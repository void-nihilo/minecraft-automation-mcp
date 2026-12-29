package minecraft.automation.mcp;

import appeng.helpers.patternprovider.PatternContainer;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import com.gregtechceu.gtceu.api.machine.trait.NotifiableItemStackHandler;
import com.gregtechceu.gtceu.common.item.IntCircuitBehaviour;
import com.gregtechceu.gtceu.integration.ae2.machine.feature.IGridConnectedMachine;
import com.lowdragmc.lowdraglib.gui.util.ClickData;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;

import static minecraft.automation.mcp.MinecraftAutomationBridge.*;

/** Native GTCEu and optional GTL pattern buffers. Resolve only known capabilities. */
final class PatternBufferSettings {
    record Target(ServerLevel level, BlockPos pos, JsonObject args) {}
    private final Target target;
    private final MetaMachine machine;
    private final String block;
    private final JsonObject args;
    private final NotifiableItemStackHandler circuit;
    private final List<Change> changes = new ArrayList<>();
    private final JsonObject before;
    private final JsonObject actions = new JsonObject();

    @FunctionalInterface
    interface Change { void run() throws ReflectiveOperationException; }

    static JsonObject run(List<Target> targets) {
        try {
            var seen = new HashSet<BlockPos>();
            var buffers = new ArrayList<PatternBufferSettings>();
            var mirrors = new HashSet<BlockPos>();
            for (Target t : targets) {
                if (t.args.has("proxy") && !mirrors.add(proxyPos(t.args.getAsJsonObject("proxy"))))
                    throw new BridgeError("duplicate_proxy", "Use a mirror only once per batch");
                if (!seen.add(t.pos)) throw new BridgeError("duplicate_position", "Duplicate buffer " + t.pos);
                buffers.add(new PatternBufferSettings(t));
            }
            JsonArray rows = new JsonArray();
            for (var buffer : buffers) rows.add(buffer.apply());
            JsonObject out = new JsonObject();
            out.add("buffers", rows);
            return out;
        } catch (ReflectiveOperationException e) {
            throw new BridgeError("buffer_api", "Pattern buffer API: " + (e.getCause() == null ? e : e.getCause()));
        }
    }

    private PatternBufferSettings(Target t) throws ReflectiveOperationException {
        target = t;
        args = t.args;
        machine = MetaMachine.getMachine(t.level, t.pos);
        block = ForgeRegistries.BLOCKS.getKey(t.level.getBlockState(t.pos).getBlock()).toString();
        if (!(machine instanceof PatternContainer) || field("customName") == null) {
            throw new BridgeError("not_pattern_buffer", "Expected GT ME pattern buffer at " + t.pos);
        }
        if (args.has("expectedBlock") && !block.equals(stringField(args, "expectedBlock"))) {
            throw new BridgeError("block_mismatch", "Found " + block + " at " + t.pos);
        }
        circuit = (NotifiableItemStackHandler) invoke(has("getSharedCircuitInventory")
                ? "getSharedCircuitInventory" : "getCircuitInventorySimulated");
        before = state();
        prepare();
        if (!changes.isEmpty() && !args.has("expectedBlock")) {
            throw new BridgeError("expected_block_required", "Supply expectedBlock for writes at " + t.pos);
        }
    }

    private Field field(String name) {
        for (Class<?> c = machine.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {}
        }
        return null;
    }

    private boolean has(String name) {
        try { machine.getClass().getMethod(name); return true; }
        catch (NoSuchMethodException absent) { return false; }
    }

    private Object invoke(String name, Object... values) throws ReflectiveOperationException {
        Class<?>[] types = new Class<?>[values.length];
        for (int i = 0; i < types.length; i++) types[i] = values[i] instanceof Integer ? int.class
                : values[i] instanceof Boolean ? boolean.class : values[i].getClass();
        for (Class<?> c = machine.getClass(); c != null; c = c.getSuperclass()) {
            Method method;
            try { method = c.getDeclaredMethod(name, types); }
            catch (NoSuchMethodException ignored) { continue; }
            method.setAccessible(true);
            return method.invoke(machine, values);
        }
        throw new NoSuchMethodException(name);
    }

    private boolean online() {
        return machine instanceof IGridConnectedMachine c && c.getMainNode() != null && c.getMainNode().isActive()
                && c.getMainNode().getGrid() != null && c.getMainNode().getGrid().getEnergyService().isNetworkPowered();
    }

