package minecraft.automation.mcp;

import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.*;
import static minecraft.automation.mcp.MinecraftAutomationBridge.*;

/** Automatic recipe buffers publish generated patterns rather than editable AE slots. */
final class RecipeBufferSettings {
    private static final String FILTER = "org.gtlcore.gtlcore.integration.ae2.handler.MERecipePatternFilter$";
    private final MetaMachine machine;
    private final Class<?> type;

    private RecipeBufferSettings(MetaMachine machine) throws NoSuchMethodException {
        this.machine = machine;
        type = machine.getClass();
        type.getMethod("getRecipeStatistics");
    }

    static JsonObject run(ServerLevel level, BlockPos pos, JsonObject args) {
        var machine = MetaMachine.getMachine(level, pos);
        String id = ForgeRegistries.BLOCKS.getKey(level.getBlockState(pos).getBlock()).toString();
        boolean edit = args.has("rule") || args.has("input") || args.has("primaryOutput")
                || args.has("blacklisted") || args.has("whitelisted");
        if ((edit || args.has("expectedBlock")) && !id.equals(stringField(args, "expectedBlock"))) {
            throw new BridgeError("block_mismatch", "Found " + id);
        }
        if (machine == null) throw new BridgeError("not_recipe_buffer", id);
        try {
            var buffer = new RecipeBufferSettings(machine);
            JsonObject out = buffer.execute(args, edit);
            out.addProperty("block", id);
            return out;
        } catch (ReflectiveOperationException e) {
            throw new BridgeError("recipe_buffer_api", "Expected automatic recipe buffer: " + e);
        }
    }

    private static Object read(Object o, String name) throws ReflectiveOperationException {
        return o.getClass().getMethod(name).invoke(o);
    }

    private Object byId(String method, String id) throws ReflectiveOperationException {
        return type.getMethod(method, String.class).invoke(machine, id);
    }

    private static AEKey choice(List<AEKey> options, int index) {
        if (index == -1) return null;
        if (index < 0 || index >= options.size()) throw new IllegalArgumentException("Invalid alternative index");
        return options.get(index);
    }

    private void rule(JsonObject args) throws ReflectiveOperationException {
        Class<?> target = Class.forName(FILTER + "Target");
        Object key = target.getField(stringField(args, "target")).get(null);
        String expression = stringField(args, "expression").trim();
        String list = stringField(args, "list").equals("whitelist") ? "Whitelist" : "Filter";
        if (stringField(args, "action").equals("add")) {
            type.getMethod("add" + list + "Rule", target, String.class).invoke(machine, key, expression);
        } else {
            Class<?> rule = Class.forName(FILTER + "Rule");
            Object value = rule.getConstructor(target, String.class).newInstance(key, expression);
            type.getMethod("remove" + list + "Rule", rule).invoke(machine, value);
        }
    }

