package minecraft.automation.mcp;

import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.GenericDirtMessageScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** Client-only. Never wait for a disconnect on the integrated server thread. */
final class ClientExit {
    private ClientExit() {}

    static JsonObject request(boolean quit, MinecraftServer expected, Supplier<MinecraftServer> current) {
        Minecraft client = Minecraft.getInstance();
        if (client == null) throw new BridgeError("client_unavailable", "Minecraft is not ready");
        var accepted = new CompletableFuture<Boolean>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        client.execute(() -> {
            boolean atTitle = client.level == null && client.getSingleplayerServer() == null
                    && client.screen instanceof TitleScreen;
            boolean inWorld = client.level != null && client.isLocalServer()
                    && client.getSingleplayerServer() == expected;
            if (!client.isRunning() || current.get() != expected || client.getOverlay() != null
                    || (expected == null ? !quit || !atTitle : !inWorld)) {
                accepted.complete(false);
                return;
            }
            // A timed-out request cannot fire later when the render thread resumes.
            if (System.nanoTime() >= deadline || !accepted.complete(true)) return;
            try {
                if (expected != null) {
                    client.level.disconnect();
                    client.clearLevel(new GenericDirtMessageScreen(Component.translatable("menu.savingLevel")));
                }
                if (quit) client.stop();
                else client.setScreen(new TitleScreen());
            } catch (RuntimeException ex) {
                LogUtils.getLogger().error("Minecraft Automation MCP could not finish the requested exit", ex);
            }
        });
        try {
            if (!accepted.get(5, TimeUnit.SECONDS)) {
                throw new BridgeError("client_changed", "Wait for the singleplayer world or title screen and refresh get_game_status");
            }
        } catch (InterruptedException e) {
            accepted.cancel(false);
            Thread.currentThread().interrupt();
            throw new BridgeError("bridge_interrupted", "Exit request interrupted");
        } catch (TimeoutException | ExecutionException e) {
            accepted.cancel(false);
            throw new BridgeError("client_timeout", "Minecraft client did not respond in time");
        }
        var result = new JsonObject();
        result.addProperty("state", "accepted");
        result.addProperty("destination", quit ? "desktop" : "title");
        return result;
    }
}
