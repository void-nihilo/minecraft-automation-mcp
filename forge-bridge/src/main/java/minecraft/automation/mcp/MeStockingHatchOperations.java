package minecraft.automation.mcp;

import appeng.api.networking.IGrid;
import appeng.api.networking.IManagedGridNode;
import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.capability.IControllable;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import com.gregtechceu.gtceu.api.machine.feature.multiblock.IDistinctPart;
import com.gregtechceu.gtceu.api.machine.multiblock.part.MultiblockPartMachine;
import com.gregtechceu.gtceu.api.machine.trait.NotifiableItemStackHandler;
import com.gregtechceu.gtceu.common.item.IntCircuitBehaviour;
import com.gregtechceu.gtceu.common.machine.multiblock.part.FluidHatchPartMachine;
import com.gregtechceu.gtceu.common.machine.multiblock.part.ItemBusPartMachine;
import com.gregtechceu.gtceu.config.ConfigHolder;
import com.gregtechceu.gtceu.integration.ae2.machine.MEStockingBusPartMachine;
import com.gregtechceu.gtceu.integration.ae2.machine.MEStockingHatchPartMachine;
import com.gregtechceu.gtceu.integration.ae2.machine.feature.IGridConnectedMachine;
import com.gregtechceu.gtceu.integration.ae2.machine.feature.multiblock.IMEStockingPart;
import com.gregtechceu.gtceu.integration.ae2.slot.ExportOnlyAEFluidList;
import com.gregtechceu.gtceu.integration.ae2.slot.ExportOnlyAEItemList;
import com.gregtechceu.gtceu.integration.ae2.slot.IConfigurableSlot;
import com.gregtechceu.gtceu.integration.ae2.slot.IConfigurableSlotList;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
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
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Objects;

final class MeStockingHatchOperations {
    private static final String DUAL_STOCK_CLASS =
            "org.gtlcore.gtlcore.common.machine.multiblock.part.MEDualHatchStockPartMachine";
    private static final String STOCKING_PATTERN_BUFFER_CLASS =
            "org.gtlcore.gtlcore.common.machine.multiblock.part.ae.MEStockingPatternBufferPartMachine";
    private static final String MACHINE_UTIL_CLASS =
            "org.gtlcore.gtlcore.utils.MachineUtil";

    private MeStockingHatchOperations() {}

    static JsonObject inspect(ServerLevel level, BlockPos position, boolean includeEmpty) {
        StockingHatchHandle handle = resolveHatch(level, position);
        return snapshot(level, position, handle, includeEmpty);
    }

