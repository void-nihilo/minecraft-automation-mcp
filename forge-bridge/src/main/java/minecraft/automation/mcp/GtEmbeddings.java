package minecraft.automation.mcp;

import appeng.api.config.Actionable;
import appeng.api.stacks.AEItemKey;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;

import java.lang.reflect.Field;
import java.util.List;
import static minecraft.automation.mcp.MinecraftAutomationBridge.*;

// GTL Additions is optional. Limit reflective access to known native controllers and slots.
final class GtEmbeddings {
    private static final String NORMAL = "gtladditions:astral_array";
    private static final String COMPRESSED = "gtladditions:compressed_astral_array";
    private static final String HEAT = "gtladditions:relativistic_heat_capacitor";
    private static final List<String> ARRAYS = List.of(NORMAL, COMPRESSED);
    private static final List<String> TURBID = List.of(NORMAL, COMPRESSED, "gtceu:enderium_nanoswarm",
            "gtceu:draconium_nanoswarm", "gtceu:spacetime_nanoswarm", "gtceu:eternity_nanoswarm");
    private final MetaMachine machine;
    private final String block, type;
    private final BlockPos pos;
    private final long capacity;

    private static BridgeError invalid(String message) { return new BridgeError("invalid_embedding", message); }

    GtEmbeddings(MinecraftServer server, ResourceLocation dimension, BlockPos pos) {
        this.pos = pos;
        var level = loadedLevel(server, dimension, pos);
        block = ForgeRegistries.BLOCKS.getKey(level.getBlockState(pos).getBlock()).toString();
        machine = MetaMachine.getMachine(level, pos);
        if (machine == null || !machine.getClass().getName().startsWith("com.gtladd.gtladditions.common.machine.multiblock."))
            throw invalid("Unsupported GTL machine: " + block);
        type = machine.getClass().getSimpleName();
        capacity = switch (type) {
            case "ArcanicAstrograph" -> Long.MAX_VALUE;
            case "MacroAtomicResonantFragmentStripper", "ApocalypticWarpQuantumMatrix" -> 256;
            // Nexus inherits the Hub counter and overrides the native increase to trigger unlocks.
            case "SubspaceCorridorHubIndustrialArray", "SubspaceCorridorNexusIndustrialArray" -> 512;
            case "TaixuTurbidArray" -> 2048;
            case "ThreadPartMachine", "AntientropyCondensationCenter" -> 0;
            default -> throw invalid("Unsupported GTL machine: " + block);
        };
    }

    static JsonObject read(MinecraftServer server, ResourceLocation dimension, JsonArray targets) {
        if (targets == null || targets.size() < 1 || targets.size() > 64) throw invalid("Supply 1-64 targets");
        var rows = new JsonArray();
        for (var target : targets) {
            var p = position(target.getAsJsonObject());
            try {
                rows.add(new GtEmbeddings(server, dimension, p).state());
            } catch (BridgeError e) {
                var row = new JsonObject();
                row.add("position", positionJson(p));
                row.addProperty("error", e.code());
                row.addProperty("message", e.getMessage());
                rows.add(row);
            }
        }
        var result = new JsonObject();
        result.add("machines", rows);
        return result;
    }

    private static Object call(Object obj, String name, Object... args) {
        try {
            Class<?>[] params = new Class<?>[args.length];
            for (int i=0; i<args.length; i++) params[i] = args[i] instanceof Integer ? int.class : ItemStack.class;
            var method = obj.getClass().getMethod(name, params);
            method.setAccessible(true);
            return method.invoke(obj, args);
        } catch (ReflectiveOperationException e) {
            throw invalid("Native operation failed: " + name);
        }
    }

    private Object field(String name) {
        try {
            Field f = machine.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(machine);
        } catch (ReflectiveOperationException e) { throw invalid("Missing native field: " + name); }
    }

    private Object inventory(String slot) {
        if (slot.equals("thread")) return field("astralArrayInventory");
        if (slot.equals("concurrency")) return field("compressedAstralInventory");
        try {
            Object handler = call(machine, "getMachineStorage");
            return handler.getClass().getField("storage").get(handler);
        } catch (ReflectiveOperationException e) { throw invalid("Cannot access machine storage"); }
    }

