package minecraft.automation.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

public final class UserMarkerStore {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "minecraft-automation-mcp-markers.json";

    public record GroupPreset(String id, String defaultName, int rgb) {
        public String hexColor() {
            return String.format("#%06X", rgb & 0xFFFFFF);
        }
    }

    public record ChunkKey(String dimension, int chunkX, int chunkZ) implements Comparable<ChunkKey> {
        @Override
        public int compareTo(ChunkKey other) {
            int dim = this.dimension.compareTo(other.dimension);
            if (dim != 0) return dim;
            int x = Integer.compare(this.chunkX, other.chunkX);
            if (x != 0) return x;
            return Integer.compare(this.chunkZ, other.chunkZ);
        }
    }

    public record PointMarker(
            int id,
            String dimension,
            int x,
            int y,
            int z,
            String group,
            String blockId,
            String blockName,
            String label,
            long createdAt
    ) {
        public String displayLabel() {
            if (label != null && !label.isBlank()) return label;
            if (blockName != null && !blockName.isBlank()) return blockName;
            if (blockId != null && !blockId.isBlank()) return blockId;
            return "#" + id;
        }
    }

    public record ClearResult(int clearedChunks, int clearedPoints, int remainingChunks, int remainingPoints) {}

    public static final List<GroupPreset> GROUPS = List.of(
            new GroupPreset("target", "目标区", 0xFF9F1C),
            new GroupPreset("build", "新建区", 0x2EC4B6),
            new GroupPreset("modify", "待改造", 0x3A86FF),
            new GroupPreset("avoid", "避开区", 0xE71D36),
            new GroupPreset("extra1", "分组5", 0x9B5DE5),
            new GroupPreset("extra2", "分组6", 0xF9C74F)
    );

    private static final Map<String, GroupPreset> GROUP_MAP = new LinkedHashMap<>();
    static {
        for (GroupPreset group : GROUPS) {
            GROUP_MAP.put(group.id(), group);
        }
    }

    private static final Map<ChunkKey, String> CHUNKS = new TreeMap<>();
    private static final List<PointMarker> POINTS = new ArrayList<>();
    private static final Map<String, String> GROUP_NOTES = new LinkedHashMap<>();
    private static Path storageFile;
    private static String activeGroup = GROUPS.get(0).id();
    private static boolean worldHighlightEnabled = true;
    private static int nextPointId = 1;

    private UserMarkerStore() {}

    public static GroupPreset groupById(String id) {
        GroupPreset found = id == null ? null : GROUP_MAP.get(id);
        return found != null ? found : GROUPS.get(0);
    }

    public static synchronized boolean isValidGroup(String id) {
        return id != null && GROUP_MAP.containsKey(id);
    }

    public static synchronized String resolveGroupId(String idOrName) {
        if (idOrName == null || idOrName.isBlank()) return null;
        String trimmed = idOrName.trim();
        if (GROUP_MAP.containsKey(trimmed)) return trimmed;
        for (GroupPreset preset : GROUPS) {
            if (trimmed.equalsIgnoreCase(preset.id())
                    || trimmed.equalsIgnoreCase(preset.defaultName())
                    || trimmed.equalsIgnoreCase(groupDisplayName(preset.id()))) {
                return preset.id();
            }
        }
        return null;
    }

    public static synchronized List<ChunkKey> chunksForGroup(String dimensionOrNull, String groupId) {
        List<ChunkKey> result = new ArrayList<>();
        for (var entry : CHUNKS.entrySet()) {
            if (entry.getValue().equals(groupId)
                    && (dimensionOrNull == null || dimensionOrNull.equals(entry.getKey().dimension()))) {
                result.add(entry.getKey());
            }
        }
        return result;
    }

    public static synchronized void bindWorld(MinecraftServer server) {
        Path dataDir = server.getWorldPath(LevelResource.ROOT).resolve("data");
        storageFile = dataDir.resolve(FILE_NAME);
        CHUNKS.clear();
        POINTS.clear();
        GROUP_NOTES.clear();
        nextPointId = 1;
        loadLocked();
    }

    public static synchronized void unbindWorld() {
        saveLocked();
        storageFile = null;
        CHUNKS.clear();
        POINTS.clear();
        GROUP_NOTES.clear();
        nextPointId = 1;
    }

