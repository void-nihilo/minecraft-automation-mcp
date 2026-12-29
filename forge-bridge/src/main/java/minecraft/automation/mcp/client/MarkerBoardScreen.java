package minecraft.automation.mcp.client;

import minecraft.automation.mcp.UserMarkerStore;
import minecraft.automation.mcp.UserMarkerStore.ChunkKey;
import minecraft.automation.mcp.UserMarkerStore.GroupPreset;
import minecraft.automation.mcp.UserMarkerStore.PointMarker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.registries.ForgeRegistries;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class MarkerBoardScreen extends Screen {
    private static final int LEFT_PANEL_W = 148;
    private static final int RIGHT_PANEL_W = 152;
    private static final int MARGIN = 8;
    private static final int HEADER_H = 22;
    private static final int FOOTER_H = 24;
    private static final int GROUP_ROW_H = 20;
    private static final int POINT_ROW_H = 24;

    private static double savedPixelsPerChunk = 16.0;

    private final String dimension;
    private double centerBlockX;
    private double centerBlockZ;
    private double pixelsPerChunk = savedPixelsPerChunk;

    private int mapX, mapY, mapW, mapH;
    private boolean showRightPanel;
    private int rightX;
    private int pointScrollOffset;

    private EditBox noteBox;
    private Button highlightButton;
    private boolean updatingNoteBox;

    private boolean painting;
    private boolean erasing;
    private boolean panning;
    private double lastMouseX;
    private double lastMouseY;
    private int lastPaintedChunkX = Integer.MIN_VALUE;
    private int lastPaintedChunkZ = Integer.MIN_VALUE;

    public MarkerBoardScreen() {
        super(Component.literal("AI 标记画板"));
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && mc.level != null) {
            this.dimension = mc.level.dimension().location().toString();
            this.centerBlockX = mc.player.getX();
            this.centerBlockZ = mc.player.getZ();
        } else {
            this.dimension = "minecraft:overworld";
            this.centerBlockX = 0.0;
            this.centerBlockZ = 0.0;
        }
    }

    @Override
    protected void init() {
        super.init();
        this.showRightPanel = this.width >= 480;
        this.mapX = MARGIN + LEFT_PANEL_W + 6;
        this.mapY = MARGIN + HEADER_H;
        this.rightX = this.width - MARGIN - RIGHT_PANEL_W;
        int mapRight = showRightPanel ? (rightX - 6) : (this.width - MARGIN);
        this.mapW = Math.max(120, mapRight - this.mapX);
        this.mapH = Math.max(120, this.height - this.mapY - MARGIN - FOOTER_H);

        int lx = MARGIN + 6;
        int lw = LEFT_PANEL_W - 12;
        int groupStartY = MARGIN + HEADER_H + 6;
        int noteLabelY = groupStartY + UserMarkerStore.GROUPS.size() * (GROUP_ROW_H + 3) + 6;
        int noteBoxY = noteLabelY + 12;

        noteBox = new EditBox(this.font, lx, noteBoxY, lw, 18, Component.literal("分组备注"));
        noteBox.setMaxLength(40);
        noteBox.setHint(Component.literal("自定义分组名/备注"));
        syncNoteBoxFromStore();
        noteBox.setResponder(text -> {
            if (!updatingNoteBox) {
                UserMarkerStore.setGroupNote(UserMarkerStore.activeGroup(), text);
            }
        });
        addRenderableWidget(noteBox);

        int btnY = noteBoxY + 26;
        addRenderableWidget(Button.builder(Component.literal("回到当前位置"), b -> centerOnPlayer())
                .bounds(lx, btnY, lw, 18).build());
        btnY += 22;

        highlightButton = Button.builder(highlightButtonLabel(), b -> {
            UserMarkerStore.setWorldHighlightEnabled(!UserMarkerStore.isWorldHighlightEnabled());
            highlightButton.setMessage(highlightButtonLabel());
        }).bounds(lx, btnY, lw, 18).build();
        addRenderableWidget(highlightButton);
        btnY += 22;

        addRenderableWidget(Button.builder(Component.literal("清空当前分组"), b ->
                UserMarkerStore.clear(dimension, UserMarkerStore.activeGroup()))
                .bounds(lx, btnY, lw, 18).build());
        btnY += 22;

        addRenderableWidget(Button.builder(Component.literal("清空本维度全部"), b -> {
            if (hasShiftDown()) {
                UserMarkerStore.clear(null, null);
            } else {
                UserMarkerStore.clear(dimension, null);
            }
        }).bounds(lx, btnY, lw, 18).build());
        btnY += 22;

        addRenderableWidget(Button.builder(Component.literal("关闭"), b -> onClose())
                .bounds(lx, Math.min(this.height - MARGIN - 22, btnY + 4), lw, 18).build());
    }

    private Component highlightButtonLabel() {
        return Component.literal("3D机器高亮: " + (UserMarkerStore.isWorldHighlightEnabled() ? "开" : "关"));
    }

    private void syncNoteBoxFromStore() {
        if (noteBox == null) return;
        updatingNoteBox = true;
        noteBox.setValue(UserMarkerStore.groupNote(UserMarkerStore.activeGroup()));
        updatingNoteBox = false;
    }

    private void centerOnPlayer() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            centerBlockX = mc.player.getX();
            centerBlockZ = mc.player.getZ();
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void onClose() {
        savedPixelsPerChunk = pixelsPerChunk;
        super.onClose();
    }

    private double pixelsPerBlock() {
        return pixelsPerChunk / 16.0;
    }

    private double screenToBlockX(double sx) {
        return centerBlockX + (sx - (mapX + mapW * 0.5)) / pixelsPerBlock();
    }

    private double screenToBlockZ(double sy) {
        return centerBlockZ + (sy - (mapY + mapH * 0.5)) / pixelsPerBlock();
    }

    private double blockToScreenX(double bx) {
        return mapX + mapW * 0.5 + (bx - centerBlockX) * pixelsPerBlock();
    }

    private double blockToScreenY(double bz) {
        return mapY + mapH * 0.5 + (bz - centerBlockZ) * pixelsPerBlock();
    }

    private boolean isInsideMap(double mx, double my) {
        return mx >= mapX && mx < mapX + mapW && my >= mapY && my < mapY + mapH;
    }

    private void applyBrushAt(double mx, double my, boolean paint) {
        if (!isInsideMap(mx, my)) return;
        int cx = Math.floorDiv((int) Math.floor(screenToBlockX(mx)), 16);
        int cz = Math.floorDiv((int) Math.floor(screenToBlockZ(my)), 16);
        if (cx == lastPaintedChunkX && cz == lastPaintedChunkZ) return;
        lastPaintedChunkX = cx;
        lastPaintedChunkZ = cz;
        if (paint) {
            UserMarkerStore.setChunk(dimension, cx, cz, UserMarkerStore.activeGroup());
        } else {
            UserMarkerStore.removeChunk(dimension, cx, cz);
        }
    }

    private void togglePointAtMap(double mx, double my) {
        List<PointMarker> points = UserMarkerStore.snapshotPoints(dimension);
        for (PointMarker point : points) {
            double px = blockToScreenX(point.x() + 0.5);
            double py = blockToScreenY(point.z() + 0.5);
            if (Math.hypot(mx - px, my - py) <= 7.0) {
                UserMarkerStore.removePoint(point.id());
                return;
            }
        }
        int bx = (int) Math.floor(screenToBlockX(mx));
        int bz = (int) Math.floor(screenToBlockZ(my));
        Minecraft mc = Minecraft.getInstance();
        int by = mc.player != null ? mc.player.blockPosition().getY() : 1;
        String blockId = "";
        String blockName = "";
        if (mc.level != null && mc.level.isLoaded(new BlockPos(bx, by, bz))) {
            BlockState state = mc.level.getBlockState(new BlockPos(bx, by, bz));
            ResourceLocation key = ForgeRegistries.BLOCKS.getKey(state.getBlock());
            blockId = key == null ? "" : key.toString();
            blockName = state.getBlock().getName().getString();
        }
        UserMarkerStore.togglePoint(dimension, new BlockPos(bx, by, bz),
                UserMarkerStore.activeGroup(), blockId, blockName, "");
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        // Group selector rows in left panel
        int lx = MARGIN + 6;
        int lw = LEFT_PANEL_W - 12;
        int groupStartY = MARGIN + HEADER_H + 6;
        for (int i = 0; i < UserMarkerStore.GROUPS.size(); i++) {
            int gy = groupStartY + i * (GROUP_ROW_H + 3);
            if (mouseX >= lx && mouseX < lx + lw && mouseY >= gy && mouseY < gy + GROUP_ROW_H) {
                UserMarkerStore.setActiveGroup(UserMarkerStore.GROUPS.get(i).id());
                syncNoteBoxFromStore();
                return true;
            }
        }

        // Right panel point list clicks
        if (showRightPanel && mouseX >= rightX && mouseX < rightX + RIGHT_PANEL_W
                && mouseY >= mapY && mouseY < mapY + mapH) {
            List<PointMarker> points = UserMarkerStore.snapshotPoints(dimension);
            int listTop = mapY + 20;
            int maxVisible = Math.max(1, (mapH - 24) / POINT_ROW_H);
            int maxOffset = Math.max(0, points.size() - maxVisible);
            pointScrollOffset = Mth.clamp(pointScrollOffset, 0, maxOffset);
            for (int idx = 0; idx < maxVisible && idx + pointScrollOffset < points.size(); idx++) {
                PointMarker pt = points.get(idx + pointScrollOffset);
                int ry = listTop + idx * POINT_ROW_H;
                if (mouseY >= ry && mouseY < ry + POINT_ROW_H - 2) {
                    int delX = rightX + RIGHT_PANEL_W - 18;
                    if (mouseX >= delX && mouseX <= delX + 14) {
                        UserMarkerStore.removePoint(pt.id());
                    } else {
                        centerBlockX = pt.x() + 0.5;
                        centerBlockZ = pt.z() + 0.5;
                    }
                    return true;
                }
            }
        }

        // Map canvas interactions
        if (isInsideMap(mouseX, mouseY)) {
            if (noteBox != null) noteBox.setFocused(false);
            lastMouseX = mouseX;
            lastMouseY = mouseY;
            lastPaintedChunkX = Integer.MIN_VALUE;
            lastPaintedChunkZ = Integer.MIN_VALUE;

            if (button == GLFW.GLFW_MOUSE_BUTTON_MIDDLE
                    || (button == GLFW.GLFW_MOUSE_BUTTON_LEFT && hasShiftDown())) {
                panning = true;
                return true;
            }
            if (button == GLFW.GLFW_MOUSE_BUTTON_RIGHT && hasShiftDown()) {
                togglePointAtMap(mouseX, mouseY);
                return true;
            }
            if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
                painting = true;
                applyBrushAt(mouseX, mouseY, true);
                return true;
            }
            if (button == GLFW.GLFW_MOUSE_BUTTON_RIGHT) {
                erasing = true;
                applyBrushAt(mouseX, mouseY, false);
                return true;
            }
        }

        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (panning) {
            double dx = mouseX - lastMouseX;
            double dy = mouseY - lastMouseY;
            lastMouseX = mouseX;
            lastMouseY = mouseY;
            centerBlockX -= dx / pixelsPerBlock();
            centerBlockZ -= dy / pixelsPerBlock();
            return true;
        }
        if (painting) {
            applyBrushAt(mouseX, mouseY, true);
            return true;
        }
        if (erasing) {
            applyBrushAt(mouseX, mouseY, false);
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        painting = false;
        erasing = false;
        panning = false;
        lastPaintedChunkX = Integer.MIN_VALUE;
        lastPaintedChunkZ = Integer.MIN_VALUE;
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
        if (showRightPanel && mouseX >= rightX && mouseX < rightX + RIGHT_PANEL_W
                && mouseY >= mapY && mouseY < mapY + mapH) {
            pointScrollOffset = Math.max(0, pointScrollOffset - (int) Math.signum(delta));
            return true;
        }
        if (isInsideMap(mouseX, mouseY)) {
            double beforeBx = screenToBlockX(mouseX);
            double beforeBz = screenToBlockZ(mouseY);
            double factor = delta > 0 ? 1.2 : (1.0 / 1.2);
            pixelsPerChunk = Mth.clamp(pixelsPerChunk * factor, 4.0, 64.0);
            double afterBx = screenToBlockX(mouseX);
            double afterBz = screenToBlockZ(mouseY);
            centerBlockX += (beforeBx - afterBx);
            centerBlockZ += (beforeBz - afterBz);
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, delta);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (noteBox != null && noteBox.isFocused()) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                noteBox.setFocused(false);
                return true;
            }
            return super.keyPressed(keyCode, scanCode, modifiers);
        }
        double panBlocks = 48.0 / pixelsPerBlock();
        if (keyCode == GLFW.GLFW_KEY_W || keyCode == GLFW.GLFW_KEY_UP) {
            centerBlockZ -= panBlocks;
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_S || keyCode == GLFW.GLFW_KEY_DOWN) {
            centerBlockZ += panBlocks;
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_A || keyCode == GLFW.GLFW_KEY_LEFT) {
            centerBlockX -= panBlocks;
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_D || keyCode == GLFW.GLFW_KEY_RIGHT) {
            centerBlockX += panBlocks;
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_C) {
            centerOnPlayer();
            return true;
        }
        if (keyCode >= GLFW.GLFW_KEY_1 && keyCode <= GLFW.GLFW_KEY_6) {
            int idx = keyCode - GLFW.GLFW_KEY_1;
            if (idx < UserMarkerStore.GROUPS.size()) {
                UserMarkerStore.setActiveGroup(UserMarkerStore.GROUPS.get(idx).id());
                syncNoteBoxFromStore();
                return true;
            }
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        renderBackground(graphics);

        // Top header bar
        graphics.fill(MARGIN, MARGIN, this.width - MARGIN, MARGIN + HEADER_H - 2, 0xCC12161F);
        graphics.drawString(this.font, "AI 标记画板", MARGIN + 8, MARGIN + 6, 0xFFFFD166, false);
        Map<ChunkKey, String> dimChunks = UserMarkerStore.snapshotChunks(dimension);
        List<PointMarker> dimPoints = UserMarkerStore.snapshotPoints(dimension);
        String summary = String.format("维度: %s  |  已选区块: %d  |  标记点: %d",
                dimension, dimChunks.size(), dimPoints.size());
        graphics.drawString(this.font, summary, mapX + 4, MARGIN + 6, 0xFFD8DEE9, false);

        // Left panel background
        graphics.fill(MARGIN, mapY, MARGIN + LEFT_PANEL_W, this.height - MARGIN, 0xCC161B26);
        drawBorder(graphics, MARGIN, mapY, LEFT_PANEL_W, this.height - MARGIN - mapY, 0xFF2E384B);

        // Group buttons
        int lx = MARGIN + 6;
        int lw = LEFT_PANEL_W - 12;
        int groupStartY = mapY + 6;
        String activeId = UserMarkerStore.activeGroup();
        for (int i = 0; i < UserMarkerStore.GROUPS.size(); i++) {
            GroupPreset preset = UserMarkerStore.GROUPS.get(i);
            int gy = groupStartY + i * (GROUP_ROW_H + 3);
            boolean active = preset.id().equals(activeId);
            boolean hovered = mouseX >= lx && mouseX < lx + lw && mouseY >= gy && mouseY < gy + GROUP_ROW_H;
            int bg = active ? 0xEE2B3548 : (hovered ? 0xCC222B3B : 0xAA1A202C);
            graphics.fill(lx, gy, lx + lw, gy + GROUP_ROW_H, bg);
            drawBorder(graphics, lx, gy, lw, GROUP_ROW_H, active ? (0xFF000000 | preset.rgb()) : 0xFF333E52);

            // Color swatch
            graphics.fill(lx + 4, gy + 4, lx + 14, gy + GROUP_ROW_H - 4, 0xFF000000 | preset.rgb());
            String name = UserMarkerStore.groupDisplayName(preset.id());
            if (name.length() > 8) name = name.substring(0, 7) + "…";
            graphics.drawString(this.font, (i + 1) + "." + name, lx + 18, gy + 6, active ? 0xFFFFFFFF : 0xFFD0D7E3, false);

            int cnt = UserMarkerStore.countInGroup(dimension, preset.id());
            if (cnt > 0) {
                String badge = Integer.toString(cnt);
                int bw = this.font.width(badge);
                graphics.drawString(this.font, badge, lx + lw - bw - 5, gy + 6, 0xFF000000 | preset.rgb(), false);
            }
        }

        int noteLabelY = groupStartY + UserMarkerStore.GROUPS.size() * (GROUP_ROW_H + 3) + 6;
        graphics.drawString(this.font, "当前分组备注:", lx, noteLabelY, 0xFFAAB4C8, false);

        // Map canvas
        graphics.fill(mapX, mapY, mapX + mapW, mapY + mapH, 0xFF10151E);
        graphics.enableScissor(mapX, mapY, mapX + mapW, mapY + mapH);
        renderMapContent(graphics, mouseX, mouseY, dimChunks, dimPoints);
        graphics.disableScissor();
        drawBorder(graphics, mapX, mapY, mapW, mapH, 0xFF3B475E);

        // Right panel: marked points list
        if (showRightPanel) {
            renderRightPanel(graphics, mouseX, mouseY, dimPoints);
        }

        // Bottom status bar under map
        int footerY = mapY + mapH + 4;
        int footerW = (showRightPanel ? (rightX - 6) : (this.width - MARGIN)) - mapX;
        graphics.fill(mapX, footerY, mapX + footerW, this.height - MARGIN, 0xCC12161F);
        String hint = "左键涂选 | 右键擦除 | 中键/Shift拖动 | 滚轮缩放 | Shift+右键标点 | 键K游戏内标机器";
        graphics.drawString(this.font, hint, mapX + 6, footerY + 6, 0xFFAAB4C8, false);

        if (isInsideMap(mouseX, mouseY)) {
            int bx = (int) Math.floor(screenToBlockX(mouseX));
            int bz = (int) Math.floor(screenToBlockZ(mouseY));
            int cx = Math.floorDiv(bx, 16);
            int cz = Math.floorDiv(bz, 16);
            String hoveredGroup = dimChunks.get(new ChunkKey(dimension, cx, cz));
            String coordInfo = String.format("区块(%d, %d) 方块(%d, %d)%s",
                    cx, cz, bx, bz,
                    hoveredGroup == null ? "" : " [" + UserMarkerStore.groupDisplayName(hoveredGroup) + "]");
            int cw = this.font.width(coordInfo);
            graphics.fill(mapX + mapW - cw - 12, mapY + mapH - 16, mapX + mapW - 2, mapY + mapH - 2, 0xCC0D1117);
            graphics.drawString(this.font, coordInfo, mapX + mapW - cw - 7, mapY + mapH - 13, 0xFFE5E9F0, false);
        }

        super.render(graphics, mouseX, mouseY, partialTick);

        // Hover tooltip for points on map
        if (isInsideMap(mouseX, mouseY)) {
            renderPointHoverTooltip(graphics, mouseX, mouseY, dimPoints);
        }
    }

    private void renderMapContent(
            GuiGraphics graphics, int mouseX, int mouseY,
            Map<ChunkKey, String> dimChunks, List<PointMarker> dimPoints
    ) {
        if (ModList.get().isLoaded("ftbchunks")) {
            FtbChunksMapRenderer.drawTerrain(
                    graphics, mapX, mapY, mapW, mapH,
                    centerBlockX, centerBlockZ, pixelsPerBlock());
        }

        double minBx = screenToBlockX(mapX);
        double maxBx = screenToBlockX(mapX + mapW);
        double minBz = screenToBlockZ(mapY);
        double maxBz = screenToBlockZ(mapY + mapH);
        int minCx = Math.floorDiv((int) Math.floor(minBx), 16) - 1;
        int maxCx = Math.floorDiv((int) Math.floor(maxBx), 16) + 1;
        int minCz = Math.floorDiv((int) Math.floor(minBz), 16) - 1;
        int maxCz = Math.floorDiv((int) Math.floor(maxBz), 16) + 1;

        // Chunk grid lines
        if (pixelsPerChunk >= 6.0) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                int sx = (int) Math.round(blockToScreenX(cx * 16.0));
                if (sx >= mapX && sx < mapX + mapW) {
                    int color = (cx % 8 == 0) ? 0x44FFFFFF : 0x22FFFFFF;
                    graphics.fill(sx, mapY, sx + 1, mapY + mapH, color);
                }
            }
            for (int cz = minCz; cz <= maxCz; cz++) {
                int sy = (int) Math.round(blockToScreenY(cz * 16.0));
                if (sy >= mapY && sy < mapY + mapH) {
                    int color = (cz % 8 == 0) ? 0x44FFFFFF : 0x22FFFFFF;
                    graphics.fill(mapX, sy, mapX + mapW, sy + 1, color);
                }
            }
        }

        // Marked chunks overlay with connected borders
        for (var entry : dimChunks.entrySet()) {
            ChunkKey key = entry.getKey();
            int cx = key.chunkX();
            int cz = key.chunkZ();
            if (cx < minCx || cx > maxCx || cz < minCz || cz > maxCz) continue;
            String group = entry.getValue();
            int rgb = UserMarkerStore.groupById(group).rgb();
            int fill = 0x70000000 | rgb;
            int edge = 0xEE000000 | rgb;

            int x0 = (int) Math.round(blockToScreenX(cx * 16.0));
            int y0 = (int) Math.round(blockToScreenY(cz * 16.0));
            int x1 = (int) Math.round(blockToScreenX((cx + 1) * 16.0));
            int y1 = (int) Math.round(blockToScreenY((cz + 1) * 16.0));
            if (x1 <= x0) x1 = x0 + 1;
            if (y1 <= y0) y1 = y0 + 1;

            graphics.fill(x0, y0, x1, y1, fill);

            int t = pixelsPerChunk >= 14.0 ? 2 : 1;
            if (!group.equals(dimChunks.get(new ChunkKey(dimension, cx, cz - 1)))) {
                graphics.fill(x0, y0, x1, Math.min(y1, y0 + t), edge);
            }
            if (!group.equals(dimChunks.get(new ChunkKey(dimension, cx, cz + 1)))) {
                graphics.fill(x0, Math.max(y0, y1 - t), x1, y1, edge);
            }
            if (!group.equals(dimChunks.get(new ChunkKey(dimension, cx - 1, cz)))) {
                graphics.fill(x0, y0, Math.min(x1, x0 + t), y1, edge);
            }
            if (!group.equals(dimChunks.get(new ChunkKey(dimension, cx + 1, cz)))) {
                graphics.fill(Math.max(x0, x1 - t), y0, x1, y1, edge);
            }
        }

        // Hover chunk highlight
        if (isInsideMap(mouseX, mouseY) && !panning) {
            int hcx = Math.floorDiv((int) Math.floor(screenToBlockX(mouseX)), 16);
            int hcz = Math.floorDiv((int) Math.floor(screenToBlockZ(mouseY)), 16);
            int hx0 = (int) Math.round(blockToScreenX(hcx * 16.0));
            int hy0 = (int) Math.round(blockToScreenY(hcz * 16.0));
            int hx1 = (int) Math.round(blockToScreenX((hcx + 1) * 16.0));
            int hy1 = (int) Math.round(blockToScreenY((hcz + 1) * 16.0));
            int activeRgb = UserMarkerStore.groupById(UserMarkerStore.activeGroup()).rgb();
            graphics.fill(hx0, hy0, hx1, hy1, 0x33FFFFFF);
            drawBorder(graphics, hx0, hy0, Math.max(2, hx1 - hx0), Math.max(2, hy1 - hy0), 0xFF000000 | activeRgb);
        }

        // Marked point pins
        for (PointMarker point : dimPoints) {
            int px = (int) Math.round(blockToScreenX(point.x() + 0.5));
            int py = (int) Math.round(blockToScreenY(point.z() + 0.5));
            if (px < mapX - 8 || px > mapX + mapW + 8 || py < mapY - 8 || py > mapY + mapH + 8) continue;
            int rgb = UserMarkerStore.groupById(point.group()).rgb();
            graphics.fill(px - 4, py - 4, px + 5, py + 5, 0xEE000000);
            graphics.fill(px - 3, py - 3, px + 4, py + 4, 0xFFFFFFFF);
            graphics.fill(px - 2, py - 2, px + 3, py + 3, 0xFF000000 | rgb);
            if (pixelsPerChunk >= 14.0) {
                String tag = "#" + point.id();
                graphics.drawString(this.font, tag, px + 6, py - 4, 0xFFFFFFFF, true);
            }
        }

        // Player position indicator
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            int px = (int) Math.round(blockToScreenX(mc.player.getX()));
            int py = (int) Math.round(blockToScreenY(mc.player.getZ()));
            if (px >= mapX - 8 && px <= mapX + mapW + 8 && py >= mapY - 8 && py <= mapY + mapH + 8) {
                // Facing tick
                double yawRad = Math.toRadians(mc.player.getYRot());
                int fx = px + (int) Math.round(-Math.sin(yawRad) * 6.0);
                int fy = py + (int) Math.round(Math.cos(yawRad) * 6.0);
                graphics.fill(fx - 1, fy - 1, fx + 2, fy + 2, 0xFF00FFFF);
                graphics.fill(px - 3, py - 3, px + 4, py + 4, 0xFF000000);
                graphics.fill(px - 2, py - 2, px + 3, py + 3, 0xFF00F5FF);
            }
        }
    }

    private void renderRightPanel(GuiGraphics graphics, int mouseX, int mouseY, List<PointMarker> dimPoints) {
        graphics.fill(rightX, mapY, rightX + RIGHT_PANEL_W, this.height - MARGIN, 0xCC161B26);
        drawBorder(graphics, rightX, mapY, RIGHT_PANEL_W, this.height - MARGIN - mapY, 0xFF2E384B);
        graphics.drawString(this.font, "标记机器/点 (" + dimPoints.size() + ")", rightX + 6, mapY + 6, 0xFFFFD166, false);

        if (dimPoints.isEmpty()) {
            graphics.drawString(this.font, "暂无标记点", rightX + 8, mapY + 26, 0xFF7B879B, false);
            graphics.drawString(this.font, "对准机器按 K 标记", rightX + 8, mapY + 40, 0xFF7B879B, false);
            graphics.drawString(this.font, "或 Shift+右键地图", rightX + 8, mapY + 52, 0xFF7B879B, false);
            return;
        }

        int listTop = mapY + 20;
        int maxVisible = Math.max(1, (this.height - MARGIN - listTop - 6) / POINT_ROW_H);
        int maxOffset = Math.max(0, dimPoints.size() - maxVisible);
        pointScrollOffset = Mth.clamp(pointScrollOffset, 0, maxOffset);

        for (int idx = 0; idx < maxVisible && idx + pointScrollOffset < dimPoints.size(); idx++) {
            PointMarker pt = dimPoints.get(idx + pointScrollOffset);
            int ry = listTop + idx * POINT_ROW_H;
            boolean hovered = mouseX >= rightX + 4 && mouseX < rightX + RIGHT_PANEL_W - 4
                    && mouseY >= ry && mouseY < ry + POINT_ROW_H - 2;
            graphics.fill(rightX + 4, ry, rightX + RIGHT_PANEL_W - 4, ry + POINT_ROW_H - 2,
                    hovered ? 0xCC242E40 : 0xAA1B2230);
            int rgb = UserMarkerStore.groupById(pt.group()).rgb();
            graphics.fill(rightX + 6, ry + 3, rightX + 10, ry + POINT_ROW_H - 5, 0xFF000000 | rgb);

            String title = "#" + pt.id() + " " + pt.displayLabel();
            if (this.font.width(title) > RIGHT_PANEL_W - 34) {
                title = this.font.plainSubstrByWidth(title, RIGHT_PANEL_W - 40) + "…";
            }
            graphics.drawString(this.font, title, rightX + 14, ry + 2, 0xFFE5E9F0, false);
            String posText = pt.x() + ", " + pt.y() + ", " + pt.z();
            graphics.drawString(this.font, posText, rightX + 14, ry + 12, 0xFF8C9AB0, false);

            int delX = rightX + RIGHT_PANEL_W - 18;
            boolean delHover = hovered && mouseX >= delX && mouseX <= delX + 14;
            graphics.drawString(this.font, "×", delX + 3, ry + 6, delHover ? 0xFFFF5555 : 0xFF9AA5B8, false);
        }
    }

    private void renderPointHoverTooltip(GuiGraphics graphics, int mouseX, int mouseY, List<PointMarker> dimPoints) {
        List<Component> lines = new ArrayList<>();
        for (PointMarker pt : dimPoints) {
            double px = blockToScreenX(pt.x() + 0.5);
            double py = blockToScreenY(pt.z() + 0.5);
            if (Math.hypot(mouseX - px, mouseY - py) <= 7.0) {
                lines.add(Component.literal(String.format("#%d %s [%s]",
                        pt.id(), pt.displayLabel(), UserMarkerStore.groupDisplayName(pt.group()))));
                lines.add(Component.literal(String.format("坐标: %d, %d, %d", pt.x(), pt.y(), pt.z())));
                if (!pt.blockId().isEmpty()) {
                    lines.add(Component.literal("方块: " + pt.blockId()));
                }
            }
        }
        if (!lines.isEmpty()) {
            graphics.renderComponentTooltip(this.font, lines, mouseX, mouseY);
        }
    }

    private static void drawBorder(GuiGraphics graphics, int x, int y, int w, int h, int color) {
        graphics.fill(x, y, x + w, y + 1, color);
        graphics.fill(x, y + h - 1, x + w, y + h, color);
        graphics.fill(x, y, x + 1, y + h, color);
        graphics.fill(x + w - 1, y, x + w, y + h, color);
    }
}
