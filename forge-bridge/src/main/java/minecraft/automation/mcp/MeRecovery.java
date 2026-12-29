package minecraft.automation.mcp;

import appeng.api.config.Actionable;
import appeng.api.stacks.AEItemKey;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import com.gregtechceu.gtceu.api.machine.feature.multiblock.IMultiPart;
import com.gregtechceu.gtceu.api.machine.multiblock.MultiblockControllerMachine;
import com.gregtechceu.gtceu.api.machine.multiblock.WorkableMultiblockMachine;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.*;

import static minecraft.automation.mcp.MinecraftAutomationBridge.*;

final class MeRecovery {
    private final ServerLevel level;
    private final MeOperations.Endpoint endpoint;
    private final JsonObject matched = new JsonObject(), stored = new JsonObject(), remaining = new JsonObject();
    private final Map<BlockPos, BlockState> targets = new LinkedHashMap<>();

    MeRecovery(ServerLevel level, MeOperations.Endpoint endpoint) {
        this.level = level;
        this.endpoint = endpoint;
    }

    private static void count(JsonObject totals, String id, long amount) {
        if (amount > 0) totals.addProperty(id, amount + (totals.has(id) ? totals.get(id).getAsLong() : 0));
    }

    private BlockState read(BlockPos pos) {
        if (!level.isInWorldBounds(pos) || !level.hasChunkAt(pos))
            throw new BridgeError("chunk_not_loaded", pos.toString());
        return level.getBlockState(pos);
    }

    private void add(BlockPos pos, BlockState state) {
        if (state.isAir() || !state.getFluidState().isEmpty() || state.getDestroySpeed(level,pos) < 0
                || (level == endpoint.level() && pos.equals(endpoint.position())))
            throw new BridgeError("block_not_removable", pos.toString());
        if (targets.putIfAbsent(pos, state) != null || targets.size() > 4096)
            throw new BridgeError("invalid_batch", pos.toString());
        count(matched, ForgeRegistries.BLOCKS.getKey(state.getBlock()).toString(), 1);
    }

    private BlockState expected(JsonObject row) {
        BlockPos pos = position(row);
        var state = read(pos);
        if (!stringField(row,"expectedBlock").equals(ForgeRegistries.BLOCKS.getKey(state.getBlock()).toString()))
            throw new BridgeError("block_changed", pos.toString());
        return state;
    }

    private void structure(JsonObject request) {
        BlockPos root = position(request);
        expected(request);
        if (!(MetaMachine.getMachine(level, root) instanceof MultiblockControllerMachine controller)
                || !controller.isFormed()) throw new BridgeError("not_formed", root.toString());
        if (controller instanceof WorkableMultiblockMachine m && m.getRecipeLogic().isWorking())
            throw new BridgeError("machine_busy", root.toString());
        boolean keep = booleanField(request,"keepHatches");
        try {
            // GTL's terminal knows about modpack-specific hatches beyond IMultiPart.
            var type = Class.forName("org.gtlcore.gtlcore.common.item.UltimateTerminalBehavior$AutoBuildSetting");
            var settings = type.getConstructor().newInstance();
            type.getMethod("setDismantleMode",boolean.class).invoke(settings,true);
            type.getMethod("setNoHatchMode",boolean.class).invoke(settings,keep);
            var preserve = type.getMethod("shouldPreserveDuringDismantle",Block.class);
            for (BlockPos pos : List.copyOf(controller.getMultiblockState().getCache())) {
                if (pos.equals(root)) continue;
                var state = read(pos);
                if (state.isAir() || (boolean) preserve.invoke(settings,state.getBlock())) continue;
                var machine = MetaMachine.getMachine(level,pos);
                if (machine instanceof IMultiPart part) {
                    if (keep) continue;
                    if (part.getControllers().size() > 1) throw new BridgeError("shared_part",pos.toString());
                }
                if (machine instanceof MultiblockControllerMachine)
                    throw new BridgeError("other_controller",pos.toString());
                add(pos.immutable(),state);
            }
        } catch (ReflectiveOperationException e) {
            throw new BridgeError("terminal_unavailable",e.toString());
        }
    }

    private void collect(ItemEntity entity, boolean preview) {
        if (!entity.isAlive() || entity.getItem().isEmpty()) return;
        var stack = entity.getItem();
        String id = ForgeRegistries.ITEMS.getKey(stack.getItem()).toString();
        count(matchedItems,id,stack.getCount());
        if (preview) return;
        var grid = endpoint.grid();
        var key = AEItemKey.of(stack);
        long inserted = key == null ? 0 : MeOperations.mutateMe(grid,grid.getStorageService().getInventory(),
                MeOperations.playerAction(endpoint.level()),key,stack.getCount(),true,Actionable.MODULATE);
        int left = stack.getCount() - (int) inserted;
        if (left == 0) entity.discard();
        else if (inserted > 0) entity.setItem(stack.copyWithCount(left));
        count(stored,id,inserted);
        count(remaining,id,left);
    }

    private final JsonObject matchedItems = new JsonObject();

    JsonObject run(String operation, JsonObject request) {
        endpoint.grid();
        boolean preview = booleanField(request,"preview");
        JsonObject result = new JsonObject();
        result.addProperty("preview",preview);
        if (operation.equals("collect_drops_to_me")) {
            var center = position(request);
            int r = coordinate(request,"radius");
            var min = center.offset(-r,-r,-r);
            var max = center.offset(r,r,r);
            if (!level.hasChunksAt(min,max)) throw new BridgeError("chunk_not_loaded","Load the whole area first");
            var box = new AABB(min,max.offset(1,1,1));
            Set<String> ids = new HashSet<>();
            if (request.has("items")) request.getAsJsonArray("items").forEach(id -> ids.add(id.getAsString()));
            int limit = coordinate(request,"limit"), n = 0;
            for (var entity : level.getEntitiesOfClass(ItemEntity.class,box)) {
                if (!box.contains(entity.position()) || (!ids.isEmpty()
                        && !ids.contains(ForgeRegistries.ITEMS.getKey(entity.getItem().getItem()).toString()))) continue;
                if (n == limit) { result.addProperty("truncated",true); break; }
                collect(entity,preview);
                n++;
            }
            result.addProperty("entities",n);
        } else {
            if (operation.equals("dismantle_gt_multiblock")) structure(request);
            else for (var entry : request.getAsJsonArray("blocks")) {
                var row = entry.getAsJsonObject();
                add(position(row),expected(row));
            }
            result.add("blocks",matched);
            result.addProperty("planned",targets.size());
            int broken = 0;
            if (!preview) for (var t : targets.entrySet()) {
                var pos = t.getKey();
                if (read(pos) != t.getValue()) { result.addProperty("changedAt",pos.toString()); break; }
                var box = new AABB(pos).inflate(2.5);
                var old = new HashSet<>(level.getEntitiesOfClass(ItemEntity.class,box));
                if (!level.destroyBlock(pos,true)) { result.addProperty("failedAt",pos.toString()); break; }
                broken++;
                for (var entity : level.getEntitiesOfClass(ItemEntity.class,box))
                    if (!old.contains(entity)) collect(entity,false);
            }
            result.addProperty("broken",broken);
        }
        result.add("drops",matchedItems);
        result.add("stored",stored);
        result.add("remaining",remaining);
        return result;
    }
}
