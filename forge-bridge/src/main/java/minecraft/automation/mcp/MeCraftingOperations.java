package minecraft.automation.mcp;

import appeng.api.crafting.IPatternDetails;
import appeng.api.crafting.PatternDetailsHelper;
import appeng.api.inventories.InternalInventory;
import appeng.api.networking.GridHelper;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.CraftingJobStatus;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingLink;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.networking.crafting.UnsuitableCpus;
import appeng.api.networking.security.IActionHost;
import appeng.api.parts.IPart;
import appeng.api.parts.IPartHost;
import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.crafting.CraftingLink;
import appeng.crafting.CraftingLinkNexus;
import appeng.helpers.patternprovider.PatternContainer;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

final class MeCraftingOperations {
    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 500;

    private final Map<UUID, Order> orders = new HashMap<>();
    private final Map<UUID, Future<ICraftingPlan>> calculations = new LinkedHashMap<>();

    static JsonObject patternProviderContents(ServerLevel level, BlockPos position, Direction side) {
        PatternContainer container = singleContainerAt(level, position, side);
        InternalInventory patterns = container.getTerminalPatternInventory();
        IGrid grid = container.getGrid();
        ICraftingProvider craftingProvider = grid == null ? null : craftingProvider(container, grid);
        Set<AEItemKey> registeredDefinitions = MeNetworkOperations.registeredDefinitions(craftingProvider);

        JsonObject result = new JsonObject();
        result.addProperty("dimension", level.dimension().location().toString());
        result.add("position", MinecraftAutomationBridge.positionJson(position));
        result.addProperty("block", ForgeRegistries.BLOCKS.getKey(level.getBlockState(position).getBlock()).toString());
        if (side != null) {
            result.addProperty("side", side.getName());
        }
        result.addProperty("online", craftingProvider != null);
        result.addProperty("size", patterns.size());

        JsonArray occupied = new JsonArray();
        JsonArray slots = new JsonArray();
        for (int slot = 0; slot < patterns.size(); slot++) {
            ItemStack stack = patterns.getStackInSlot(slot);
            JsonObject row = new JsonObject();
            row.addProperty("slot", slot);
            row.addProperty("count", stack.getCount());
            if (!stack.isEmpty()) {
                row.addProperty("item", ForgeRegistries.ITEMS.getKey(stack.getItem()).toString());
                row.addProperty("stackToken", ItemHandlerOperations.stackToken(stack));
                IPatternDetails details = PatternDetailsHelper.decodePattern(stack, level);
                row.addProperty("registered",
                        MeNetworkOperations.isPatternRegistered(container, slot, registeredDefinitions, details, level));
                if (details != null) {
                    row.add("pattern", patternSummary(details));
                }
                occupied.add(row);
            }
            slots.add(row);
        }
        result.add("patterns", occupied);
        result.add("slots", slots);
        return result;
    }

    static JsonObject patternSummary(ServerLevel level, ItemStack stack) {
        if (!PatternDetailsHelper.isEncodedPattern(stack)) {
            return null;
        }
        IPatternDetails details = PatternDetailsHelper.decodePattern(stack, level);
        return details == null ? null : patternSummary(details);
    }

    static JsonObject patternSummary(IPatternDetails details) {
        return MeNetworkOperations.describePattern(details);
    }

    private static LinkedHashSet<PatternContainer> patternContainersAt(ServerLevel level, BlockPos position,
                                                                       Direction side) {
        var candidates = new LinkedHashSet<PatternContainer>();
        var entity = level.getBlockEntity(position);
        if (entity instanceof PatternContainer container) {
            candidates.add(container);
        }
        if (ModList.get().isLoaded("gtceu")
                && MetaMachine.getMachine(level, position) instanceof PatternContainer container) {
            candidates.add(container);
        }
        var nodeHost = GridHelper.getNodeHost(level, position);
        for (Direction face : side == null ? Direction.values() : new Direction[] {side}) {
            if (entity instanceof IPartHost parts && parts.getPart(face) instanceof PatternContainer container) {
                candidates.add(container);
            }
            var node = nodeHost == null ? null : nodeHost.getGridNode(face);
            if (node != null && node.getOwner() instanceof PatternContainer container) {
                candidates.add(container);
            }
        }
        return candidates;
    }

