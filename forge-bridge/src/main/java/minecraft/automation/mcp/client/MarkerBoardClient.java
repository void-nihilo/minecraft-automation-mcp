package minecraft.automation.mcp.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import minecraft.automation.mcp.UserMarkerStore;
import minecraft.automation.mcp.UserMarkerStore.PointMarker;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.registries.ForgeRegistries;
import org.lwjgl.glfw.GLFW;

import java.util.List;

public final class MarkerBoardClient {
    private static final String KEY_CATEGORY = "key.categories.minecraft_automation_mcp";
    private static final KeyMapping OPEN_BOARD_KEY = new KeyMapping(
            "key.minecraft_automation_mcp.open_board",
            GLFW.GLFW_KEY_F8,
            KEY_CATEGORY
    );
    private static final KeyMapping MARK_BLOCK_KEY = new KeyMapping(
            "key.minecraft_automation_mcp.mark_block",
            GLFW.GLFW_KEY_K,
            KEY_CATEGORY
    );

    private MarkerBoardClient() {}

    public static void init() {
        FMLJavaModLoadingContext.get().getModEventBus().addListener(MarkerBoardClient::onRegisterKeys);
        MinecraftForge.EVENT_BUS.addListener(MarkerBoardClient::onClientTick);
        MinecraftForge.EVENT_BUS.addListener(MarkerBoardClient::onRenderLevel);
        if (ModList.get().isLoaded("ftblibrary")) {
            FtbLibraryHook.register();
        }
    }

    private static void onRegisterKeys(RegisterKeyMappingsEvent event) {
        event.register(OPEN_BOARD_KEY);
        event.register(MARK_BLOCK_KEY);
    }

    private static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.screen != null) return;

        while (OPEN_BOARD_KEY.consumeClick()) {
            mc.setScreen(new MarkerBoardScreen());
        }

        while (MARK_BLOCK_KEY.consumeClick()) {
            HitResult hit = mc.player.pick(64.0, 0.0f, false);
            if (hit.getType() != HitResult.Type.BLOCK || !(hit instanceof BlockHitResult blockHit)) {
                mc.player.displayClientMessage(
                        Component.literal("未指向方块（请在 64 格内对准机器或方块）").withStyle(ChatFormatting.GRAY), true);
                continue;
            }
            BlockPos pos = blockHit.getBlockPos();
            BlockState state = mc.level.getBlockState(pos);
            ResourceLocation key = ForgeRegistries.BLOCKS.getKey(state.getBlock());
            String blockId = key == null ? "" : key.toString();
            String blockName = state.getBlock().getName().getString();
            String dim = mc.level.dimension().location().toString();
            String group = UserMarkerStore.activeGroup();
            PointMarker result = UserMarkerStore.togglePoint(dim, pos, group, blockId, blockName, "");
            if (result != null) {
                mc.player.displayClientMessage(Component.literal(String.format(
                        "已标记 #%d [%s] %s (%d, %d, %d)",
                        result.id(), UserMarkerStore.groupDisplayName(group), result.displayLabel(),
                        pos.getX(), pos.getY(), pos.getZ()))
                        .withStyle(ChatFormatting.GOLD), true);
            } else {
                mc.player.displayClientMessage(Component.literal(String.format(
                        "已取消标记 %s (%d, %d, %d)", blockName, pos.getX(), pos.getY(), pos.getZ()))
                        .withStyle(ChatFormatting.YELLOW), true);
            }
        }
    }

    private static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) return;
        if (!UserMarkerStore.isWorldHighlightEnabled()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) return;

        String dim = mc.level.dimension().location().toString();
        List<PointMarker> points = UserMarkerStore.snapshotPoints(dim);
        if (points.isEmpty()) return;

        Vec3 cam = event.getCamera().getPosition();
        PoseStack poseStack = event.getPoseStack();
        MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();
        VertexConsumer lines = buffers.getBuffer(RenderType.lines());

        poseStack.pushPose();
        poseStack.translate(-cam.x, -cam.y, -cam.z);
        for (PointMarker point : points) {
            double distSq = mc.player.distanceToSqr(point.x() + 0.5, point.y() + 0.5, point.z() + 0.5);
            if (distSq > 128.0 * 128.0) continue;
            int rgb = UserMarkerStore.groupById(point.group()).rgb();
            float r = ((rgb >> 16) & 0xFF) / 255.0f;
            float g = ((rgb >> 8) & 0xFF) / 255.0f;
            float b = (rgb & 0xFF) / 255.0f;
            LevelRenderer.renderLineBox(
                    poseStack, lines,
                    point.x() - 0.01, point.y() - 0.01, point.z() - 0.01,
                    point.x() + 1.01, point.y() + 1.01, point.z() + 1.01,
                    r, g, b, 0.95f
            );
        }
        poseStack.popPose();
        buffers.endBatch(RenderType.lines());
    }
}
