package minecraft.automation.mcp;

import appeng.api.config.Actionable;
import appeng.api.stacks.AEItemKey;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import minecraft.automation.mcp.UserMarkerStore.ChunkKey;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

final class BlockScanOperations {
    private static final int MAX_SCAN_CHUNKS = 256;
    private static final int MAX_REPLACEMENTS = 128;

    private BlockScanOperations() {}

    static JsonObject findBlocks(MinecraftServer server, JsonObject request) {
        String markerGroupArg = MinecraftAutomationBridge.optionalStringField(request, "markerGroup");
        String dimArg = MinecraftAutomationBridge.optionalStringField(request, "dimension");
        String exactBlock = MinecraftAutomationBridge.optionalStringField(request, "block");
        String query = MinecraftAutomationBridge.optionalStringField(request, "query");
        if (exactBlock == null && query == null) {
            throw new BridgeError("missing_filter", "Provide either block or query to filter scanned blocks");
        }

        int limit = request.has("limit") ? MinecraftAutomationBridge.coordinate(request, "limit") : 500;
        limit = Math.max(1, Math.min(limit, 2000));

        ResourceLocation dimId;
        Set<ChunkPos> targetChunks = new LinkedHashSet<>();

        if (markerGroupArg != null) {
            String resolvedGroup = UserMarkerStore.resolveGroupId(markerGroupArg);
            if (resolvedGroup == null) {
                throw new BridgeError("unknown_marker_group", "Unknown marker group or label: " + markerGroupArg);
            }
            List<ChunkKey> keys = UserMarkerStore.chunksForGroup(dimArg, resolvedGroup);
            if (keys.isEmpty()) {
                throw new BridgeError("empty_marker_group", "No marked chunks found for group: " + markerGroupArg);
            }
            String chosenDim = dimArg != null ? dimArg : keys.get(0).dimension();
            dimId = ResourceLocation.tryParse(chosenDim);
            if (dimId == null) {
                throw new BridgeError("unknown_dimension", "Invalid dimension: " + chosenDim);
            }
            for (ChunkKey key : keys) {
                if (chosenDim.equals(key.dimension())) {
                    targetChunks.add(new ChunkPos(key.chunkX(), key.chunkZ()));
                }
            }
        } else {
            if (dimArg != null) {
                dimId = ResourceLocation.tryParse(dimArg);
            } else {
                ServerPlayer player = server.getPlayerList().getPlayers().isEmpty()
                        ? null : server.getPlayerList().getPlayers().get(0);
                dimId = player != null ? player.serverLevel().dimension().location() : new ResourceLocation("minecraft", "overworld");
            }
            if (dimId == null) {
                throw new BridgeError("unknown_dimension", "Invalid dimension");
            }
            int minCx = MinecraftAutomationBridge.coordinate(request, "minChunkX");
            int maxCx = MinecraftAutomationBridge.coordinate(request, "maxChunkX");
            int minCz = MinecraftAutomationBridge.coordinate(request, "minChunkZ");
            int maxCz = MinecraftAutomationBridge.coordinate(request, "maxChunkZ");
            if (minCx > maxCx || minCz > maxCz) {
                throw new BridgeError("invalid_chunk_bounds", "minChunk must be <= maxChunk");
            }
            long total = (long) (maxCx - minCx + 1) * (maxCz - minCz + 1);
            if (total > MAX_SCAN_CHUNKS) {
                throw new BridgeError("too_many_chunks", "At most " + MAX_SCAN_CHUNKS + " chunks may be scanned per call");
            }
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    targetChunks.add(new ChunkPos(cx, cz));
                }
            }
        }

        if (targetChunks.size() > MAX_SCAN_CHUNKS) {
            throw new BridgeError("too_many_chunks", "At most " + MAX_SCAN_CHUNKS + " chunks may be scanned per call");
        }

        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
        if (level == null) {
            throw new BridgeError("unknown_dimension", "Dimension is unavailable: " + dimId);
        }

        int minY = request.has("minY") ? MinecraftAutomationBridge.coordinate(request, "minY") : level.getMinBuildHeight();
        int maxY = request.has("maxY") ? MinecraftAutomationBridge.coordinate(request, "maxY") : level.getMaxBuildHeight() - 1;
        minY = Math.max(minY, level.getMinBuildHeight());
        maxY = Math.min(maxY, level.getMaxBuildHeight() - 1);
        if (minY > maxY) {
            throw new BridgeError("invalid_y_bounds", "minY must be <= maxY");
        }

        Map<Block, Boolean> matchCache = new HashMap<>();
        Map<Block, String> idCache = new HashMap<>();
        String lowerQuery = query == null ? null : query.toLowerCase(Locale.ROOT);
        Block exactTargetBlock = null;
        if (exactBlock != null) {
            ResourceLocation exactId = ResourceLocation.tryParse(exactBlock);
            if (exactId == null || !ForgeRegistries.BLOCKS.containsKey(exactId)) {
                throw new BridgeError("unknown_block", "Unknown block ID: " + exactBlock);
            }
            exactTargetBlock = ForgeRegistries.BLOCKS.getValue(exactId);
        }
        final Block finalExactBlock = exactTargetBlock;

        Predicate<BlockState> statePredicate = state -> {
            Block b = state.getBlock();
            if (b == Blocks.AIR || b == Blocks.CAVE_AIR || b == Blocks.VOID_AIR) return false;
            return matchCache.computeIfAbsent(b, blk -> {
                if (finalExactBlock != null && blk != finalExactBlock) return false;
                if (lowerQuery == null) return true;
                String id = idCache.computeIfAbsent(blk, k -> {
                    ResourceLocation rl = ForgeRegistries.BLOCKS.getKey(k);
                    return rl == null ? "" : rl.toString();
                });
                if (id.toLowerCase(Locale.ROOT).contains(lowerQuery)) return true;
                String displayName = blk.getName().getString();
                return displayName.toLowerCase(Locale.ROOT).contains(lowerQuery);
            });
        };

        boolean gtLoaded = ModList.get().isLoaded("gtceu");
        int scannedChunks = 0;
        int unloadedChunks = 0;
        int matchedTotal = 0;
        Map<String, Integer> countsByBlock = new LinkedHashMap<>();

        record Match(BlockPos pos, String blockId, String name, String facing) {}
        List<Match> matches = new ArrayList<>();

        for (ChunkPos cp : targetChunks) {
            LevelChunk chunk = level.getChunkSource().getChunkNow(cp.x, cp.z);
            if (chunk == null) {
                unloadedChunks++;
                continue;
            }
            scannedChunks++;
            LevelChunkSection[] sections = chunk.getSections();
            int minSection = chunk.getMinSection();
            for (int s = 0; s < sections.length; s++) {
                LevelChunkSection section = sections[s];
                if (section == null || section.hasOnlyAir()) continue;
                int sectionBaseY = (minSection + s) << 4;
                int sectionTopY = sectionBaseY + 15;
                if (sectionTopY < minY || sectionBaseY > maxY) continue;
                if (!section.maybeHas(statePredicate)) continue;

                int lyStart = Math.max(0, minY - sectionBaseY);
                int lyEnd = Math.min(15, maxY - sectionBaseY);
                for (int ly = lyStart; ly <= lyEnd; ly++) {
                    int y = sectionBaseY + ly;
                    for (int lz = 0; lz < 16; lz++) {
                        int z = (cp.z << 4) + lz;
                        for (int lx = 0; lx < 16; lx++) {
                            BlockState state = section.getBlockState(lx, ly, lz);
                            if (!statePredicate.test(state)) continue;
                            matchedTotal++;
                            Block blk = state.getBlock();
                            String blockId = idCache.computeIfAbsent(blk, k -> {
                                ResourceLocation rl = ForgeRegistries.BLOCKS.getKey(k);
                                return rl == null ? "" : rl.toString();
                            });
                            countsByBlock.merge(blockId, 1, Integer::sum);
                            if (matches.size() < limit) {
                                int x = (cp.x << 4) + lx;
                                BlockPos pos = new BlockPos(x, y, z);
                                String facing = readFacing(level, pos, state, gtLoaded);
                                matches.add(new Match(pos, blockId, blk.getName().getString(), facing));
                            }
                        }
                    }
                }
            }
        }

        matches.sort(Comparator.comparingInt((Match m) -> m.pos().getZ())
                .thenComparingInt(m -> m.pos().getX())
                .thenComparingInt(m -> m.pos().getY()));

        JsonArray matchesArr = new JsonArray();
        for (Match m : matches) {
            JsonObject row = new JsonObject();
            row.add("position", MinecraftAutomationBridge.positionJson(m.pos()));
            JsonObject chunkObj = new JsonObject();
            chunkObj.addProperty("x", m.pos().getX() >> 4);
            chunkObj.addProperty("z", m.pos().getZ() >> 4);
            row.add("chunk", chunkObj);
            row.addProperty("block", m.blockId());
            row.addProperty("name", m.name());
            if (m.facing() != null) row.addProperty("facing", m.facing());
            matchesArr.add(row);
        }

        JsonObject countsObj = new JsonObject();
        for (var entry : countsByBlock.entrySet()) {
            countsObj.addProperty(entry.getKey(), entry.getValue());
        }

        JsonObject out = new JsonObject();
        out.addProperty("dimension", dimId.toString());
        if (markerGroupArg != null) out.addProperty("markerGroup", markerGroupArg);
        out.addProperty("scannedChunks", scannedChunks);
        out.addProperty("unloadedChunks", unloadedChunks);
        out.addProperty("matchedTotal", matchedTotal);
        out.addProperty("returned", matches.size());
        out.addProperty("truncated", matchedTotal > matches.size());
        out.add("countsByBlock", countsObj);
        out.add("matches", matchesArr);
        return out;
    }

    static JsonObject replaceBlocksFromMe(MinecraftServer server, JsonObject request, MeOperations.Endpoint endpoint) {
        ResourceLocation dimId = ResourceLocation.tryParse(MinecraftAutomationBridge.stringField(request, "dimension"));
        if (dimId == null) {
            throw new BridgeError("unknown_dimension", "Invalid dimension");
        }
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
        if (level == null) {
            throw new BridgeError("unknown_dimension", "Dimension is unavailable: " + dimId);
        }

        JsonArray items = request.getAsJsonArray("replacements");
        if (items == null || items.isEmpty() || items.size() > MAX_REPLACEMENTS) {
            throw new BridgeError("invalid_batch", "Provide between 1 and " + MAX_REPLACEMENTS + " replacements");
        }

        record ReplaceTarget(
                BlockPos pos,
                ResourceLocation expectedBlock,
                ResourceLocation newItem,
                String expectedSourceToken,
                Direction facing
        ) {}

        List<ReplaceTarget> targets = new ArrayList<>();
        Set<BlockPos> seen = new HashSet<>();
        Map<ResourceLocation, Integer> neededCounts = new LinkedHashMap<>();

        for (JsonElement elem : items) {
            if (!elem.isJsonObject()) throw new IllegalArgumentException("Replacement entry must be an object");
            JsonObject row = elem.getAsJsonObject();
            JsonObject posObj = row.getAsJsonObject("position");
            BlockPos pos = new BlockPos(
                    MinecraftAutomationBridge.coordinate(posObj, "x"),
                    MinecraftAutomationBridge.coordinate(posObj, "y"),
                    MinecraftAutomationBridge.coordinate(posObj, "z")
            );
            if (!seen.add(pos)) {
                throw new BridgeError("duplicate_position", "Duplicate position in replacements: " + pos);
            }
            ResourceLocation expected = ResourceLocation.tryParse(MinecraftAutomationBridge.stringField(row, "expectedBlock"));
            ResourceLocation newItem = ResourceLocation.tryParse(MinecraftAutomationBridge.stringField(row, "item"));
            if (expected == null || newItem == null) {
                throw new IllegalArgumentException("Invalid block or item ID");
            }
            String token = MinecraftAutomationBridge.optionalStringField(row, "expectedSourceToken");
            String facingStr = MinecraftAutomationBridge.optionalStringField(row, "facing");
            Direction facing = facingStr == null ? null : Direction.byName(facingStr);
            if (facingStr != null && facing == null) {
                throw new IllegalArgumentException("Invalid facing: " + facingStr);
            }
            targets.add(new ReplaceTarget(pos, expected, newItem, token, facing));
            neededCounts.merge(newItem, 1, Integer::sum);
        }

        // Pre-validate every target and ME stock before making any changes
        var grid = endpoint.grid();
        var storage = grid.getStorageService().getInventory();
        var actor = MeOperations.playerAction(endpoint.level());

        for (ReplaceTarget t : targets) {
            if (!level.isInWorldBounds(t.pos()) || !level.hasChunkAt(t.pos())) {
                throw new BridgeError("chunk_not_loaded", "Target chunk is not loaded: " + t.pos());
            }
            BlockState state = level.getBlockState(t.pos());
            ResourceLocation actual = ForgeRegistries.BLOCKS.getKey(state.getBlock());
            if (!t.expectedBlock().equals(actual)) {
                throw new BridgeError("block_changed", "At " + t.pos() + " expected " + t.expectedBlock() + " but found " + actual);
            }
            if (state.isAir() || !state.getFluidState().isEmpty() || state.getDestroySpeed(level, t.pos()) < 0) {
                throw new BridgeError("block_not_removable", "Block cannot be removed at " + t.pos());
            }
            AEItemKey key = MeOperations.resolveMeStack(storage, AEItemKey.class, t.newItem(), t.expectedSourceToken());
            if (!(key.toStack().getItem() instanceof BlockItem)) {
                throw new BridgeError("not_block_item", "ME item is not a BlockItem: " + t.newItem());
            }
        }

        for (var entry : neededCounts.entrySet()) {
            AEItemKey key = MeOperations.resolveMeStack(storage, AEItemKey.class, entry.getKey(), null);
            MeOperations.requireWithdrawal(grid, storage, actor, key, entry.getValue());
        }

        boolean gtLoaded = ModList.get().isLoaded("gtceu");
        Map<String, Long> recycledTotals = new LinkedHashMap<>();
        Map<String, Long> leftOnGroundTotals = new LinkedHashMap<>();
        JsonArray results = new JsonArray();
        int succeeded = 0;

        for (ReplaceTarget t : targets) {
            // Snapshot existing nearby item entities before breaking
            AABB beforeBox = new AABB(t.pos()).inflate(2.0);
            Set<UUID> existingDrops = new HashSet<>();
            for (ItemEntity entity : level.getEntitiesOfClass(ItemEntity.class, beforeBox)) {
                existingDrops.add(entity.getUUID());
            }

            if (!level.destroyBlock(t.pos(), true)) {
                throw new BridgeError("block_not_removed", "Failed to remove block at " + t.pos());
            }

            // Collect newly spawned drops and insert into AE2 ME network
            AABB afterBox = new AABB(t.pos()).inflate(2.5);
            JsonArray recycledRow = new JsonArray();
            for (ItemEntity entity : level.getEntitiesOfClass(ItemEntity.class, afterBox)) {
                if (existingDrops.contains(entity.getUUID()) || !entity.isAlive()) continue;
                ItemStack drop = entity.getItem();
                if (drop.isEmpty()) continue;
                AEItemKey dropKey = AEItemKey.of(drop);
                if (dropKey == null) continue;
                ResourceLocation dropId = ForgeRegistries.ITEMS.getKey(drop.getItem());
                String dropIdStr = dropId == null ? drop.getItem().toString() : dropId.toString();
                long inserted = MeOperations.mutateMe(grid, storage, actor, dropKey, drop.getCount(), true, Actionable.MODULATE);
                if (inserted > 0) {
                    recycledTotals.merge(dropIdStr, inserted, Long::sum);
                    JsonObject rec = new JsonObject();
                    rec.addProperty("item", dropIdStr);
                    rec.addProperty("count", inserted);
                    recycledRow.add(rec);
                }
                int remaining = drop.getCount() - (int) inserted;
                if (remaining <= 0) {
                    entity.discard();
                } else {
                    ItemStack leftover = drop.copy();
                    leftover.setCount(remaining);
                    entity.setItem(leftover);
                    leftOnGroundTotals.merge(dropIdStr, (long) remaining, Long::sum);
                }
            }

            // Place replacement block from ME
            JsonObject placed = MeBlockPlacementOperations.place(
                    level, t.pos(), endpoint, t.newItem(), t.expectedSourceToken(), t.facing());

            // Ensure GT machine front facing matches requested facing
            if (t.facing() != null && gtLoaded) {
                GtFacingHelper.ensureFacing(level, t.pos(), t.facing());
            }

            JsonObject rowOut = new JsonObject();
            rowOut.add("position", MinecraftAutomationBridge.positionJson(t.pos()));
            rowOut.addProperty("removed", t.expectedBlock().toString());
            rowOut.addProperty("placed", t.newItem().toString());
            if (t.facing() != null) rowOut.addProperty("facing", t.facing().getSerializedName());
            if (placed.has("hostBinding")) rowOut.add("hostBinding", placed.get("hostBinding"));
            rowOut.add("recycledToMe", recycledRow);
            rowOut.addProperty("blockState", placed.get("blockState").getAsString());
            results.add(rowOut);
            succeeded++;
        }

        JsonObject recycledObj = new JsonObject();
        for (var entry : recycledTotals.entrySet()) {
            recycledObj.addProperty(entry.getKey(), entry.getValue());
        }
        JsonObject leftObj = new JsonObject();
        for (var entry : leftOnGroundTotals.entrySet()) {
            leftObj.addProperty(entry.getKey(), entry.getValue());
        }

        JsonObject out = new JsonObject();
        out.addProperty("dimension", dimId.toString());
        out.addProperty("replaced", succeeded);
        out.add("recycledToMe", recycledObj);
        if (!leftOnGroundTotals.isEmpty()) {
            out.add("leftOnGround", leftObj);
        }
        out.add("results", results);
        return out;
    }

    private static String readFacing(ServerLevel level, BlockPos pos, BlockState state, boolean gtLoaded) {
        if (gtLoaded) {
            String gtFacing = GtFacingHelper.getFacing(level, pos);
            if (gtFacing != null) return gtFacing;
        }
        if (state.getBlock().getStateDefinition().getProperty("facing") instanceof DirectionProperty prop) {
            return state.getValue(prop).getSerializedName();
        }
        return null;
    }

    private static final class GtFacingHelper {
        private GtFacingHelper() {}

        static String getFacing(ServerLevel level, BlockPos pos) {
            MetaMachine machine = MetaMachine.getMachine(level, pos);
            if (machine != null && machine.hasFrontFacing()) {
                return machine.getFrontFacing().getSerializedName();
            }
            return null;
        }

        static void ensureFacing(ServerLevel level, BlockPos pos, Direction facing) {
            MetaMachine machine = MetaMachine.getMachine(level, pos);
            if (machine != null && machine.hasFrontFacing()
                    && machine.getFrontFacing() != facing && machine.isFacingValid(facing)) {
                machine.setFrontFacing(facing);
            }
        }
    }
}