    public static synchronized String activeGroup() {
        return activeGroup;
    }

    public static synchronized void setActiveGroup(String groupId) {
        if (GROUP_MAP.containsKey(groupId)) {
            activeGroup = groupId;
        }
    }

    public static synchronized boolean isWorldHighlightEnabled() {
        return worldHighlightEnabled;
    }

    public static synchronized void setWorldHighlightEnabled(boolean enabled) {
        worldHighlightEnabled = enabled;
    }

    public static synchronized String groupNote(String groupId) {
        return GROUP_NOTES.getOrDefault(groupId, "");
    }

    public static synchronized String groupDisplayName(String groupId) {
        GroupPreset preset = groupById(groupId);
        String note = GROUP_NOTES.get(preset.id());
        return (note == null || note.isBlank()) ? preset.defaultName() : note.trim();
    }

    public static synchronized void setGroupNote(String groupId, String note) {
        if (!GROUP_MAP.containsKey(groupId)) return;
        String clean = note == null ? "" : note.trim();
        if (clean.length() > 64) clean = clean.substring(0, 64);
        String prev = GROUP_NOTES.getOrDefault(groupId, "");
        if (Objects.equals(prev, clean)) return;
        if (clean.isEmpty()) {
            GROUP_NOTES.remove(groupId);
        } else {
            GROUP_NOTES.put(groupId, clean);
        }
        saveLocked();
    }

    public static synchronized boolean setChunk(String dimension, int chunkX, int chunkZ, String groupId) {
        if (dimension == null || dimension.isBlank() || !GROUP_MAP.containsKey(groupId)) return false;
        ChunkKey key = new ChunkKey(dimension, chunkX, chunkZ);
        if (groupId.equals(CHUNKS.get(key))) return false;
        CHUNKS.put(key, groupId);
        saveLocked();
        return true;
    }

    public static synchronized boolean removeChunk(String dimension, int chunkX, int chunkZ) {
        if (dimension == null || dimension.isBlank()) return false;
        if (CHUNKS.remove(new ChunkKey(dimension, chunkX, chunkZ)) != null) {
            saveLocked();
            return true;
        }
        return false;
    }

    public static synchronized String chunkGroup(String dimension, int chunkX, int chunkZ) {
        return CHUNKS.get(new ChunkKey(dimension, chunkX, chunkZ));
    }

    public static synchronized Map<ChunkKey, String> snapshotChunks(String dimension) {
        Map<ChunkKey, String> copy = new LinkedHashMap<>();
        for (var entry : CHUNKS.entrySet()) {
            if (dimension == null || dimension.equals(entry.getKey().dimension())) {
                copy.put(entry.getKey(), entry.getValue());
            }
        }
        return copy;
    }

    public static synchronized List<PointMarker> snapshotPoints(String dimension) {
        List<PointMarker> copy = new ArrayList<>();
        for (PointMarker point : POINTS) {
            if (dimension == null || dimension.equals(point.dimension())) {
                copy.add(point);
            }
        }
        return copy;
    }

    public static synchronized PointMarker togglePoint(
            String dimension, BlockPos pos, String groupId, String blockId, String blockName, String label) {
        for (int i = 0; i < POINTS.size(); i++) {
            PointMarker existing = POINTS.get(i);
            if (existing.dimension().equals(dimension)
                    && existing.x() == pos.getX()
                    && existing.y() == pos.getY()
                    && existing.z() == pos.getZ()) {
                POINTS.remove(i);
                saveLocked();
                return null;
            }
        }
        String resolvedGroup = GROUP_MAP.containsKey(groupId) ? groupId : activeGroup;
        PointMarker created = new PointMarker(
                nextPointId++,
                dimension,
                pos.getX(),
                pos.getY(),
                pos.getZ(),
                resolvedGroup,
                blockId == null ? "" : blockId,
                blockName == null ? "" : blockName,
                label == null ? "" : label.trim(),
                System.currentTimeMillis()
        );
        POINTS.add(created);
        saveLocked();
        return created;
    }

    public static synchronized boolean removePoint(int id) {
        boolean removed = POINTS.removeIf(point -> point.id() == id);
        if (removed) saveLocked();
        return removed;
    }

