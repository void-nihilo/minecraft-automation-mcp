package minecraft.automation.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.GlobalPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class WirelessMeNetwork {
    record Target(ResourceLocation dimension, BlockPos pos, Direction side, String expected) {}
    private record Network(UUID id, String name, boolean online) {}
    private record Device(Object key, JsonObject row, UUID previous, boolean linked) {}

    // GTLCore is optional. Use its shared member and network APIs, not block-specific NBT.
    private static final String API = "org.gtlcore.gtlcore.integration.ae2.wireless.";
    private final MinecraftServer server;
    private final Class<?> runtime;
    private final Class<?> member;
    private final Object data;
    private final Map<UUID, Network> networks = new LinkedHashMap<>();

    private WirelessMeNetwork(MinecraftServer server) throws ReflectiveOperationException {
        this.server = server;
        runtime = Class.forName(API + "WirelessAeNetworkRuntime");
        member = Class.forName(API + "WirelessAeSavedData$MemberKey");
        data = Class.forName(API + "WirelessAeSavedData").getMethod("get", MinecraftServer.class).invoke(null, server);
        var profile = server.getSingleplayerProfile();
        ServerPlayer host = profile == null ? null : server.getPlayerList().getPlayer(profile.getId());
        if (host == null) throw new BridgeError("host_missing", "Singleplayer host is not online");
        List<?> accessible = (List<?>) runtime.getMethod("getAccessibleNetworkInfo", ServerPlayer.class).invoke(null, host);
        for (Object info : accessible) {
            UUID id = (UUID) info.getClass().getMethod("frequency").invoke(info);
            String name = (String) info.getClass().getMethod("name").invoke(info);
            Object core = runtime.getMethod("getLoadedCore", MinecraftServer.class, UUID.class).invoke(null, server, id);
            boolean online = core != null && (boolean) core.getClass().getMethod("isLinkedToAeNetwork").invoke(core);
            networks.put(id, new Network(id, name, online));
        }
    }

    static JsonObject run(MinecraftServer server, String action, String network, List<Target> targets) {
        try {
            return new WirelessMeNetwork(server).execute(action == null ? "inspect" : action, network, targets);
        } catch (ReflectiveOperationException e) {
            throw new BridgeError("wireless_me_api_error", "GTL wireless ME API: " + (e.getCause() == null ? e : e.getCause()));
        }
    }

    private Network select(String selector) {
        var matches = networks.values().stream()
                .filter(n -> n.id.toString().equalsIgnoreCase(selector) || selector.equals(n.name)).toList();
        if (matches.size() != 1) throw new BridgeError("network_selection",
                "Choose one accessible network by exact name or UUID. Matches: " + matches.size());
        return matches.get(0);
    }

    private JsonObject execute(String action, String selector, List<Target> targets) throws ReflectiveOperationException {
        boolean write = !action.equals("inspect");
        if (write && (targets.isEmpty() || selector == null)) throw new IllegalArgumentException("Missing targets or network");
        Network chosen = selector == null ? null : select(selector);
        if (action.equals("connect") && !chosen.online) throw new BridgeError("core_offline", "Wireless core is offline");
        JsonObject result = new JsonObject();
        JsonArray available = new JsonArray();
        for (Network n : networks.values()) {
            JsonObject item = new JsonObject();
            item.addProperty("id", n.id.toString());
            item.addProperty("name", n.name);
            item.addProperty("online", n.online);
            available.add(item);
        }
        result.add("networks", available);
        var devices = new ArrayList<Device>();
        var seen = new HashSet<>();
        for (Target t : targets) {
            ServerLevel level = MinecraftAutomationBridge.loadedLevel(server, t.dimension, t.pos);
            String block = ForgeRegistries.BLOCKS.getKey(level.getBlockState(t.pos).getBlock()).toString();
            if ((write || t.expected != null) && !block.equals(t.expected)) {
                throw new BridgeError("block_mismatch", "Check expectedBlock at " + t.pos + " (found " + block + ")");
            }
            Object key = member.getConstructor(GlobalPos.class, Direction.class)
                    .newInstance(GlobalPos.of(level.dimension(), t.pos), t.side);
            if (!seen.add(key)) throw new BridgeError("duplicate_target", "Duplicate wireless endpoint at " + t.pos);
            boolean bindable = (boolean) runtime.getMethod("canBindAsWirelessTarget", ServerLevel.class, BlockPos.class,
                    Direction.class).invoke(null, level, t.pos, t.side);
            UUID previous = binding(key);
            boolean linked = previous != null && wireless(previous, key);
            if (write && previous != null && !chosen.id.equals(previous)) {
                throw new BridgeError("network_mismatch", "Different wireless binding at " + t.pos);
            }
            if (action.equals("connect") && !linked) {
                if (!bindable) throw new BridgeError("unsupported_target", "No bindable ME device at " + t.pos);
                UUID wired = (UUID) runtime.getMethod("findWiredNetworkFrequency", MinecraftServer.class, member)
                        .invoke(null, server, key);
                if (wired != null) throw new BridgeError("wired_target", "Already connected by cable at " + t.pos);
            }
            JsonObject row = MinecraftAutomationBridge.positionJson(t.pos);
            row.addProperty("block", block);
            if (t.side != null) row.addProperty("side", t.side.getName());
            row.addProperty("bindable", bindable);
            devices.add(new Device(key, row, previous, linked));
        }

        JsonArray rows = new JsonArray();
        int changed = 0;
        for (Device d : devices) {
            boolean modified = false;
            if (action.equals("connect") && !d.linked) {
                String status = ((Enum<?>) runtime.getMethod("connectMemberNow", MinecraftServer.class, UUID.class, member)
                        .invoke(null, server, chosen.id, d.key)).name();
                d.row.addProperty("status", status);
                if (status.equals("CONNECTED") || status.equals("ALREADY_CONNECTED")) {
                    data.getClass().getMethod("addMember", UUID.class, member).invoke(data, chosen.id, d.key);
                    runtime.getMethod("requestReconnect", UUID.class).invoke(null, chosen.id);
                    modified = true;
                }
            } else if (action.equals("disconnect") && d.previous != null) {
                data.getClass().getMethod("removeMember", UUID.class, member).invoke(data, chosen.id, d.key);
                runtime.getMethod("disconnectMember", UUID.class, member).invoke(null, chosen.id, d.key);
                modified = true;
            }
            if (modified) changed++;
            d.row.addProperty("changed", modified);
            rows.add(d.row);
        }
        int succeeded = 0;
        for (Device d : devices) {
            UUID id = binding(d.key);
            boolean linked = id != null && wireless(id, d.key);
            boolean connected = id != null && (boolean) runtime.getMethod("isMemberConnected", MinecraftServer.class,
                    UUID.class, member).invoke(null, server, id, d.key);
            d.row.addProperty("bound", id != null);
            d.row.addProperty("wireless", linked);
            d.row.addProperty("connected", connected);
            if (networks.containsKey(id)) {
                d.row.addProperty("network", networks.get(id).name);
                d.row.addProperty("networkId", id.toString());
            }
            boolean ok = switch (action) {
                case "connect" -> chosen.id.equals(id) && linked && connected;
                case "disconnect" -> id == null && !wireless(chosen.id, d.key);
                default -> true;
            };
            d.row.addProperty("ok", ok);
            if (ok) succeeded++;
        }
        result.add("targets", rows);
        result.addProperty("changed", changed);
        result.addProperty("succeeded", succeeded);
        result.addProperty("failed", devices.size() - succeeded);
        return result;
    }

    private UUID binding(Object key) throws ReflectiveOperationException {
        return (UUID) data.getClass().getMethod("getExactMemberNetwork", member).invoke(data, key);
    }

    private boolean wireless(UUID id, Object key) throws ReflectiveOperationException {
        return (boolean) runtime.getMethod("hasWirelessConnection", UUID.class, member).invoke(null, id, key);
    }
}
