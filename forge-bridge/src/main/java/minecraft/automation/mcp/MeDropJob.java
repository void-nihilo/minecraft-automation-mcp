package minecraft.automation.mcp;

import appeng.api.config.Actionable;
import appeng.api.stacks.AEItemKey;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.AABB;
import java.util.UUID;
import static minecraft.automation.mcp.MinecraftAutomationBridge.*;

final class MeDropJob {
    private final MeOperations.Endpoint source;
    private final ServerLevel level;
    private final BlockPos pos;
    private final AEItemKey key;
    private final int amount, stackSize, rate;
    private final String id = UUID.randomUUID().toString();
    private int dropped, entities, blockedTicks, notReturned;
    private String state = "preview", error;

    MeDropJob(MeOperations.Endpoint source, ServerLevel level, BlockPos pos, ResourceLocation item, JsonObject request) {
        this.source = source;
        this.level = level;
        this.pos = pos;
        amount = coordinate(request, "amount");
        rate = request.has("stacksPerTick") ? coordinate(request, "stacksPerTick") : 8;
        if (amount < 1 || amount > 1000000 || rate < 1 || rate > 32)
            throw new BridgeError("invalid_request", "Use 1-1000000 items and 1-32 stacks per tick");
        checkTarget();
        var grid = source.grid();
        var storage = grid.getStorageService().getInventory();
        key = MeOperations.resolveMeStack(storage, AEItemKey.class, item, optionalStringField(request, "expectedSourceToken"));
        stackSize = Math.min(64, key.toStack().getMaxStackSize());
        if (stackSize < 1) throw new BridgeError("unsupported_item", "Invalid stack size");
        MeOperations.requireWithdrawal(grid, storage, MeOperations.playerAction(source.level()), key, amount);
    }

    private void checkTarget() {
        if (!level.isInWorldBounds(pos) || !level.getWorldBorder().isWithinBounds(pos)
                || !level.hasChunkAt(pos) || !level.isEmptyBlock(pos))
            throw new BridgeError("invalid_drop_target", "Target must be loaded air inside the world border");
    }

    void start() { state = "running"; }
    boolean active() { return state.equals("running") || state.equals("blocked"); }

    JsonObject inspect(JsonObject request) {
        String expected = optionalStringField(request, "jobId");
        if (expected != null && !id.equals(expected))
            throw new BridgeError("job_changed", "Drop job ID does not match");
        if (request.has("cancel") && booleanField(request, "cancel")) {
            if (expected == null) throw new BridgeError("job_id_required", "Supply jobId to cancel");
            if (active()) state = "cancelled";
        }
        return report();
    }

    JsonObject report() {
        var result = new JsonObject();
        if (!state.equals("preview")) result.addProperty("jobId", id);
        result.addProperty("state", state);
        result.addProperty("item", key.getId().toString());
        result.addProperty("dimension", level.dimension().location().toString());
        result.addProperty("target", pos.toShortString());
        result.addProperty("requested", amount);
        result.addProperty("stackSize", stackSize);
        result.addProperty("stacksPerTick", rate);
        result.addProperty("plannedStacks", (amount + stackSize - 1) / stackSize);
        result.addProperty("dropped", dropped);
        result.addProperty("entities", entities);
        result.addProperty("remaining", amount - dropped);
        result.addProperty("notReturned", notReturned);
        if (error != null) result.addProperty("error", error);
        return result;
    }

    void tick() {
        if (!active()) return;
        try {
            checkTarget();
            int room = 256 - level.getEntitiesOfClass(ItemEntity.class, new AABB(pos).inflate(4)).size();
            if (room <= 0) {
                state = "blocked";
                if (++blockedTicks >= 600) throw new BridgeError("drop_area_full", "Clear nearby drops");
                return;
            }
            blockedTicks = 0;
            state = "running";
            var grid = source.grid();
            var storage = grid.getStorageService().getInventory();
            var actor = MeOperations.playerAction(source.level());
            for (int i = 0; i < Math.min(rate, room) && dropped < amount; i++) {
                int n = Math.min(stackSize, amount - dropped);
                var entity = new ItemEntity(level, pos.getX()+0.5, pos.getY()+0.5, pos.getZ()+0.5,
                        key.toStack(n), 0, 0, 0);
                entity.setDefaultPickUpDelay();
                long taken = MeOperations.mutateMe(grid, storage, actor, key, n, false, Actionable.MODULATE);
                try {
                    if (taken != n) throw new BridgeError("me_transfer_refused", "Could not extract full stack");
                    if (!level.addFreshEntity(entity)) throw new BridgeError("spawn_refused", "Drop was rejected");
                    taken = 0;
                    dropped += n;
                    entities++;
                } finally {
                    if (taken > 0) {
                        notReturned = (int) taken;
                        notReturned -= (int) storage.insert(key, taken, Actionable.MODULATE, actor);
                    }
                }
            }
            if (dropped == amount) state = "completed";
        } catch (RuntimeException failure) {
            state = "failed";
            error = failure instanceof BridgeError e ? e.code() : failure.getClass().getSimpleName();
        }
    }
}