    public static synchronized int countInGroup(String dimension, String groupId) {
        int count = 0;
        for (var entry : CHUNKS.entrySet()) {
            if (entry.getValue().equals(groupId)
                    && (dimension == null || dimension.equals(entry.getKey().dimension()))) {
                count++;
            }
        }
        for (PointMarker point : POINTS) {
            if (point.group().equals(groupId)
                    && (dimension == null || dimension.equals(point.dimension()))) {
                count++;
            }
        }
        return count;
    }

    public static synchronized int totalCount() {
        return CHUNKS.size() + POINTS.size();
    }

    public static synchronized ClearResult clear(String dimension, String groupId) {
        int beforeChunks = CHUNKS.size();
        int beforePoints = POINTS.size();
        CHUNKS.entrySet().removeIf(entry ->
                (dimension == null || dimension.equals(entry.getKey().dimension()))
                        && (groupId == null || groupId.equals(entry.getValue())));
        POINTS.removeIf(point ->
                (dimension == null || dimension.equals(point.dimension()))
                        && (groupId == null || groupId.equals(point.group())));
        int clearedChunks = beforeChunks - CHUNKS.size();
        int clearedPoints = beforePoints - POINTS.size();
        if (clearedChunks > 0 || clearedPoints > 0) {
            saveLocked();
        }
        return new ClearResult(clearedChunks, clearedPoints, CHUNKS.size(), POINTS.size());
    }

