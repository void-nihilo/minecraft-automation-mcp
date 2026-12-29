package minecraft.automation.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import com.gregtechceu.gtceu.api.machine.feature.IRecipeLogicMachine;
import com.gregtechceu.gtceu.api.machine.feature.IMachineLife;
import net.minecraft.world.item.ItemStack;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.registries.ForgeRegistries;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.UUID;

final class GtMachineSettings {
    private GtMachineSettings() {}

    static JsonObject apply(ServerLevel level, BlockPos pos, JsonObject args, ServerLevel sourceLevel, BlockPos sourcePos) {
        MetaMachine machine = MetaMachine.getMachine(level, pos);
        if (machine == null) throw new BridgeError("not_gt_machine", "Expected a GT machine");
        String block = ForgeRegistries.BLOCKS.getKey(level.getBlockState(pos).getBlock()).toString();
        boolean mode = args.has("recipeType") || args.has("modeIndex");
        boolean network = args.has("frequency") || sourcePos != null;
        boolean bind = args.has("bindHost") && MinecraftAutomationBridge.booleanField(args, "bindHost");
        if (bind && (mode || network)) throw new IllegalArgumentException("Bind separately from other settings");
        if (mode && network || args.has("recipeType") && args.has("modeIndex")) {
            throw new IllegalArgumentException("Choose one of recipeType, modeIndex or network settings");
        }
        if ((bind || mode || network || args.has("expectedBlock")) &&
                !block.equals(MinecraftAutomationBridge.stringField(args, "expectedBlock"))) {
            throw new BridgeError("block_mismatch", "Expected block does not match " + block);
        }
        JsonObject result = new JsonObject();
        result.addProperty("block", block);
        result.add("position", MinecraftAutomationBridge.positionJson(pos));
        result.addProperty("changed", false);
        if (machine instanceof IRecipeLogicMachine logic) {
            recipes(machine, logic, args, result);
        } else if (mode) {
            throw new BridgeError("unsupported_mode", "Machine has no recipe selector");
        }
        try {
            Frequency endpoint = Frequency.find(machine);
            if (endpoint != null) {
                endpoint.configure(args, result, level, sourceLevel, sourcePos);
            } else if (network) {
                throw new BridgeError("unsupported_frequency", "Machine has no frequency control");
            }
        } catch (ReflectiveOperationException e) {
            throw new BridgeError("frequency_api_error", "Cannot access frequency controls: " + e);
        }
        JsonObject owner = ownership(level, machine, bind);
        if (owner != null) {
            result.add("hostBinding", owner);
            if (owner.get("changed").getAsBoolean()) result.addProperty("changed", true);
        } else if (bind) {
            throw new BridgeError("unsupported_owner", "Machine has no supported host binding");
        }
        return result;
    }

    private static Class<?> bindableType() {
        try {
            return Class.forName("com.hepdd.gtmthings.api.capability.IBindable");
        } catch (ClassNotFoundException absent) {
            return null;
        }
    }

    private static final Class<?> BINDABLE = bindableType();

    // The adaptive master UUID is a network key (including a public zero key), not an owner.
    static JsonObject ownership(ServerLevel level, MetaMachine machine, boolean bind) {
        if (BINDABLE == null || !BINDABLE.isInstance(machine) || !(machine instanceof IMachineLife life)
                || machine.getClass().getName().endsWith(".AdaptiveNetEnergyTerminal")) return null;
        try {
            Method read = BINDABLE.getMethod("getUUID");
            UUID owner = (UUID) read.invoke(machine);
            var host = HostInventoryOperations.host(level.getServer());
            UUID player = host.getUUID();
            UUID team = (UUID) Class.forName("com.hepdd.gtmthings.utils.TeamUtil")
                    .getMethod("getTeamUUID", UUID.class).invoke(null, player);
            boolean changed = bind && owner == null;
            if (changed) {
                // Adaptive placement may read the player's offhand data stick. Set only its owner.
                AdaptiveLink link = AdaptiveLink.find(machine);
                if (link != null) link.initializeOwner(level);
                else life.onMachinePlaced(host, ItemStack.EMPTY);
                machine.markDirty();
                owner = (UUID) read.invoke(machine);
            }
            boolean matches = owner != null && (player.equals(owner) || owner.equals(team));
            if (bind && !matches) {
                throw new BridgeError(owner == null ? "binding_failed" : "owner_conflict",
                        "Could not verify host binding. Existing owners are never replaced");
            }
            JsonObject result = new JsonObject();
            result.addProperty("assigned", owner != null);
            result.addProperty("matchesHost", matches);
            result.addProperty("changed", changed);
            return result;
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new BridgeError("binding_api_error", "Cannot access GT host binding: " + e);
        }
    }

