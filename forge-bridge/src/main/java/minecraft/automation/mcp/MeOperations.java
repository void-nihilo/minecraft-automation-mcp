package minecraft.automation.mcp;

import appeng.api.config.Actionable;
import appeng.api.networking.GridHelper;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.api.storage.MEStorage;
import appeng.api.storage.StorageHelper;
import com.google.common.hash.Hashing;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.items.IItemHandler;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;

final class MeOperations {
    private MeOperations() {}

    static JsonObject creativeGive(Endpoint endpoint, String kind, ResourceLocation id, long amount) {
        AEKey key = switch (kind) {
            case "item" -> AEItemKey.of(MeNetworkOperations.resolveItem(id), null);
            case "fluid" -> AEFluidKey.of(MeNetworkOperations.resolveFluid(id), null);
            default -> throw new IllegalArgumentException("Choose item or fluid");
        };
        MEStorage storage = endpoint.grid().getStorageService().getInventory();
        IActionSource actor = IActionSource.empty();
        if (storage.insert(key, amount, Actionable.SIMULATE, actor) != amount)
            throw new BridgeError("me_transfer_refused", "ME cannot accept the full amount");
        long accepted = storage.insert(key, amount, Actionable.MODULATE, actor);
        JsonObject result = new JsonObject();
        result.addProperty("kind", kind);
        result.addProperty("id", id.toString());
        result.addProperty("requested", amount);
        result.addProperty("accepted", accepted);
        result.addProperty("complete", accepted == amount);
        return result;
    }

    static JsonObject contents(Endpoint endpoint, ResourceLocation id,
                               Class<? extends AEKey> type, String field) {
        return contents(endpoint, List.of(id), type, field).get(0).getAsJsonObject();
    }

    static JsonArray contents(Endpoint endpoint, List<ResourceLocation> ids,
                              Class<? extends AEKey> type, String field) {
        IGrid grid = endpoint.grid();
        var byId = new LinkedHashMap<ResourceLocation, JsonObject>();
        for (ResourceLocation id : ids) {
            JsonObject result = new JsonObject();
            result.addProperty(field, id.toString());
            result.addProperty("total", 0L);
            result.add("variants", new JsonArray());
            byId.putIfAbsent(id, result);
        }
        for (var entry : grid.getStorageService().getInventory().getAvailableStacks()) {
            AEKey key = entry.getKey();
            JsonObject result = byId.get(key.getId());
            if (result != null && type.isInstance(key)) {
                long count = entry.getLongValue();
                JsonObject variant = new JsonObject();
                variant.addProperty("count", count);
                variant.addProperty("meToken", meToken(key));
                addItemDetails(variant, endpoint.level(), key);
                result.getAsJsonArray("variants").add(variant);
                result.addProperty("total", result.get("total").getAsLong() + count);
            }
        }
        JsonArray result = new JsonArray();
        byId.values().forEach(result::add);
        return result;
    }

    static JsonObject listStorage(Endpoint endpoint, Class<? extends AEKey> typeFilter,
                                  String query, String sortBy, int offset, int limit) {
        IGrid grid = endpoint.grid();
        String needle = query == null || query.isBlank() ? null : query.trim().toLowerCase(Locale.ROOT);
        record Entry(AEKey key, long count) {}

        int totalEntries = 0;
        List<Entry> matched = new ArrayList<>();
        for (var stack : grid.getStorageService().getInventory().getAvailableStacks()) {
            long count = stack.getLongValue();
            if (count <= 0) {
                continue;
            }
            AEKey key = stack.getKey();
            if (typeFilter != null && !typeFilter.isInstance(key)) {
                continue;
            }
            totalEntries++;
            if (needle != null && !matchesQuery(key, needle)) {
                continue;
            }
            matched.add(new Entry(key, count));
        }

        if ("id".equalsIgnoreCase(sortBy)) {
            matched.sort(Comparator.comparing((Entry e) -> e.key.getId().toString())
                    .thenComparing(e -> e.key.getType().getId().toString())
                    .thenComparing(e -> meToken(e.key)));
        } else {
            matched.sort(Comparator.comparingLong((Entry e) -> e.count).reversed()
                    .thenComparing(e -> e.key.getId().toString())
                    .thenComparing(e -> meToken(e.key)));
        }

        int safeOffset = Math.max(0, offset);
        int safeLimit = limit <= 0 ? 100 : Math.min(limit, 500);
        int end = Math.min(matched.size(), safeOffset + safeLimit);
        JsonArray entries = new JsonArray();
        for (int i = safeOffset; i < end; i++) {
            Entry e = matched.get(i);
            JsonObject row = describeKey(e.key);
            row.addProperty("keyType", e.key.getType().getId().toString());
            addItemDetails(row, endpoint.level(), e.key);
            row.addProperty("count", e.count);
            entries.add(row);
        }

        JsonObject result = new JsonObject();
        result.addProperty("totalEntries", totalEntries);
        result.addProperty("matchedEntries", matched.size());
        result.addProperty("offset", safeOffset);
        result.addProperty("limit", safeLimit);
        result.addProperty("truncated", end < matched.size());
        result.add("entries", entries);
        return result;
    }