    private void notifyMachine() {
        try {
            var method = machine.getClass().getDeclaredMethod("onConcurrentStateChanged");
            method.setAccessible(true);
            method.invoke(machine);
        } catch (NoSuchMethodException e) {
            call(machine, "onConcurrentStateChanged");
        } catch (ReflectiveOperationException e) { throw invalid("Cannot refresh concurrency"); }
    }

    private void setSlot(Object inv, ItemStack stack) {
        call(inv, "setStackInSlot", 0, stack);
        machine.markDirty();
        call(inv, "onContentsChanged");
        if (type.equals("ThreadPartMachine")) notifyMachine();
    }

    private long embedded() {
        if (capacity > 0) return ((Number) call(machine, "getAstralArrayCount")).longValue();
        return (boolean) call(machine, "hasRelativisticHeatCapacitor") ? 64 : 0;
    }

    private void install(int units) {
        if (capacity > 0) {
            call(machine, "increaseAstralArrayCount", units);
        } else {
            try {
                Field f = machine.getClass().getDeclaredField("relativisticHeatCapacitorInstalled");
                f.setAccessible(true);
                f.setBoolean(machine, true);
            } catch (ReflectiveOperationException e) { throw invalid("Heat capacitor installation failed"); }
            if ((boolean)call(machine, "isFormed")) notifyMachine();
        }
    }

    private void add(JsonObject slots, String name, long max, List<String> allowed, boolean removable) {
        var row = new JsonObject();
        var items = new JsonArray();
        allowed.forEach(items::add);
        row.add("items", items);
        row.addProperty("removable", removable);
        row.addProperty("capacity", Long.toString(max));
        long count;
        if (removable) {
            ItemStack stack = (ItemStack)call(inventory(name), "getStackInSlot", 0);
            count = stack.getCount();
            if (!stack.isEmpty()) row.addProperty("item", ForgeRegistries.ITEMS.getKey(stack.getItem()).toString());
        } else count = embedded();
        row.addProperty("count", Long.toString(count));
        slots.add(name, row);
    }

    JsonObject state() {
        var r = new JsonObject();
        r.add("position", positionJson(pos));
        r.addProperty("block", block);
        var slots = new JsonObject();
        if (capacity > 0) {
            add(slots, "embedded", capacity, ARRAYS, false);
            r.addProperty("compressedEquivalent", 1024);
            if (type.equals("ArcanicAstrograph")) r.addProperty("fullChanceAt", 42432);
            if (type.equals("TaixuTurbidArray")) add(slots, "storage", 64, TURBID, true);
        } else if (type.equals("ThreadPartMachine")) {
            add(slots, "thread", 64, List.of(NORMAL), true);
            add(slots, "concurrency", 1, List.of(COMPRESSED), true);
            r.addProperty("threadCount", (Number)call(machine, "getThreadCount"));
            r.addProperty("threadMultiplier", (Number)field("threadMultiplier"));
            r.addProperty("concurrentEnabled", (boolean)call(machine, "isConcurrentEnabled"));
            r.addProperty("concurrentSupported", (boolean)field("concurrentSupported"));
        } else add(slots, "heat", 64, List.of(HEAT), false);
        r.add("slots", slots);
        return r;
    }

    private static long count(JsonObject args, String name) {
        try {
            long value = Long.parseLong(args.get(name).getAsString());
            if (value >= 0) return value;
        } catch (NumberFormatException ignored) {}
        throw invalid("Expected a nonnegative integer for " + name);
    }

