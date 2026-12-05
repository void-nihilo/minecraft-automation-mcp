package minecraft.automation.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;

final class McpHttpEndpoint {
    private static final String PATH = "/mcp";
    private static final String VERSION = "2025-11-25";
    private static final Set<String> VERSIONS = Set.of(VERSION, "2025-06-18", "2025-03-26");
    private static final int MAX_REQUEST_BYTES = 256 * 1024;
    private static final int DEFAULT_PORT = 8765;

    private final McpToolCatalog catalog;
    private final Set<InetAddress> allowedTailnetPeers;
    private final BiFunction<String, JsonObject, JsonObject> tools;
    private final Logger logger;

    private McpHttpEndpoint(Set<InetAddress> allowedTailnetPeers,
                            BiFunction<String, JsonObject, JsonObject> tools, Logger logger) throws IOException {
        this.catalog = new McpToolCatalog();
        this.allowedTailnetPeers = allowedTailnetPeers;
        this.tools = tools;
        this.logger = logger;
    }

    static void start(Path configDirectory, BiFunction<String, JsonObject, JsonObject> tools, Logger logger) {
        try {
            Path settingsFile = configDirectory.resolve("minecraft-automation-mcp-http.properties");
            createIfMissing(settingsFile, "port=" + DEFAULT_PORT + "\ntailscaleAddress=\ntailscaleIpv6Address=\ntailscaleHostname=\n"
                    + "allowedTailscaleIpv4=\nallowedTailscaleIpv6=\n");
            Properties settings = new Properties();
            try (var reader = Files.newBufferedReader(settingsFile)) {
                settings.load(reader);
            }
            int port = Integer.parseInt(settings.getProperty("port", Integer.toString(DEFAULT_PORT)).strip());
            if (port < 1 || port > 65535) throw new IllegalArgumentException("MCP HTTP port must be between 1 and 65535");

            Set<InetAddress> allowedPeers = new HashSet<>();
            addAllowedPeer(settings, "allowedTailscaleIpv4", "tokenlessTailscaleIpv4", 4, allowedPeers, logger);
            addAllowedPeer(settings, "allowedTailscaleIpv6", "tokenlessTailscaleIpv6", 16, allowedPeers, logger);
            McpHttpEndpoint endpoint = new McpHttpEndpoint(Set.copyOf(allowedPeers), tools, logger);

            String hostname = withoutFinalDot(settings.getProperty("tailscaleHostname", "").strip());
            if (!hostname.isEmpty() && !hostname.matches("(?i)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+ts\\.net")) {
                logger.error("Invalid MCP tailscaleHostname; use the device's full MagicDNS name");
                hostname = "";
            }
            endpoint.listenConfigured("127.0.0.1", port, false, "");
            endpoint.listenConfigured("::1", port, false, "");
            for (String key : new String[]{"tailscaleAddress", "tailscaleIpv6Address"}) {
                String address = settings.getProperty(key, "").strip();
                if (!address.isEmpty()) endpoint.listenConfigured(address, port, true, hostname);
            }
        } catch (IOException | IllegalArgumentException exception) {
            logger.error("Could not configure the Minecraft Automation MCP HTTP endpoint", exception);
        }
    }

    private static void addAllowedPeer(Properties settings, String key, String previousKey, int addressBytes,
                                       Set<InetAddress> peers, Logger logger) {
        String value = settings.getProperty(key, settings.getProperty(previousKey, "")).strip();
        if (value.isEmpty()) return;
        InetAddress address = numericAddress(value);
        if (address == null || address.getAddress().length != addressBytes || !isTailscaleAddress(address)) {
            logger.warn("Ignoring invalid {}; use a single Tailscale IP address of the matching family", key);
            return;
        }
        peers.add(address);
    }

    private static void createIfMissing(Path path, String contents) throws IOException {
        try {
            Files.writeString(path, contents, StandardOpenOption.CREATE_NEW);
        } catch (FileAlreadyExistsException ignored) {
            // Preserve existing instance configuration.
        }
    }