    public static synchronized JsonObject toMcpJson(MinecraftServer server, String filterDimension, String filterGroup) {
        JsonObject root = new JsonObject();
        root.addProperty("world", server.getWorldPath(LevelResource.ROOT).normalize().getFileName().toString());
        ServerPlayer player = server.getPlayerList().getPlayers().isEmpty()
                ? null
                : server.getPlayerList().getPlayers().get(0);
        if (player != null) {
            root.addProperty("currentDimension", player.level().dimension().location().toString());
            root.add("playerPosition", MinecraftAutomationBridge.positionJson(player.blockPosition()));
        }

        Map<String, Integer> chunkCountByGroup = new LinkedHashMap<>();
        Map<String, Integer> pointCountByGroup = new LinkedHashMap<>();
        for (GroupPreset preset : GROUPS) {
            chunkCountByGroup.put(preset.id(), 0);
            pointCountByGroup.put(preset.id(), 0);
        }

        // Grouped summaries by (dimension + group)
        record DimGroup(String dimension, String group) {}
        Map<DimGroup, List<ChunkKey>> groupedChunks = new LinkedHashMap<>();
        JsonArray chunksArray = new JsonArray();

        for (var entry : CHUNKS.entrySet()) {
            ChunkKey key = entry.getKey();
            String group = entry.getValue();
            if (filterDimension != null && !filterDimension.equals(key.dimension())) continue;
            if (filterGroup != null && !filterGroup.equals(group)) continue;

            chunkCountByGroup.merge(group, 1, Integer::sum);
            groupedChunks.computeIfAbsent(new DimGroup(key.dimension(), group), k -> new ArrayList<>()).add(key);

            JsonObject chunkObj = new JsonObject();
            chunkObj.addProperty("dimension", key.dimension());
            chunkObj.addProperty("group", group);
            chunkObj.addProperty("groupName", groupDisplayName(group));
            chunkObj.addProperty("chunkX", key.chunkX());
            chunkObj.addProperty("chunkZ", key.chunkZ());
            chunkObj.addProperty("minX", key.chunkX() * 16);
            chunkObj.addProperty("maxX", key.chunkX() * 16 + 15);
            chunkObj.addProperty("minZ", key.chunkZ() * 16);
            chunkObj.addProperty("maxZ", key.chunkZ() * 16 + 15);
            chunksArray.add(chunkObj);
        }

        JsonArray chunkGroupsArray = new JsonArray();
        for (var entry : groupedChunks.entrySet()) {
            DimGroup dg = entry.getKey();
            List<ChunkKey> list = entry.getValue();
            int minCx = Integer.MAX_VALUE, maxCx = Integer.MIN_VALUE;
            int minCz = Integer.MAX_VALUE, maxCz = Integer.MIN_VALUE;
            JsonArray coords = new JsonArray();
            for (ChunkKey key : list) {
                minCx = Math.min(minCx, key.chunkX());
                maxCx = Math.max(maxCx, key.chunkX());
                minCz = Math.min(minCz, key.chunkZ());
                maxCz = Math.max(maxCz, key.chunkZ());
                JsonArray pair = new JsonArray();
                pair.add(key.chunkX());
                pair.add(key.chunkZ());
                coords.add(pair);
            }
            JsonObject summary = new JsonObject();
            summary.addProperty("dimension", dg.dimension());
            summary.addProperty("group", dg.group());
            summary.addProperty("groupName", groupDisplayName(dg.group()));
            summary.addProperty("color", groupById(dg.group()).hexColor());
            summary.addProperty("chunkCount", list.size());
            summary.addProperty("minChunkX", minCx);
            summary.addProperty("maxChunkX", maxCx);
            summary.addProperty("minChunkZ", minCz);
            summary.addProperty("maxChunkZ", maxCz);
            summary.addProperty("minX", minCx * 16);
            summary.addProperty("maxX", maxCx * 16 + 15);
            summary.addProperty("minZ", minCz * 16);
            summary.addProperty("maxZ", maxCz * 16 + 15);
            summary.add("chunks", coords);
            chunkGroupsArray.add(summary);
        }

        JsonArray pointsArray = new JsonArray();
        List<PointMarker> sortedPoints = new ArrayList<>(POINTS);
        sortedPoints.sort(Comparator.comparingInt(PointMarker::id));
        for (PointMarker point : sortedPoints) {
            if (filterDimension != null && !filterDimension.equals(point.dimension())) continue;
            if (filterGroup != null && !filterGroup.equals(point.group())) continue;

            pointCountByGroup.merge(point.group(), 1, Integer::sum);
            JsonObject obj = new JsonObject();
            obj.addProperty("id", point.id());
            obj.addProperty("dimension", point.dimension());
            obj.addProperty("group", point.group());
            obj.addProperty("groupName", groupDisplayName(point.group()));
            obj.addProperty("label", point.displayLabel());
            if (!point.blockId().isEmpty()) obj.addProperty("blockId", point.blockId());
            if (!point.blockName().isEmpty()) obj.addProperty("blockName", point.blockName());
            obj.add("position", MinecraftAutomationBridge.positionJson(new BlockPos(point.x(), point.y(), point.z())));
            JsonObject chunk = new JsonObject();
            chunk.addProperty("x", point.x() >> 4);
            chunk.addProperty("z", point.z() >> 4);
            obj.add("chunk", chunk);
            pointsArray.add(obj);
        }

        JsonArray groupsArray = new JsonArray();
        for (GroupPreset preset : GROUPS) {
            int cc = chunkCountByGroup.getOrDefault(preset.id(), 0);
            int pc = pointCountByGroup.getOrDefault(preset.id(), 0);
            String note = GROUP_NOTES.getOrDefault(preset.id(), "");
            if (filterGroup != null && !filterGroup.equals(preset.id())) continue;
            if (cc == 0 && pc == 0 && note.isEmpty()) continue;

            JsonObject g = new JsonObject();
            g.addProperty("id", preset.id());
            g.addProperty("defaultName", preset.defaultName());
            g.addProperty("note", note);
            g.addProperty("displayName", groupDisplayName(preset.id()));
            g.addProperty("color", preset.hexColor());
            g.addProperty("chunkCount", cc);
            g.addProperty("pointCount", pc);
            groupsArray.add(g);
        }

        root.addProperty("totalChunks", chunksArray.size());
        root.addProperty("totalPoints", pointsArray.size());
        root.add("groups", groupsArray);
        root.add("chunkGroups", chunkGroupsArray);
        root.add("chunks", chunksArray);
        root.add("points", pointsArray);
        return root;
    }