    private static void recipes(MetaMachine machine, IRecipeLogicMachine logic, JsonObject args, JsonObject result) {
        var types = logic.getRecipeTypes();
        JsonArray ids = new JsonArray();
        for (var type : types) ids.add(type.registryName.toString());
        result.add("recipeTypes", ids);
        int before = logic.getActiveRecipeType();
        int selected = before;
        if (args.has("recipeType")) {
            String id = MinecraftAutomationBridge.stringField(args, "recipeType");
            selected = -1;
            for (int i = 0; i < types.length; i++) {
                if (types[i].registryName.toString().equals(id)) {
                    selected = i;
                    break;
                }
            }
        } else if (args.has("modeIndex")) {
            selected = MinecraftAutomationBridge.coordinate(args, "modeIndex");
        }
        if (args.has("recipeType") || args.has("modeIndex")) {
            if (selected < 0 || selected >= types.length) {
                throw new BridgeError("unsupported_mode", "Available recipe types: " + ids);
            }
        }
        if (selected != before) {
            var work = logic.getRecipeLogic();
            if (logic.isActive() || work.getProgress() > 0 || work.getMaxProgress() > 0) {
                throw new BridgeError("machine_busy", "Wait for the current recipe to finish");
            }
            logic.setActiveRecipeType(selected);
            work.markLastRecipeDirty();
            machine.markDirty();
            if (logic.getActiveRecipeType() != selected || logic.getRecipeType() != types[selected]) {
                logic.setActiveRecipeType(before);
                throw new BridgeError("mode_rejected", "Machine rejected recipe mode");
            }
            result.addProperty("previousModeIndex", before);
            result.addProperty("changed", true);
        }
        result.addProperty("modeIndex", logic.getActiveRecipeType());
        if (selected >= 0 && selected < types.length) result.add("recipeType", ids.get(selected));
    }

    // Optional mod API. Resolve capabilities on the machine, never by block ID.
    private record Frequency(MetaMachine machine, Method read, Method write, Method network) {
        static Frequency find(MetaMachine machine) {
            if (machine == null) return null;
            Class<?> type = machine.getClass();
            try {
                Method read = type.getMethod("getFrequency");
                Method write = type.getMethod("setFrequency", long.class);
                if (read.getReturnType() != long.class) return null;
                Method network = null;
                try {
                    network = type.getMethod("getNet_uuid");
                } catch (NoSuchMethodException ignored) {
                    // Standalone frequency controls and master terminals have no slave binding.
                }
                return new Frequency(machine, read, write, network);
            } catch (NoSuchMethodException absent) {
                return null;
            }
        }

        long value() throws ReflectiveOperationException {
            return (long) read.invoke(machine);
        }

        UUID binding() throws ReflectiveOperationException {
            return (UUID) (network != null ? network : machine.getClass().getMethod("getUUID")).invoke(machine);
        }