    static PatternContainer singleContainerAt(ServerLevel level, BlockPos position, Direction side) {
        var candidates = patternContainersAt(level, position, side);
        if (candidates.isEmpty()) {
            throw new BridgeError("provider_unavailable", "No AE2 pattern container found at this location");
        }
        if (candidates.size() > 1) {
            throw new BridgeError("ambiguous_provider", "Several pattern containers are available here; specify the side");
        }
        return candidates.iterator().next();
    }

    static ICraftingProvider craftingProvider(PatternContainer container, IGrid grid) {
        IGridNode node = container instanceof IActionHost host ? host.getActionableNode()
                : container instanceof IPart part ? part.getGridNode() : null;
        if (node != null && node.getGrid() == grid && node.isActive()) {
            ICraftingProvider provider = node.getService(ICraftingProvider.class);
            if (provider != null) {
                return provider;
            }
        }
        for (IGridNode candidate : grid.getNodes()) {
            if (candidate.getOwner() == container && candidate.isActive()) {
                ICraftingProvider provider = candidate.getService(ICraftingProvider.class);
                if (provider != null) {
                    return provider;
                }
            }
        }
        return null;
    }

    static JsonObject craftables(MeOperations.Endpoint endpoint, ResourceLocation item, ResourceLocation fluid,
                                 String query, int offset, int limit) {
        if (item != null && fluid != null) {
            throw new IllegalArgumentException("Specify at most one of 'item' or 'fluid'");
        }
        IGrid grid = endpoint.grid();
        var service = grid.getCraftingService();
        var inventory = grid.getStorageService().getInventory().getAvailableStacks();
        String needle = query == null || query.isBlank() ? null : query.trim().toLowerCase(Locale.ROOT);

        List<AEKey> matched = new ArrayList<>();
        for (AEKey key : service.getCraftables(k -> {
            if (item != null) {
                return k instanceof AEItemKey && k.getId().equals(item);
            }
            if (fluid != null) {
                return k instanceof AEFluidKey && k.getId().equals(fluid);
            }
            return true;
        })) {
            if (needle != null && !MeOperations.matchesQuery(key, needle)) {
                continue;
            }
            matched.add(key);
        }
        matched.sort(Comparator.comparing((AEKey k) -> k.getType().getId().toString())
                .thenComparing(k -> k.getId().toString())
                .thenComparing(MeOperations::meToken));

        int safeOffset = Math.max(0, offset);
        int safeLimit = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        int end = Math.min(matched.size(), safeOffset + safeLimit);
        JsonArray variants = new JsonArray();
        for (int i = safeOffset; i < end; i++) {
            AEKey key = matched.get(i);
            JsonObject variant = MeNetworkOperations.describeStack(new GenericStack(key, inventory.get(key)));
            variant.addProperty("patterns", service.getCraftingFor(key).size());
            long requesting = service.getRequestedAmount(key);
            if (requesting > 0) {
                variant.addProperty("requesting", requesting);
            }
            variants.add(variant);
        }

        JsonObject result = new JsonObject();
        if (item != null) {
            result.addProperty("item", item.toString());
        }
        if (fluid != null) {
            result.addProperty("fluid", fluid.toString());
        }
        result.addProperty("total", matched.size());
        result.addProperty("offset", safeOffset);
        result.addProperty("limit", safeLimit);
        result.addProperty("truncated", end < matched.size());
        result.add("variants", variants);
        return result;
    }

    final CraftPreview previews = new CraftPreview();

    static AEKey resolveOutput(IGrid grid, ResourceLocation item, ResourceLocation fluid, String variant) {
        if ((item == null) == (fluid == null)) {
            throw new IllegalArgumentException("Specify either 'item' or 'fluid'");
        }
        Class<? extends AEKey> type = fluid != null ? AEFluidKey.class : AEItemKey.class;
        ResourceLocation target = fluid != null ? fluid : item;
        var keys = grid.getCraftingService().getCraftables(key -> type.isInstance(key) && key.getId().equals(target)
                && (variant == null || variant.equals(MeOperations.meToken(key))));
        if (keys.size() != 1) {
            throw new BridgeError(keys.isEmpty() ? "not_craftable" : "ambiguous_output",
                    keys.isEmpty() ? "AE2 has no active pattern for " + target : "Select a craftable variant");
        }
        return keys.iterator().next();
    }

