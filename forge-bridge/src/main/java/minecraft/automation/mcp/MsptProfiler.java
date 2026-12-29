package minecraft.automation.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;

public final class MsptProfiler {
    private static volatile Thread samplingThread;
    private static MsptProfiler session;
    private final long[] ticks;
    private int count;
    private final Map<Location, Cost> costs = new HashMap<>();
    private record Location(String dimension, BlockPos pos, String block) {}
    private static final class Cost {
        long total, peak, calls;
    }

    private MsptProfiler(int duration) {
        ticks = new long[duration];
    }

    static void reset() {
        samplingThread = null;
        session = null;
    }

    static void beginTick() {
        if (session != null && session.count < session.ticks.length)
            samplingThread = Thread.currentThread();
    }

    static void endTick(MinecraftServer server) {
        if (samplingThread == null) return;
        samplingThread = null;
        session.ticks[session.count++] = server.tickTimes[Math.floorMod(server.getTickCount(), server.tickTimes.length)];
    }

    public static boolean sampling() {
        return samplingThread == Thread.currentThread();
    }

    public static void record(BlockEntity entity, long nanos) {
        if (!(entity.getLevel() instanceof ServerLevel level)) return;
        var key = new Location(level.dimension().location().toString(), entity.getBlockPos().immutable(),
                BuiltInRegistries.BLOCK.getKey(entity.getBlockState().getBlock()).toString());
        Cost cost = session.costs.computeIfAbsent(key, ignored -> new Cost());
        cost.calls++;
        cost.total += nanos;
        cost.peak = Math.max(cost.peak, nanos);
    }

    static JsonObject stats(long[] times) {
        long[] sorted = Arrays.stream(times).filter(n -> n > 0).sorted().toArray();
        JsonObject result = new JsonObject();
        int n = sorted.length;
        result.addProperty("ticks", n);
        if (n > 0) {
            result.addProperty("meanMs", Arrays.stream(sorted).average().orElseThrow() / 1e6);
            result.addProperty("p50Ms", sorted[(n-1)/2] / 1e6);
            result.addProperty("p95Ms", sorted[(95*n-1)/100] / 1e6);
            result.addProperty("maxMs", sorted[n-1] / 1e6);
            result.addProperty("over50ms", Arrays.stream(sorted).filter(v -> v > 50000000L).count());
        }
        return result;
    }

    static JsonObject query(MinecraftServer server, JsonObject request) {
        String action = request.has("action") ? request.get("action").getAsString() : "status";
        int limit = number(request, "limit", 10, 1, 100);
        int duration = number(request, "ticks", 100, 20, 1200);
        JsonObject out = new JsonObject();
        switch (action) {
            case "start" -> {
                boolean busy = session != null && session.count < session.ticks.length;
                if (!busy) session = new MsptProfiler(duration);
                out.addProperty("started", !busy);
            }
            case "clear" -> reset();
            case "status" -> {}
            default -> throw new IllegalArgumentException();
        }
        out.add("recent", stats(server.tickTimes));
        JsonObject dimensions = new JsonObject();
        for (ServerLevel level : server.getAllLevels()) {
            long[] times = server.getTickTime(level.dimension());
            if (times != null) dimensions.add(level.dimension().location().toString(), stats(times));
        }
        out.add("dimensions", dimensions);
        if (session == null) out.addProperty("state", "idle");
        else session.report(out, limit);
        return out;
    }

    private static int number(JsonObject request, String field, int fallback, int min, int max) {
        if (!request.has(field)) return fallback;
        double value = request.get(field).getAsDouble();
        if (value < min || value > max || value != (int)value) throw new IllegalArgumentException();
        return (int)value;
    }

    private void report(JsonObject out, int limit) {
        out.addProperty("targetTicks", ticks.length);
        out.addProperty("sampledTicks", count);
        out.addProperty("state", count < ticks.length ? "sampling" : "complete");
        if (count < ticks.length) return;
        out.add("sample", stats(ticks));
        out.addProperty("blockEntityCount", costs.size());
        JsonArray top = new JsonArray();
        costs.entrySet().stream().sorted((a,b) -> Long.compare(b.getValue().total, a.getValue().total))
                .limit(limit).forEach(entry -> {
                    Location loc = entry.getKey();
                    Cost cost = entry.getValue();
                    JsonObject row = new JsonObject();
                    row.addProperty("dimension", loc.dimension);
                    row.addProperty("block", loc.block);
                    row.addProperty("x", loc.pos.getX());
                    row.addProperty("y", loc.pos.getY());
                    row.addProperty("z", loc.pos.getZ());
                    row.addProperty("calls", cost.calls);
                    row.addProperty("mspt", cost.total / 1e6 / count);
                    row.addProperty("maxCallMs", cost.peak / 1e6);
                    top.add(row);
                });
        out.add("topBlockEntities", top);
    }
}
