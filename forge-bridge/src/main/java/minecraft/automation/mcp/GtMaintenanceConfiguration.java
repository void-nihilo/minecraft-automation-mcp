package minecraft.automation.mcp;

import appeng.api.config.Actionable;
import appeng.api.stacks.AEItemKey;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import com.gregtechceu.gtceu.api.machine.trait.NotifiableItemStackHandler;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;

import java.lang.reflect.Method;
import java.util.List;

final class GtMaintenanceConfiguration {
    // GTLCore is an optional runtime mod. Its clean and gravity variants inherit this class.
    private static final String BASE = "org.gtlcore.gtlcore.common.machine.multiblock.part.maintenance."
            + "AutoConfigurationMaintenanceHatchPartMachine";

    record Limits(float min, float max) {}

    static Limits limits(String frame) {
        return switch (frame) {
            case "" -> new Limits(0.2f, 1.2f);
            case "kubejs:bioware_mainframe" -> new Limits(0.15f, 3f);
            case "kubejs:cosmic_mainframe" -> new Limits(0.1f, 7.5f);
            case "kubejs:suprachronal_mainframe_complex" -> new Limits(0.05f, 25f);
            default -> throw new BridgeError("unknown_mainframe", "Unsupported mainframe: " + frame);
        };
    }

    record Hatch(BlockPos pos, MetaMachine machine, NotifiableItemStackHandler slot,
                 Method getter, Method setter, float before, String original) {
        String frame() {
            return frameId(slot);
        }

        float read() {
            return (float) invoke(getter, machine);
        }

        void set(float value) {
            invoke(setter, machine, value);
            machine.markDirty();
            if (read() != value) throw new BridgeError("multiplier_rejected", "Multiplier rejected at " + pos);
        }

        JsonObject describe() {
            String current = frame();
            Limits range = limits(current);
            JsonObject row = new JsonObject();
            row.add("position", MinecraftAutomationBridge.positionJson(pos));
            row.addProperty("mainframe", current.isEmpty() ? null : current);
            row.addProperty("multiplier", read());
            row.addProperty("minimum", range.min());
            row.addProperty("maximum", range.max());
            return row;
        }
    }

    private static String frameId(NotifiableItemStackHandler slot) {
        ItemStack stack = slot.getStackInSlot(0);
        return stack.isEmpty() ? "" : String.valueOf(ForgeRegistries.ITEMS.getKey(stack.getItem()));
    }

    private static Object invoke(Method method, MetaMachine machine, Object... args) {
        try {
            return method.invoke(machine, args);
        } catch (ReflectiveOperationException e) {
            throw new BridgeError("maintenance_api_error", "GTLCore failed to execute " + method.getName());
        }
    }

    static Hatch inspect(ServerLevel level, BlockPos pos) {
        MetaMachine machine = MetaMachine.getMachine(level, pos);
        Class<?> type = machine == null ? null : machine.getClass();
        while (type != null && !BASE.equals(type.getName())) type = type.getSuperclass();
        if (type == null) throw new BridgeError("not_configurable_hatch", "Expected GTL configurable hatch at " + pos);
        var slots = machine.getTraits().stream().filter(NotifiableItemStackHandler.class::isInstance)
                .map(NotifiableItemStackHandler.class::cast).filter(s -> s.getSlots() == 1).toList();
        if (slots.size() != 1) throw new BridgeError("mainframe_slot_missing", "No unique mainframe slot at " + pos);
        try {
            Method getter = type.getMethod("getDurationMultiplier");
            Method setter = type.getMethod("setDurationMultiplier", float.class);
            return new Hatch(pos, machine, slots.get(0), getter, setter,
                    (float) invoke(getter, machine), frameId(slots.get(0)));
        } catch (NoSuchMethodException e) {
            throw new BridgeError("maintenance_api_error", "GTLCore duration API unavailable");
        }
    }

    static JsonObject apply(List<Hatch> hatches, Float multiplier, String frame,
                            MeOperations.Endpoint source, String token) {
        int needed = 0;
        for (Hatch h : hatches) {
            if (frame != null && h.original().isEmpty()) needed++;
            else if (frame != null && !frame.equals(h.original())) {
                throw new BridgeError("occupied_hatch", "Different mainframe at " + h.pos());
            }
            Limits range = limits(frame == null ? h.original() : frame);
            if (multiplier != null && !(multiplier >= range.min() && multiplier <= range.max())) {
                throw new BridgeError("invalid_multiplier", "Allowed at " + h.pos() + ": " + range.min() + " to " + range.max());
            }
        }
        if (needed == 0) return configure(hatches, multiplier, null, 0);
        var grid = source.grid();
        var actor = MeOperations.playerAction(source.level());
        var storage = grid.getStorageService().getInventory();
        var key = MeOperations.resolveMeStack(storage, AEItemKey.class, ResourceLocation.tryParse(frame), token);
        for (Hatch h : hatches) {
            if (h.original().isEmpty() && !h.slot().insertItemInternal(0, key.toStack(), true).isEmpty()) {
                throw new BridgeError("mainframe_rejected", "Cannot insert mainframe at " + h.pos());
            }
        }
        if (MeOperations.mutateMe(grid, storage, actor, key, needed, false, Actionable.SIMULATE) != needed) {
            throw new BridgeError("missing_mainframes", "ME must supply " + needed + " mainframes");
        }
        long taken = MeOperations.mutateMe(grid, storage, actor, key, needed, false, Actionable.MODULATE);
        try {
            if (taken != needed) throw new BridgeError("missing_mainframes", "Incomplete ME withdrawal");
            return configure(hatches, multiplier, key, needed);
        } catch (RuntimeException failure) {
            // Never refund a frame still in a hatch.
            long retained = hatches.stream().filter(h -> h.original().isEmpty() && !h.frame().isEmpty()).count();
            long refund = taken - retained;
            if (refund > 0 && storage.insert(key, refund, Actionable.MODULATE, actor) != refund) {
                throw new IllegalStateException("Could not return all mainframes to ME", failure);
            }
            throw failure;
        }
    }

    private static JsonObject configure(List<Hatch> hatches, Float multiplier, AEItemKey key, int needed) {
        JsonArray rows = new JsonArray();
        int visited = 0;
        try {
            for (Hatch h : hatches) {
                visited++;
                if (key != null && h.original().isEmpty()) {
                    if (!h.slot().insertItemInternal(0, key.toStack(), false).isEmpty()
                            || !ItemStack.matches(h.slot().getStackInSlot(0), key.toStack())) {
                        throw new BridgeError("mainframe_rejected", "Mainframe verification failed at " + h.pos());
                    }
                    h.machine().markDirty();
                }
                if (multiplier != null && h.read() != multiplier) h.set(multiplier);
                rows.add(h.describe());
            }
        } catch (RuntimeException failure) {
            for (int i = visited - 1; i >= 0; i--) {
                Hatch h = hatches.get(i);
                try {
                    if (key != null && h.original().isEmpty() && !h.frame().isEmpty()) {
                        h.slot().setStackInSlot(0, ItemStack.EMPTY);
                        h.machine().markDirty();
                        if (!h.frame().isEmpty()) throw new IllegalStateException("Slot rollback failed");
                    }
                    if (multiplier != null && h.read() != h.before()) h.set(h.before());
                } catch (RuntimeException rollback) {
                    failure.addSuppressed(rollback);
                }
            }
            if (failure.getSuppressed().length > 0) throw new IllegalStateException("Hatch rollback incomplete", failure);
            throw failure;
        }
        JsonObject result = new JsonObject();
        result.addProperty("installed", needed);
        result.add("hatches", rows);
        return result;
    }
}