    JsonObject order(MeOperations.Endpoint endpoint, UUID id, ResourceLocation item, ResourceLocation fluid,
                     String variant, long amount, String cpuName) {
        ServerLevel level = endpoint.level();
        if (item == null == (fluid == null)) {
            throw new IllegalArgumentException("Specify either 'item' or 'fluid'");
        }
        if (amount < 1) {
            throw new IllegalArgumentException("Specify a positive crafting amount");
        }
        UUID orderId = id != null ? id : UUID.randomUUID();
        var request = new OrderRequest(endpoint, item, fluid, variant, amount, cpuName);
        var existing = orders.get(orderId);
        if (existing != null) {
            if (!existing.request.equals(request)) {
                throw new BridgeError("order_id_in_use", "Order ID already belongs to a different request");
            }
            return existing.status();
        }

        IGrid grid = endpoint.grid();
        var service = grid.getCraftingService();
        AEKey output = resolveOutput(grid, item, fluid, variant);
        var actor = MeOperations.playerAction(level);
        var calculation = service.beginCraftingCalculation(level, () -> actor, output, amount,
                CalculationStrategy.REPORT_MISSING_ITEMS);
        var order = new Order(orderId, request, grid, output);
        orders.put(orderId, order);
        calculations.put(orderId, calculation);
        return order.status();
    }

    JsonObject listCpus(MeOperations.Endpoint endpoint, boolean busyOnly) {
        IGrid grid = endpoint.grid();
        List<ICraftingCPU> cpus = sortedCpus(grid);
        JsonArray list = new JsonArray();
        int busyCount = 0;

        for (int index = 0; index < cpus.size(); index++) {
            ICraftingCPU cpu = cpus.get(index);
            boolean busy = cpu.isBusy();
            if (busy) {
                busyCount++;
            }
            if (busyOnly && !busy) {
                continue;
            }
            list.add(describeCpu(cpu, index));
        }

        JsonArray pending = new JsonArray();
        for (UUID pendingId : calculations.keySet()) {
            Order pendingOrder = orders.get(pendingId);
            if (pendingOrder != null && pendingOrder.grid == grid) {
                pending.add(pendingOrder.status());
            }
        }

        JsonObject result = new JsonObject();
        result.addProperty("totalCpus", cpus.size());
        result.addProperty("busyCpus", busyCount);
        result.addProperty("idleCpus", cpus.size() - busyCount);
        result.add("cpus", list);
        if (!pending.isEmpty()) {
            result.add("pendingCalculations", pending);
        }
        return result;
    }

    JsonObject cancelCpuJob(MeOperations.Endpoint endpoint, UUID ae2JobId, Integer cpuIndex, String cpuName) {
        IGrid grid = endpoint.grid();
        List<ICraftingCPU> cpus = sortedCpus(grid);
        ICraftingCPU target = null;
        int matchedIndex = -1;

        if (ae2JobId != null) {
            for (int i = 0; i < cpus.size(); i++) {
                ICraftingCPU cpu = cpus.get(i);
                UUID currentJobId = cpuJobId(cpu);
                if (ae2JobId.equals(currentJobId)) {
                    target = cpu;
                    matchedIndex = i;
                    break;
                }
            }
            if (target == null) {
                throw new BridgeError("crafting_job_not_found", "No active crafting CPU job matches ae2JobId");
            }
        } else if (cpuIndex != null) {
            if (cpuIndex < 0 || cpuIndex >= cpus.size()) {
                throw new BridgeError("invalid_cpu_index", "Supply a valid cpuIndex from list_me_crafting_cpus");
            }
            target = cpus.get(cpuIndex);
            matchedIndex = cpuIndex;
        } else if (cpuName != null) {
            for (int i = 0; i < cpus.size(); i++) {
                ICraftingCPU cpu = cpus.get(i);
                Component name = cpu.getName();
                if (name != null && name.getString().equalsIgnoreCase(cpuName)) {
                    if (target != null) {
                        throw new BridgeError("ambiguous_cpu", "Multiple crafting CPUs share that name; use cpuIndex or ae2JobId");
                    }
                    target = cpu;
                    matchedIndex = i;
                }
            }
            if (target == null) {
                throw new BridgeError("cpu_not_found", "No crafting CPU matches name: " + cpuName);
            }
        } else {
            throw new IllegalArgumentException("Specify orderId, ae2JobId, cpuIndex, or cpuName");
        }

        if (!target.isBusy()) {
            throw new BridgeError("cpu_not_busy", "The selected crafting CPU has no running job");
        }
        JsonObject before = describeCpu(target, matchedIndex);
        UUID canceledJobId = cpuJobId(target);
        target.cancelJob();
        if (canceledJobId != null) {
            for (Order order : orders.values()) {
                if (order.link != null && canceledJobId.equals(order.link.getCraftingID())) {
                    order.state = "canceled";
                }
            }
        }
        JsonObject result = new JsonObject();
        result.addProperty("canceled", true);
        result.add("cpu", before);
        result.addProperty("busyAfter", target.isBusy());
        return result;
    }

