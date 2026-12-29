package minecraft.automation.mcp;

import appeng.api.networking.IGrid;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.menu.me.crafting.CraftingPlanSummary;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.resources.ResourceLocation;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.Future;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;

// Preview futures never enter the order queue. All cache access runs on the server thread.
final class CraftPreview {
    private final Map<UUID, Snapshot> cache = new LinkedHashMap<>();

    private static final class Snapshot {
        final IGrid grid;
        final IActionSource actor;
        final Future<ICraftingPlan> calculation;
        CraftingPlanSummary summary;
        Future<?> ring;

        Snapshot(IGrid grid, IActionSource actor, Future<ICraftingPlan> calculation) {
            this.grid = grid;
            this.actor = actor;
            this.calculation = calculation;
        }
    }

    JsonObject start(MeOperations.Endpoint endpoint, ResourceLocation item, ResourceLocation fluid,
                     String variant, long amount) {
        var grid = endpoint.grid();
        var output = MeCraftingOperations.resolveOutput(grid, item, fluid, variant);
        var actor = MeOperations.playerAction(endpoint.level());
        long units = fluid == null ? amount : Math.multiplyExact(amount, 1000L);
        var future = grid.getCraftingService().beginCraftingCalculation(endpoint.level(), () -> actor,
                output, units, CalculationStrategy.REPORT_MISSING_ITEMS);
        if (cache.size() >= 3) cache.remove(cache.keySet().iterator().next()).calculation.cancel(true);
        UUID id = UUID.randomUUID();
        cache.put(id, new Snapshot(grid, actor, future));
        return pending(id);
    }

    void clear() {
        cache.values().forEach(s -> s.calculation.cancel(true));
        cache.clear();
    }

    private static JsonObject pending(UUID id) {
        var result = new JsonObject();
        result.addProperty("previewId", id.toString());
        result.addProperty("state", "calculating");
        return result;
    }

    JsonObject read(UUID id, String view, String query, int offset, int limit) {
        var s = cache.get(id);
        if (s == null) throw new BridgeError("unknown_preview", "Preview expired or unknown");
        var result = pending(id);
        if (!s.calculation.isDone()) return result;
        try {
            var plan = s.calculation.get();
            boolean graph = plan.getClass().getSimpleName().equals("AeGraphPlan");
            result.addProperty("bytes", graph ? call(plan, "exactBytes").toString() : Long.toString(plan.bytes()));
            result.addProperty("ringAvailable", graph);
            result.addProperty("insufficient", plan.simulation());
            result.add("target", stack(plan.finalOutput()));
            var rows = new JsonArray();
            result.add("entries", rows);
            String needle = query == null ? "" : query.toLowerCase(Locale.ROOT);
            if ("ring".equals(view)) {
                if (!graph) throw new BridgeError("no_ring", "No GTL graph for this calculation");
                if (s.ring == null) s.ring = (Future<?>) call(plan, "displayAsync");
                if (!s.ring.isDone()) return result;
                Object ring = s.ring.get();
                Object page = ring.getClass().getMethod("page", int.class).invoke(ring, offset);
                int total = (int) call(page, "total");
                result.addProperty("total", total);
                result.addProperty("graphRows", (int) call(page, "graphRows"));
                int next = offset;
                for (Object row : (List<?>) call(page, "rows")) {
                    var entry = ringRow(row, next++);
                    if (needle.isEmpty() || entry.toString().toLowerCase(Locale.ROOT).contains(needle)) rows.add(entry);
                    if (rows.size() >= limit) break;
                }
                if (next < total && next > offset) result.addProperty("nextOffset", next);
            } else {
                if (s.summary == null) s.summary = CraftingPlanSummary.fromJob(s.grid, s.actor, plan);
                int matched = 0;
                for (var entry : s.summary.getEntries()) {
                    if ("missing".equals(view) && entry.getMissingAmount() <= 0) continue;
                    var key = entry.getWhat();
                    if (!needle.isEmpty() && !MeOperations.matchesQuery(key, needle)) continue;
                    if (matched++ < offset || rows.size() >= limit) continue;
                    var row = identity(key);
                    row.addProperty("stored", units(key, entry.getStoredAmount()));
                    row.addProperty("missing", units(key, entry.getMissingAmount()));
                    row.addProperty("craft", units(key, entry.getCraftAmount()));
                    try {
                        row.addProperty("rounds", (long) call(entry, "gtlcore$getCraftTimes"));
                    } catch (NoSuchMethodException absent) {
                        // Plain AE2 has no GTL round counter.
                    }
                    rows.add(row);
                }
                result.addProperty("total", matched);
                if (offset + rows.size() < matched) result.addProperty("nextOffset", offset + rows.size());
            }
            result.addProperty("state", "ready");
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new BridgeError("preview_interrupted", "Preview interrupted");
        } catch (ReflectiveOperationException | java.util.concurrent.ExecutionException failure) {
            throw new BridgeError("preview_failed", Objects.toString(failure.getCause(), failure.toString()));
        }
    }

    // GTLCore is optional. Use its own ring pages and preserve native row indices.
    private static Object call(Object source, String name) throws ReflectiveOperationException {
        return source.getClass().getMethod(name).invoke(source);
    }

    private static JsonObject ringRow(Object row, int index) throws ReflectiveOperationException {
        var out = new JsonObject();
        out.addProperty("index", index);
        out.addProperty("parent", (int) call(row, "parent"));
        out.addProperty("kind", call(row, "kind").toString());
        out.addProperty("id", (String) call(row, "id"));
        var icon = (GenericStack) call(row, "icon");
        if (icon != null) out.add("icon", stack(icon));
        for (String field : List.of("count", "seed", "missing")) {
            var value = (Number) call(row, field);
            if (value != null) out.addProperty(field, value.toString());
        }
        for (String field : List.of("inputs", "outputs")) {
            var stacks = new JsonArray();
            for (Object value : (List<?>) call(row, field)) stacks.add(stack((GenericStack) value));
            out.add(field, stacks);
        }
        return out;
    }

    private static JsonObject identity(AEKey key) {
        var out = MeNetworkOperations.describeStack(new GenericStack(key, 1));
        out.remove("amount");
        out.remove("item");
        out.remove("keyType");
        out.addProperty("name", key.getDisplayName().getString());
        return out;
    }

    private static Number units(AEKey key, long amount) {
        if (key instanceof AEFluidKey) return BigDecimal.valueOf(amount, 3);
        return amount;
    }

    private static JsonObject stack(GenericStack stack) {
        var out = identity(stack.what());
        out.addProperty("amount", units(stack.what(), stack.amount()));
        return out;
    }
}
