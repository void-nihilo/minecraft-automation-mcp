package minecraft.automation.mcp;

import appeng.api.config.FuzzyMode;
import appeng.api.config.RedstoneMode;
import appeng.api.config.Settings;
import appeng.api.config.YesNo;
import appeng.api.networking.IGrid;
import appeng.api.parts.IPart;
import appeng.api.parts.IPartHost;
import appeng.api.parts.PartHelper;
import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.api.upgrades.IUpgradeInventory;
import appeng.core.definitions.AEItems;
import appeng.parts.automation.AbstractLevelEmitterPart;
import appeng.parts.automation.StorageLevelEmitterPart;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraftforge.registries.ForgeRegistries;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class MeLevelEmitterOperations {
    private MeLevelEmitterOperations() {}

    static JsonObject inspect(ServerLevel level, BlockPos position, Direction side) {
        StorageLevelEmitterPart emitter = resolveEmitter(level, position, side);
        return snapshot(level, position, emitter);
    }

    static JsonObject edit(ServerLevel level, BlockPos position, Direction side, JsonObject request) {
        StorageLevelEmitterPart emitter = resolveEmitter(level, position, side);

        boolean hasTargetField = request.has("target");
        boolean clearTarget = request.has("clearTarget")
                && MinecraftAutomationBridge.booleanField(request, "clearTarget");
        Long reportingValue = request.has("reportingValue")
                ? parseNonNegativeLong(request, "reportingValue")
                : null;
        RedstoneMode redstoneMode = request.has("redstoneMode")
                ? parseRedstoneMode(MinecraftAutomationBridge.stringField(request, "redstoneMode"))
                : null;
        FuzzyMode fuzzyMode = request.has("fuzzyMode")
                ? parseFuzzyMode(MinecraftAutomationBridge.stringField(request, "fuzzyMode"))
                : null;
        Boolean craftViaRedstone = request.has("craftViaRedstone")
                ? MinecraftAutomationBridge.booleanField(request, "craftViaRedstone")
                : null;

        if (!hasTargetField && !clearTarget && reportingValue == null
                && redstoneMode == null && fuzzyMode == null && craftViaRedstone == null) {
            throw new BridgeError("empty_edit",
                    "Specify target, clearTarget, reportingValue, redstoneMode, fuzzyMode, or craftViaRedstone");
        }

        boolean shouldUpdateTarget = false;
        AEKey newTargetKey = null;
        if (hasTargetField) {
            JsonElement targetElem = request.get("target");
            if (targetElem.isJsonNull()) {
                shouldUpdateTarget = true;
                newTargetKey = null;
            } else if (targetElem.isJsonObject()) {
                if (clearTarget) {
                    throw new IllegalArgumentException("Specify either target or clearTarget, not both");
                }
                shouldUpdateTarget = true;
                newTargetKey = resolveTargetKey(targetElem.getAsJsonObject(), emitter);
            } else {
                throw new IllegalArgumentException("target must be an object or null");
            }
        } else if (clearTarget) {
            shouldUpdateTarget = true;
            newTargetKey = null;
        }

        if (shouldUpdateTarget) {
            emitter.getConfig().setStack(0, newTargetKey == null ? null : new GenericStack(newTargetKey, 0L));
        }
        if (redstoneMode != null) {
            emitter.getConfigManager().putSetting(Settings.REDSTONE_EMITTER, redstoneMode);
        }
        if (fuzzyMode != null) {
            emitter.getConfigManager().putSetting(Settings.FUZZY_MODE, fuzzyMode);
        }
        if (craftViaRedstone != null) {
            emitter.getConfigManager().putSetting(Settings.CRAFT_VIA_REDSTONE,
                    craftViaRedstone ? YesNo.YES : YesNo.NO);
        }
        if (reportingValue != null) {
            emitter.setReportingValue(reportingValue);
        }

        IPartHost host = emitter.getHost();
        if (host != null) {
            host.markForSave();
            host.markForUpdate();
        }
        return snapshot(level, position, emitter);
    }

    private static StorageLevelEmitterPart resolveEmitter(ServerLevel level, BlockPos position, Direction side) {
        IPartHost host = PartHelper.getPartHost(level, position);
        if (host == null) {
            throw new BridgeError("not_level_emitter", "No AE2 cable bus or part host found at this location");
        }
        if (side != null) {
            IPart part = host.getPart(side);
            if (part instanceof StorageLevelEmitterPart emitter) {
                return emitter;
            }
            throw new BridgeError("not_level_emitter",
                    "No ME storage level emitter found on side " + side.getName());
        }
        List<StorageLevelEmitterPart> found = new ArrayList<>();
        for (Direction face : Direction.values()) {
            IPart part = host.getPart(face);
            if (part instanceof StorageLevelEmitterPart emitter) {
                found.add(emitter);
            }
        }
        if (found.isEmpty()) {
            throw new BridgeError("not_level_emitter", "No ME storage level emitter found at this location");
        }
        if (found.size() > 1) {
            throw new BridgeError("ambiguous_level_emitter",
                    "Several ME storage level emitters are attached here; specify the side");
        }
        return found.get(0);
    }

    private static JsonObject snapshot(ServerLevel level, BlockPos position, StorageLevelEmitterPart emitter) {
        JsonObject result = new JsonObject();
        result.addProperty("dimension", level.dimension().location().toString());
        result.add("position", MinecraftAutomationBridge.positionJson(position));
        if (emitter.getSide() != null) {
            result.addProperty("side", emitter.getSide().getName());
        }
        ResourceLocation itemId = ForgeRegistries.ITEMS.getKey(emitter.getPartItem().asItem());
        if (itemId != null) {
            result.addProperty("item", itemId.toString());
        }

        boolean active = emitter.isActive();
        boolean powered = emitter.isPowered();
        result.addProperty("online", active && powered);
        result.addProperty("active", active);
        result.addProperty("powered", powered);

        int redstonePower = emitter.isProvidingStrongPower();
        result.addProperty("emitting", redstonePower > 0);
        result.addProperty("redstonePower", redstonePower);

        long reportingValue = emitter.getReportingValue();
        result.addProperty("reportingValue", reportingValue);

        AEKey target = emitter.getConfig().getKey(0);
        boolean hasFuzzyCard = emitter.isUpgradedWith(AEItems.FUZZY_CARD);
        boolean hasCraftingCard = emitter.isUpgradedWith(AEItems.CRAFTING_CARD);
        RedstoneMode redstoneMode = emitter.getConfigManager().getSetting(Settings.REDSTONE_EMITTER);
        FuzzyMode fuzzyMode = emitter.getConfigManager().getSetting(Settings.FUZZY_MODE);
        YesNo craftMode = emitter.getConfigManager().getSetting(Settings.CRAFT_VIA_REDSTONE);

        IGrid grid = emitter.getMainNode().getGrid();
        long currentValue = readCurrentValue(emitter, grid, target, hasFuzzyCard, fuzzyMode);
        result.addProperty("currentValue", currentValue);
        if (hasCraftingCard && grid != null) {
            boolean requesting = target != null
                    ? grid.getCraftingService().isRequesting(target)
                    : grid.getCraftingService().isRequestingAny();
            result.addProperty("requestingCraft", requesting);
        }

        result.addProperty("redstoneMode", redstoneMode.name().toLowerCase(Locale.ROOT));
        result.addProperty("fuzzyMode", fuzzyMode.name().toLowerCase(Locale.ROOT));
        result.addProperty("craftViaRedstone", craftMode == YesNo.YES);
        result.addProperty("hasFuzzyCard", hasFuzzyCard);
        result.addProperty("hasCraftingCard", hasCraftingCard);

        JsonArray upgrades = new JsonArray();
        IUpgradeInventory upgradeInv = emitter.getUpgrades();
        for (int i = 0; i < upgradeInv.size(); i++) {
            ItemStack stack = upgradeInv.getStackInSlot(i);
            if (!stack.isEmpty()) {
                ResourceLocation upgradeId = ForgeRegistries.ITEMS.getKey(stack.getItem());
                if (upgradeId != null) {
                    upgrades.add(upgradeId.toString());
                }
            }
        }
        result.add("upgrades", upgrades);
        result.add("target", target == null ? JsonNull.INSTANCE : describeKey(target));
        return result;
    }

    private static long readCurrentValue(StorageLevelEmitterPart emitter, IGrid grid, AEKey target,
                                         boolean hasFuzzyCard, FuzzyMode fuzzyMode) {
        if (grid != null && target != null) {
            KeyCounter cached = grid.getStorageService().getCachedInventory();
            if (hasFuzzyCard) {
                long total = 0L;
                for (var entry : cached.findFuzzy(target, fuzzyMode)) {
                    total += entry.getLongValue();
                }
                return total;
            }
            return cached.get(target);
        }
        return readLastReportedValue(emitter);
    }

    private static long readLastReportedValue(StorageLevelEmitterPart emitter) {
        try {
            Field field = AbstractLevelEmitterPart.class.getDeclaredField("lastReportedValue");
            field.setAccessible(true);
            return field.getLong(emitter);
        } catch (NoSuchFieldException | IllegalAccessException ignored) {
            return 0L;
        }
    }

    private static AEKey resolveTargetKey(JsonObject entry, StorageLevelEmitterPart emitter) {
        boolean hasItem = entry.has("item");
        boolean hasFluid = entry.has("fluid");
        if (hasItem == hasFluid) {
            throw new IllegalArgumentException("Specify either 'item' or 'fluid' in target, not both");
        }
        boolean hasNbt = entry.has("nbt");
        boolean hasToken = entry.has("meToken");
        if (hasNbt && hasToken) {
            throw new IllegalArgumentException("Specify either 'nbt' or 'meToken', not both");
        }
        ResourceLocation id = MinecraftAutomationBridge.resourceId(entry, hasItem ? "item" : "fluid");
        if (hasToken) {
            IGrid grid = emitter.getMainNode().getGrid();
            if (grid == null || !emitter.isActive()) {
                throw new BridgeError("me_offline", "Level emitter ME network must be online to resolve meToken");
            }
            KeyCounter inventory = grid.getStorageService().getInventory().getAvailableStacks();
            String token = MinecraftAutomationBridge.stringField(entry, "meToken");
            return hasItem
                    ? MeOperations.resolveMeStack(inventory, AEItemKey.class, id, token)
                    : MeOperations.resolveMeStack(inventory, AEFluidKey.class, id, token);
        }
        CompoundTag tag = hasNbt ? parseNbt(MinecraftAutomationBridge.stringField(entry, "nbt")) : null;
        if (hasItem) {
            Item item = ForgeRegistries.ITEMS.getValue(id);
            if (item == null || item == Items.AIR) {
                throw new BridgeError("unknown_item", "Unknown item: " + id);
            }
            return AEItemKey.of(item, tag);
        }
        Fluid fluid = ForgeRegistries.FLUIDS.getValue(id);
        if (fluid == null || fluid == Fluids.EMPTY) {
            throw new BridgeError("unknown_fluid", "Unknown fluid: " + id);
        }
        return AEFluidKey.of(fluid, tag);
    }

    private static JsonObject describeKey(AEKey key) {
        JsonObject entry = new JsonObject();
        String id = key.getId().toString();
        entry.addProperty("id", id);
        if (key instanceof AEItemKey itemKey) {
            entry.addProperty("kind", "item");
            entry.addProperty("item", id);
            if (itemKey.hasTag() && itemKey.getTag() != null) {
                entry.addProperty("nbt", itemKey.getTag().toString());
            }
        } else if (key instanceof AEFluidKey fluidKey) {
            entry.addProperty("kind", "fluid");
            entry.addProperty("fluid", id);
            if (fluidKey.hasTag() && fluidKey.getTag() != null) {
                entry.addProperty("nbt", fluidKey.getTag().toString());
            }
        } else {
            entry.addProperty("kind", key.getType().getId().toString());
        }
        entry.addProperty("meToken", MeOperations.meToken(key));
        return entry;
    }

    private static RedstoneMode parseRedstoneMode(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "high_signal" -> RedstoneMode.HIGH_SIGNAL;
            case "low_signal" -> RedstoneMode.LOW_SIGNAL;
            default -> throw new IllegalArgumentException("Unsupported redstoneMode: " + value);
        };
    }

    private static FuzzyMode parseFuzzyMode(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "ignore_all" -> FuzzyMode.IGNORE_ALL;
            case "percent_99" -> FuzzyMode.PERCENT_99;
            case "percent_75" -> FuzzyMode.PERCENT_75;
            case "percent_50" -> FuzzyMode.PERCENT_50;
            case "percent_25" -> FuzzyMode.PERCENT_25;
            default -> throw new IllegalArgumentException("Unsupported fuzzyMode: " + value);
        };
    }

    private static long parseNonNegativeLong(JsonObject data, String key) {
        if (!data.has(key) || !data.get(key).isJsonPrimitive() || !data.getAsJsonPrimitive(key).isNumber()) {
            throw new IllegalArgumentException("Missing integer: " + key);
        }
        try {
            long value = data.get(key).getAsBigDecimal().longValueExact();
            if (value < 0) {
                throw new IllegalArgumentException(key + " must be non-negative");
            }
            return value;
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("Invalid integer: " + key, exception);
        }
    }

    private static CompoundTag parseNbt(String snbt) {
        try {
            return TagParser.parseTag(snbt);
        } catch (CommandSyntaxException exception) {
            throw new BridgeError("invalid_nbt", "Invalid NBT string: " + exception.getMessage());
        }
    }
}