    private JsonObject state() throws ReflectiveOperationException {
        JsonObject out = new JsonObject();
        out.add("position", positionJson(target.pos));
        out.addProperty("block", block);
        out.addProperty("online", online());
        out.addProperty("name", Objects.toString(field("customName").get(machine), ""));
        ItemStack stack = circuit.getStackInSlot(0);
        out.addProperty("sharedCircuit", stack.isEmpty() ? -1 : IntCircuitBehaviour.getCircuitConfiguration(stack));
        if (has("getPatternPriority")) out.addProperty("priority", (int) invoke("getPatternPriority"));
        if (field("isHiddenTerminal") != null) out.addProperty("hidden", field("isHiddenTerminal").getBoolean(machine));
        if (field("keepByProduct") != null) out.addProperty("disableByproducts", !field("keepByProduct").getBoolean(machine));
        if (field("embeddedCircuitConfig") != null) {
            out.addProperty("patternCircuit", field("embeddedCircuitConfig").getInt(machine));
            out.addProperty("skipExisting", field("skipExistingCircuitPatterns").getBoolean(machine));
            int slots = ((PatternContainer) machine).getTerminalPatternInventory().size();
            out.addProperty("patternSlots", slots);
            if (args.has("patternSlot")) {
                int slot = coordinate(args, "patternSlot");
                if (slot < 0 || slot >= slots) throw new IllegalArgumentException("Invalid patternSlot");
                out.addProperty("patternSlot", slot);
                out.addProperty("cacheCount", (int) ((byte[]) field("cacheRecipeCount").get(machine))[slot]);
            }
        }
        if (has("getOutputTransferLimit")) out.addProperty("outputLimit", (int) invoke("getOutputTransferLimit"));
        if (has("isFOAModeEnabled")) {
            out.addProperty("forgeMode", (boolean) invoke("isFOAModeEnabled"));
            out.addProperty("forgeMultiplier", (int) invoke("getFOAPatternOutputMultiplier"));
        }
        if (has("getOffset")) out.addProperty("syncOffset", (int) invoke("getOffset"));
        JsonArray proxies = new JsonArray();
        if (has("getBoundProxyPositions")) {
            for (Object pos : (Collection<?>) invoke("getBoundProxyPositions")) proxies.add(positionJson((BlockPos) pos));
        } else if (has("getProxies")) {
            for (Object proxy : (Collection<?>) invoke("getProxies")) proxies.add(positionJson(((MetaMachine) proxy).getPos()));
        }
        out.add("proxies", proxies);
        out.addProperty("recipeControls", has("getRecipeStatistics"));
        return out;
    }

    private void require(String setting) {
        if (!before.has(setting)) throw new BridgeError("unsupported_setting", block + " does not support " + setting);
    }

    private void setting(String key, Change change) {
        if (!args.has(key)) return;
        require(key);
        if (!args.get(key).equals(before.get(key))) changes.add(change);
    }