    static boolean matchesQuery(AEKey key, String lowerNeedle) {
        if (key.getId().toString().toLowerCase(Locale.ROOT).contains(lowerNeedle)) {
            return true;
        }
        Component display = key.getDisplayName();
        if (display != null && display.getString().toLowerCase(Locale.ROOT).contains(lowerNeedle)) {
            return true;
        }
        CompoundTag tag = keyTag(key);
        return tag != null && tag.toString().toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }

    private static CompoundTag keyTag(AEKey key) {
        if (key instanceof AEItemKey item && item.hasTag()) return item.getTag();
        if (key instanceof AEFluidKey fluid && fluid.hasTag()) return fluid.getTag();
        return null;
    }

    static void addKeyDetails(JsonObject row, AEKey key) {
        row.addProperty("id", key.getId().toString());
        String kind = key instanceof AEItemKey ? "item"
                : key instanceof AEFluidKey ? "fluid" : key.getType().getId().toString();
        row.addProperty("kind", kind);
        CompoundTag tag = keyTag(key);
        if (tag != null) row.addProperty("nbt", tag.toString());
    }

    static JsonObject describeKey(AEKey key) {
        JsonObject row = new JsonObject();
        addKeyDetails(row, key);
        if (key instanceof AEItemKey) row.addProperty("item", key.getId().toString());
        if (key instanceof AEFluidKey) row.addProperty("fluid", key.getId().toString());
        row.addProperty("meToken", meToken(key));
        return row;
    }

    private static void addItemDetails(JsonObject row, ServerLevel level, AEKey key) {
        if (!(key instanceof AEItemKey item)) return;
        ItemStack stack = item.toStack();
        if (stack.getMaxDamage() > 0) {
            row.addProperty("damage", stack.getDamageValue());
            row.addProperty("maxDamage", stack.getMaxDamage());
        }
        JsonObject pattern = MeCraftingOperations.patternSummary(level, stack);
        if (pattern != null) row.add("pattern", pattern);
    }

    static JsonObject transfer(ServerLevel level, BlockPos pos, Direction side, Endpoint endpoint,
                               boolean toMe, ResourceLocation itemId, int amount, Integer slot, String expectedSourceToken) {
        if (!toMe && ItemHandlerOperations.isVirtualSupplier(level, pos)) {
            return VirtualSupply.item(level, pos, side, endpoint.grid(), playerAction(endpoint.level),
                    itemId, amount, slot, expectedSourceToken);
        }
        var handler = toMe ? ItemHandlerOperations.at(level, pos, side)
                : ItemHandlerOperations.insertionTarget(level, pos, side);
        return transfer(handler, endpoint.grid(), playerAction(endpoint.level),
                toMe, itemId, amount, slot, expectedSourceToken);
    }