    JsonObject status(UUID id, boolean cancel) {
        Order order = orders.get(id);
        if (order == null) {
            throw new BridgeError("unknown_order", "No such order in the current world session");
        }
        if (cancel) {
            var calculation = calculations.remove(id);
            if (calculation != null) {
                calculation.cancel(true);
                order.state = "canceled";
            } else if (order.cpu != null && order.isLinkActive()
                    && !order.link.isDone() && !order.link.isCanceled()) {
                order.cpu.cancelJob();
                order.state = "canceled";
            }
        }
        return order.status();
    }

    void tick() {
        var pending = calculations.entrySet().iterator();
        while (pending.hasNext()) {
            var entry = pending.next();
            if (!entry.getValue().isDone()) {
                continue;
            }
            pending.remove();
            Order order = orders.get(entry.getKey());
            try {
                order.submit(entry.getValue().get());
            } catch (ExecutionException | RuntimeException failure) {
                order.fail(failure instanceof BridgeError error ? error.code() : "crafting_calculation_failed");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                order.fail("crafting_calculation_interrupted");
            }
        }
    }

    void clear() {
        previews.clear();
        calculations.values().forEach(future -> future.cancel(true));
        calculations.clear();
        orders.clear();
    }

    private JsonObject describeCpu(ICraftingCPU cpu, int index) {
        JsonObject out = new JsonObject();
        out.addProperty("cpuIndex", index);
        Component name = cpu.getName();
        if (name != null && !name.getString().isBlank()) {
            out.addProperty("name", name.getString());
        }
        out.addProperty("storageBytes", cpu.getAvailableStorage());
        out.addProperty("coProcessors", cpu.getCoProcessors());
        out.addProperty("selectionMode", cpu.getSelectionMode().name().toLowerCase(Locale.ROOT));
        out.addProperty("busy", cpu.isBusy());
        if (cpu instanceof CraftingCPUCluster cluster) {
            out.addProperty("online", cluster.isActive() && !cluster.isDestroyed());
            if (cluster.getLevel() != null) {
                out.addProperty("dimension", cluster.getLevel().dimension().location().toString());
            }
            if (cluster.getBoundsMin() != null) {
                out.add("boundsMin", MinecraftAutomationBridge.positionJson(cluster.getBoundsMin()));
            }
            if (cluster.getBoundsMax() != null) {
                out.add("boundsMax", MinecraftAutomationBridge.positionJson(cluster.getBoundsMax()));
            }
        } else {
            out.addProperty("online", true);
        }

        CraftingJobStatus job = cpu.getJobStatus();
        if (job != null) {
            JsonObject jobJson = new JsonObject();
            jobJson.add("target", MeNetworkOperations.describeStack(job.crafting()));
            jobJson.addProperty("processedItems", job.progress());
            jobJson.addProperty("totalWorkItems", job.totalItems());
            jobJson.addProperty("elapsedSeconds", Math.round(job.elapsedTimeNanos() / 1_000_000.0) / 1000.0);
            UUID ae2JobId = cpuJobId(cpu);
            if (ae2JobId != null) {
                jobJson.addProperty("ae2JobId", ae2JobId.toString());
                for (Order order : orders.values()) {
                    if (order.link != null && ae2JobId.equals(order.link.getCraftingID())) {
                        jobJson.addProperty("orderId", order.id.toString());
                        break;
                    }
                }
            }
            out.add("job", jobJson);
        }
        return out;
    }

