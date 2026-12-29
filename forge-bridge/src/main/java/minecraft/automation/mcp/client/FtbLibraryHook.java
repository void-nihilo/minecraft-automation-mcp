package minecraft.automation.mcp.client;

import dev.architectury.event.EventResult;
import dev.ftb.mods.ftblibrary.sidebar.SidebarButtonCreatedEvent;
import dev.ftb.mods.ftblibrary.ui.CustomClickEvent;
import minecraft.automation.mcp.UserMarkerStore;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;

final class FtbLibraryHook {
    private static final ResourceLocation OPEN_BOARD_ID =
            new ResourceLocation("minecraft_automation_mcp", "open_marker_board");
    private static final ResourceLocation BUTTON_ID =
            new ResourceLocation("minecraft_automation_mcp", "marker_board");

    private FtbLibraryHook() {}

    static void register() {
        CustomClickEvent.EVENT.register(event -> {
            if (OPEN_BOARD_ID.equals(event.id())) {
                Minecraft mc = Minecraft.getInstance();
                if (mc.player != null && mc.level != null) {
                    mc.setScreen(new MarkerBoardScreen());
                }
                return EventResult.interruptTrue();
            }
            return EventResult.pass();
        });

        SidebarButtonCreatedEvent.EVENT.register(event -> {
            if (BUTTON_ID.equals(event.getButton().getId())) {
                event.getButton().setCustomTextHandler(() -> {
                    int total = UserMarkerStore.totalCount();
                    return total > 0 ? Integer.toString(total) : "";
                });
            }
        });
    }
}