    static JsonObject transfer(IItemHandler handler, IGrid grid, IActionSource actor, boolean toMe,
                               ResourceLocation itemId, int amount, Integer slot, String expectedSourceToken) {
        if (amount < 1) {
            throw new BridgeError("invalid_transfer", "Specify a positive amount");
        }
        MEStorage storage = grid.getStorageService().getInventory();
        long before;
        long after;
        int moved = amount;
        if (toMe) {
            if (slot == null) {
                throw new BridgeError("invalid_source_slot", "Specify the source slot for a deposit");
            }
            ItemStack current = ItemHandlerOperations.sourceStack(handler, slot, amount, expectedSourceToken);
            AEItemKey key = AEItemKey.of(current);
            if (key == null || !key.getId().equals(itemId)) {
                throw new BridgeError("source_changed", "Source stack does not match the requested item");
            }
            if (!ItemStack.isSameItemSameTags(current, key.toStack())) {
                throw new BridgeError("unsupported_item", "AE2 cannot represent this stack exactly");
            }
            before = count(storage, key);
            moved = deposit(grid, storage, actor, key, amount,
                    () -> ItemHandlerOperations.extract(handler, slot, current, amount),
                    accepted -> ItemHandlerOperations.restoreSlot(handler, slot,
                            current.copyWithCount(current.getCount() - accepted), current));
            after = count(storage, key);
        } else {
            AEItemKey key = resolveMeStack(storage, AEItemKey.class, itemId, expectedSourceToken);
            var plan = ItemHandlerOperations.planInsertion(handler, key.toStack(amount), slot);
            before = count(storage, key);
            after = withdraw(grid, storage, actor, key, amount, before, plan::apply, plan::restore);
        }

        JsonObject result = new JsonObject();
        result.addProperty("direction", toMe ? "to_me" : "from_me");
        result.addProperty("item", itemId.toString());
        result.addProperty("requested", amount);
        result.addProperty("moved", moved);
        result.addProperty("meBefore", before);
        result.addProperty("meAfter", after);
        return result;
    }

    static int deposit(IGrid grid, MEStorage storage, IActionSource actor, AEKey key, int amount,
                       Runnable withdrawSource, IntConsumer settleSource) {
        if (mutateMe(grid, storage, actor, key, amount, true, Actionable.SIMULATE) != amount) {
            throw new BridgeError("me_transfer_refused", "ME cannot accept the full requested amount");
        }

        try {
            withdrawSource.run();
        } catch (RuntimeException failure) {
            try {
                settleSource.accept(0);
            } catch (RuntimeException rollbackError) {
                failure.addSuppressed(rollbackError);
                throw new IllegalStateException("Could not restore the source before depositing into ME", failure);
            }
            throw failure;
        }

        // The return value includes items accepted by crafting jobs, which are not ordinary stock.
        long acceptedAmount = mutateMe(grid, storage, actor, key, amount, true, Actionable.MODULATE);
        if (acceptedAmount < 0 || acceptedAmount > amount) {
            throw new IllegalStateException("AE2 reported an invalid accepted quantity: " + acceptedAmount);
        }
        int accepted = (int) acceptedAmount;
        if (accepted != amount) {
            settleSource.accept(accepted);
        }
        if (accepted == 0) {
            throw new BridgeError("me_transfer_refused", "ME did not accept any of the requested amount");
        }
        return accepted;
    }

    static void requireWithdrawal(IGrid grid, MEStorage storage, IActionSource actor, AEKey key, int amount) {
        if (mutateMe(grid, storage, actor, key, amount, false, Actionable.SIMULATE) != amount) {
            throw new BridgeError("me_transfer_refused", "ME cannot extract the full amount");
        }
    }

    static long withdraw(IGrid grid, MEStorage storage, IActionSource actor, AEKey key, int amount,
                         long before, Runnable putTarget, Runnable restoreTarget) {
        requireWithdrawal(grid, storage, actor, key, amount);
        long extracted = 0;
        try {
            extracted = mutateMe(grid, storage, actor, key, amount, false, Actionable.MODULATE);
            if (extracted != amount) {
                throw new BridgeError("me_transfer_refused", "ME did not extract the full requested amount");
            }
            putTarget.run();
        } catch (RuntimeException failure) {
            try {
                restoreTarget.run();
                if (extracted > 0) {
                    storage.insert(key, extracted, Actionable.MODULATE, actor);
                }
            } catch (RuntimeException rollback) {
                failure.addSuppressed(rollback);
                throw new IllegalStateException("ME withdrawal rollback did not finish", failure);
            }
            throw failure;
        }
        return count(storage, key);
    }

