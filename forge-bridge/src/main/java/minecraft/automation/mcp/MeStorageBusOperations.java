package minecraft.automation.mcp;

import appeng.api.config.Settings;
import appeng.api.config.YesNo;
import appeng.api.parts.PartHelper;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.GenericStack;
import appeng.core.definitions.AEItems;
import appeng.parts.storagebus.StorageBusPart;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Items;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

final class MeStorageBusOperations {
    private MeStorageBusOperations() {}

    static JsonObject access(ServerLevel level, BlockPos pos, Direction side, JsonObject edit) {
        var host = PartHelper.getPartHost(level, pos);
        if (side == null || host == null || !(host.getPart(side) instanceof StorageBusPart bus)) {
            throw new BridgeError("not_storage_bus", "No AE2 storage bus on the specified face");
        }
        var config = bus.getConfig();
        int cards = bus.getInstalledUpgrades(AEItems.CAPACITY_CARD);
        int capacity = Math.min(config.size(), 18 + 9 * cards);
        boolean inverted = bus.getInstalledUpgrades(AEItems.INVERTER_CARD) > 0;
        if (edit != null) {
            if (inverted) throw new BridgeError("inverted_bus", "Remove the inverter before setting a whitelist");
            var expected = edit.getAsJsonArray("expectedItems");
            for (int i = 0; i < config.size(); i++) {
                var key = config.getKey(i);
                if (i >= expected.size() ? key != null
                        : !expected.get(i).getAsString().equals(plainId(key))) {
                    throw new BridgeError("filter_changed", "Unexpected filter at slot " + i + ". Read the bus again.");
                }
            }
            var items = edit.getAsJsonArray("items");
            if (items.size() > capacity) {
                throw new BridgeError("insufficient_slots", "Storage bus has " + capacity + " enabled slots");
            }
            List<GenericStack> next = new ArrayList<>();
            var seen = new HashSet<ResourceLocation>();
            for (var entry : items) {
                var id = ResourceLocation.tryParse(entry.getAsString());
                var item = id == null ? null : ForgeRegistries.ITEMS.getValue(id);
                if (item == null || item == Items.AIR || !seen.add(id)) {
                    throw new BridgeError("invalid_filter", "Unknown or duplicate item " + entry.getAsString());
                }
                var stack = new GenericStack(AEItemKey.of(item), 0);
                if (!config.isAllowed(stack)) throw new BridgeError("invalid_filter", "Rejected item " + id);
                next.add(stack);
            }
            config.beginBatch();
            try {
                for (int i = 0; i < Math.max(expected.size(), next.size()); i++) {
                    config.setStack(i, i < next.size() ? next.get(i) : null);
                }
            } finally {
                config.endBatch();
            }
            if (edit.has("filterOnExtract")) {
                bus.getConfigManager().putSetting(Settings.FILTER_ON_EXTRACT,
                        edit.get("filterOnExtract").getAsBoolean() ? YesNo.YES : YesNo.NO);
            }
            host.markForSave();
            host.markForUpdate();
        }
        var result = new JsonObject();
        result.addProperty("dimension", level.dimension().location().toString());
        result.add("position", MinecraftAutomationBridge.positionJson(pos));
        result.addProperty("side", side.getName());
        result.addProperty("capacityCards", cards);
        result.addProperty("capacity", capacity);
        result.addProperty("inverted", inverted);
        result.addProperty("filterOnExtract", bus.getConfigManager().getSetting(Settings.FILTER_ON_EXTRACT) == YesNo.YES);
        var slots = new JsonArray();
        for (int i = 0; i < config.size(); i++) {
            var key = config.getKey(i);
            if (key == null) continue;
            var slot = new JsonObject();
            slot.addProperty("slot", i);
            slot.addProperty("id", key.getId().toString());
            slot.addProperty("plainItem", plainId(key) != null);
            slots.add(slot);
        }
        result.add("slots", slots);
        result.addProperty("configuredCount", slots.size());
        return result;
    }

    private static String plainId(appeng.api.stacks.AEKey key) {
        return key instanceof AEItemKey item && item.equals(AEItemKey.of(item.getItem()))
                ? item.getId().toString() : null;
    }
}