    private static List<ICraftingCPU> sortedCpus(IGrid grid) {
        List<ICraftingCPU> cpus = new ArrayList<>(grid.getCraftingService().getCpus());
        cpus.sort(Comparator
                .comparing((ICraftingCPU cpu) -> cpu instanceof CraftingCPUCluster c && c.getLevel() != null
                        ? c.getLevel().dimension().location().toString() : "")
                .thenComparingInt(cpu -> cpu instanceof CraftingCPUCluster c && c.getBoundsMin() != null
                        ? c.getBoundsMin().getX() : Integer.MAX_VALUE)
                .thenComparingInt(cpu -> cpu instanceof CraftingCPUCluster c && c.getBoundsMin() != null
                        ? c.getBoundsMin().getY() : Integer.MAX_VALUE)
                .thenComparingInt(cpu -> cpu instanceof CraftingCPUCluster c && c.getBoundsMin() != null
                        ? c.getBoundsMin().getZ() : Integer.MAX_VALUE)
                .thenComparingLong(ICraftingCPU::getAvailableStorage)
                .thenComparingInt(ICraftingCPU::getCoProcessors)
                .thenComparing(cpu -> cpu.getName() == null ? "" : cpu.getName().getString()));
        return cpus;
    }

    JsonObject details(MeOperations.Endpoint endpoint, UUID job, Integer index, String filter,
                       String query, int offset, int limit) {
        var cpus = sortedCpus(endpoint.grid());
        if (index != null && (index < 0 || index >= cpus.size())) {
            throw new BridgeError("invalid_cpu_index", "Use cpuIndex from list_me_crafting_cpus");
        }
        int selected = -1;
        for (int i = 0; i < cpus.size(); i++) {
            ICraftingCPU cpu = cpus.get(i);
            if (index != null && index != i) continue;
            if (job != null && !job.equals(cpuJobId(cpu))) continue;
            if (index == null && !cpu.isBusy()) continue;
            if (selected >= 0) {
                throw new BridgeError("ambiguous_cpu", "Select ae2JobId or cpuIndex from list_me_crafting_cpus");
            }
            selected = i;
        }
        if (selected < 0) {
            throw new BridgeError("crafting_job_not_found", "No matching active job. Refresh list_me_crafting_cpus");
        }
        var cpu = cpus.get(selected);
        var result = describeCpu(cpu, selected);
        CraftingDetails.append(result, cpu, filter, query, offset, limit);
        return result;
    }

    private static UUID cpuJobId(ICraftingCPU cpu) {
        ICraftingLink link = CraftingDetails.lastLink(cpu);
        return link != null && !link.isDone() && !link.isCanceled() ? link.getCraftingID() : null;
    }

    static ItemStack plainItem(ResourceLocation id) {
        var item = ForgeRegistries.ITEMS.getValue(id);
        if (item == null || item == Items.AIR) {
            throw new BridgeError("unknown_item", "Unknown recipe ingredient: " + id);
        }
        return item.getDefaultInstance();
    }

    static JsonObject stack(GenericStack stack) {
        JsonObject result = new JsonObject();
        result.addProperty("keyType", stack.what().getType().getId().toString());
        result.addProperty("item", stack.what().getId().toString());
        result.addProperty("variant", MeOperations.meToken(stack.what()));
        result.addProperty("amount", stack.amount());
        return result;
    }

    private record OrderRequest(MeOperations.Endpoint endpoint, ResourceLocation item, ResourceLocation fluid,
                                String variant, long amount, String cpuName) {}

    private static final class Order {
        final UUID id;
        final OrderRequest request;
        final IGrid grid;
        final AEKey output;
        String state = "calculating";
        String error;
        JsonObject errorDetail;
        JsonArray missing;
        ICraftingCPU cpu;
        ICraftingLink link;
        long before;

        Order(UUID id, OrderRequest request, IGrid grid, AEKey output) {
            this.id = id;
            this.request = request;
            this.grid = grid;
            this.output = output;
        }

