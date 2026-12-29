package minecraft.automation.mcp.mixin;

import minecraft.automation.mcp.MsptProfiler;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.world.level.chunk.LevelChunk$BoundTickingBlockEntity", remap = false)
abstract class BlockTickMixin {
    @Shadow(aliases = "f_156428_", remap = false) @Final private BlockEntity blockEntity;
    @Unique private long automationMcpStart;

    @Inject(method = {"tick", "m_142224_"}, at = @At("HEAD"), remap = false)
    private void automationMcpBegin(CallbackInfo ci) {
        if (MsptProfiler.sampling()) automationMcpStart = System.nanoTime();
    }

    @Inject(method = {"tick", "m_142224_"}, at = @At("RETURN"), remap = false)
    private void automationMcpEnd(CallbackInfo ci) {
        if (MsptProfiler.sampling()) MsptProfiler.record(blockEntity, System.nanoTime() - automationMcpStart);
    }
}