    static JsonObject edit(ServerLevel level, BlockPos position, JsonObject request) {
        StockingHatchHandle handle = resolveHatch(level, position);

        String requestedAutoPull = request.has("autoPullMode")
                ? MinecraftAutomationBridge.stringField(request, "autoPullMode")
                : null;
        Boolean requestedWorking = request.has("workingEnabled")
                ? MinecraftAutomationBridge.booleanField(request, "workingEnabled")
                : null;
        Integer requestedCircuit = request.has("circuit")
                ? MinecraftAutomationBridge.coordinate(request, "circuit")
                : null;
        Boolean requestedDistinct = request.has("distinct")
                ? MinecraftAutomationBridge.booleanField(request, "distinct")
                : null;
        Integer requestedSyncOffset = request.has("syncOffset")
                ? MinecraftAutomationBridge.coordinate(request, "syncOffset")
                : null;
        boolean clearAll = request.has("clearAll")
                && MinecraftAutomationBridge.booleanField(request, "clearAll");
        boolean stopOnError = request.has("stopOnError")
                && MinecraftAutomationBridge.booleanField(request, "stopOnError");
        boolean includeEmpty = request.has("includeEmpty")
                && MinecraftAutomationBridge.booleanField(request, "includeEmpty");
        JsonArray operations = null;
        if (request.has("operations")) {
            if (!request.get("operations").isJsonArray()) {
                throw new IllegalArgumentException("Supply an operations array");
            }
            operations = request.getAsJsonArray("operations");
            if (operations.isEmpty()) {
                throw new IllegalArgumentException("Supply at least one operation");
            }
        }

        boolean hasSlotEdits = clearAll || operations != null;
        if (requestedAutoPull == null && requestedWorking == null && requestedCircuit == null
                && requestedDistinct == null && requestedSyncOffset == null && !hasSlotEdits) {
            throw new BridgeError("empty_edit",
                    "Specify autoPullMode, workingEnabled, circuit, distinct, syncOffset, clearAll, or operations");
        }

        // Validate settings before mutating machine state.
        if (requestedAutoPull != null) {
            handle.validateAutoPullMode(requestedAutoPull);
        }
        if (requestedWorking != null && !handle.supportsWorkingEnabled()) {
            throw new BridgeError("unsupported_working_enabled", "This hatch does not expose workingEnabled");
        }
        if (requestedCircuit != null) {
            validateCircuit(handle, requestedCircuit);
        }
        if (requestedDistinct != null && !handle.supportsDistinct()) {
            throw new BridgeError("unsupported_distinct", "This hatch does not support distinct mode");
        }
        if (requestedSyncOffset != null) {
            if (!handle.supportsSyncOffset()) {
                throw new BridgeError("unsupported_sync_offset", "This hatch does not support syncOffset");
            }
            if (requestedSyncOffset < 0) {
                throw new IllegalArgumentException("syncOffset must be non-negative");
            }
        }

        String effectiveAutoPull = requestedAutoPull != null ? requestedAutoPull : handle.getAutoPullMode();
        if (hasSlotEdits && effectiveAutoPull != null && !"off".equals(effectiveAutoPull)) {
            throw new BridgeError("auto_pull_enabled",
                    "Disable autoPullMode ('off') before manually editing slots");
        }

        boolean slotsMutated = false;

        // Apply autoPullMode first: turning it off clears auto-pulled slots in MEDualHatchStockPartMachine,
        // so manual slot edits must happen afterwards. Avoid re-applying if already equal.
        if (requestedAutoPull != null) {
            String currentAutoPull = handle.getAutoPullMode();
            if (!requestedAutoPull.equals(currentAutoPull)) {
                handle.setAutoPullMode(requestedAutoPull);
            }
        }

        if (requestedCircuit != null) {
            applyCircuit(handle, requestedCircuit);
        }
        if (requestedDistinct != null) {
            handle.setDistinct(requestedDistinct);
        }
        if (requestedSyncOffset != null) {
            handle.setSyncOffset(requestedSyncOffset);
        }
        if (requestedWorking != null) {
            handle.setWorkingEnabled(requestedWorking);
        }

        if (clearAll) {
            handle.clearAllSlots();
            slotsMutated = true;
        }

        JsonArray results = new JsonArray();
        int succeeded = 0;
        int failed = 0;
        boolean stoppedEarly = false;

        if (operations != null) {
            KeyCounter cachedInventory = null;
            boolean inventoryLoaded = false;

            for (int i = 0; i < operations.size(); i++) {
                JsonElement elem = operations.get(i);
                if (!elem.isJsonObject()) {
                    throw new IllegalArgumentException("Each operation must be an object");
                }
                JsonObject op = elem.getAsJsonObject();
                String action = MinecraftAutomationBridge.stringField(op, "action");
                Integer requestedSlot = op.has("slot") ? MinecraftAutomationBridge.coordinate(op, "slot") : null;

                try {
                    if (op.has("meToken") && !inventoryLoaded) {
                        IGrid grid = handle.grid();
                        cachedInventory = grid == null ? null : grid.getStorageService().getInventory().getAvailableStacks();
                        inventoryLoaded = true;
                    }
                    JsonObject opResult = executeSlotOp(handle, action, requestedSlot, op, cachedInventory);
                    opResult.addProperty("index", i);
                    opResult.addProperty("ok", true);
                    results.add(opResult);
                    succeeded++;
                    slotsMutated = true;
                } catch (BridgeError | IllegalArgumentException failure) {
                    JsonObject opResult = new JsonObject();
                    opResult.addProperty("index", i);
                    opResult.addProperty("ok", false);
                    opResult.addProperty("action", action);
                    if (requestedSlot != null) {
                        opResult.addProperty("slot", requestedSlot);
                    }
                    JsonObject err = new JsonObject();
                    err.addProperty("code", failure instanceof BridgeError be ? be.code() : "invalid_request");
                    err.addProperty("message", failure.getMessage());
                    opResult.add("error", err);
                    results.add(opResult);
                    failed++;
                    if (stopOnError) {
                        stoppedEarly = i + 1 < operations.size();
                        break;
                    }
                }
            }
        }

        handle.finishEdit(slotsMutated);

        JsonObject response = new JsonObject();
        if (operations != null) {
            response.addProperty("total", operations.size());
            response.addProperty("succeeded", succeeded);
            response.addProperty("failed", failed);
            response.addProperty("stoppedEarly", stoppedEarly);
            response.add("results", results);
        }
        response.add("hatch", snapshot(level, position, handle, includeEmpty));
        return response;
    }