        void submit(ICraftingPlan plan) {
            if (plan.simulation()) {
                missing = new JsonArray();
                for (var shortage : plan.missingItems()) {
                    missing.add(MeNetworkOperations.describeStack(new GenericStack(shortage.getKey(), shortage.getLongValue())));
                }
                fail("missing_ingredients");
                return;
            }
            if (request.endpoint.grid() != grid) {
                fail("me_network_changed");
                return;
            }
            var actor = MeOperations.playerAction(request.endpoint.level());
            var service = grid.getCraftingService();
            ICraftingCPU targetCpu = null;
            if (request.cpuName != null) {
                for (ICraftingCPU candidate : service.getCpus()) {
                    Component name = candidate.getName();
                    if (name != null && name.getString().equalsIgnoreCase(request.cpuName)) {
                        if (targetCpu != null) {
                            fail("ambiguous_cpu");
                            return;
                        }
                        targetCpu = candidate;
                    }
                }
                if (targetCpu == null) {
                    fail("cpu_not_found");
                    return;
                }
            }
            before = MeOperations.count(grid.getStorageService().getInventory(), output);
            // Standalone submissions can succeed with no requester link. The server
            // thread runs submitJob synchronously, including creation of GTL's virtual CPU.
            Set<UUID> existingJobs = new HashSet<>();
            for (ICraftingCPU candidate : service.getCpus()) {
                UUID job = cpuJobId(candidate);
                if (job != null) existingJobs.add(job);
            }
            var submitted = service.submitJob(plan, null, targetCpu, true, actor);
            if (!submitted.successful()) {
                if (submitted.errorDetail() instanceof UnsuitableCpus unsuitable) {
                    JsonObject detail = new JsonObject();
                    detail.addProperty("offline", unsuitable.offline());
                    detail.addProperty("busy", unsuitable.busy());
                    detail.addProperty("tooSmall", unsuitable.tooSmall());
                    detail.addProperty("excluded", unsuitable.excluded());
                    errorDetail = detail;
                }
                fail(submitted.errorCode() == null
                        ? "crafting_submit_failed"
                        : submitted.errorCode().name().toLowerCase(Locale.ROOT));
                return;
            }
            link = submitted.link();
            for (ICraftingCPU candidate : service.getCpus()) {
                ICraftingLink current = CraftingDetails.lastLink(candidate);
                if (current == null || current.isCanceled() || current.isDone()) continue;
                if (submitted.link() != null) {
                    if (!current.getCraftingID().equals(submitted.link().getCraftingID())) continue;
                } else {
                    if (existingJobs.contains(current.getCraftingID())) continue;
                    var job = candidate.getJobStatus();
                    if (job == null || !output.equals(job.crafting().what())) continue;
                    if (cpu != null) {
                        // Never attach cancellation to an ambiguous job.
                        cpu = null;
                        link = null;
                        break;
                    }
                }
                cpu = candidate;
                link = current;
                if (submitted.link() != null) break;
            }
            if (link == null) {
                state = "untracked";
                return;
            }
            // AE2's standalone markDone only publishes completion through its nexus.
            if (link instanceof CraftingLink standalone && standalone.isStandalone()) {
                standalone.setNexus(new CraftingLinkNexus(standalone.getCraftingID()));
            }
            state = "running";
        }

        boolean isLinkActive() {
            return link != null && cpu != null && !link.isDone() && !link.isCanceled()
                    && link.getCraftingID().equals(cpuJobId(cpu));
        }

        void fail(String code) {
            state = "failed";
            error = code;
        }

        JsonObject status() {
            JsonObject result = MeNetworkOperations.describeStack(new GenericStack(output, request.amount));
            result.addProperty("orderId", id.toString());
            boolean activeLink = isLinkActive();
            result.addProperty("state", link == null ? state : link.isCanceled() ? "canceled"
                    : link.isDone() ? "completed" : activeLink ? "running" : "interrupted");
            if (error != null) {
                result.addProperty("error", error);
            }
            if (errorDetail != null) {
                result.add("errorDetail", errorDetail);
            }
            if (missing != null) {
                result.add("missing", missing);
            }
            if (cpu != null && cpu.getName() != null && !cpu.getName().getString().isBlank()) {
                result.addProperty("cpuName", cpu.getName().getString());
            }
            if (link != null) {
                result.addProperty("ae2JobId", link.getCraftingID().toString());
                result.addProperty("storedBefore", before);
                if (request.endpoint.level().hasChunkAt(request.endpoint.position())) {
                    try {
                        if (request.endpoint.grid() == grid) {
                            result.addProperty("storedNow", MeOperations.count(grid.getStorageService().getInventory(), output));
                        }
                    } catch (BridgeError ignored) {
                        // The job link remains readable while the ME network is offline.
                    }
                }
                var progress = activeLink && cpu != null ? cpu.getJobStatus() : null;
                if (progress != null) {
                    result.addProperty("processedItems", progress.progress());
                    result.addProperty("totalWorkItems", progress.totalItems());
                }
            }
            return result;
        }
    }
}