    JsonObject change(JsonObject args, MeOperations.Endpoint node) {
        boolean preview = booleanField(args, "preview");
        if (!block.equals(stringField(args, "expectedBlock"))) throw invalid("Block changed");
        var result = state();
        String slot = stringField(args, "slot");
        var row = result.getAsJsonObject("slots").getAsJsonObject(slot);
        if (row == null) throw invalid("Unsupported slot");
        long before = count(row,"count"), limit = count(row,"capacity");
        if (before != count(args,"expectedCount")) throw invalid("Count changed, read the machine again");
        var item = resourceId(args,"item");
        if (!row.getAsJsonArray("items").contains(new com.google.gson.JsonPrimitive(item.toString()))
                || (row.has("item") && !item.toString().equals(row.get("item").getAsString())))
            throw invalid("Unsupported or mismatched item");
        boolean removable = row.get("removable").getAsBoolean();
        int factor = slot.equals("embedded") && COMPRESSED.equals(item.toString()) ? 1024 : 1;
        if (args.has("amount") == args.has("targetCount")) throw invalid("Specify either amount or targetCount");
        long target;
        if (args.has("amount")) {
            long amount = positiveLongField(args, "amount");
            if (amount > (limit-before)/factor) throw invalid("Capacity exceeded, refusing excess consumption");
            target = before + amount*factor;
        } else target = count(args,"targetCount");
        if (target > limit || (!removable && target < before) || (slot.equals("heat") && target != 64))
            throw invalid("Outside capacity, irreversible removal or incomplete heat stack");
        long delta = target-before;
        if (delta % factor != 0 || Math.abs(delta) > Integer.MAX_VALUE)
            throw invalid("Use exact multiples of item value within 2147483647 units per operation");
        int n = (int)Math.abs(delta/factor);
        result.addProperty("targetCount", Long.toString(target));
        result.addProperty("preview", preview);
        result.addProperty("item", item.toString());
        result.addProperty("slot", slot);
        result.addProperty("fromMe", delta > 0 ? n : 0);
        result.addProperty("toMe", delta < 0 ? n : 0);
        if (n == 0) return result;

        var grid = node.grid();
        var storage = grid.getStorageService().getInventory();
        var actor = MeOperations.playerAction(node.level());
        Object inv = removable ? inventory(slot) : null;
        ItemStack old = removable ? ((ItemStack)call(inv,"getStackInSlot",0)).copy() : ItemStack.EMPTY;
        if (delta < 0) {
            var key = AEItemKey.of(old);
            if (key == null || !ItemStack.isSameItemSameTags(key.toStack(), old)
                    || MeOperations.mutateMe(grid,storage,actor,key,n,true,Actionable.SIMULATE) != n)
                throw invalid("ME cannot accept these items");
            if (!preview) {
                int accepted = MeOperations.deposit(grid,storage,actor,key,n,
                        () -> setSlot(inv,old.copyWithCount((int)target)),
                        moved -> setSlot(inv,old.copyWithCount(old.getCount()-moved)));
                result.addProperty("toMe",accepted);
            }
        } else {
            var key = MeOperations.resolveMeStack(storage, AEItemKey.class, item, optionalStringField(args,"expectedSourceToken"));
            if (removable && ((!old.isEmpty() && !ItemStack.isSameItemSameTags(old,key.toStack()))
                    || target > key.toStack().getMaxStackSize() || !(boolean)call(inv,"isItemValid",0,key.toStack())))
                throw invalid("Slot rejects this stack");
            MeOperations.requireWithdrawal(grid,storage,actor,key,n);
            if (!preview) {
                if (removable) {
                    MeOperations.withdraw(grid,storage,actor,key,n,0,
                            () -> setSlot(inv,key.toStack((int)target)), () -> setSlot(inv,old));
                } else {
                    // Permanent increases cannot be undone. Refund only units that did not take effect.
                    long taken = MeOperations.mutateMe(grid,storage,actor,key,n,false,Actionable.MODULATE);
                    try {
                        if (taken != n) throw invalid("ME extraction incomplete");
                        install((int)delta);
                    } finally {
                        machine.markDirty();
                        long applied = embedded()-before;
                        long refund = taken - (applied+factor-1)/factor;
                        if (refund > 0 && storage.insert(key,refund,Actionable.MODULATE,actor) != refund)
                            throw invalid("Incomplete ME refund, check inventory before retrying");
                        if (applied != delta) throw invalid("Embedding incomplete, read machine before retrying");
                    }
                }
            }
        }
        if (!preview) result.add("after", state());
        return result;
    }
}