    private void listenConfigured(String address, int port, boolean tailscale, String hostname) {
        try {
            InetAddress ip = numericAddress(address);
            if (ip == null || !(tailscale ? isTailscaleAddress(ip) : ip.isLoopbackAddress())) {
                throw new IllegalArgumentException("Use an address assigned locally in the Tailscale or loopback range");
            }
            HttpServer server = HttpServer.create(new InetSocketAddress(ip, port), 8);
            server.createContext(PATH, exchange -> handle(exchange, tailscale, hostname));
            server.setExecutor(Executors.newFixedThreadPool(4, job -> {
                Thread thread = new Thread(job, "Minecraft Automation MCP request");
                thread.setDaemon(true);
                return thread;
            }));
            // The dispatcher inherits the mod's daemon starter thread status.
            server.start();
            String authority = ip.getAddress().length == 16 ? "[" + address + "]" : address;
            logger.info("Minecraft Automation MCP HTTP listening at http://{}:{}{}", authority, port, PATH);
        } catch (IOException | IllegalArgumentException exception) {
            logger.error("Could not listen for Minecraft Automation MCP HTTP on {}:{}", address, port, exception);
        }
    }

    private void handle(HttpExchange exchange, boolean tailscale, String hostname) throws IOException {
        try (exchange) {
            if (!PATH.equals(exchange.getRequestURI().getRawPath())) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            var headers = exchange.getRequestHeaders();
            InetAddress peer = exchange.getRemoteAddress().getAddress();
            boolean forwardedToLoopback = !tailscale && (headers.containsKey("Forwarded")
                    || headers.containsKey("X-Forwarded-For") || headers.containsKey("X-Forwarded-Host")
                    || headers.containsKey("X-Forwarded-Proto"));
            if (!peerAllowed(tailscale, peer) || headers.containsKey("Origin") || forwardedToLoopback
                    || !validHost(exchange, tailscale, hostname)) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "POST");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            String version = headers.getFirst("MCP-Protocol-Version");
            if (version != null && !VERSIONS.contains(version)) {
                respond(exchange, 400, rpcError(JsonNull.INSTANCE, -32600, "Unsupported MCP protocol version"));
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
            if (body.length > MAX_REQUEST_BYTES) {
                exchange.sendResponseHeaders(413, -1);
                return;
            }
            handleMessage(exchange, new String(body, StandardCharsets.UTF_8));
        }
    }

    private boolean peerAllowed(boolean tailscale, InetAddress remoteAddress) {
        InetAddress peer = normalizePeer(remoteAddress);
        return tailscale ? allowedTailnetPeers.contains(peer) : peer.isLoopbackAddress();
    }

    private static InetAddress normalizePeer(InetAddress address) {
        if (!(address instanceof Inet6Address)) return address;
        try {
            // Java converts IPv4-mapped IPv6 bytes to Inet4Address here.
            return InetAddress.getByAddress(address.getAddress());
        } catch (UnknownHostException impossible) {
            throw new IllegalArgumentException("Malformed peer address", impossible);
        }
    }

    private void handleMessage(HttpExchange exchange, String body) throws IOException {
        JsonElement message;
        try {
            message = JsonParser.parseString(body);
        } catch (JsonParseException exception) {
            respond(exchange, 400, rpcError(JsonNull.INSTANCE, -32700, "Parse error"));
            return;
        }
        if (!message.isJsonObject()) {
            respond(exchange, 400, rpcError(JsonNull.INSTANCE, -32600, "Invalid JSON-RPC request"));
            return;
        }
        JsonObject request = message.getAsJsonObject();
        JsonElement id = request.get("id");
        String method = string(request, "method");
        if (!"2.0".equals(string(request, "jsonrpc")) || method == null || id != null && !validId(id)) {
            respond(exchange, 400, rpcError(JsonNull.INSTANCE, -32600, "Invalid JSON-RPC request"));
            return;
        }
        if (id == null) {
            // Notifications, including initialized and cancelled, never execute a tool.
            exchange.sendResponseHeaders(202, -1);
            return;
        }
        JsonElement params = request.get("params");
        if (params != null && !params.isJsonObject()) {
            respond(exchange, 200, rpcError(id, -32602, "Expected an object for params"));
            return;
        }
        try {
            JsonObject arguments = params == null ? new JsonObject() : params.getAsJsonObject();
            JsonObject result = switch (method) {
                case "initialize" -> initialize(arguments);
                case "ping" -> new JsonObject();
                case "tools/list" -> catalog.listing();
                case "tools/call" -> callTool(arguments);
                default -> null;
            };
            respond(exchange, 200, result == null
                    ? rpcError(id, -32601, "Method not found") : envelope(id, "result", result));
        } catch (IllegalArgumentException exception) {
            respond(exchange, 200, rpcError(id, -32602, exception.getMessage()));
        } catch (RuntimeException exception) {
            // Never write request bodies or credentials to the instance log.
            logger.error("Unexpected Minecraft Automation MCP HTTP failure ({})", exception.getClass().getSimpleName());
            respond(exchange, 200, rpcError(id, -32603, "Internal error"));
        }
    }