        void configure(JsonObject args, JsonObject result, ServerLevel level, ServerLevel sourceLevel, BlockPos sourcePos)
                throws ReflectiveOperationException {
            long before = value();
            long target = before;
            UUID oldKey = network == null ? null : binding();
            UUID key = oldKey;
            Method bind = null;
            if (sourcePos != null) {
                Frequency source = find(MetaMachine.getMachine(sourceLevel, sourcePos));
                if (network == null || source == null) {
                    throw new BridgeError("unsupported_binding", "Expected a network receiver and a frequency source");
                }
                key = source.binding();
                if (key == null || source.value() == 0) {
                    throw new BridgeError("unbound_source", "Source has no network binding");
                }
                bind = machine.getClass().getMethod("setNetUUID", UUID.class);
                target = source.value();
            }
            if (args.has("frequency")) {
                try {
                    target = Long.parseLong(args.getAsJsonPrimitive("frequency").getAsString());
                } catch (RuntimeException invalid) {
                    throw new IllegalArgumentException("Expected a signed 64-bit integer frequency");
                }
            }
            boolean rebind = bind != null && !key.equals(oldKey);
            boolean writing = sourcePos != null || args.has("frequency");
            AdaptiveLink link = network == null ? null : AdaptiveLink.find(machine);
            boolean initialized = writing && target != 0 && link != null && link.initializeOwner(level);
            if (rebind || target != before || initialized || writing && link != null && target != 0 && !link.connected()) {
                try {
                    change(link, bind, rebind, key, target);
                    if (value() != target || network != null && !java.util.Objects.equals(key, binding())) {
                        throw new BridgeError("frequency_rejected", "Machine rejected network settings");
                    }
                } catch (ReflectiveOperationException | RuntimeException failure) {
                    change(link, bind, rebind, oldKey, before);
                    throw failure;
                } finally {
                    machine.markDirty();
                }
                result.addProperty("previousFrequency", Long.toString(before));
                result.addProperty("changed", true);
            }
            result.addProperty("frequency", Long.toString(value()));
            if (network != null) {
                UUID actual = binding();
                // The zero UUID is a valid public network. Frequency zero is disconnected.
                result.addProperty("bound", actual != null && value() != 0);
                if (actual != null) result.addProperty("networkId", actual.toString());
                if (link != null) {
                    result.addProperty("connected", link.connected());
                    result.addProperty("ownerAssigned", link.owner() != null);
                }
            }
        }

        private void change(AdaptiveLink link, Method bind, boolean rebind, UUID key, long target)
                throws ReflectiveOperationException {
            if (link != null) link.disconnect(value(), binding());
            if (rebind) {
                if (link != null) write.invoke(machine, 0L);
                bind.invoke(machine, key);
            }
            write.invoke(machine, target);
        }
    }

    // Shared adaptive receiver protocol. The mod tries its cached master before
    // looking up a new key, so a live master would overwrite the requested frequency.
    private record AdaptiveLink(MetaMachine machine, Object slave) {
        static Field field(Object object, String name) throws NoSuchFieldException {
            for (Class<?> c = object.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    Field field = c.getDeclaredField(name);
                    field.setAccessible(true);
                    return field;
                } catch (NoSuchFieldException ignored) {
                    // Check inherited capabilities.
                }
            }
            throw new NoSuchFieldException(name);
        }

        static AdaptiveLink find(MetaMachine machine) throws ReflectiveOperationException {
            try {
                Object slave = field(machine, "adaptiveSlave").get(machine);
                return slave == null ? null : new AdaptiveLink(machine, slave);
            } catch (NoSuchFieldException absent) {
                return null;
            }
        }

        boolean connected() throws ReflectiveOperationException {
            return field(machine, "isConnect").getBoolean(machine);
        }

        UUID owner() throws ReflectiveOperationException {
            return (UUID) machine.getClass().getMethod("getUUID").invoke(machine);
        }

        boolean initializeOwner(ServerLevel level) throws ReflectiveOperationException {
            // ME placement has no placing entity. Only initialize unowned wireless containers.
            if (owner() != null) return false;
            var profile = level.getServer().getSingleplayerProfile();
            if (profile == null) throw new BridgeError("no_owner", "Missing singleplayer host");
            Object container = field(machine, "energyContainer").get(machine);
            Method setOwner = container.getClass().getMethod("setOwner_uuid", UUID.class);
            UUID team = (UUID) Class.forName("com.hepdd.gtmthings.utils.TeamUtil")
                    .getMethod("getTeamUUID", UUID.class).invoke(null, profile.getId());
            if (team == null) throw new BridgeError("no_owner", "Missing wireless team");
            machine.getClass().getMethod("setUUID", UUID.class).invoke(machine, team);
            setOwner.invoke(container, team);
            return true;
        }

        void disconnect(long frequency, UUID key) throws ReflectiveOperationException {
            if (connected()) {
                Class.forName(slave.getClass().getPackageName() + ".ActiveAdaptiveNetStatistics")
                        .getMethod("decrement", String.class, long.class, UUID.class, String.class,
                                net.minecraft.core.Vec3i.class)
                        .invoke(null, field(slave, "type").get(slave), frequency, key,
                                field(machine, "special").get(machine), machine.getPos());
            }
            field(slave, "master").set(slave, null);
            field(slave, "shutdown").setBoolean(slave, true);
            // Force a fresh lookup even when retrying the same frequency.
            field(slave, "uuid").set(slave, null);
        }
    }
}
