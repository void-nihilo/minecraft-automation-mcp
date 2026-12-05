package minecraft.automation.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

final class McpToolCatalog {
    private final JsonObject catalog;
    private final Map<String, JsonObject> schemas = new HashMap<>();

    McpToolCatalog() throws IOException {
        try (var resource = McpToolCatalog.class.getResourceAsStream("/minecraft-automation-mcp-tools.json")) {
            if (resource == null) throw new IOException("Missing MCP tool catalog");
            catalog = JsonParser.parseReader(new InputStreamReader(resource, StandardCharsets.UTF_8)).getAsJsonObject();
        }
        for (JsonElement element : catalog.getAsJsonArray("tools")) {
            JsonObject tool = element.getAsJsonObject();
            schemas.put(tool.get("name").getAsString(), tool.getAsJsonObject("inputSchema"));
        }
    }

    JsonObject listing() {
        return catalog;
    }

    boolean contains(String name) {
        return schemas.containsKey(name);
    }

    JsonObject arguments(String name, JsonElement value) {
        return validate(schemas.get(name), value == null ? new JsonObject() : value, "arguments").getAsJsonObject();
    }

    // The catalog uses the JSON Schema subset emitted by the project's Zod schemas.
    private static JsonElement validate(JsonObject schema, JsonElement value, String path) {
        if (schema.has("anyOf")) {
            for (JsonElement alternative : schema.getAsJsonArray("anyOf")) {
                try {
                    return validate(alternative.getAsJsonObject(), value, path);
                } catch (IllegalArgumentException ignored) {
                    // Try the next permitted shape.
                }
            }
            throw invalid(path);
        }
        String type = schema.get("type").getAsString();
        if (schema.has("enum") && !schema.getAsJsonArray("enum").contains(value)) throw invalid(path);
        return switch (type) {
            case "object" -> object(schema, value, path);
            case "array" -> array(schema, value, path);
            case "string" -> string(schema, value, path);
            case "integer", "number" -> number(schema, value, path, type.equals("integer"));
            case "null" -> {
                if (!value.isJsonNull()) throw invalid(path);
                yield value;
            }
            case "boolean" -> {
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw invalid(path);
                yield value;
            }
            default -> throw new IllegalStateException("Unsupported MCP schema type " + type);
        };
    }

    private static JsonObject object(JsonObject schema, JsonElement value, String path) {
        if (!value.isJsonObject()) throw invalid(path);
        JsonObject input = value.getAsJsonObject();
        JsonObject result = new JsonObject();
        if (schema.has("required")) {
            for (JsonElement field : schema.getAsJsonArray("required")) {
                if (!input.has(field.getAsString())) throw invalid(path + "." + field.getAsString());
            }
        }
        for (var property : schema.getAsJsonObject("properties").entrySet()) {
            String name = property.getKey();
            if (input.has(name)) result.add(name, validate(property.getValue().getAsJsonObject(), input.get(name), path + "." + name));
        }
        return result;
    }

    private static JsonArray array(JsonObject schema, JsonElement value, String path) {
        if (!value.isJsonArray()) throw invalid(path);
        JsonArray input = value.getAsJsonArray();
        checkLength(schema, input.size(), "minItems", "maxItems", path);
        JsonArray result = new JsonArray(input.size());
        for (int index = 0; index < input.size(); index++) {
            result.add(validate(schema.getAsJsonObject("items"), input.get(index), path + "[" + index + "]"));
        }
        return result;
    }

    private static JsonElement string(JsonObject schema, JsonElement value, String path) {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw invalid(path);
        String text = value.getAsString();
        checkLength(schema, text.length(), "minLength", "maxLength", path);
        if (schema.has("pattern") && !Pattern.compile(schema.get("pattern").getAsString()).matcher(text).find()) throw invalid(path);
        if (schema.has("format") && "uuid".equals(schema.get("format").getAsString())
                && !UUID.fromString(text).toString().equalsIgnoreCase(text)) throw invalid(path);
        return value;
    }

    private static JsonElement number(JsonObject schema, JsonElement value, String path, boolean integer) {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw invalid(path);
        BigDecimal number = value.getAsBigDecimal();
        if (integer && number.stripTrailingZeros().scale() > 0
                || schema.has("minimum") && number.compareTo(schema.get("minimum").getAsBigDecimal()) < 0
                || schema.has("maximum") && number.compareTo(schema.get("maximum").getAsBigDecimal()) > 0
                || schema.has("exclusiveMinimum") && number.compareTo(schema.get("exclusiveMinimum").getAsBigDecimal()) <= 0) {
            throw invalid(path);
        }
        return value;
    }

    private static void checkLength(JsonObject schema, int length, String minimum, String maximum, String path) {
        if (schema.has(minimum) && length < schema.get(minimum).getAsInt()
                || schema.has(maximum) && length > schema.get(maximum).getAsInt()) throw invalid(path);
    }

    private static IllegalArgumentException invalid(String path) {
        return new IllegalArgumentException("Invalid or missing value at " + path);
    }
}
