package minecraft.automation.mcp;

import appeng.api.networking.IGrid;
import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.helpers.patternprovider.PatternContainer;
import com.google.common.hash.Hashing;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import com.gregtechceu.gtceu.integration.ae2.machine.feature.IGridConnectedMachine;
import com.lowdragmc.lowdraglib.side.fluid.FluidStack;
import com.lowdragmc.lowdraglib.side.fluid.IFluidTransfer;
import com.lowdragmc.lowdraglib.side.item.IItemTransfer;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import static minecraft.automation.mcp.MinecraftAutomationBridge.*;

/** GTL keeps real catalyst stacks separate from the pattern inventory and its derived AE key maps. */
final class MeCatalystOperations {
    private static final String BUFFER =
            "org.gtlcore.gtlcore.common.machine.multiblock.part.ae.MEPatternBufferPartMachine";

    private MeCatalystOperations() {}

    private record Slots(IItemTransfer items, IFluidTransfer fluids, int pattern, String identity) {
        int size(boolean fluid) {
            return fluid ? fluids.getTanks() : items.getSlots();
        }

        long capacity(boolean fluid, int slot) {
            return fluid ? fluids.getTankCapacity(slot) : items.getSlotLimit(slot);
        }

        GenericStack read(boolean fluid, int slot) {
            if (fluid) {
                FluidStack stack = fluids.getFluidInTank(slot);
                return stack.isEmpty() ? null : new GenericStack(
                        AEFluidKey.of(stack.getFluid(), stack.getTag()), stack.getAmount());
            }
            ItemStack stack = items.getStackInSlot(slot);
            return stack.isEmpty() ? null : new GenericStack(AEItemKey.of(stack), stack.getCount());
        }

        String token(boolean fluid, int slot, GenericStack stack) {
            String state = stack == null ? "empty" : MeOperations.meToken(stack.what()) + ":" + stack.amount();
            return Hashing.sha256().hashString(identity + ":" + fluid + ":" + slot + ":" + state,
                    StandardCharsets.UTF_8).toString();
        }

        JsonObject describe(boolean fluid, int slot, GenericStack stack) {
            JsonObject row = stack == null ? new JsonObject() : MeNetworkOperations.describeStack(stack);
            row.addProperty("scope", pattern < 0 ? "shared" : "pattern");
            if (pattern >= 0) row.addProperty("patternSlot", pattern);
            row.addProperty("kind", fluid ? "fluid" : "item");
            row.addProperty("slot", slot);
            row.addProperty("capacity", capacity(fluid, slot));
            row.addProperty("amount", stack == null ? 0 : stack.amount());
            row.addProperty("slotToken", token(fluid, slot, stack));
            return row;
        }

        void append(JsonArray rows, boolean includeEmpty) {
            for (boolean fluid : new boolean[]{false, true}) {
                for (int slot = 0; slot < size(fluid); slot++) {
                    GenericStack stack = read(fluid, slot);
                    if (includeEmpty || stack != null) rows.add(describe(fluid, slot, stack));
                }
            }
        }

        void write(int slot, AEKey key, long amount) {
            boolean fluid = key instanceof AEFluidKey;
            if (fluid) {
                fluids.setFluidInTank(slot, amount == 0 ? FluidStack.empty() : fluidStack((AEFluidKey) key, amount));
                fluids.onContentsChanged();
            } else {
                items.setStackInSlot(slot, amount == 0 ? ItemStack.EMPTY : ((AEItemKey) key).toStack(Math.toIntExact(amount)));
                // LDLib setStackInSlot alone does not run GTL's catalyst and recipe cache callbacks.
                items.onContentsChanged();
            }
            GenericStack expected = amount == 0 ? null : new GenericStack(key, amount);
            if (!Objects.equals(read(fluid, slot), expected)) {
                throw new BridgeError("catalyst_write_failed", "Catalyst slot did not retain the requested stack");
            }
        }

        private static FluidStack fluidStack(AEFluidKey key, long amount) {
            return FluidStack.create(key.getFluid(), amount, key.getTag() == null ? null : key.getTag().copy());
        }

