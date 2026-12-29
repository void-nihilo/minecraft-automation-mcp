package minecraft.automation.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class WirelessEnergy {
    private static final String STATS = "org.gtlcore.gtlcore.integration.gtmt.monitor.WirelessEnergyMachineStats";

    static JsonObject query(MinecraftServer server, int limit) {
        if (limit < 0 || limit > 100) throw new BridgeError("invalid_limit", "limit must be 0 to 100");
        UUID player = HostInventoryOperations.host(server).getUUID();
        try {
            UUID account = (UUID) Class.forName("com.hepdd.gtmthings.utils.TeamUtil")
                    .getMethod("getTeamUUID", UUID.class).invoke(null, player);
            // getUserEU repairs negative balances. This query must never write to the grid.
            Map<?, ?> balances = (Map<?, ?>) Class.forName("com.hepdd.gtmthings.api.misc.GlobalVariableStorage")
                    .getField("GlobalEnergy").get(null);
            BigInteger stored = (BigInteger) balances.get(account);
            List<?> rows = (List<?>) Class.forName(STATS)
                    .getMethod("rows", MinecraftServer.class, UUID.class, int.class).invoke(null, server, account, 0);
            return summarize(stored == null ? BigInteger.ZERO : stored, rows, limit);
        } catch (ReflectiveOperationException | LinkageError | ClassCastException e) {
            throw new BridgeError("wireless_energy_api_error", "GTL wireless energy API: " +
                    (e.getCause() == null ? e : e.getCause()));
        }
    }

    private static String rate(BigInteger eu, long ticks) {
        return new BigDecimal(eu).divide(BigDecimal.valueOf(ticks), 8, RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString();
    }

    // Published rows are already sorted by absolute net EU per device in one common window.
    private static JsonObject summarize(BigInteger balance, List<?> rows, int limit) throws ReflectiveOperationException {
        Class<?> row = Class.forName(STATS + "$Row");
        var energy = row.getMethod("energy");
        var duration = row.getMethod("ticks");
        var name = row.getMethod("name");
        var dimension = row.getMethod("dimension");
        var position = row.getMethod("pos");
        JsonArray sources = new JsonArray(), sinks = new JsonArray();
        BigInteger generated = BigInteger.ZERO, consumed = BigInteger.ZERO;
        int producers = 0, consumers = 0;
        long ticks = 0;
        for (Object entry : rows) {
            BigInteger eu = (BigInteger) energy.invoke(entry);
            long window = (long) duration.invoke(entry);
            if (window <= 0 || (ticks != 0 && window != ticks))
                throw new BridgeError("invalid_energy_window", "Inconsistent GTL energy sample");
            ticks = window;
            if (eu.signum() == 0) continue;
            JsonArray devices;
            if (eu.signum() > 0) {
                generated = generated.add(eu);
                producers++;
                devices = sources;
            } else {
                consumed = consumed.subtract(eu);
                consumers++;
                devices = sinks;
            }
            if (devices.size() >= limit) continue;
            BlockPos pos = (BlockPos) position.invoke(entry);
            JsonObject item = new JsonObject();
            item.addProperty("name", ((Component) name.invoke(entry)).getString());
            item.addProperty("dimension", (String) dimension.invoke(entry));
            item.addProperty("x", pos.getX());
            item.addProperty("y", pos.getY());
            item.addProperty("z", pos.getZ());
            item.addProperty("euPerTick", rate(eu.abs(), ticks));
            devices.add(item);
        }
        JsonObject result = new JsonObject();
        result.addProperty("storedEU", balance.toString());
        result.addProperty("sampleTicks", ticks);
        result.addProperty("generationEUPerTick", rate(generated, Math.max(1, ticks)));
        result.addProperty("consumptionEUPerTick", rate(consumed, Math.max(1, ticks)));
        result.addProperty("netEUPerTick", rate(generated.subtract(consumed), Math.max(1, ticks)));
        result.addProperty("producerCount", producers);
        result.addProperty("consumerCount", consumers);
        result.add("producers", sources);
        result.add("consumers", sinks);
        return result;
    }
}
