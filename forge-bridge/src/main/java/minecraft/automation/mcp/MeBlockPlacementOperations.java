package minecraft.automation.mcp;

import appeng.api.config.Actionable;
import appeng.api.stacks.AEItemKey;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.block.IMachineBlock;
import com.gregtechceu.gtceu.api.item.MetaMachineItem;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.fml.ModList;

/** Places one BlockItem from ME onto a loaded air position. */
final class MeBlockPlacementOperations {
    private MeBlockPlacementOperations() {}

    static JsonObject place(ServerLevel level, BlockPos target, MeOperations.Endpoint endpoint,
                            ResourceLocation itemId, String expectedMeToken, Direction facing) {
        requireTarget(level, target);

        var grid = endpoint.grid();
        var storage = grid.getStorageService().getInventory();
        var actor = MeOperations.playerAction(endpoint.level());
        AEItemKey key = MeOperations.resolveMeStack(storage, AEItemKey.class, itemId, expectedMeToken);
        ItemStack stack = key.toStack();
        if (!(stack.getItem() instanceof BlockItem blockItem)) {
            throw new BridgeError("not_block_item", "The ME item is not a placeable BlockItem");
        }

        Block block = blockItem.getBlock();
        BlockState state = oriented(block.defaultBlockState(), facing);
        if (block == Blocks.AIR || state.isAir() || state.getBlock() != block
                || !state.canSurvive(level, target)) {
            throw new BridgeError("unsupported_block_state", "The requested BlockItem state is not valid at the target");
        }
        boolean gtLoaded = ModList.get().isLoaded("gtceu");
        boolean isGtMachine = gtLoaded && GtPlacementHelper.validateBeforePlace(block, stack);

        long before = MeOperations.count(storage, key);
        MeOperations.requireWithdrawal(grid, storage, actor, key, 1);
        JsonObject binding = null;
        long taken = 0;
        try {
            taken = MeOperations.mutateMe(grid, storage, actor, key, 1, false, Actionable.MODULATE);
            if (taken != 1) {
                throw new BridgeError("me_withdrawal_failed", "ME did not withdraw exactly one BlockItem");
            }
            if (!level.setBlock(target, state, Block.UPDATE_ALL)
                    || !level.getBlockState(target).equals(state)) {
                throw new BridgeError("placement_failed", "The target did not retain the requested BlockItem state");
            }
            if (stack.hasTag()) {
                BlockItem.updateCustomBlockEntityTag(level, null, target, stack);
            }
            if (isGtMachine) {
                binding = GtPlacementHelper.initialize(level, target);
            }
        } catch (RuntimeException failure) {
            try {
                if (level.getBlockState(target).is(block)) {
                    level.setBlock(target, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                }
                if (!level.getBlockState(target).isAir()) {
                    throw new IllegalStateException("Could not restore the target block to air");
                }
                MeOperations.returnToMe(storage, actor, key, taken);
            } catch (RuntimeException rollback) {
                failure.addSuppressed(rollback);
                throw new IllegalStateException("ME block placement rollback did not finish", failure);
            }
            throw failure;
        }

        JsonObject result = new JsonObject();
        result.addProperty("item", itemId.toString());
        result.addProperty("placed", 1);
        result.addProperty("meBefore", before);
        result.addProperty("meAfter", MeOperations.count(storage, key));
        result.add("position", MinecraftAutomationBridge.positionJson(target));
        result.addProperty("blockState", state.toString());
        if (binding != null) result.add("hostBinding", binding);
        result.addProperty("gtMachineInitialized", isGtMachine);
        return result;
    }

    static BlockState oriented(BlockState state, Direction facing) {
        if (facing == null) {
            return state;
        }
        if (state.getBlock().getStateDefinition().getProperty("facing") instanceof DirectionProperty property
                && property.getPossibleValues().contains(facing)) {
            return state.setValue(property, facing);
        }
        throw new BridgeError("invalid_facing", "The block does not support that facing");
    }

    private static void requireTarget(ServerLevel level, BlockPos target) {
        if (!level.isInWorldBounds(target) || !level.hasChunkAt(target)
                || !level.getBlockState(target).isAir()) {
            throw new BridgeError("placement_site_unavailable", "The target must be a loaded air block");
        }
        if (!level.getEntitiesOfClass(LivingEntity.class, new AABB(target), LivingEntity::isAlive).isEmpty()) {
            throw new BridgeError("placement_site_occupied", "A living entity occupies the target block");
        }
    }

    private static final class GtPlacementHelper {
        private GtPlacementHelper() {}

        static boolean validateBeforePlace(Block block, ItemStack stack) {
            if (block instanceof IMachineBlock) {
                if (!(stack.getItem() instanceof MetaMachineItem)) {
                    throw new BridgeError("unsupported_machine_item",
                            "GT machine blocks require their registered MetaMachineItem");
                }
                return true;
            }
            return false;
        }

        static JsonObject initialize(ServerLevel level, BlockPos target) {
            MetaMachine machine = MetaMachine.getMachine(level, target);
            if (machine == null) {
                throw new BridgeError("machine_initialization_failed",
                        "The GT machine block entity did not initialize from its default state");
            }
            return GtMachineSettings.ownership(level, machine, true);
        }
    }
}