    private JsonObject callTool(JsonObject params) {
        String name = string(params, "name");
        if (name == null || !catalog.contains(name)) throw new IllegalArgumentException("Unknown MCP tool");
        JsonObject arguments;
        try {
            arguments = catalog.arguments(name, params.get("arguments"));
        } catch (IllegalArgumentException exception) {
            return toolError("invalid_arguments", exception.getMessage());
        }
        return tools.apply(name, arguments);
    }

    private static JsonObject initialize(JsonObject arguments) {
        String requested = string(arguments, "protocolVersion");
        if (requested == null) throw new IllegalArgumentException("Missing protocolVersion");
        JsonObject capabilities = new JsonObject();
        capabilities.add("tools", new JsonObject());
        JsonObject info = new JsonObject();
        info.addProperty("name", "minecraft-automation-mcp");
        info.addProperty("version", "0.1.0");
        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", VERSIONS.contains(requested) ? requested : VERSION);
        result.add("capabilities", capabilities);
        result.add("serverInfo", info);
        return result;
    }

    static JsonObject toolResult(JsonObject value, boolean failed) {
        JsonObject text = new JsonObject();
        text.addProperty("type", "text");
        text.addProperty("text", value.toString());
        JsonArray content = new JsonArray();
        content.add(text);
        JsonObject result = new JsonObject();
        result.add("content", content);
        result.add("structuredContent", value);
        result.addProperty("isError", failed);
        return result;
    }

    static JsonObject toolError(String code, String message) {
        JsonObject value = new JsonObject();
        value.addProperty("code", code);
        value.addProperty("message", message);
        return toolResult(value, true);
    }

    private static boolean isTailscaleAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) return bytes[0] == 100 && (bytes[1] & 0xc0) == 64;
        return (bytes[0] & 0xff) == 0xfd && bytes[1] == 0x7a && bytes[2] == 0x11
                && bytes[3] == 0x5c && (bytes[4] & 0xff) == 0xa1 && (bytes[5] & 0xff) == 0xe0;
    }

    private static boolean validHost(HttpExchange exchange, boolean tailscale, String hostname) {
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (host == null) return false;
        InetSocketAddress local = exchange.getLocalAddress();
        String suffix = ":" + local.getPort();
        if (host.endsWith(suffix)) host = host.substring(0, host.length() - suffix.length());
        else if (local.getPort() != 80) return false;
        if (host.startsWith("[") && host.endsWith("]")) {
            String literal = host.substring(1, host.length() - 1);
            return literal.indexOf(':') >= 0 && local.getAddress().equals(numericAddress(literal));
        }
        if (host.indexOf(':') >= 0) return false;
        if (local.getAddress().equals(numericAddress(host))) return true;
        host = withoutFinalDot(host);
        return tailscale ? !hostname.isEmpty() && hostname.equalsIgnoreCase(host) : "localhost".equalsIgnoreCase(host);
    }

    private static InetAddress numericAddress(String value) {
        if (!value.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")
                && !(value.indexOf(':') >= 0 && value.matches("[0-9a-fA-F:]+"))) return null;
        try {
            return InetAddress.getByName(value);
        } catch (UnknownHostException exception) {
            return null;
        }
    }

    private static String withoutFinalDot(String name) {
        return name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
    }

    private static boolean validId(JsonElement id) {
        return id.isJsonPrimitive() && (id.getAsJsonPrimitive().isString() || id.getAsJsonPrimitive().isNumber());
    }

    private static String string(JsonObject object, String name) {
        JsonElement value = object.get(name);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : null;
    }

    private static JsonObject rpcError(JsonElement id, int code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        return envelope(id, "error", error);
    }

    private static JsonObject envelope(JsonElement id, String key, JsonObject value) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", id);
        response.add(key, value);
        return response;
    }

    private static void respond(HttpExchange exchange, int status, JsonObject response) throws IOException {
        byte[] body = response.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }
}