    private static JsonObject executeSlotOp(StockingHatchHandle handle, String action, Integer requestedSlot,
                                            JsonObject op, KeyCounter meInventory) {
        return switch (action) {
            case "set" -> {
                if (requestedSlot == null) {
                    throw new IllegalArgumentException("Action 'set' requires a slot index");
                }
                validateSlotIndex(handle, requestedSlot);
                AEKey key = resolveKeySpec(op, handle, meInventory);
                checkNoDuplicate(handle, key, requestedSlot);
                checkOtherMultiblockParts(handle, key);
                GenericStack previous = handle.getSlotConfig(requestedSlot);
                handle.setSlotConfig(requestedSlot, key);
                JsonObject result = new JsonObject();
                result.addProperty("action", "set");
                result.addProperty("slot", requestedSlot);
                result.add("entry", describeConfiguredKey(key, 0L));
                if (previous != null) {
                    result.add("previous", describeConfiguredKey(previous.what(), 0L));
                }
                yield result;
            }
            case "add" -> {
                AEKey key = resolveKeySpec(op, handle, meInventory);
                checkNoDuplicate(handle, key, -1);
                checkOtherMultiblockParts(handle, key);
                int targetSlot;
                if (requestedSlot != null) {
                    validateSlotIndex(handle, requestedSlot);
                    if (handle.getSlotConfig(requestedSlot) != null) {
                        throw new BridgeError("slot_occupied",
                                "Slot " + requestedSlot + " is already configured; use action 'set' to overwrite");
                    }
                    targetSlot = requestedSlot;
                } else {
                    targetSlot = handle.firstEmptySlot();
                    if (targetSlot < 0) {
                        throw new BridgeError("no_empty_slot", "No empty stocking slot is available");
                    }
                }
                handle.setSlotConfig(targetSlot, key);
                JsonObject result = new JsonObject();
                result.addProperty("action", "add");
                result.addProperty("slot", targetSlot);
                result.add("entry", describeConfiguredKey(key, 0L));
                yield result;
            }
            case "clear" -> {
                boolean hasTarget = op.has("item") || op.has("fluid");
                if (requestedSlot != null && hasTarget) {
                    throw new IllegalArgumentException("Action 'clear' accepts either slot or item/fluid, not both");
                }
                int targetSlot;
                if (requestedSlot != null) {
                    validateSlotIndex(handle, requestedSlot);
                    targetSlot = requestedSlot;
                } else {
                    if (!hasTarget) {
                        throw new IllegalArgumentException("Action 'clear' requires slot, item, or fluid");
                    }
                    AEKey key = resolveKeySpec(op, handle, meInventory);
                    targetSlot = handle.findSlot(key);
                    if (targetSlot < 0) {
                        throw new BridgeError("not_configured", "Not configured in this hatch: " + key.getId());
                    }
                }
                GenericStack previous = handle.getSlotConfig(targetSlot);
                handle.clearSlot(targetSlot);
                JsonObject result = new JsonObject();
                result.addProperty("action", "clear");
                result.addProperty("slot", targetSlot);
                if (previous != null) {
                    result.add("removed", describeConfiguredKey(previous.what(), 0L));
                }
                yield result;
            }
            case "clear_all" -> {
                int cleared = handle.clearAllSlots();
                JsonObject result = new JsonObject();
                result.addProperty("action", "clear_all");
                result.addProperty("clearedCount", cleared);
                yield result;
            }
            default -> throw new IllegalArgumentException("Unsupported action: " + action);
        };
    }

    private static void validateSlotIndex(StockingHatchHandle handle, int slot) {
        if (slot < 0 || slot >= handle.slotCount()) {
            throw new BridgeError("invalid_slot",
                    "Slot " + slot + " is outside 0.." + (handle.slotCount() - 1));
        }
    }

    private static void checkNoDuplicate(StockingHatchHandle handle, AEKey key, int allowSlot) {
        int existing = handle.findSlot(key);
        if (existing >= 0 && existing != allowSlot) {
            throw new BridgeError("duplicate_config",
                    key.getId() + " is already configured in slot " + existing);
        }
    }