        void validate(int slot, AEKey key, long amount) {
            if (amount > capacity(key instanceof AEFluidKey, slot)) {
                throw new BridgeError("catalyst_full", "Requested amount exceeds slot capacity");
            }
            if (key instanceof AEItemKey item) {
                ItemStack stack = item.toStack(Math.toIntExact(amount));
                if (amount > stack.getMaxStackSize() || !items.isItemValid(slot, stack)) {
                    throw new BridgeError("invalid_catalyst", "Item or stack size rejected by catalyst slot");
                }
            } else if (!fluids.isFluidValid(slot, fluidStack((AEFluidKey) key, amount))) {
                throw new BridgeError("invalid_catalyst", "Fluid rejected by catalyst tank");
            }
        }
    }

    // GTLCore is optional. Resolve the native handlers on the declaring class, including for GTLAdditions subclasses.
    private record Buffer(MetaMachine machine, PatternContainer container, Slots shared,
                          IItemTransfer[] items, IFluidTransfer[] fluids, String identity) {
        static Buffer resolve(ServerLevel level, BlockPos pos) {
            if (!level.isInWorldBounds(pos) || !level.hasChunkAt(pos)) {
                throw new BridgeError("chunk_unavailable", "The pattern buffer must be loaded");
            }
            MetaMachine machine = MetaMachine.getMachine(level, pos);
            if (machine instanceof PatternContainer container) {
                for (Class<?> cls = machine.getClass(); cls != null; cls = cls.getSuperclass()) {
                    boolean legacy = cls.getName().equals("com.gregtechceu.gtceu.integration.ae2.machine.MEPatternBufferPartMachine");
                    boolean sharedOnly = legacy || cls.getName().equals(BUFFER + "Base");
                    if (!sharedOnly && !BUFFER.equals(cls.getName())) continue;
                    try {
                        String id = level.dimension().location() + ":" + pos.asLong() + ":" + machine.getClass().getName();
                        Slots shared = new Slots((IItemTransfer) cls.getMethod(legacy ? "getShareInventory" : "getSharedCatalystInventory").invoke(machine),
                                (IFluidTransfer) cls.getMethod(legacy ? "getShareTank" : "getSharedCatalystTank").invoke(machine), -1, id);
                        if (sharedOnly) return new Buffer(machine, container, shared, new IItemTransfer[0], new IFluidTransfer[0], id);
                        IItemTransfer[] items = (IItemTransfer[]) field(cls, machine, "catalystItems");
                        IFluidTransfer[] fluids = (IFluidTransfer[]) field(cls, machine, "catalystFluids");
                        // GTL reserves storage for the maximum multiplier even at lower configured capacities.
                        int visible = container.getTerminalPatternInventory().size();
                        if (items.length < visible || fluids.length < visible) {
                            throw new BridgeError("unsupported_buffer", "Missing catalyst handlers for visible patterns");
                        }
                        return new Buffer(machine, container, shared, java.util.Arrays.copyOf(items, visible),
                                java.util.Arrays.copyOf(fluids, visible), id);
                    } catch (ReflectiveOperationException | ClassCastException e) {
                        throw new BridgeError("unsupported_buffer", "This GTL version does not expose compatible catalyst slots");
                    }
                }
            }
            throw new BridgeError("not_pattern_buffer", "Expected a GTL ME pattern buffer or super pattern buffer");
        }

        private static Object field(Class<?> cls, MetaMachine machine, String name) throws ReflectiveOperationException {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(machine);
        }

        Slots pattern(int index) {
            if (index < 0 || index >= items.length) throw new IllegalArgumentException("Invalid patternSlot");
            ItemStack stack = container.getTerminalPatternInventory().getStackInSlot(index);
            String patternId = stack.isEmpty() ? "empty" : ItemHandlerOperations.stackToken(stack);
            return new Slots(items[index], fluids[index], index, identity + ":" + index + ":" + patternId);
        }

        IGrid grid() {
            if (machine instanceof IGridConnectedMachine connected && connected.getMainNode() != null) {
                var node = connected.getMainNode();
                if (node.isActive() && node.getGrid() != null && node.getGrid().getEnergyService().isNetworkPowered()) {
                    return node.getGrid();
                }
            }
            throw new BridgeError("me_offline", "The pattern buffer needs an active powered ME connection");
        }
    }