    static boolean matchesWithdrawal(long before, int amount, long after) {
        // Creative cells can expose an inexhaustible stack as Long.MAX_VALUE.
        return after == before - amount || (before == Long.MAX_VALUE && after == before);
    }

    static long mutateMe(IGrid grid, MEStorage storage, IActionSource actor, AEKey key,
                                 long amount, boolean insert, Actionable mode) {
        return insert
                ? StorageHelper.poweredInsert(grid.getEnergyService(), storage, key, amount, actor, mode)
                : StorageHelper.poweredExtraction(grid.getEnergyService(), storage, key, amount, actor, mode);
    }

    static long count(MEStorage storage, AEKey key) {
        return storage.getAvailableStacks().get(key);
    }

    static <K extends AEKey> K resolveMeStack(MEStorage storage, Class<K> type, ResourceLocation id, String token) {
        return resolveMeStack(storage.getAvailableStacks(), type, id, token);
    }

    static <K extends AEKey> K resolveMeStack(KeyCounter stacks, Class<K> type, ResourceLocation id, String token) {
        K single = null;
        int matches = 0;
        for (var entry : stacks) {
            if (entry.getLongValue() <= 0) {
                continue;
            }
            AEKey key = entry.getKey();
            if (!type.isInstance(key) || !key.getId().equals(id)) {
                continue;
            }
            if (token != null) {
                if (meToken(key).equals(token)) {
                    return type.cast(key);
                }
            } else {
                single = type.cast(key);
                matches++;
            }
        }
        if (token != null) {
            throw new BridgeError("source_changed", "ME does not contain a variant matching the requested token");
        }
        if (matches == 1) {
            return single;
        }
        if (matches == 0) {
            throw new BridgeError("insufficient_items", "ME does not contain " + id);
        }
        throw new BridgeError("ambiguous_me_item",
                "Multiple variants of " + id + " exist in ME; supply meToken/expectedSourceToken to select one");
    }

    static String meToken(AEKey key) {
        return Hashing.sha256().hashString(key.toTag().toString(), StandardCharsets.UTF_8).toString();
    }

    static void returnToMe(MEStorage storage, IActionSource actor, AEKey key, long amount) {
        if (amount > 0) {
            storage.insert(key, amount, Actionable.MODULATE, actor);
        }
    }

    static void takeBackFromMe(MEStorage storage, IActionSource actor, AEKey key, long amount) {
        if (amount > 0) {
            storage.extract(key, amount, Actionable.MODULATE, actor);
        }
    }

    static IActionSource playerAction(ServerLevel level) {
        var players = level.getServer().getPlayerList().getPlayers();
        if (players.isEmpty()) {
            throw new BridgeError("no_player", "Enter the singleplayer world first");
        }
        return IActionSource.ofPlayer(players.get(0));
    }

    record Endpoint(ServerLevel level, BlockPos position, Direction side) {
        IGrid grid() {
            if (!level.isInWorldBounds(position) || !level.hasChunkAt(position)) {
                throw new BridgeError("me_unavailable", "The ME endpoint must be in a loaded chunk");
            }
            var host = GridHelper.getNodeHost(level, position);
            if (host == null) {
                throw new BridgeError("not_me_node", "The position does not expose an AE2 network node");
            }
            if (side != null) {
                return activeGrid(host.getGridNode(side));
            }
            IGridNode selected = null;
            IGrid selectedGrid = null;
            for (Direction face : Direction.values()) {
                IGridNode candidate = host.getGridNode(face);
                if (candidate == null) {
                    continue;
                }
                IGrid candidateGrid = candidate.getGrid();
                if (candidateGrid == null) {
                    continue;
                }
                if (selectedGrid != null && selectedGrid != candidateGrid) {
                    throw new BridgeError("ambiguous_me_node", "Several ME networks are exposed here; specify the side");
                }
                if (selected == null || !selected.isActive()) {
                    selected = candidate;
                    selectedGrid = candidateGrid;
                }
            }
            return activeGrid(selected);
        }
    }

    private static IGrid activeGrid(IGridNode node) {
        IGrid grid = node == null ? null : node.getGrid();
        if (grid == null || !node.isActive() || !grid.getEnergyService().isNetworkPowered()) {
            throw new BridgeError("me_offline", "No active powered ME node is available on the selected side");
        }
        return grid;
    }
}