    private JsonObject execute(JsonObject args, boolean edit) throws ReflectiveOperationException {
        String id = optionalStringField(args, "recipe");
        if (edit && id == null && !args.has("rule")) throw new IllegalArgumentException("Specify recipe");
        if (args.has("rule") && (id != null || args.has("input") || args.has("primaryOutput")
                || args.has("blacklisted") || args.has("whitelisted"))) throw new IllegalArgumentException("Edit rules separately");
        JsonObject out = new JsonObject();
        if (args.has("rule")) rule(args.getAsJsonObject("rule"));
        if (id != null) {
            Object recipe = byId("getRecipePattern", id);
            if (recipe == null) throw new BridgeError("unknown_recipe", id);
            details(args, out, id, recipe);
        } else {
            int offset = args.has("offset") ? coordinate(args, "offset") : 0;
            int limit = args.has("limit") ? coordinate(args, "limit") : 40;
            String query = Objects.toString(optionalStringField(args, "query"), "").toLowerCase(Locale.ROOT);
            var field = type.getDeclaredField("recipePatterns");
            field.setAccessible(true);
            JsonArray rows = new JsonArray();
            int matches = 0;
            for (Object recipe : (List<?>) field.get(machine)) {
                String key = (String) read(recipe, "id");
                if (!key.toLowerCase(Locale.ROOT).contains(query) || matches++ < offset || rows.size() >= limit) continue;
                JsonObject row = new JsonObject();
                row.addProperty("recipe", key);
                row.addProperty("status", (int) byId("getRecipeStatus", key));
                rows.add(row);
            }
            out.add("recipes", rows);
            out.addProperty("matched", matches);
        }
        if (edit) machine.markDirty();
        for (String list : List.of("Filter", "Whitelist")) {
            JsonArray rules = new JsonArray();
            for (Object rule : (List<?>) read(machine, "get" + list + "Rules")) {
                JsonObject row = new JsonObject();
                row.addProperty("target", ((Enum<?>) read(rule, "target")).name());
                row.addProperty("expression", (String) read(rule, "expression"));
                rules.add(row);
            }
            out.add(list.equals("Filter") ? "blacklistRules" : "whitelistRules", rules);
        }
        out.addProperty("whitelistActive", (boolean) read(machine, "isWhitelistActive"));
        return out;
    }

    @SuppressWarnings("unchecked")
    private void details(JsonObject args, JsonObject out, String id, Object recipe) throws ReflectiveOperationException {
        var outputs = ((IPatternDetails) read(recipe, "pattern")).getOutputs();
        List<AEKey> keys = Arrays.stream(outputs).map(GenericStack::what).toList();
        AEKey primary = args.has("primaryOutput") ? choice(keys, coordinate(args, "primaryOutput")) : null;
        if (args.has("input")) {
            JsonObject input = args.getAsJsonObject("input");
            String slot = stringField(input, "slot");
            Object entry = type.getMethod("getInputSlot", recipe.getClass(), String.class).invoke(machine, recipe, slot);
            if (entry == null) throw new IllegalArgumentException("Unknown input slot");
            AEKey value = choice((List<AEKey>) read(entry, "alternatives"), coordinate(input, "index"));
            type.getMethod("setInputChoice", String.class, String.class, AEKey.class).invoke(machine, id, slot, value);
        }
        if (args.has("primaryOutput")) type.getMethod("setPrimaryOutput", String.class, AEKey.class).invoke(machine, id, primary);
        for (String flag : List.of("Blacklisted", "Whitelisted")) {
            String name = flag.toLowerCase(Locale.ROOT);
            if (args.has(name)) type.getMethod("setRecipe" + flag, String.class, boolean.class)
                    .invoke(machine, id, booleanField(args, name));
            out.addProperty(name, ((Collection<?>) read(machine, "get" + flag + "Recipes")).contains(id));
        }
        out.addProperty("recipe", id);
        out.addProperty("status", (int) byId("getRecipeStatus", id));
        out.addProperty("primaryOutput", keys.indexOf(type.getMethod("getPrimaryOutput", recipe.getClass()).invoke(machine, recipe)));
        JsonArray results = new JsonArray();
        for (GenericStack stack : outputs) results.add(MeNetworkOperations.describeStack(stack));
        out.add("outputs", results);
        JsonArray slots = new JsonArray();
        for (Object slot : (List<?>) read(recipe, "inputSlots")) {
            JsonObject row = new JsonObject();
            row.addProperty("slot", (String) read(slot, "id"));
            List<AEKey> options = (List<AEKey>) read(slot, "alternatives");
            row.addProperty("selected", options.indexOf(type.getMethod("getInputChoice", recipe.getClass(), slot.getClass())
                    .invoke(machine, recipe, slot)));
            JsonArray alternatives = new JsonArray();
            long amount = (long) read(slot, "amount");
            for (AEKey key : options) alternatives.add(MeNetworkOperations.describeStack(new GenericStack(key, amount)));
            row.add("alternatives", alternatives);
            slots.add(row);
        }
        out.add("inputs", slots);
    }
}