    static JsonObject run(ServerLevel level, BlockPos pos, JsonObject request, boolean edit) {
        Buffer buffer = Buffer.resolve(level, pos);
        JsonObject result = new JsonObject();
        result.addProperty("dimension", level.dimension().location().toString());
        result.add("position", positionJson(pos));
        result.addProperty("patternSlots", buffer.items.length);
        String scope = optionalStringField(request, "scope");
        if (scope == null && !edit) scope = request.has("patternSlot") ? "pattern" : "all";
        if ("all".equals(scope) && !edit) {
            if (request.has("patternSlot") || (request.has("includeEmpty") && booleanField(request, "includeEmpty"))) {
                throw new IllegalArgumentException("Choose shared or a specific patternSlot to include empty slots");
            }
            JsonArray rows = new JsonArray();
            buffer.shared.append(rows, false);
            for (int i = 0; i < buffer.items.length; i++) buffer.pattern(i).append(rows, false);
            result.add("slots", rows);
            return result;
        }
        Slots slots;
        if ("shared".equals(scope) && !request.has("patternSlot")) slots = buffer.shared;
        else if ("pattern".equals(scope)) slots = buffer.pattern(coordinate(request, "patternSlot"));
        else throw new IllegalArgumentException("Use shared without patternSlot, or pattern with patternSlot");
        result.addProperty("itemSlots", slots.items.getSlots());
        result.addProperty("fluidTanks", slots.fluids.getTanks());
        if (edit) {
            edit(level, buffer, slots, request, result);
        } else {
            JsonArray rows = new JsonArray();
            slots.append(rows, !request.has("includeEmpty") || booleanField(request, "includeEmpty"));
            result.add("slots", rows);
        }
        return result;
    }

    private static void edit(ServerLevel level, Buffer buffer, Slots slots, JsonObject request, JsonObject result) {
        boolean fluid = switch (stringField(request, "kind")) {
            case "fluid" -> true;
            case "item" -> false;
            default -> throw new IllegalArgumentException("kind must be item or fluid");
        };
        int slot = coordinate(request, "slot");
        if (slot < 0 || slot >= slots.size(fluid)) throw new IllegalArgumentException("Invalid catalyst slot");
        GenericStack old = slots.read(fluid, slot);
        if (!slots.token(fluid, slot, old).equals(stringField(request, "expectedSlotToken"))) {
            throw new BridgeError("source_changed", "Pattern or catalyst changed; read catalysts again");
        }
        long before = old == null ? 0 : old.amount();
        IGrid grid = buffer.grid();
        var storage = grid.getStorageService().getInventory();
        var actor = MeOperations.playerAction(level);
        int moved;
        switch (stringField(request, "action")) {
            case "add" -> {
                if (slots.pattern >= 0 && buffer.container.getTerminalPatternInventory()
                        .getStackInSlot(slots.pattern).isEmpty()) {
                    throw new BridgeError("empty_pattern", "Install a pattern before adding its catalyst");
                }
                int amount = coordinate(request, "amount");
                if (amount <= 0) throw new IllegalArgumentException("amount must be positive");
                var id = resourceId(request, "id");
                String token = optionalStringField(request, "meToken");
                AEKey key = fluid ? MeOperations.resolveMeStack(storage, AEFluidKey.class, id, token)
                        : MeOperations.resolveMeStack(storage, AEItemKey.class, id, token);
                if (old != null && !old.what().equals(key)) {
                    throw new BridgeError("catalyst_occupied", "Return the existing catalyst to ME before replacing it");
                }
                long after = Math.addExact(before, amount);
                slots.validate(slot, key, after);
                MeOperations.withdraw(grid, storage, actor, key, amount, MeOperations.count(storage, key),
                        () -> slots.write(slot, key, after), () -> slots.write(slot, key, before));
                moved = amount;
            }
            case "remove" -> {
                if (old == null) throw new BridgeError("empty_catalyst", "Catalyst slot is empty");
                if (request.has("id") || request.has("meToken")) {
                    throw new IllegalArgumentException("remove uses the slot token only; omit id and meToken");
                }
                long requested = request.has("amount") ? positiveLongField(request, "amount") : before;
                if (requested > before || requested > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("Amount exceeds slot contents or single transfer limit");
                }
                moved = MeOperations.deposit(grid, storage, actor, old.what(), (int) requested,
                        () -> slots.write(slot, old.what(), before - requested),
                        accepted -> slots.write(slot, old.what(), before - accepted));
            }
            default -> throw new IllegalArgumentException("action must be add or remove");
        }
        buffer.machine.markDirty();
        result.addProperty("moved", moved);
        result.add("before", slots.describe(fluid, slot, old));
        result.add("after", slots.describe(fluid, slot, slots.read(fluid, slot)));
    }
}