    private static void checkOtherMultiblockParts(StockingHatchHandle handle, AEKey key) {
        if (handle.machine instanceof IMEStockingPart stockingPart) {
            if (stockingPart.testConfiguredInOtherPart(new GenericStack(key, 1L))) {
                throw new BridgeError("configured_in_other_part",
                        key.getId() + " is already configured in another stocking part of this multiblock");
            }
        }
    }

    private static AEKey resolveKeySpec(JsonObject entry, StockingHatchHandle handle, KeyCounter inventory) {
        boolean hasItem = entry.has("item");
        boolean hasFluid = entry.has("fluid");
        if (hasItem == hasFluid) {
            throw new IllegalArgumentException("Specify either 'item' or 'fluid', not both");
        }
        if (hasItem && !handle.supportsItems()) {
            throw new BridgeError("unsupported_entry_kind", "This stocking hatch only accepts fluids");
        }
        if (hasFluid && !handle.supportsFluids()) {
            throw new BridgeError("unsupported_entry_kind", "This stocking hatch only accepts items");
        }
        boolean hasNbt = entry.has("nbt");
        boolean hasToken = entry.has("meToken");
        if (hasNbt && hasToken) {
            throw new IllegalArgumentException("Specify either 'nbt' or 'meToken', not both");
        }
        ResourceLocation id = MinecraftAutomationBridge.resourceId(entry, hasItem ? "item" : "fluid");
        if (hasToken) {
            if (inventory == null) {
                throw new BridgeError("me_offline", "Hatch ME network must be online to resolve meToken");
            }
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

    private static CompoundTag parseNbt(String snbt) {
        try {
            return TagParser.parseTag(snbt);
        } catch (CommandSyntaxException exception) {
            throw new BridgeError("invalid_nbt", "Invalid NBT string: " + exception.getMessage());
        }
    }

    private static void validateCircuit(StockingHatchHandle handle, int circuit) {
        NotifiableItemStackHandler inventory = handle.circuitInventory();
        if (inventory == null || inventory.getSlots() == 0 || circuit < -1 || circuit > IntCircuitBehaviour.CIRCUIT_MAX) {
            throw new BridgeError("unsupported_circuit", "This hatch or circuit setting is unavailable");
        }
        if (!ConfigHolder.INSTANCE.machines.ghostCircuit) {
            ItemStack realCircuit = inventory.getStackInSlot(0);
            if (circuit < 0 || !IntCircuitBehaviour.isIntegratedCircuit(realCircuit)) {
                throw new BridgeError("physical_circuit_required", "Place a physical integrated circuit first");
            }
        }
    }

    private static void applyCircuit(StockingHatchHandle handle, int circuit) {
        NotifiableItemStackHandler inventory = handle.circuitInventory();
        if (ConfigHolder.INSTANCE.machines.ghostCircuit) {
            inventory.setStackInSlot(0, circuit < 0 ? ItemStack.EMPTY : IntCircuitBehaviour.stack(circuit));
        } else {
            ItemStack realCircuit = inventory.getStackInSlot(0).copy();
            IntCircuitBehaviour.setCircuitConfiguration(realCircuit, circuit);
            inventory.setStackInSlot(0, realCircuit);
        }
    }

    private static JsonObject snapshot(ServerLevel level, BlockPos position, StockingHatchHandle handle,
                                       boolean includeEmpty) {
        JsonObject result = new JsonObject();
        result.addProperty("dimension", level.dimension().location().toString());
        result.add("position", MinecraftAutomationBridge.positionJson(position));
        ResourceLocation blockId = ForgeRegistries.BLOCKS.getKey(level.getBlockState(position).getBlock());
        if (blockId != null) {
            result.addProperty("block", blockId.toString());
        }
        result.addProperty("hatchType", handle.hatchType);
        result.addProperty("facing", handle.machine.getFrontFacing().getSerializedName());
        result.addProperty("online", handle.isOnline());
        if (handle.supportsWorkingEnabled()) {
            result.addProperty("workingEnabled", handle.isWorkingEnabled());
        }
        if (handle.supportsDistinct()) {
            result.addProperty("distinct", handle.isDistinct());
        }
        NotifiableItemStackHandler circuits = handle.circuitInventory();
        if (circuits != null && circuits.getSlots() > 0) {
            ItemStack circuit = circuits.getStackInSlot(0);
            if (!circuit.isEmpty()) {
                result.addProperty("circuit", IntCircuitBehaviour.getCircuitConfiguration(circuit));
            }
        }
        if (handle.supportsSyncOffset()) {
            result.addProperty("syncOffset", handle.getSyncOffset());
        }
        String autoPullMode = handle.getAutoPullMode();
        if (autoPullMode != null) {
            result.addProperty("autoPullMode", autoPullMode);
        }
        result.addProperty("supportsItems", handle.supportsItems());
        result.addProperty("supportsFluids", handle.supportsFluids());
        int totalSlots = handle.slotCount();
        result.addProperty("slotCount", totalSlots);

        JsonArray slots = new JsonArray();
        int configured = 0;
        for (int i = 0; i < totalSlots; i++) {
            GenericStack config = handle.getSlotConfig(i);
            if (config == null) {
                if (includeEmpty) {
                    JsonObject empty = new JsonObject();
                    empty.addProperty("slot", i);
                    empty.addProperty("empty", true);
                    slots.add(empty);
                }
                continue;
            }
            configured++;
            GenericStack stock = handle.getSlotStock(i);
            long stockAmount = stock == null ? 0L : stock.amount();
            JsonObject entry = describeConfiguredKey(config.what(), stockAmount);
            entry.addProperty("slot", i);
            slots.add(entry);
        }
        result.addProperty("configuredCount", configured);
        result.add("slots", slots);
        return result;
    }

    private static JsonObject describeConfiguredKey(AEKey key, long stock) {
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
        entry.addProperty("stock", stock);
        return entry;
    }

    private static StockingHatchHandle resolveHatch(ServerLevel level, BlockPos position) {
        MetaMachine machine = MetaMachine.getMachine(level, position);
        if (machine == null) {
            throw new BridgeError("not_me_stocking_hatch", "The position does not contain a GT machine");
        }
        if (isAssignableByName(machine.getClass(), DUAL_STOCK_CLASS)) {
            ExportOnlyAEItemList items = readField(machine, "aeItemHandler", ExportOnlyAEItemList.class);
            ExportOnlyAEFluidList fluids = readField(machine, "aeFluidHandler", ExportOnlyAEFluidList.class);
            if (items == null || fluids == null) {
                throw new BridgeError("unsupported_hatch_layout",
                        "ME dual stocking hatch did not expose aeItemHandler/aeFluidHandler");
            }
            return new StockingHatchHandle(machine, "dual_stocking", items, fluids, AutoPullKind.DUAL_MODE);
        }
        if (machine instanceof MEStockingBusPartMachine bus) {
            ExportOnlyAEItemList items = bus.getSlotList() instanceof ExportOnlyAEItemList list ? list : null;
            if (items == null) {
                throw new BridgeError("unsupported_hatch_layout",
                        "ME stocking input bus did not expose an ExportOnlyAEItemList");
            }
            return new StockingHatchHandle(machine, "item_stocking", items, null, AutoPullKind.ITEM_BOOLEAN);
        }
        if (machine instanceof MEStockingHatchPartMachine hatch) {
            ExportOnlyAEFluidList fluids = hatch.getSlotList() instanceof ExportOnlyAEFluidList list ? list : null;
            if (fluids == null) {
                throw new BridgeError("unsupported_hatch_layout",
                        "ME stocking input hatch did not expose an ExportOnlyAEFluidList");
            }
            return new StockingHatchHandle(machine, "fluid_stocking", null, fluids, AutoPullKind.FLUID_BOOLEAN);
        }
        if (isAssignableByName(machine.getClass(), STOCKING_PATTERN_BUFFER_CLASS)) {
            ExportOnlyAEItemList items = readField(machine, "stockItemHandler", ExportOnlyAEItemList.class);
            ExportOnlyAEFluidList fluids = readField(machine, "stockFluidHandler", ExportOnlyAEFluidList.class);
            if (items == null || fluids == null) {
                throw new BridgeError("unsupported_hatch_layout",
                        "ME stocking pattern buffer did not expose stockItemHandler/stockFluidHandler");
            }
            return new StockingHatchHandle(machine, "stocking_pattern_buffer", items, fluids, AutoPullKind.NONE);
        }
        throw new BridgeError("not_me_stocking_hatch",
                "The position must contain an ME stocking input hatch/bus/dual hatch or stocking pattern buffer");
    }

    private enum AutoPullKind {
        NONE,
        DUAL_MODE,
        ITEM_BOOLEAN,
        FLUID_BOOLEAN
    }

    private static final class StockingHatchHandle {
        final MetaMachine machine;
        final String hatchType;
        final ExportOnlyAEItemList itemList;
        final ExportOnlyAEFluidList fluidList;
        final AutoPullKind autoPullKind;
        private final Method getOffsetMethod;
        private final Method setOffsetMethod;

        StockingHatchHandle(MetaMachine machine, String hatchType,
                            ExportOnlyAEItemList itemList, ExportOnlyAEFluidList fluidList,
                            AutoPullKind autoPullKind) {
            this.machine = machine;
            this.hatchType = hatchType;
            this.itemList = itemList;
            this.fluidList = fluidList;
            this.autoPullKind = autoPullKind;
            this.getOffsetMethod = findMethod(machine.getClass(), "getOffset");
            this.setOffsetMethod = findMethod(machine.getClass(), "setOffset", int.class);
        }

        boolean supportsItems() {
            return itemList != null;
        }

        boolean supportsFluids() {
            return fluidList != null;
        }

        int slotCount() {
            if (itemList != null && fluidList != null) {
                return Math.min(itemList.getConfigurableSlots(), fluidList.getConfigurableSlots());
            }
            return itemList != null ? itemList.getConfigurableSlots() : fluidList.getConfigurableSlots();
        }

        boolean isOnline() {
            if (machine instanceof IGridConnectedMachine connected) {
                return connected.isOnline();
            }
            IGrid grid = grid();
            return grid != null;
        }

        IGrid grid() {
            if (machine instanceof IGridConnectedMachine connected) {
                IManagedGridNode mainNode = connected.getMainNode();
                return mainNode == null ? null : mainNode.getGrid();
            }
            Object mainNodeObj = invokeNoArgIfPresent(machine, "getMainNode");
            if (mainNodeObj instanceof IManagedGridNode mainNode) {
                return mainNode.getGrid();
            }
            return null;
        }

        boolean supportsWorkingEnabled() {
            return machine instanceof IControllable;
        }

        boolean isWorkingEnabled() {
            return machine instanceof IControllable controllable && controllable.isWorkingEnabled();
        }

        void setWorkingEnabled(boolean enabled) {
            if (machine instanceof IControllable controllable) {
                controllable.setWorkingEnabled(enabled);
            }
        }

        boolean supportsDistinct() {
            return machine instanceof IDistinctPart;
        }

        boolean isDistinct() {
            return machine instanceof IDistinctPart distinctPart && distinctPart.isDistinct();
        }

        void setDistinct(boolean distinct) {
            if (machine instanceof IDistinctPart distinctPart) {
                distinctPart.setDistinct(distinct);
            }
        }

        NotifiableItemStackHandler circuitInventory() {
            if (machine instanceof ItemBusPartMachine bus) {
                return bus.getCircuitInventory();
            }
            if (machine instanceof FluidHatchPartMachine hatch) {
                return hatch.getCircuitInventory();
            }
            return null;
        }

        boolean supportsSyncOffset() {
            return getOffsetMethod != null && setOffsetMethod != null;
        }

        int getSyncOffset() {
            Object value = invokeMethod(getOffsetMethod, machine);
            return value instanceof Number n ? n.intValue() : 0;
        }

        void setSyncOffset(int offset) {
            invokeMethod(setOffsetMethod, machine, offset);
        }

        String getAutoPullMode() {
            return switch (autoPullKind) {
                case NONE -> null;
                case DUAL_MODE -> {
                    Object modeObj = invokeNoArgIfPresent(machine, "getAutoPullMode");
                    int mode = modeObj instanceof Number n ? n.intValue() : 0;
                    yield switch (mode) {
                        case 1 -> "all";
                        case 2 -> "item";
                        case 3 -> "fluid";
                        default -> "off";
                    };
                }
                case ITEM_BOOLEAN -> ((MEStockingBusPartMachine) machine).isAutoPull() ? "item" : "off";
                case FLUID_BOOLEAN -> ((MEStockingHatchPartMachine) machine).isAutoPull() ? "fluid" : "off";
            };
        }

        void validateAutoPullMode(String mode) {
            switch (autoPullKind) {
                case NONE -> throw new BridgeError("unsupported_auto_pull_mode",
                        "This hatch does not support autoPullMode");
                case DUAL_MODE -> {
                    if (!"off".equals(mode) && !"all".equals(mode) && !"item".equals(mode) && !"fluid".equals(mode)) {
                        throw new BridgeError("unsupported_auto_pull_mode",
                                "Unsupported autoPullMode: " + mode);
                    }
                }
                case ITEM_BOOLEAN -> {
                    if (!"off".equals(mode) && !"item".equals(mode) && !"all".equals(mode)) {
                        throw new BridgeError("unsupported_auto_pull_mode",
                                "ME stocking input bus only supports autoPullMode 'off', 'item', or 'all'");
                    }
                }
                case FLUID_BOOLEAN -> {
                    if (!"off".equals(mode) && !"fluid".equals(mode) && !"all".equals(mode)) {
                        throw new BridgeError("unsupported_auto_pull_mode",
                                "ME stocking input hatch only supports autoPullMode 'off', 'fluid', or 'all'");
                    }
                }
            }
        }

        void setAutoPullMode(String mode) {
            switch (autoPullKind) {
                case NONE -> throw new BridgeError("unsupported_auto_pull_mode",
                        "This hatch does not support autoPullMode");
                case DUAL_MODE -> {
                    int code = switch (mode) {
                        case "all" -> 1;
                        case "item" -> 2;
                        case "fluid" -> 3;
                        default -> 0;
                    };
                    Method setter = findMethod(machine.getClass(), "setTerminalAutoPullMode", int.class);
                    if (setter == null) {
                        setter = findMethod(machine.getClass(), "setAutoPullMode", int.class);
                    }
                    if (setter == null) {
                        throw new BridgeError("unsupported_auto_pull_mode",
                                "Could not locate autoPullMode setter on dual stocking hatch");
                    }
                    invokeMethod(setter, machine, code);
                }
                case ITEM_BOOLEAN -> ((MEStockingBusPartMachine) machine).setAutoPull(!"off".equals(mode));
                case FLUID_BOOLEAN -> ((MEStockingHatchPartMachine) machine).setAutoPull(!"off".equals(mode));
            }
        }

        GenericStack getSlotConfig(int slot) {
            if (itemList != null) {
                GenericStack cfg = itemList.getConfigurableSlot(slot).getConfig();
                if (cfg != null) {
                    return cfg;
                }
            }
            if (fluidList != null) {
                return fluidList.getConfigurableSlot(slot).getConfig();
            }
            return null;
        }

        GenericStack getSlotStock(int slot) {
            if (itemList != null) {
                IConfigurableSlot itemSlot = itemList.getConfigurableSlot(slot);
                if (itemSlot.getConfig() != null) {
                    return itemSlot.getStock();
                }
            }
            if (fluidList != null) {
                IConfigurableSlot fluidSlot = fluidList.getConfigurableSlot(slot);
                if (fluidSlot.getConfig() != null) {
                    return fluidSlot.getStock();
                }
            }
            return null;
        }

        int findSlot(AEKey key) {
            int count = slotCount();
            for (int i = 0; i < count; i++) {
                GenericStack cfg = getSlotConfig(i);
                if (cfg != null && Objects.equals(cfg.what(), key)) {
                    return i;
                }
            }
            return -1;
        }

        int firstEmptySlot() {
            int count = slotCount();
            for (int i = 0; i < count; i++) {
                if (getSlotConfig(i) == null) {
                    return i;
                }
            }
            return -1;
        }

        void setSlotConfig(int slot, AEKey key) {
            GenericStack stack = new GenericStack(key, 1L);
            if (key instanceof AEItemKey) {
                if (fluidList != null) {
                    clearConfigurableSlot(fluidList.getConfigurableSlot(slot));
                }
                setConfigurableSlot(itemList.getConfigurableSlot(slot), stack);
            } else if (key instanceof AEFluidKey) {
                if (itemList != null) {
                    clearConfigurableSlot(itemList.getConfigurableSlot(slot));
                }
                setConfigurableSlot(fluidList.getConfigurableSlot(slot), stack);
            } else {
                throw new BridgeError("unsupported_entry_kind", "Unsupported AE key type: " + key.getType().getId());
            }
        }

        void clearSlot(int slot) {
            if (itemList != null) {
                clearConfigurableSlot(itemList.getConfigurableSlot(slot));
            }
            if (fluidList != null) {
                clearConfigurableSlot(fluidList.getConfigurableSlot(slot));
            }
        }

        int clearAllSlots() {
            int count = slotCount();
            int cleared = 0;
            for (int i = 0; i < count; i++) {
                if (getSlotConfig(i) != null) {
                    cleared++;
                }
                clearSlot(i);
            }
            return cleared;
        }

        void finishEdit(boolean slotsMutated) {
            notifyListConfigChanged(itemList);
            notifyListConfigChanged(fluidList);
            switch (hatchType) {
                case "dual_stocking" -> {
                    if (grid() != null) {
                        invokeNoArgIfPresent(machine, "syncME");
                    }
                    invokeNoArgIfPresent(machine, "markMEStockChanged");
                    invokeNoArgIfPresent(machine, "updateInventorySubscription");
                    notifyControllersRecipeLogic(machine);
                }
                case "item_stocking" -> {
                    markListChanged(itemList);
                    if (grid() != null) {
                        invokeNoArgIfPresent(machine, "syncME");
                    }
                    itemList.notifyListeners();
                    invokeNoArgIfPresent(machine, "updateInventorySubscription");
                    notifyControllersRecipeLogic(machine);
                }
                case "fluid_stocking" -> {
                    markListChanged(fluidList);
                    if (grid() != null) {
                        invokeNoArgIfPresent(machine, "syncME");
                    }
                    fluidList.notifyListeners();
                    invokeNoArgIfPresent(machine, "updateTankSubscription");
                    notifyControllersRecipeLogic(machine);
                }
                case "stocking_pattern_buffer" -> {
                    Method onChanged = findMethod(machine.getClass(), "onStockInputConfigChanged", boolean.class);
                    if (onChanged != null) {
                        invokeMethod(onChanged, machine, true);
                    }
                }
                default -> {}
            }
            machine.markDirty();
        }
    }

    private static void setConfigurableSlot(IConfigurableSlot slot, GenericStack config) {
        Method withoutNotify = findMethod(slot.getClass(), "setConfigWithoutNotify", GenericStack.class);
        if (withoutNotify != null) {
            invokeMethod(withoutNotify, slot, config);
        } else {
            slot.setConfig(config);
        }
        slot.setStock(null);
    }

    private static void clearConfigurableSlot(IConfigurableSlot slot) {
        setConfigurableSlot(slot, null);
    }

    private static void notifyListConfigChanged(IConfigurableSlotList list) {
        if (list == null) {
            return;
        }
        invokeNoArgIfPresent(list, "onConfigChanged");
    }

    private static void markListChanged(IConfigurableSlotList list) {
        if (list == null) {
            return;
        }
        Method setChanged = findMethod(list.getClass(), "setChanged", boolean.class);
        if (setChanged != null) {
            invokeMethod(setChanged, list, true);
        }
    }

    private static void notifyControllersRecipeLogic(MetaMachine machine) {
        if (!(machine instanceof MultiblockPartMachine part)) {
            return;
        }
        try {
            Class<?> util = Class.forName(MACHINE_UTIL_CLASS);
            Method notify = util.getMethod("notifyControllersRecipeLogic", MultiblockPartMachine.class);
            notify.invoke(null, part);
        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
            // Optional GTLCore helper; standard notifyListeners already ran.
        } catch (IllegalAccessException | InvocationTargetException ignored) {
            // Best-effort wake-up.
        }
    }

    private static boolean isAssignableByName(Class<?> type, String targetClassName) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (current.getName().equals(targetClassName)) {
                return true;
            }
        }
        return false;
    }

