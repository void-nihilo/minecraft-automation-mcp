package minecraft.automation.mcp;

import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingLink;
import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Same per-key counters as AE2's crafting status menu. GTLCore is optional. */
final class CraftingDetails {
    private static final String GTL = "org.gtlcore.gtlcore.integration.ae2.crafting.";
    private static final Set<String> FILTERS = Set.of("all", "stored", "crafting", "pending", "withReasons");

    private static Object logic(ICraftingCPU cpu) throws ReflectiveOperationException {
        if (cpu instanceof CraftingCPUCluster cluster) {
            return cluster.isDestroyed() ? null : cluster.craftingLogic;
        }
        if (cpu.getClass().getName().equals(GTL + "transfinite.TransfiniteCraftingCPU")) {
            return cpu.getClass().getMethod("getCraftingLogic").invoke(cpu);
        }
        return null;
    }

    static ICraftingLink lastLink(ICraftingCPU cpu) {
        if (cpu instanceof CraftingCPUCluster cluster) {
            return cluster.isDestroyed() ? null : cluster.craftingLogic.getLastLink();
        }
        try {
            Object logic = logic(cpu);
            return logic == null ? null : (ICraftingLink) logic.getClass().getMethod("getLastLink").invoke(logic);
        } catch (ReflectiveOperationException ignored) {
            // An incompatible extension should not prevent listing other CPUs.
            return null;
        }
    }

    private record Entry(AEKey key, long stored, long crafting, long pending, int mask) {
        boolean matches(String filter) {
            return switch (filter) {
                case "stored" -> stored > 0;
                case "crafting" -> crafting > 0;
                case "pending" -> pending > 0;
                case "withReasons" -> mask != 0;
                default -> true;
            };
        }

        Number amount(long value) {
            if (key instanceof AEFluidKey) return BigDecimal.valueOf(value, 3);
            return value;
        }

        JsonObject describe(Method decode) throws ReflectiveOperationException {
            JsonObject row = MeNetworkOperations.describeStack(new GenericStack(key, 1));
            row.remove("amount");
            row.addProperty("name", key.getDisplayName().getString());
            row.addProperty("unit", key instanceof AEFluidKey ? "B" : "items");
            row.addProperty("stored", amount(stored));
            row.addProperty("crafting", amount(crafting));
            row.addProperty("pending", amount(pending));
            if (decode != null) {
                JsonArray reasons = new JsonArray();
                if (mask != 0) {
                    for (Object reason : (List<?>) decode.invoke(null, mask)) {
                        reasons.add(((Enum<?>) reason).name());
                    }
                }
                row.add("dispatchReasons", reasons);
            }
            return row;
        }
    }

    static void append(JsonObject result, ICraftingCPU cpu, String filter, String query, int offset, int limit) {
        if (filter == null) filter = "all";
        if (!FILTERS.contains(filter) || offset < 0 || limit < 1 || limit > 500) {
            throw new BridgeError("invalid_argument", "Invalid filter, offset or limit");
        }
        var entries = new ArrayList<Entry>();
        int total = 0;
        String needle = query == null ? null : query.toLowerCase(Locale.ROOT);
        try {
            Method decode = null;
            if (cpu.isBusy()) {
                Object logic = logic(cpu);
                if (logic == null) throw new BridgeError("unsupported_cpu", "This CPU does not expose crafting details");
                Class<?> type = logic.getClass();
                KeyCounter keys = new KeyCounter();
                type.getMethod("getAllItems", KeyCounter.class).invoke(logic, keys);
                Method stored = type.getMethod("getStored", AEKey.class);
                Method waiting = type.getMethod("getWaitingFor", AEKey.class);
                Method pending = type.getMethod("getPendingOutputs", AEKey.class);
                Method reasons = null;
                try {
                    reasons = type.getMethod("gtlcore$getDispatchReasonMask", AEKey.class);
                    decode = Class.forName(GTL + "CraftingDispatchReason").getMethod("decode", int.class);
                } catch (ClassNotFoundException | NoSuchMethodException ignored) {
                    reasons = null;
                }
                for (AEKey key : keys.keySet()) {
                    long have = (long) stored.invoke(logic, key);
                    long active = (long) waiting.invoke(logic, key);
                    long planned = (long) pending.invoke(logic, key);
                    if (have == 0 && active == 0 && planned == 0) continue;
                    total++;
                    if (needle != null && !MeOperations.matchesQuery(key, needle)) continue;
                    int mask = reasons == null ? 0 : (int) reasons.invoke(logic, key);
                    Entry row = new Entry(key, have, active, planned, mask);
                    if (row.matches(filter)) entries.add(row);
                }
            }
            entries.sort(Comparator.comparing((Entry e) -> e.key.getId().toString())
                    .thenComparing(e -> MeOperations.meToken(e.key)));
            JsonArray page = new JsonArray();
            int start = Math.min(offset, entries.size());
            int end = Math.min(start + limit, entries.size());
            for (Entry entry : entries.subList(start, end)) page.add(entry.describe(decode));
            result.addProperty("dispatchReasonsSupported", decode != null);
            result.addProperty("totalEntries", total);
            result.addProperty("matchedEntries", entries.size());
            result.addProperty("offset", offset);
            result.addProperty("limit", limit);
            result.addProperty("truncated", end < entries.size());
            result.add("entries", page);
        } catch (ReflectiveOperationException e) {
            throw new BridgeError("crafting_details_unavailable", "Cannot read CPU details: " + e);
        }
    }
}
