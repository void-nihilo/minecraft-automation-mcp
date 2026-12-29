package minecraft.automation.mcp;

import appeng.api.config.Actionable;
import appeng.api.networking.IGrid;
import appeng.api.networking.IManagedGridNode;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.fluids.FluidType;
import net.minecraftforge.fluids.capability.IFluidHandler.FluidAction;

import java.util.Collection;
import java.util.HashSet;
import java.util.function.IntSupplier;

/** GTL seals inputs immediately. Its intake is not a reversible inventory. */
final class VirtualSupply {
    private static final String MACHINE = "org.gtlcore.gtlcore.common.machine.VirtualIngredientSupplyMachine";

    static JsonObject item(ServerLevel level, BlockPos pos, Direction side, IGrid grid, IActionSource actor,
                           ResourceLocation id, int amount, Integer slot, String token) {
        var handler = ItemHandlerOperations.at(level, pos, side);
        if (amount != 1 || (slot != null && slot != 0) || handler.getSlots() != 1
                || !handler.getStackInSlot(0).isEmpty() || id.toString().equals("gtlcore:virtual_ingredient")) {
            throw new BridgeError("invalid_transfer", "Supply one physical item to empty slot 0");
        }
        var key = MeOperations.resolveMeStack(grid.getStorageService().getInventory(), AEItemKey.class, id, token);
        if (!handler.insertItem(0, key.toStack(), true).isEmpty()) {
            throw new BridgeError("insert_refused", "Item already supplied or not sealable");
        }
        return seal(level, pos, grid, actor, key, amount,
                () -> handler.insertItem(0, key.toStack(), false).isEmpty() ? 1 : 0,
                () -> handler.getStackInSlot(0).getCount());
    }

    static JsonObject fluid(ServerLevel level, BlockPos pos, Direction side, IGrid grid, IActionSource actor,
                            ResourceLocation id, int amount, String token) {
        var tank = TankOperations.tankAt(level, pos, side);
        if (tank.getTanks() != 1 || tank.getTankCapacity(0) != FluidType.BUCKET_VOLUME
                || amount != FluidType.BUCKET_VOLUME || !tank.getFluidInTank(0).isEmpty()) {
            throw new BridgeError("invalid_transfer", "Supply exactly one bucket to an empty virtual intake");
        }
        var key = MeOperations.resolveMeStack(grid.getStorageService().getInventory(), AEFluidKey.class, id, token);
        if (key.hasTag() || tank.fill(key.toStack(amount), FluidAction.SIMULATE) != amount) {
            throw new BridgeError("fill_refused", "Fluid tagged, already supplied or not sealable");
        }
        return seal(level, pos, grid, actor, key, amount,
                () -> tank.fill(key.toStack(amount), FluidAction.EXECUTE),
                () -> tank.getFluidInTank(0).getAmount());
    }

    // GTL is optional. Resolve its public registry API before touching ME.
    private static boolean contains(Object machine, AEKey key, IGrid grid) {
        try {
            var type = machine.getClass();
            var node = (IManagedGridNode) type.getMethod("getMainNode").invoke(machine);
            if (node == null || node.getGrid() != grid || !node.isOnline()) {
                throw new BridgeError("me_unavailable", "Supplier must be online on the source grid");
            }
            var keys = new HashSet<AEKey>();
            type.getMethod("copySealedPayloadsInto", Collection.class).invoke(machine, keys);
            return keys.contains(key);
        } catch (ReflectiveOperationException ex) {
            throw new BridgeError("unsupported_supplier", "Cannot inspect GTL sealed payloads");
        }
    }

    private static JsonObject seal(ServerLevel level, BlockPos pos, IGrid grid, IActionSource actor,
                                   AEKey key, int amount, IntSupplier insert, IntSupplier remaining) {
        var machine = MetaMachine.getMachine(level, pos);
        if (machine == null || !MACHINE.equals(machine.getClass().getName()) || contains(machine, key, grid)) {
            throw new BridgeError("insert_refused", "Unsupported supplier or already sealed");
        }
        var storage = grid.getStorageService().getInventory();
        long before = MeOperations.count(storage, key);
        MeOperations.requireWithdrawal(grid, storage, actor, key, amount);
        long taken = MeOperations.mutateMe(grid, storage, actor, key, amount, false, Actionable.MODULATE);
        if (taken != amount) {
            refund(grid, actor, key, taken);
            throw new BridgeError("me_transfer_refused", "Incomplete withdrawal");
        }

        // Never roll back accepted input on a verification error. GTL queues its own
        // refund if a full fluid intake fails to seal. Only return an explicit remainder.
        int accepted;
        boolean sealed;
        int retained;
        try {
            accepted = insert.getAsInt();
            sealed = contains(machine, key, grid);
            retained = remaining.getAsInt();
        } catch (RuntimeException ex) {
            throw new BridgeError("supply_uncertain", "Intake attempted, check supply and ME before retrying");
        }
        if (!sealed && accepted >= 0 && accepted < amount && retained == accepted) {
            refund(grid, actor, key, amount - accepted);
            if (accepted == 0) throw new BridgeError("insert_refused", "Supplier refused input, ME refunded");
        }
        if (!sealed || accepted != amount || retained != 0) {
            throw new BridgeError("supply_unconfirmed", "Accepted " + accepted + ", retained " + retained
                    + ", sealed " + sealed + ". Check ME and GTL pending refunds before retrying");
        }
        long after = MeOperations.count(storage, key);
        var result = new JsonObject();
        result.addProperty("direction", "from_me");
        result.addProperty(key instanceof AEFluidKey ? "fluid" : "item", key.getId().toString());
        result.addProperty("requested", amount);
        result.addProperty("moved", accepted);
        result.addProperty("meBefore", before);
        result.addProperty("meAfter", after);
        result.addProperty("virtualSupplied", sealed);
        result.addProperty("intakeEmpty", retained == 0);
        result.addProperty("balanceVerified", MeOperations.matchesWithdrawal(before, accepted, after));
        if (key instanceof AEFluidKey) {
            result.addProperty("tankBefore", 0);
            result.addProperty("tankAfter", retained);
            result.addProperty("totalBefore", before);
            result.addProperty("totalAfter", after + retained);
        }
        return result;
    }

    private static void refund(IGrid grid, IActionSource actor, AEKey key, long amount) {
        if (amount > 0 && grid.getStorageService().getInventory().insert(key, amount, Actionable.MODULATE, actor) != amount) {
            throw new BridgeError("refund_incomplete", "ME refused part of the unaccepted input");
        }
    }
}