    private void prepare() throws ReflectiveOperationException {
        if (args.has("patternSlot")) require("patternSlots");
        if (args.has("cacheCount") && !args.has("patternSlot")) throw new IllegalArgumentException("Specify patternSlot");
        setting("cacheCount", () -> {
            int slot = coordinate(args, "patternSlot");
            ((byte[]) field("cacheRecipeCount").get(machine))[slot] = (byte) coordinate(args, "cacheCount");
            invoke("removeSlotFromGTRecipeCache", slot);
        });
        setting("name", () -> invoke("setCustomName", args.get("name").getAsString()));
        setting("priority", () -> invoke("setPatternPriority", coordinate(args, "priority")));
        setting("hidden", () -> field("isHiddenTerminal").setBoolean(machine, booleanField(args, "hidden")));
        setting("sharedCircuit", () -> {
            int n = coordinate(args, "sharedCircuit");
            circuit.setStackInSlot(0, n < 0 ? ItemStack.EMPTY : IntCircuitBehaviour.stack(n));
            circuit.onContentsChanged();
        });
        setting("patternCircuit", () -> invoke("setEmbeddedCircuitConfig", coordinate(args, "patternCircuit")));
        setting("skipExisting", () -> field("skipExistingCircuitPatterns").setBoolean(machine, booleanField(args, "skipExisting")));
        setting("syncOffset", () -> invoke("setOffset", coordinate(args, "syncOffset")));
        setting("outputLimit", () -> invoke("setOutputTransferLimit", coordinate(args, "outputLimit")));
        setting("forgeMultiplier", () -> invoke("setFOAPatternOutputMultiplier", coordinate(args, "forgeMultiplier")));
        setting("forgeMode", () -> invoke("setFOAModeEnabled", booleanField(args, "forgeMode")));
        setting("disableByproducts", () -> {
            field("keepByProduct").setBoolean(machine, !booleanField(args, "disableByproducts"));
            invoke(has("getRecipeStatistics") ? "configurationChanged" : "refreshAllByProduct");
        });
        if (args.has("circuitAction")) {
            require("patternCircuit");
            boolean clear = stringField(args, "circuitAction").equals("clear");
            changes.add(() -> {
                var inv = ((PatternContainer) machine).getTerminalPatternInventory();
                ItemStack[] old = new ItemStack[inv.size()];
                for (int i = 0; i < old.length; i++) old[i] = inv.getStackInSlot(i).copy();
                invoke(clear ? "removeAllPatternCircuits" : "applyConfiguredCircuit", serverAction());
                int count = 0;
                for (int i = 0; i < old.length; i++) if (!ItemStack.matches(old[i], inv.getStackInSlot(i))) count++;
                actions.addProperty("patternsChanged", count);
            });
        }
        if (args.has("refund") && booleanField(args, "refund")) {
            if (!online()) throw new BridgeError("me_offline", "Refund requires an active ME network");
            changes.add(() -> {
                invoke("refundAll", serverAction());
                actions.addProperty("refundRequested", true);
            });
        }
        if (args.has("proxy")) prepareProxy(args.getAsJsonObject("proxy"));
    }

    // LDLib's public constructor samples client input. Only use the server-side action flags.
    private static ClickData serverAction() throws ReflectiveOperationException {
        var ctor = ClickData.class.getDeclaredConstructor(int.class, boolean.class, boolean.class, boolean.class);
        ctor.setAccessible(true);
        return ctor.newInstance(0, false, false, false);
    }

    private static BlockPos proxyPos(JsonObject spec) {
        JsonObject xyz = spec.getAsJsonObject("position");
        return new BlockPos(coordinate(xyz, "x"), coordinate(xyz, "y"), coordinate(xyz, "z"));
    }

    private void prepareProxy(JsonObject spec) throws ReflectiveOperationException {
        BlockPos p = proxyPos(spec);
        ServerLevel level = loadedLevel(target.level.getServer(), target.level.dimension().location(), p);
        MetaMachine proxy = MetaMachine.getMachine(level, p);
        if (proxy == null || !stringField(spec, "expectedBlock").equals(
                ForgeRegistries.BLOCKS.getKey(level.getBlockState(p).getBlock()).toString())) {
            throw new BridgeError("block_mismatch", "Check proxy at " + p);
        }
        Method getter = proxy.getClass().getMethod("getBufferPos");
        Method setter = proxy.getClass().getMethod("setBuffer", BlockPos.class);
        BlockPos current = (BlockPos) getter.invoke(proxy);
        boolean link = booleanField(spec, "bind");
        if (current != null && !current.equals(target.pos)) throw new BridgeError("proxy_busy", "Already bound to " + current);
        if (link == (current != null)) return;
        if (!link && setter.getReturnType() == boolean.class) {
            throw new BridgeError("unsupported_setting", "This legacy proxy has no native unlink action");
        }
        changes.add(() -> {
            BlockPos wanted = link ? target.pos : null;
            setter.invoke(proxy, new Object[]{wanted});
            proxy.markDirty();
            if (!Objects.equals(wanted, getter.invoke(proxy))) throw new BridgeError("proxy_rejected", "Check proxy type");
        });
    }

    private JsonObject apply() throws ReflectiveOperationException {
        if (changes.isEmpty()) return before;
        try {
            for (Change change : changes) change.run();
        } finally {
            machine.markDirty();
        }
        JsonObject after = state();
        for (String key : args.keySet()) {
            if (before.has(key) && !key.equals("position") && !after.get(key).equals(args.get(key))) {
                throw new BridgeError("setting_rejected", key + " rejected at " + target.pos);
            }
        }
        after.add("actions", actions);
        return after;
    }
}