    private static <T> T readField(Object target, String name, Class<T> expectedType) {
        for (Class<?> current = target.getClass(); current != null; current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                Object value = field.get(target);
                return expectedType.isInstance(value) ? expectedType.cast(value) : null;
            } catch (NoSuchFieldException ignored) {
                // Walk superclass chain.
            } catch (IllegalAccessException exception) {
                throw new BridgeError("reflection_error", "Could not access field " + name + ": " + exception.getMessage());
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... parameterTypes) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name, parameterTypes);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // Walk superclass chain.
            }
        }
        try {
            Method method = type.getMethod(name, parameterTypes);
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static Object invokeNoArgIfPresent(Object target, String methodName) {
        Method method = findMethod(target.getClass(), methodName);
        return method == null ? null : invokeMethod(method, target);
    }

    private static Object invokeMethod(Method method, Object target, Object... args) {
        try {
            return method.invoke(target, args);
        } catch (IllegalAccessException exception) {
            throw new BridgeError("reflection_error", "Could not invoke " + method.getName() + ": " + exception.getMessage());
        } catch (InvocationTargetException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof BridgeError be) {
                throw be;
            }
            if (cause instanceof IllegalArgumentException iae) {
                throw iae;
            }
            throw new BridgeError("reflection_error",
                    "Invocation of " + method.getName() + " failed: "
                            + (cause != null ? cause.getMessage() : exception.getMessage()));
        }
    }
}