    private static void loadLocked() {
        if (storageFile == null || !Files.isRegularFile(storageFile)) return;
        try {
            String raw = Files.readString(storageFile, StandardCharsets.UTF_8);
            JsonElement parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) return;
            JsonObject root = parsed.getAsJsonObject();

            if (root.has("groupNotes") && root.get("groupNotes").isJsonObject()) {
                for (var entry : root.getAsJsonObject("groupNotes").entrySet()) {
                    if (GROUP_MAP.containsKey(entry.getKey()) && entry.getValue().isJsonPrimitive()) {
                        String val = entry.getValue().getAsString().trim();
                        if (!val.isEmpty()) GROUP_NOTES.put(entry.getKey(), val);
                    }
                }
            }
            if (root.has("chunks") && root.get("chunks").isJsonArray()) {
                for (JsonElement elem : root.getAsJsonArray("chunks")) {
                    if (!elem.isJsonObject()) continue;
                    JsonObject obj = elem.getAsJsonObject();
                    String dim = obj.has("dimension") ? obj.get("dimension").getAsString() : "";
                    String group = obj.has("group") ? obj.get("group").getAsString() : GROUPS.get(0).id();
                    if (!dim.isBlank() && obj.has("chunkX") && obj.has("chunkZ")) {
                        if (!GROUP_MAP.containsKey(group)) group = GROUPS.get(0).id();
                        CHUNKS.put(new ChunkKey(dim, obj.get("chunkX").getAsInt(), obj.get("chunkZ").getAsInt()), group);
                    }
                }
            }
            if (root.has("points") && root.get("points").isJsonArray()) {
                int maxId = 0;
                for (JsonElement elem : root.getAsJsonArray("points")) {
                    if (!elem.isJsonObject()) continue;
                    JsonObject obj = elem.getAsJsonObject();
                    int id = obj.has("id") ? obj.get("id").getAsInt() : ++maxId;
                    maxId = Math.max(maxId, id);
                    String dim = obj.has("dimension") ? obj.get("dimension").getAsString() : "";
                    String group = obj.has("group") ? obj.get("group").getAsString() : GROUPS.get(0).id();
                    if (!GROUP_MAP.containsKey(group)) group = GROUPS.get(0).id();
                    if (dim.isBlank() || !obj.has("x") || !obj.has("y") || !obj.has("z")) continue;
                    POINTS.add(new PointMarker(
                            id,
                            dim,
                            obj.get("x").getAsInt(),
                            obj.get("y").getAsInt(),
                            obj.get("z").getAsInt(),
                            group,
                            obj.has("blockId") ? obj.get("blockId").getAsString() : "",
                            obj.has("blockName") ? obj.get("blockName").getAsString() : "",
                            obj.has("label") ? obj.get("label").getAsString() : "",
                            obj.has("createdAt") ? obj.get("createdAt").getAsLong() : 0L
                    ));
                }
                nextPointId = Math.max(1, maxId + 1);
            }
        } catch (Exception exception) {
            LOGGER.warn("Minecraft Automation MCP could not load user markers from {}", storageFile, exception);
        }
    }

    private static void saveLocked() {
        if (storageFile == null) return;
        try {
            Files.createDirectories(storageFile.getParent());
            JsonObject root = new JsonObject();
            root.addProperty("version", 1);

            JsonObject notes = new JsonObject();
            for (var entry : GROUP_NOTES.entrySet()) {
                notes.addProperty(entry.getKey(), entry.getValue());
            }
            root.add("groupNotes", notes);

            JsonArray chunks = new JsonArray();
            for (var entry : CHUNKS.entrySet()) {
                JsonObject obj = new JsonObject();
                obj.addProperty("dimension", entry.getKey().dimension());
                obj.addProperty("chunkX", entry.getKey().chunkX());
                obj.addProperty("chunkZ", entry.getKey().chunkZ());
                obj.addProperty("group", entry.getValue());
                chunks.add(obj);
            }
            root.add("chunks", chunks);

            JsonArray points = new JsonArray();
            for (PointMarker point : POINTS) {
                JsonObject obj = new JsonObject();
                obj.addProperty("id", point.id());
                obj.addProperty("dimension", point.dimension());
                obj.addProperty("x", point.x());
                obj.addProperty("y", point.y());
                obj.addProperty("z", point.z());
                obj.addProperty("group", point.group());
                obj.addProperty("blockId", point.blockId());
                obj.addProperty("blockName", point.blockName());
                obj.addProperty("label", point.label());
                obj.addProperty("createdAt", point.createdAt());
                points.add(obj);
            }
            root.add("points", points);

            Files.writeString(storageFile, GSON.toJson(root), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            LOGGER.warn("Minecraft Automation MCP could not save user markers to {}", storageFile, exception);
        }
    }
}
