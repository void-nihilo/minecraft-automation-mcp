package minecraft.automation.mcp;

import appeng.api.config.Actionable;
import appeng.api.networking.IGrid;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEItemKey;
import appeng.api.storage.MEStorage;
import com.google.gson.JsonObject;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.fluids.FluidType;
import net.minecraftforge.fluids.FluidUtil;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.registries.ForgeRegistries;

final class MeFluidOperations {
    private MeFluidOperations() {}

    static JsonObject transfer(ServerLevel tankLevel, BlockPos tankPosition, Direction tankSide, MeOperations.Endpoint endpoint, boolean toMe, ResourceLocation fluidId, int amount,
                               String expectedSourceToken) {
        if (amount < 1) {
            throw new BridgeError("invalid_transfer", "Specify a positive transfer amount in mB");
        }
        if (!toMe && ItemHandlerOperations.isVirtualSupplier(tankLevel, tankPosition)) {
            return VirtualSupply.fluid(tankLevel, tankPosition, tankSide, endpoint.grid(),
                    MeOperations.playerAction(endpoint.level()), fluidId, amount, expectedSourceToken);
        }
        var tank = toMe ? TankOperations.tankAt(tankLevel, tankPosition, tankSide)
                : TankOperations.fillingTarget(tankLevel, tankPosition, tankSide);
        var tankBalances = TankOperations.balances(tank);
        IGrid grid = endpoint.grid();
        IActionSource actor = MeOperations.playerAction(endpoint.level());
        MEStorage storage = grid.getStorageService().getInventory();

        AEFluidKey key;
        FluidStack moving;
        if (toMe) {
            moving = expectedSourceToken != null
                    ? TankOperations.select(tankBalances, expectedSourceToken, amount)
                    : TankOperations.selectByFluid(tankBalances, fluidId, amount);
            key = AEFluidKey.of(moving);
            if (key == null || !key.getId().equals(fluidId)) {
                throw new BridgeError("source_changed", "Tank fluid no longer matches the tank read");
            }
            TankOperations.requireDrain(tank, moving);
        } else {
            key = MeOperations.resolveMeStack(storage, AEFluidKey.class, fluidId, expectedSourceToken);
            moving = key.toStack(amount);
            TankOperations.requireFill(tank, moving);
        }

        long tankBefore = TankOperations.amount(tankBalances, moving);
        long meBefore = MeOperations.count(storage, key);
        long meAfter;
        long tankAfter;
        int moved = amount;
        if (toMe) {
            moved = MeOperations.deposit(grid, storage, actor, key, amount,
                    () -> TankOperations.drain(tank, tankBalances, moving),
                    accepted -> TankOperations.restore(tank, tankBalances, moving, -accepted));
            meAfter = MeOperations.count(storage, key);
            tankAfter = tankBefore - moved;
        } else {
            meAfter = MeOperations.withdraw(grid, storage, actor, key, amount, meBefore,
                    () -> TankOperations.fill(tank, tankBalances, moving),
                    () -> TankOperations.restore(tank, tankBalances, moving, 0));
            tankAfter = tankBefore + amount;
        }

        JsonObject result = new JsonObject();
        result.addProperty("direction", toMe ? "to_me" : "from_me");
        result.addProperty("fluid", fluidId.toString());
        result.addProperty("requested", amount);
        result.addProperty("moved", moved);
        result.addProperty("tankBefore", tankBefore);
        result.addProperty("tankAfter", tankAfter);
        result.addProperty("meBefore", meBefore);
        result.addProperty("meAfter", meAfter);
        result.addProperty("totalBefore", meBefore + tankBefore);
        result.addProperty("totalAfter", meAfter + tankAfter);
        return result;
    }

    static JsonObject fillBucket(MeOperations.Endpoint endpoint, ResourceLocation fluidId,
                                 String fluidToken, String bucketToken) {
        IGrid grid = endpoint.grid();
        MEStorage storage = grid.getStorageService().getInventory();
        IActionSource actor = MeOperations.playerAction(endpoint.level());
        AEFluidKey fluid = MeOperations.resolveMeStack(storage, AEFluidKey.class, fluidId, fluidToken);
        AEItemKey emptyBucket = MeOperations.resolveMeStack(storage, AEItemKey.class,
                ForgeRegistries.ITEMS.getKey(Items.BUCKET), bucketToken);
        int amount = FluidType.BUCKET_VOLUME;
        FluidStack requested = fluid.toStack(amount);
        ItemStack filled = FluidUtil.getFilledBucket(requested);
        AEItemKey filledBucket = AEItemKey.of(filled);
        if (filledBucket == null || filled.is(Items.BUCKET)
                || FluidUtil.getFluidContained(filled)
                        .filter(contents -> TankOperations.matches(contents, requested)).isEmpty()) {
            throw new BridgeError("unsupported_bucket_fluid",
                    "The exact fluid cannot be stored in a filled bucket");
        }

        MeOperations.requireWithdrawal(grid, storage, actor, fluid, amount);
        MeOperations.requireWithdrawal(grid, storage, actor, emptyBucket, 1);

        long fluidTaken = 0;
        long emptyTaken = 0;
        long filledInserted = 0;
        try {
            fluidTaken = MeOperations.mutateMe(grid, storage, actor, fluid, amount, false, Actionable.MODULATE);
            if (fluidTaken != amount) {
                throw new BridgeError("bucket_input_refused", "ME did not provide the requested fluid");
            }
            emptyTaken = MeOperations.mutateMe(grid, storage, actor, emptyBucket, 1, false, Actionable.MODULATE);
            if (emptyTaken != 1) {
                throw new BridgeError("bucket_input_refused", "ME did not provide an empty bucket");
            }
            if (MeOperations.mutateMe(grid, storage, actor, filledBucket, 1, true, Actionable.SIMULATE) != 1) {
                throw new BridgeError("bucket_output_refused", "ME cannot store the filled bucket");
            }
            filledInserted = MeOperations.mutateMe(grid, storage, actor, filledBucket, 1, true, Actionable.MODULATE);
            if (filledInserted != 1) {
                throw new BridgeError("bucket_output_refused", "ME did not accept the filled bucket");
            }
        } catch (RuntimeException failure) {
            try {
                MeOperations.takeBackFromMe(storage, actor, filledBucket, filledInserted);
                MeOperations.returnToMe(storage, actor, emptyBucket, emptyTaken);
                MeOperations.returnToMe(storage, actor, fluid, fluidTaken);
            } catch (RuntimeException rollback) {
                failure.addSuppressed(rollback);
                throw new IllegalStateException("ME bucket filling rollback did not finish", failure);
            }
            throw failure;
        }

        JsonObject result = new JsonObject();
        result.addProperty("fluid", fluidId.toString());
        result.addProperty("amount", amount);
        result.addProperty("item", filledBucket.getId().toString());
        result.addProperty("count", 1);
        result.addProperty("fluidAfter", MeOperations.count(storage, fluid));
        result.addProperty("emptyBucketsAfter", MeOperations.count(storage, emptyBucket));
        result.addProperty("filledBucketsAfter", MeOperations.count(storage, filledBucket));
        return result;
    }
}
