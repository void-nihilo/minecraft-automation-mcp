package minecraft.automation.mcp;

import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

final class ChestOperations {
    private ChestOperations() {}

    static ChestBlockEntity chestAt(ServerLevel level, BlockPos position) {
        BlockState state = level.getBlockState(position);
        if (!(state.is(Blocks.CHEST) || state.is(Blocks.TRAPPED_CHEST))
                || state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                || !(level.getBlockEntity(position) instanceof ChestBlockEntity chest)
                || chest.isRemoved()) {
            throw new BridgeError("not_single_chest", "The position must contain a single vanilla chest");
        }
        if (chest.saveWithoutMetadata().contains("LootTable", Tag.TAG_STRING)) {
            throw new BridgeError("unopened_loot_chest", "Open this chest in game to resolve its loot table first");
        }
        return chest;
    }
}
