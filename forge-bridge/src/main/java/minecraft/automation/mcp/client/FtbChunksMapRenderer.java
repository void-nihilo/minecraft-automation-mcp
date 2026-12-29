package minecraft.automation.mcp.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.ftb.mods.ftbchunks.client.map.MapDimension;
import dev.ftb.mods.ftbchunks.client.map.MapRegion;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;

import java.util.Optional;

final class FtbChunksMapRenderer {
    private FtbChunksMapRenderer() {}

    static boolean drawTerrain(
            GuiGraphics graphics,
            int mapX, int mapY, int mapW, int mapH,
            double centerBlockX, double centerBlockZ,
            double pixelsPerBlock
    ) {
        Optional<MapDimension> dimOpt = MapDimension.getCurrent();
        if (dimOpt.isEmpty()) return false;
        MapDimension dim = dimOpt.get();
        if (dim.getRegions().isEmpty()) return false;

        double halfWBlocks = (mapW * 0.5) / pixelsPerBlock;
        double halfHBlocks = (mapH * 0.5) / pixelsPerBlock;
        double minBlockX = centerBlockX - halfWBlocks;
        double maxBlockX = centerBlockX + halfWBlocks;
        double minBlockZ = centerBlockZ - halfHBlocks;
        double maxBlockZ = centerBlockZ + halfHBlocks;

        int minRx = Math.floorDiv((int) Math.floor(minBlockX), 512);
        int maxRx = Math.floorDiv((int) Math.floor(maxBlockX), 512);
        int minRz = Math.floorDiv((int) Math.floor(minBlockZ), 512);
        int maxRz = Math.floorDiv((int) Math.floor(maxBlockZ), 512);

        double guiScale = Minecraft.getInstance().getWindow().getGuiScale();
        double regionSizePx = 512.0 * pixelsPerBlock;
        int filter = (regionSizePx * guiScale < 512.0) ? GL11.GL_LINEAR : GL11.GL_NEAREST;

        RenderSystem.setShader(GameRenderer::getPositionTexShader);
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();

        Matrix4f matrix = graphics.pose().last().pose();
        boolean drewAny = false;

        for (MapRegion region : dim.getRegions().values()) {
            int rx = region.pos.x();
            int rz = region.pos.z();
            if (rx < minRx || rx > maxRx || rz < minRz || rz > maxRz) continue;

            int texId = region.getRenderedMapImageTextureId();
            if (!region.isMapImageLoaded() || texId == 0) continue;

            float x0 = (float) (mapX + mapW * 0.5 + (rx * 512.0 - centerBlockX) * pixelsPerBlock);
            float y0 = (float) (mapY + mapH * 0.5 + (rz * 512.0 - centerBlockZ) * pixelsPerBlock);
            float x1 = (float) (x0 + regionSizePx);
            float y1 = (float) (y0 + regionSizePx);

            RenderSystem.bindTextureForSetup(texId);
            RenderSystem.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, filter);
            RenderSystem.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, filter);
            RenderSystem.setShaderTexture(0, texId);

            BufferBuilder buffer = Tesselator.getInstance().getBuilder();
            buffer.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
            buffer.vertex(matrix, x0, y1, 0f).uv(0f, 1f).endVertex();
            buffer.vertex(matrix, x1, y1, 0f).uv(1f, 1f).endVertex();
            buffer.vertex(matrix, x1, y0, 0f).uv(1f, 0f).endVertex();
            buffer.vertex(matrix, x0, y0, 0f).uv(0f, 0f).endVertex();
            BufferUploader.drawWithShader(buffer.end());
            drewAny = true;
        }
        return drewAny;
    }
}
