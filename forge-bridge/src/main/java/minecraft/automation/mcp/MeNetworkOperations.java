package minecraft.automation.mcp;

import appeng.api.crafting.IPatternDetails;
import appeng.api.crafting.PatternDetailsHelper;
import appeng.api.implementations.blockentities.PatternContainerGroup;
import appeng.api.inventories.InternalInventory;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.parts.IPart;
import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.blockentity.crafting.IMolecularAssemblerSupportedPattern;
import appeng.crafting.pattern.AECraftingPattern;
import appeng.crafting.pattern.AEProcessingPattern;
import appeng.crafting.pattern.AESmithingTablePattern;
import appeng.crafting.pattern.AEStonecuttingPattern;
import appeng.helpers.patternprovider.PatternContainer;
import appeng.parts.AEBasePart;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Nameable;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.SmithingRecipe;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class MeNetworkOperations {
    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 500;

    private MeNetworkOperations() {}

    static JsonObject listDevices(MeOperations.Endpoint endpoint, String query,
                                  boolean onlyPatternContainers, boolean onlineOnly,
                                  int offset, int limit) {
        IGrid grid = endpoint.grid();
        NetworkScan scan = scanNetwork(grid);
        String needle = normalizeQuery(query);

        List<DeviceRecord> matched = new ArrayList<>();
        for (DeviceRecord device : scan.devices()) {
            if (onlyPatternContainers && device.patternContainer == null && device.craftingProvider == null) {
                continue;
            }
            if (onlineOnly && !device.online) {
                continue;
            }
            if (needle != null && !device.matchesQuery(needle)) {
                continue;
            }
            matched.add(device);
        }

        int safeOffset = Math.max(0, offset);
        int safeLimit = clampLimit(limit);
        int end = Math.min(matched.size(), safeOffset + safeLimit);
        JsonArray devicesJson = new JsonArray();
        for (int i = safeOffset; i < end; i++) {
            devicesJson.add(matched.get(i).toJson());
        }

        JsonObject result = new JsonObject();
        result.addProperty("totalNodes", scan.totalNodes());
        result.addProperty("totalDevices", scan.devices().size());
        result.addProperty("matchedDevices", matched.size());
        result.addProperty("offset", safeOffset);
        result.addProperty("limit", safeLimit);
        result.addProperty("truncated", end < matched.size());
        result.add("devices", devicesJson);
        return result;
    }

    static JsonObject listPatterns(MeOperations.Endpoint endpoint, String query,
                                   String outputQuery, String inputQuery, String providerQuery,
                                   Boolean includeEmptyProviders, int offset, int limit) {
        IGrid grid = endpoint.grid();
        NetworkScan scan = scanNetwork(grid);
        String anyNeedle = normalizeQuery(query);
        String outNeedle = normalizeQuery(outputQuery);
        String inNeedle = normalizeQuery(inputQuery);
        String provNeedle = normalizeQuery(providerQuery);
        boolean hasPatternFilter = anyNeedle != null || outNeedle != null || inNeedle != null;
        boolean showEmpty = includeEmptyProviders != null ? includeEmptyProviders : !hasPatternFilter;

        int totalProviders = 0;
        int totalPatterns = 0;
        JsonArray providersJson = new JsonArray();
        List<JsonObject> matchedPatterns = new ArrayList<>();

        for (DeviceRecord device : scan.devices()) {
            if (device.patternContainer == null) {
                continue;
            }
            totalProviders++;
            if (provNeedle != null && !device.matchesQuery(provNeedle)) {
                continue;
            }
            InternalInventory inv = device.patternContainer.getTerminalPatternInventory();
            ServerLevel slotLevel = device.level != null ? device.level : endpoint.level();
            ICraftingProvider craftingProvider = device.craftingProvider != null
                    ? device.craftingProvider
                    : MeCraftingOperations.craftingProvider(device.patternContainer, grid);
            Set<AEItemKey> registeredDefinitions = registeredDefinitions(craftingProvider);

            List<JsonObject> providerMatches = new ArrayList<>();
            int usedSlots = 0;
            for (int slot = 0; slot < inv.size(); slot++) {
                ItemStack stack = inv.getStackInSlot(slot);
                if (stack.isEmpty()) {
                    continue;
                }
                usedSlots++;
                totalPatterns++;
                IPatternDetails details = PatternDetailsHelper.decodePattern(stack, slotLevel);
                if (!matchesPatternFilters(device, stack, details, anyNeedle, outNeedle, inNeedle)) {
                    continue;
                }
                JsonObject entry = new JsonObject();
                entry.add("provider", device.compactLocationJson());
                entry.addProperty("slot", slot);
                entry.addProperty("count", stack.getCount());
                ResourceLocation patternItemId = ForgeRegistries.ITEMS.getKey(stack.getItem());
                if (patternItemId != null) {
                    entry.addProperty("patternItem", patternItemId.toString());
                }
                entry.addProperty("stackToken", ItemHandlerOperations.stackToken(stack));
                entry.addProperty("registered",
                        isPatternRegistered(device.patternContainer, slot, registeredDefinitions, details, slotLevel));
                if (details != null) {
                    entry.add("pattern", describePattern(details));
                }
                providerMatches.add(entry);
            }

            if (providerMatches.isEmpty() && !showEmpty) {
                continue;
            }
            int providerIndex = providersJson.size();
            JsonObject providerSummary = device.providerSummaryJson(inv.size(), usedSlots, providerMatches.size());
            providerSummary.addProperty("providerIndex", providerIndex);
            providersJson.add(providerSummary);
            for (JsonObject entry : providerMatches) {
                entry.addProperty("providerIndex", providerIndex);
                matchedPatterns.add(entry);
            }
        }

        int safeOffset = Math.max(0, offset);
        int safeLimit = clampLimit(limit);
        int end = Math.min(matchedPatterns.size(), safeOffset + safeLimit);
        JsonArray patternsPage = new JsonArray();
        for (int i = safeOffset; i < end; i++) {
            patternsPage.add(matchedPatterns.get(i));
        }

        JsonObject result = new JsonObject();
        result.addProperty("totalProviders", totalProviders);
        result.addProperty("matchedProviders", providersJson.size());
        result.addProperty("totalPatterns", totalPatterns);
        result.addProperty("matchedPatterns", matchedPatterns.size());
        result.addProperty("offset", safeOffset);
        result.addProperty("limit", safeLimit);
        result.addProperty("truncated", end < matchedPatterns.size());
        result.add("providers", providersJson);
        result.add("patterns", patternsPage);
        return result;
    }

    static JsonObject editProviderPatterns(MinecraftServer server, JsonObject request) {
        JsonObject defaultProvider = request.has("provider") && request.get("provider").isJsonObject()
                ? request.getAsJsonObject("provider")
                : null;
        boolean stopOnError = request.has("stopOnError") && request.get("stopOnError").getAsBoolean();
        if (!request.has("operations") || !request.get("operations").isJsonArray()) {
            throw new IllegalArgumentException("Supply an operations array");
        }
        JsonArray operations = request.getAsJsonArray("operations");
        if (operations.isEmpty()) {
            throw new IllegalArgumentException("Supply at least one operation");
        }

        JsonArray results = new JsonArray();
        int succeeded = 0;
        int failed = 0;
        boolean stoppedEarly = false;

        for (int i = 0; i < operations.size(); i++) {
            JsonElement elem = operations.get(i);
            if (!elem.isJsonObject()) {
                throw new IllegalArgumentException("Each operation must be an object");
            }
            JsonObject op = elem.getAsJsonObject();
            String action = MinecraftAutomationBridge.stringField(op, "action");
            JsonObject providerObj = op.has("provider") && op.get("provider").isJsonObject()
                    ? op.getAsJsonObject("provider")
                    : defaultProvider;
            Integer requestedSlot = op.has("slot") ? MinecraftAutomationBridge.coordinate(op, "slot") : null;

            try {
                if (providerObj == null) {
                    throw new BridgeError("missing_provider", "Specify a provider on the request or on each operation");
                }
                JsonObject opResult = executePatternEdit(server, action, providerObj, requestedSlot, op);
                opResult.addProperty("index", i);
                opResult.addProperty("ok", true);
                results.add(opResult);
                succeeded++;
            } catch (BridgeError | IllegalArgumentException failure) {
                JsonObject opResult = new JsonObject();
                opResult.addProperty("index", i);
                opResult.addProperty("ok", false);
                opResult.addProperty("action", action);
                if (providerObj != null) {
                    opResult.add("provider", providerEcho(providerObj));
                }
                if (requestedSlot != null) {
                    opResult.addProperty("slot", requestedSlot);
                }
                JsonObject err = new JsonObject();
                err.addProperty("code", failure instanceof BridgeError be ? be.code() : "invalid_request");
                err.addProperty("message", failure.getMessage());
                opResult.add("error", err);
                results.add(opResult);
                failed++;
                if (stopOnError) {
                    stoppedEarly = i + 1 < operations.size();
                    break;
                }
            }
        }

        JsonObject response = new JsonObject();
        response.addProperty("total", operations.size());
        response.addProperty("succeeded", succeeded);
        response.addProperty("failed", failed);
        response.addProperty("stoppedEarly", stoppedEarly);
        response.add("results", results);
        return response;
    }

    private static JsonObject executePatternEdit(MinecraftServer server, String action,
                                                 JsonObject providerObj, Integer requestedSlot,
                                                 JsonObject op) {
        ResourceLocation dimension = MinecraftAutomationBridge.resourceId(providerObj, "dimension");
        BlockPos position = parsePosition(providerObj);
        Direction side = providerObj.has("side") ? parseSide(providerObj, "side") : null;
        ServerLevel level = MinecraftAutomationBridge.loadedLevel(server, dimension, position);

        PatternContainer container = MeCraftingOperations.singleContainerAt(level, position, side);
        InternalInventory patterns = container.getTerminalPatternInventory();
        IGrid grid = container.getGrid();
        ICraftingProvider craftingProvider = grid == null ? null : MeCraftingOperations.craftingProvider(container, grid);

        String expectedStackToken = op.has("expectedStackToken")
                ? MinecraftAutomationBridge.stringField(op, "expectedStackToken")
                : null;

        return switch (action) {
            case "add" -> applyAdd(level, dimension, position, side, container, patterns, grid, craftingProvider,
                    requestedSlot, op);
            case "replace" -> applyReplace(level, dimension, position, side, container, patterns, grid, craftingProvider,
                    requestedSlot, expectedStackToken, op);
            case "delete" -> applyDelete(level, dimension, position, side, container, patterns, craftingProvider,
                    requestedSlot, expectedStackToken);
            default -> throw new IllegalArgumentException("Unsupported action: " + action);
        };
    }

    private static JsonObject applyAdd(ServerLevel level, ResourceLocation dimension, BlockPos position, Direction side,
                                       PatternContainer container, InternalInventory patterns, IGrid grid,
                                       ICraftingProvider craftingProvider, Integer requestedSlot, JsonObject op) {
        if (!op.has("pattern") || !op.get("pattern").isJsonObject()) {
            throw new IllegalArgumentException("Action 'add' requires a pattern object");
        }
        ItemStack encoded = encodePatternSpec(level, grid, op.getAsJsonObject("pattern"));
        IPatternDetails details = PatternDetailsHelper.decodePattern(encoded, level);
        if (details == null) {
            throw new BridgeError("invalid_pattern", "AE2 could not decode the encoded pattern");
        }

        int targetSlot = resolveAddSlot(patterns, encoded, requestedSlot);
        ItemStack remainder = patterns.insertItem(targetSlot, encoded.copy(), false);
        ItemStack installed = patterns.getStackInSlot(targetSlot);
        boolean registered = craftingProvider != null && isRegistered(container, targetSlot, craftingProvider, details, level);
        if (!remainder.isEmpty() || !ItemStack.matches(installed, encoded)
                || (craftingProvider != null && !registered)) {
            rollbackSlot(patterns, targetSlot, ItemStack.EMPTY);
            throw new BridgeError("pattern_install_refused", "Pattern container did not accept or register the pattern");
        }

        JsonObject result = new JsonObject();
        result.addProperty("action", "add");
        result.add("provider", providerJson(dimension, position, side, level, container));
        result.addProperty("slot", targetSlot);
        result.addProperty("stackToken", ItemHandlerOperations.stackToken(installed));
        result.addProperty("online", craftingProvider != null);
        result.addProperty("registered", registered);
        result.add("pattern", describePattern(details));
        return result;
    }

    private static JsonObject applyReplace(ServerLevel level, ResourceLocation dimension, BlockPos position, Direction side,
                                           PatternContainer container, InternalInventory patterns, IGrid grid,
                                           ICraftingProvider craftingProvider, Integer requestedSlot,
                                           String expectedStackToken, JsonObject op) {
        if (requestedSlot == null) {
            throw new BridgeError("invalid_slot", "Action 'replace' requires a slot number");
        }
        if (requestedSlot < 0 || requestedSlot >= patterns.size()) {
            throw new BridgeError("invalid_slot", "Supply a valid pattern container slot");
        }
        if (!op.has("pattern") || !op.get("pattern").isJsonObject()) {
            throw new IllegalArgumentException("Action 'replace' requires a pattern object");
        }

        ItemStack oldStack = patterns.getStackInSlot(requestedSlot).copy();
        if (oldStack.isEmpty()) {
            throw new BridgeError("slot_empty", "Target slot is empty; use action 'add' instead");
        }
        if (expectedStackToken != null && !ItemHandlerOperations.stackToken(oldStack).equals(expectedStackToken)) {
            throw new BridgeError("source_changed", "Pattern slot no longer matches expectedStackToken");
        }

        ItemStack encoded = encodePatternSpec(level, grid, op.getAsJsonObject("pattern"));
        IPatternDetails details = PatternDetailsHelper.decodePattern(encoded, level);
        if (details == null) {
            throw new BridgeError("invalid_pattern", "AE2 could not decode the encoded pattern");
        }
        if (!patterns.isItemValid(requestedSlot, encoded)) {
            throw new BridgeError("pattern_install_refused", "Pattern container does not accept this pattern type");
        }

        ItemStack simExtract = patterns.extractItem(requestedSlot, oldStack.getCount(), true);
        if (!ItemStack.matches(simExtract, oldStack)) {
            throw new BridgeError("extract_refused", "Pattern container refused extraction of the existing pattern");
        }

        ItemStack extracted = patterns.extractItem(requestedSlot, oldStack.getCount(), false);
        if (!ItemStack.matches(extracted, oldStack) || !patterns.getStackInSlot(requestedSlot).isEmpty()) {
            rollbackSlot(patterns, requestedSlot, oldStack);
            throw new BridgeError("extract_refused", "Pattern container did not clear the slot before replacement");
        }

        ItemStack remainder = patterns.insertItem(requestedSlot, encoded.copy(), false);
        ItemStack installed = patterns.getStackInSlot(requestedSlot);
        boolean registered = craftingProvider != null && isRegistered(container, requestedSlot, craftingProvider, details, level);
        if (!remainder.isEmpty() || !ItemStack.matches(installed, encoded)
                || (craftingProvider != null && !registered)) {
            rollbackSlot(patterns, requestedSlot, oldStack);
            throw new BridgeError("pattern_install_refused", "Pattern container did not accept or register the replacement pattern");
        }

        JsonObject result = new JsonObject();
        result.addProperty("action", "replace");
        result.add("provider", providerJson(dimension, position, side, level, container));
        result.addProperty("slot", requestedSlot);
        result.addProperty("stackToken", ItemHandlerOperations.stackToken(installed));
        result.addProperty("online", craftingProvider != null);
        result.addProperty("registered", registered);
        JsonObject previous = MeCraftingOperations.patternSummary(level, oldStack);
        if (previous != null) {
            result.add("previousPattern", previous);
        }
        result.add("pattern", describePattern(details));
        return result;
    }

    private static JsonObject applyDelete(ServerLevel level, ResourceLocation dimension, BlockPos position, Direction side,
                                          PatternContainer container, InternalInventory patterns,
                                          ICraftingProvider craftingProvider,
                                          Integer requestedSlot, String expectedStackToken) {
        if (requestedSlot == null) {
            throw new BridgeError("invalid_slot", "Action 'delete' requires a slot number");
        }
        if (requestedSlot < 0 || requestedSlot >= patterns.size()) {
            throw new BridgeError("invalid_slot", "Supply a valid pattern container slot");
        }
        ItemStack oldStack = patterns.getStackInSlot(requestedSlot).copy();
        if (oldStack.isEmpty()) {
            throw new BridgeError("slot_empty", "Target slot is already empty");
        }
        if (expectedStackToken != null && !ItemHandlerOperations.stackToken(oldStack).equals(expectedStackToken)) {
            throw new BridgeError("source_changed", "Pattern slot no longer matches expectedStackToken");
        }

        ItemStack simExtract = patterns.extractItem(requestedSlot, oldStack.getCount(), true);
        if (!ItemStack.matches(simExtract, oldStack)) {
            throw new BridgeError("extract_refused", "Pattern container refused pattern removal");
        }
        ItemStack extracted = patterns.extractItem(requestedSlot, oldStack.getCount(), false);
        if (!ItemStack.matches(extracted, oldStack) || !patterns.getStackInSlot(requestedSlot).isEmpty()) {
            rollbackSlot(patterns, requestedSlot, oldStack);
            throw new BridgeError("extract_refused", "Pattern container did not clear the removed slot");
        }

        JsonObject result = new JsonObject();
        result.addProperty("action", "delete");
        result.add("provider", providerJson(dimension, position, side, level, container));
        result.addProperty("slot", requestedSlot);
        result.addProperty("online", craftingProvider != null);
        ResourceLocation removedItemId = ForgeRegistries.ITEMS.getKey(oldStack.getItem());
        if (removedItemId != null) {
            result.addProperty("removedItem", removedItemId.toString());
        }
        JsonObject previous = MeCraftingOperations.patternSummary(level, oldStack);
        if (previous != null) {
            result.add("previousPattern", previous);
        }
        return result;
    }

    private static void rollbackSlot(InternalInventory patterns, int slot, ItemStack restore) {
        ItemStack current = patterns.getStackInSlot(slot);
        if (!current.isEmpty()) {
            patterns.extractItem(slot, current.getCount(), false);
        }
        if (!patterns.getStackInSlot(slot).isEmpty()) {
            patterns.setItemDirect(slot, ItemStack.EMPTY);
        }
        if (!restore.isEmpty()) {
            if (!patterns.insertItem(slot, restore.copy(), false).isEmpty()
                    || !ItemStack.matches(patterns.getStackInSlot(slot), restore)) {
                patterns.setItemDirect(slot, restore.copy());
            }
        }
    }

    private static int resolveAddSlot(InternalInventory patterns, ItemStack encoded, Integer requestedSlot) {
        if (requestedSlot != null) {
            if (requestedSlot < 0 || requestedSlot >= patterns.size()) {
                throw new BridgeError("invalid_slot", "Supply a valid pattern container slot");
            }
            if (!patterns.getStackInSlot(requestedSlot).isEmpty()
                    || !patterns.insertItem(requestedSlot, encoded.copy(), true).isEmpty()) {
                throw new BridgeError("provider_slot_unavailable", "Choose an empty pattern container slot");
            }
            return requestedSlot;
        }
        for (int candidate = 0; candidate < patterns.size(); candidate++) {
            if (patterns.getStackInSlot(candidate).isEmpty()
                    && patterns.insertItem(candidate, encoded.copy(), true).isEmpty()) {
                return candidate;
            }
        }
        throw new BridgeError("provider_full", "No empty slot is available in this pattern container");
    }

    private static ItemStack encodePatternSpec(ServerLevel level, IGrid grid, JsonObject spec) {
        String type = MinecraftAutomationBridge.stringField(spec, "type");
        return switch (type) {
            case "processing" -> encodeProcessingSpec(grid, spec);
            case "crafting" -> encodeCraftingSpec(level, grid, spec);
            case "stonecutting" -> encodeStonecuttingSpec(level, grid, spec);
            case "smithing" -> encodeSmithingSpec(level, grid, spec);
            default -> throw new IllegalArgumentException("Unsupported pattern type: " + type);
        };
    }

    private static ItemStack encodeProcessingSpec(IGrid grid, JsonObject spec) {
        if (!spec.has("inputs") || !spec.get("inputs").isJsonArray()
                || !spec.has("outputs") || !spec.get("outputs").isJsonArray()) {
            throw new IllegalArgumentException("Processing pattern requires inputs and outputs arrays");
        }
        KeyCounter inventory = grid == null ? null : grid.getStorageService().getInventory().getAvailableStacks();
        GenericStack[] inputs = parseProcessingStacks(spec.getAsJsonArray("inputs"), inventory);
        GenericStack[] outputs = parseProcessingStacks(spec.getAsJsonArray("outputs"), inventory);
        try {
            return PatternDetailsHelper.encodeProcessingPattern(inputs, outputs);
        } catch (IllegalArgumentException exception) {
            throw new BridgeError("invalid_pattern", exception.getMessage());
        }
    }

    private static GenericStack[] parseProcessingStacks(JsonArray entries, KeyCounter inventory) {
        if (entries.isEmpty()) {
            throw new IllegalArgumentException("Supply at least one processing stack");
        }
        GenericStack[] stacks = new GenericStack[entries.size()];
        for (int i = 0; i < entries.size(); i++) {
            if (!entries.get(i).isJsonObject()) {
                throw new IllegalArgumentException("Each processing stack entry must be an object");
            }
            JsonObject entry = entries.get(i).getAsJsonObject();
            boolean hasItem = entry.has("item");
            boolean hasFluid = entry.has("fluid");
            if (hasItem == hasFluid) {
                throw new IllegalArgumentException("Specify either 'item' or 'fluid' for each processing stack");
            }
            long amount = parsePositiveLong(entry, "amount");
            boolean hasNbt = entry.has("nbt");
            boolean hasToken = entry.has("meToken");
            if (hasNbt && hasToken) {
                throw new IllegalArgumentException("Specify either 'nbt' or 'meToken', not both");
            }
            AEKey key;
            if (hasItem) {
                ResourceLocation id = MinecraftAutomationBridge.resourceId(entry, "item");
                if (hasToken) {
                    if (inventory == null) {
                        throw new BridgeError("me_offline", "ME network must be online to resolve meToken");
                    }
                    key = MeOperations.resolveMeStack(inventory, AEItemKey.class, id,
                            MinecraftAutomationBridge.stringField(entry, "meToken"));
                } else {
                    Item item = resolveItem(id);
                    CompoundTag tag = hasNbt ? parseNbt(MinecraftAutomationBridge.stringField(entry, "nbt")) : null;
                    key = AEItemKey.of(item, tag);
                }
            } else {
                ResourceLocation id = MinecraftAutomationBridge.resourceId(entry, "fluid");
                if (hasToken) {
                    if (inventory == null) {
                        throw new BridgeError("me_offline", "ME network must be online to resolve meToken");
                    }
                    key = MeOperations.resolveMeStack(inventory, AEFluidKey.class, id,
                            MinecraftAutomationBridge.stringField(entry, "meToken"));
                } else {
                    Fluid fluid = resolveFluid(id);
                    CompoundTag tag = hasNbt ? parseNbt(MinecraftAutomationBridge.stringField(entry, "nbt")) : null;
                    key = AEFluidKey.of(fluid, tag);
                }
            }
            stacks[i] = new GenericStack(key, amount);
        }
        return stacks;
    }

    private static ItemStack encodeCraftingSpec(ServerLevel level, IGrid grid, JsonObject spec) {
        ResourceLocation recipe = MinecraftAutomationBridge.resourceId(spec, "recipe");
        if (!spec.has("grid") || !spec.get("grid").isJsonArray()) {
            throw new IllegalArgumentException("Crafting pattern requires a 9-slot grid array");
        }
        JsonArray requestedGrid = spec.getAsJsonArray("grid");
        if (requestedGrid.size() != 9) {
            throw new IllegalArgumentException("Supply nine recipe slots");
        }
        boolean allowSubstitutions = spec.has("allowSubstitutions") && spec.get("allowSubstitutions").getAsBoolean();
        boolean allowFluidSubstitutions = spec.has("allowFluidSubstitutions")
                && spec.get("allowFluidSubstitutions").getAsBoolean();

        KeyCounter inventory = grid == null ? null : grid.getStorageService().getInventory().getAvailableStacks();
        ItemStack[] inputs = new ItemStack[9];
        for (int i = 0; i < inputs.length; i++) {
            JsonElement entry = requestedGrid.get(i);
            inputs[i] = ItemStack.EMPTY;
            if (!entry.isJsonNull()) {
                if (!entry.isJsonObject()) {
                    throw new IllegalArgumentException("Each recipe slot must be an item object or null");
                }
                JsonObject input = entry.getAsJsonObject();
                ResourceLocation id = MinecraftAutomationBridge.resourceId(input, "item");
                boolean hasNbt = input.has("nbt");
                boolean hasToken = input.has("meToken");
                if (hasNbt && hasToken) {
                    throw new IllegalArgumentException("Specify either 'nbt' or 'meToken', not both");
                }
                if (hasToken) {
                    if (inventory == null) {
                        throw new BridgeError("me_offline", "ME network must be online to resolve meToken");
                    }
                    inputs[i] = MeOperations.resolveMeStack(inventory, AEItemKey.class, id,
                            MinecraftAutomationBridge.stringField(input, "meToken")).toStack();
                } else if (hasNbt) {
                    Item item = resolveItem(id);
                    CompoundTag tag = parseNbt(MinecraftAutomationBridge.stringField(input, "nbt"));
                    inputs[i] = AEItemKey.of(item, tag).toStack();
                } else {
                    inputs[i] = MeCraftingOperations.plainItem(id);
                }
            }
        }
        return MeWorkbenchOperations.encodePattern(level, recipe, inputs, allowSubstitutions, allowFluidSubstitutions);
    }

    private static ItemStack encodeStonecuttingSpec(ServerLevel level, IGrid grid, JsonObject spec) {
        ResourceLocation recipeId = MinecraftAutomationBridge.resourceId(spec, "recipe");
        StonecutterRecipe recipe = level.getRecipeManager().byKey(recipeId)
                .filter(StonecutterRecipe.class::isInstance).map(StonecutterRecipe.class::cast)
                .orElseThrow(() -> new BridgeError("stonecutting_recipe_not_found",
                        "No registered stonecutting recipe: " + recipeId));
        if (!spec.has("input") || !spec.get("input").isJsonObject()) {
            throw new IllegalArgumentException("Stonecutting pattern requires an input item object");
        }
        KeyCounter inventory = grid == null ? null : grid.getStorageService().getInventory().getAvailableStacks();
        AEItemKey inputKey = resolveItemKeySpec(spec.getAsJsonObject("input"), inventory);
        SimpleContainer container = new SimpleContainer(inputKey.toStack());
        if (!recipe.matches(container, level)) {
            throw new BridgeError("recipe_mismatch", "The input item does not match the stonecutting recipe");
        }
        ItemStack output = recipe.assemble(container, level.registryAccess());
        AEItemKey outputKey = AEItemKey.of(output);
        if (output.isEmpty() || outputKey == null) {
            throw new BridgeError("unsupported_pattern_recipe", "The stonecutting recipe returned no valid output");
        }
        boolean allowSubstitutions = spec.has("allowSubstitutions") && spec.get("allowSubstitutions").getAsBoolean();
        try {
            return PatternDetailsHelper.encodeStonecuttingPattern(recipe, inputKey, outputKey, allowSubstitutions);
        } catch (IllegalArgumentException exception) {
            throw new BridgeError("invalid_pattern", exception.getMessage());
        }
    }

    private static ItemStack encodeSmithingSpec(ServerLevel level, IGrid grid, JsonObject spec) {
        ResourceLocation recipeId = MinecraftAutomationBridge.resourceId(spec, "recipe");
        SmithingRecipe recipe = level.getRecipeManager().byKey(recipeId)
                .filter(SmithingRecipe.class::isInstance).map(SmithingRecipe.class::cast)
                .orElseThrow(() -> new BridgeError("smithing_recipe_not_found",
                        "No registered smithing recipe: " + recipeId));
        if (!spec.has("template") || !spec.get("template").isJsonObject()
                || !spec.has("base") || !spec.get("base").isJsonObject()
                || !spec.has("addition") || !spec.get("addition").isJsonObject()) {
            throw new IllegalArgumentException("Smithing pattern requires template, base, and addition item objects");
        }
        KeyCounter inventory = grid == null ? null : grid.getStorageService().getInventory().getAvailableStacks();
        AEItemKey templateKey = resolveItemKeySpec(spec.getAsJsonObject("template"), inventory);
        AEItemKey baseKey = resolveItemKeySpec(spec.getAsJsonObject("base"), inventory);
        AEItemKey additionKey = resolveItemKeySpec(spec.getAsJsonObject("addition"), inventory);
        SimpleContainer container = new SimpleContainer(templateKey.toStack(), baseKey.toStack(), additionKey.toStack());
        if (!recipe.matches(container, level)) {
            throw new BridgeError("recipe_mismatch", "The selected items do not match the smithing recipe");
        }
        ItemStack output = recipe.assemble(container, level.registryAccess());
        AEItemKey outputKey = AEItemKey.of(output);
        if (output.isEmpty() || outputKey == null) {
            throw new BridgeError("unsupported_pattern_recipe", "The smithing recipe returned no valid output");
        }
        boolean allowSubstitutions = spec.has("allowSubstitutions") && spec.get("allowSubstitutions").getAsBoolean();
        try {
            return PatternDetailsHelper.encodeSmithingTablePattern(
                    recipe, templateKey, baseKey, additionKey, outputKey, allowSubstitutions);
        } catch (IllegalArgumentException exception) {
            throw new BridgeError("invalid_pattern", exception.getMessage());
        }
    }

    private static AEItemKey resolveItemKeySpec(JsonObject entry, KeyCounter inventory) {
        ResourceLocation id = MinecraftAutomationBridge.resourceId(entry, "item");
        boolean hasNbt = entry.has("nbt");
        boolean hasToken = entry.has("meToken");
        if (hasNbt && hasToken) {
            throw new IllegalArgumentException("Specify either 'nbt' or 'meToken', not both");
        }
        if (hasToken) {
            if (inventory == null) {
                throw new BridgeError("me_offline", "ME network must be online to resolve meToken");
            }
            return MeOperations.resolveMeStack(inventory, AEItemKey.class, id,
                    MinecraftAutomationBridge.stringField(entry, "meToken"));
        }
        Item item = resolveItem(id);
        CompoundTag tag = hasNbt ? parseNbt(MinecraftAutomationBridge.stringField(entry, "nbt")) : null;
        return AEItemKey.of(item, tag);
    }

    static JsonObject describePattern(IPatternDetails details) {
        JsonObject summary = new JsonObject();
        summary.addProperty("type", patternType(details));
        summary.add("primaryOutput", describeStack(details.getPrimaryOutput()));
        summary.addProperty("inputCount", details.getInputs().length);
        summary.addProperty("outputCount", details.getOutputs().length);

        JsonArray inputs = new JsonArray();
        if (details instanceof AEProcessingPattern processing) {
            for (GenericStack stack : processing.getSparseInputs()) {
                if (stack != null) {
                    inputs.add(describeStack(stack));
                }
            }
        } else {
            for (IPatternDetails.IInput input : details.getInputs()) {
                GenericStack[] possible = input.getPossibleInputs();
                if (possible.length == 0) {
                    continue;
                }
                long multiplier = input.getMultiplier();
                JsonObject row = describeStack(new GenericStack(possible[0].what(), possible[0].amount() * multiplier));
                if (possible.length > 1) {
                    JsonArray alternatives = new JsonArray();
                    for (int i = 1; i < possible.length && i < 8; i++) {
                        alternatives.add(describeStack(new GenericStack(possible[i].what(), possible[i].amount() * multiplier)));
                    }
                    row.add("alternatives", alternatives);
                    row.addProperty("alternativeCount", possible.length - 1);
                }
                inputs.add(row);
            }
        }
        summary.add("inputs", inputs);

        JsonArray outputs = new JsonArray();
        for (GenericStack output : details.getOutputs()) {
            if (output != null) {
                outputs.add(describeStack(output));
            }
        }
        summary.add("outputs", outputs);

        if (details instanceof AECraftingPattern crafting) {
            summary.addProperty("canSubstitute", crafting.canSubstitute());
            summary.addProperty("canSubstituteFluids", crafting.canSubstituteFluids());
            JsonArray grid = new JsonArray();
            for (GenericStack slot : crafting.getSparseInputs()) {
                grid.add(slot == null ? JsonNull.INSTANCE : describeStack(slot));
            }
            summary.add("grid", grid);
        } else if (details instanceof AEStonecuttingPattern stonecutting) {
            summary.addProperty("recipe", stonecutting.getRecipeId().toString());
            summary.addProperty("canSubstitute", stonecutting.canSubstitute());
        } else if (details instanceof AESmithingTablePattern smithing) {
            summary.addProperty("recipe", smithing.getRecipeId().toString());
            summary.addProperty("canSubstitute", smithing.canSubstitute());
            summary.add("template", describeStack(new GenericStack(smithing.getTemplate(), 1)));
            summary.add("base", describeStack(new GenericStack(smithing.getBase(), 1)));
            summary.add("addition", describeStack(new GenericStack(smithing.getAddition(), 1)));
        }
        return summary;
    }

    static JsonObject describeStack(GenericStack stack) {
        JsonObject result = MeCraftingOperations.stack(stack);
        AEKey what = stack.what();
        result.addProperty("id", what.getId().toString());
        if (what instanceof AEFluidKey fluidKey) {
            result.addProperty("kind", "fluid");
            if (fluidKey.hasTag() && fluidKey.getTag() != null) {
                result.addProperty("nbt", fluidKey.getTag().toString());
            }
        } else if (what instanceof AEItemKey itemKey) {
            result.addProperty("kind", "item");
            if (itemKey.hasTag() && itemKey.getTag() != null) {
                result.addProperty("nbt", itemKey.getTag().toString());
            }
        } else {
            result.addProperty("kind", what.getType().getId().toString());
        }
        return result;
    }

    private static String patternType(IPatternDetails details) {
        if (details instanceof AEProcessingPattern) {
            return "processing";
        }
        if (details instanceof AECraftingPattern) {
            return "crafting";
        }
        if (details instanceof AEStonecuttingPattern) {
            return "stonecutting";
        }
        if (details instanceof AESmithingTablePattern) {
            return "smithing";
        }
        return "other";
    }

    private static boolean matchesPatternFilters(DeviceRecord device, ItemStack stack, IPatternDetails details,
                                                 String anyNeedle, String outNeedle, String inNeedle) {
        if (outNeedle != null) {
            if (details == null || !matchesAnyOutput(details, outNeedle)) {
                return false;
            }
        }
        if (inNeedle != null) {
            if (details == null || !matchesAnyInput(details, inNeedle)) {
                return false;
            }
        }
        if (anyNeedle != null) {
            if (device.matchesQuery(anyNeedle)) {
                return true;
            }
            ResourceLocation patternItemId = ForgeRegistries.ITEMS.getKey(stack.getItem());
            if (patternItemId != null && containsIgnoreCase(patternItemId.toString(), anyNeedle)) {
                return true;
            }
            if (details == null) {
                return false;
            }
            return containsIgnoreCase(patternType(details), anyNeedle)
                    || matchesAnyOutput(details, anyNeedle)
                    || matchesAnyInput(details, anyNeedle);
        }
        return true;
    }

    private static boolean matchesAnyOutput(IPatternDetails details, String needle) {
        for (GenericStack out : details.getOutputs()) {
            if (out != null && matchesKey(out.what(), needle)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAnyInput(IPatternDetails details, String needle) {
        if (details instanceof AEProcessingPattern processing) {
            for (GenericStack in : processing.getSparseInputs()) {
                if (in != null && matchesKey(in.what(), needle)) {
                    return true;
                }
            }
            return false;
        }
        for (IPatternDetails.IInput input : details.getInputs()) {
            for (GenericStack possible : input.getPossibleInputs()) {
                if (possible != null && matchesKey(possible.what(), needle)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesKey(AEKey key, String needle) {
        if (containsIgnoreCase(key.getId().toString(), needle)) {
            return true;
        }
        if (key instanceof AEItemKey itemKey && itemKey.hasTag() && itemKey.getTag() != null
                && containsIgnoreCase(itemKey.getTag().toString(), needle)) {
            return true;
        }
        if (key instanceof AEFluidKey fluidKey && fluidKey.hasTag() && fluidKey.getTag() != null
                && containsIgnoreCase(fluidKey.getTag().toString(), needle)) {
            return true;
        }
        Component display = key.getDisplayName();
        return display != null && containsIgnoreCase(display.getString(), needle);
    }

    private static NetworkScan scanNetwork(IGrid grid) {
        boolean gtLoaded = ModList.get().isLoaded("gtceu");
        Map<Object, DeviceRecord> byOwner = new IdentityHashMap<>();
        int totalNodes = 0;

        for (IGridNode node : grid.getNodes()) {
            totalNodes++;
            Object owner = node.getOwner() != null ? node.getOwner() : node;
            DeviceRecord record = byOwner.get(owner);
            if (record == null) {
                record = DeviceRecord.fromNode(owner, node, gtLoaded);
                byOwner.put(owner, record);
            }
            record.addNode(node);
        }

        List<DeviceRecord> devices = new ArrayList<>(byOwner.values());
        devices.sort(DeviceRecord.ORDER);
        return new NetworkScan(totalNodes, devices);
    }

    static Set<AEItemKey> registeredDefinitions(ICraftingProvider provider) {
        Set<AEItemKey> definitions = new HashSet<>();
        if (provider != null) {
            for (IPatternDetails available : provider.getAvailablePatterns()) {
                if (available != null && available.getDefinition() != null) {
                    definitions.add(available.getDefinition());
                }
            }
        }
        return definitions;
    }

    static boolean isPatternRegistered(PatternContainer container, int slot, Set<AEItemKey> registeredDefinitions,
                                       IPatternDetails details, ServerLevel level) {
        if (details == null || registeredDefinitions.isEmpty()) {
            return false;
        }
        if (details instanceof AEProcessingPattern processing && GtlPatternRegistration.supports(container)) {
            return GtlPatternRegistration.matches(container, slot, processing, registeredDefinitions);
        }
        AEItemKey direct = details.getDefinition();
        if (direct != null && registeredDefinitions.contains(direct)) {
            return true;
        }
        if (!isMolecularAssemblerPatternContainer(container)) {
            return false;
        }
        AEItemKey converted = molecularProcessingDefinition(details, level);
        return converted != null && registeredDefinitions.contains(converted);
    }

    private static boolean isRegistered(PatternContainer container, int slot, ICraftingProvider provider,
                                        IPatternDetails details, ServerLevel level) {
        if (provider == null || details == null) {
            return false;
        }
        return isPatternRegistered(container, slot, registeredDefinitions(provider), details, level);
    }

    private static boolean isMolecularAssemblerPatternContainer(PatternContainer container) {
        if (container == null) {
            return false;
        }
        Class<?> type = container.getClass();
        if (type.getName().endsWith(".MEMolecularAssemblerIOPartMachine")) {
            return true;
        }
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Class<?> iface : current.getInterfaces()) {
                if (iface.getName().endsWith(".IMECraftIOPart")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static AEItemKey molecularProcessingDefinition(IPatternDetails details, ServerLevel level) {
        if (!(details instanceof IMolecularAssemblerSupportedPattern)) {
            return null;
        }
        List<GenericStack> processingInputs = new ArrayList<>();
        for (IPatternDetails.IInput input : details.getInputs()) {
            GenericStack[] possible = input.getPossibleInputs();
            if (possible == null || possible.length == 0 || possible[0] == null) {
                return null;
            }
            GenericStack first = possible[0];
            AEKey remaining = input.getRemainingKey(first.what());
            if (remaining != null) {
                if (remaining instanceof AEItemKey itemKey && itemKey.toStack().isDamageableItem()) {
                    return null;
                }
                continue;
            }
            processingInputs.add(new GenericStack(first.what(), first.amount() * input.getMultiplier()));
        }
        GenericStack[] outputs = details.getOutputs();
        if (processingInputs.isEmpty() || outputs == null || outputs.length == 0) {
            return null;
        }
        try {
            ItemStack encoded = PatternDetailsHelper.encodeProcessingPattern(
                    processingInputs.toArray(GenericStack[]::new), outputs);
            IPatternDetails decoded = PatternDetailsHelper.decodePattern(encoded, level);
            return decoded == null ? null : decoded.getDefinition();
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static PatternContainerGroup safeTerminalGroup(PatternContainer container) {
        try {
            return container.getTerminalGroup();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static Item resolveItem(ResourceLocation id) {
        Item item = ForgeRegistries.ITEMS.getValue(id);
        if (item == null || item == Items.AIR) {
            throw new BridgeError("unknown_item", "Unknown item: " + id);
        }
        return item;
    }

    private static Fluid resolveFluid(ResourceLocation id) {
        Fluid fluid = ForgeRegistries.FLUIDS.getValue(id);
        if (fluid == null || fluid == Fluids.EMPTY) {
            throw new BridgeError("unknown_fluid", "Unknown fluid: " + id);
        }
        return fluid;
    }

    private static CompoundTag parseNbt(String snbt) {
        try {
            return TagParser.parseTag(snbt);
        } catch (CommandSyntaxException exception) {
            throw new BridgeError("invalid_nbt", "Invalid NBT string: " + exception.getMessage());
        }
    }

    private static long parsePositiveLong(JsonObject data, String key) {
        if (!data.has(key) || !data.get(key).isJsonPrimitive() || !data.getAsJsonPrimitive(key).isNumber()) {
            throw new IllegalArgumentException("Missing integer: " + key);
        }
        try {
            long value = data.get(key).getAsBigDecimal().longValueExact();
            if (value < 1) {
                throw new IllegalArgumentException("Specify a positive amount: " + key);
            }
            return value;
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("Invalid integer: " + key, exception);
        }
    }

    private static BlockPos parsePosition(JsonObject data) {
        if (!data.has("position") || !data.get("position").isJsonObject()) {
            throw new IllegalArgumentException("Missing position");
        }
        JsonObject pos = data.getAsJsonObject("position");
        return new BlockPos(
                MinecraftAutomationBridge.coordinate(pos, "x"),
                MinecraftAutomationBridge.coordinate(pos, "y"),
                MinecraftAutomationBridge.coordinate(pos, "z"));
    }

    private static Direction parseSide(JsonObject data, String field) {
        Direction side = Direction.byName(MinecraftAutomationBridge.stringField(data, field));
        if (side == null) {
            throw new IllegalArgumentException("Invalid block side");
        }
        return side;
    }

    private static JsonObject providerEcho(JsonObject providerObj) {
        JsonObject out = new JsonObject();
        if (providerObj.has("dimension")) {
            out.add("dimension", providerObj.get("dimension"));
        }
        if (providerObj.has("position")) {
            out.add("position", providerObj.get("position"));
        }
        if (providerObj.has("side")) {
            out.add("side", providerObj.get("side"));
        }
        return out;
    }

    private static JsonObject providerJson(ResourceLocation dimension, BlockPos position, Direction side,
                                           ServerLevel level, PatternContainer container) {
        JsonObject out = new JsonObject();
        out.addProperty("dimension", dimension.toString());
        out.add("position", MinecraftAutomationBridge.positionJson(position));
        if (side != null) {
            out.addProperty("side", side.getName());
        }
        ResourceLocation block = ForgeRegistries.BLOCKS.getKey(level.getBlockState(position).getBlock());
        if (block != null) {
            out.addProperty("block", block.toString());
        }
        if (container != null) {
            PatternContainerGroup group = safeTerminalGroup(container);
            if (group != null && group.name() != null) {
                out.addProperty("terminalGroup", group.name().getString());
            }
        }
        return out;
    }

    private static String normalizeQuery(String query) {
        if (query == null) {
            return null;
        }
        String trimmed = query.trim();
        return trimmed.isEmpty() ? null : trimmed.toLowerCase(Locale.ROOT);
    }

    private static int clampLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(limit, MAX_LIMIT);
    }

    private static boolean containsIgnoreCase(String text, String lowerNeedle) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }

    private record NetworkScan(int totalNodes, List<DeviceRecord> devices) {}

    private static final class DeviceRecord {
        static final Comparator<DeviceRecord> ORDER = Comparator
                .comparing((DeviceRecord d) -> d.dimension == null ? "" : d.dimension)
                .thenComparingInt(d -> d.position == null ? Integer.MAX_VALUE : d.position.getX())
                .thenComparingInt(d -> d.position == null ? Integer.MAX_VALUE : d.position.getY())
                .thenComparingInt(d -> d.position == null ? Integer.MAX_VALUE : d.position.getZ())
                .thenComparing(d -> d.side == null ? "" : d.side.getName())
                .thenComparing(d -> d.ownerType == null ? "" : d.ownerType)
                .thenComparing(d -> d.item == null ? "" : d.item);

        final String kind;
        final String ownerType;
        final ServerLevel level;
        final String dimension;
        final BlockPos position;
        final Direction side;
        final String block;
        String item;
        String name;
        final String customName;
        final PatternContainer patternContainer;
        final String terminalGroup;
        final Boolean visibleInTerminal;
        int nodeCount;
        boolean online;
        ICraftingProvider craftingProvider;

        private DeviceRecord(String kind, String ownerType, ServerLevel level, BlockPos position, Direction side,
                             String block, String item, String name, String customName,
                             PatternContainer patternContainer, String terminalGroup, Boolean visibleInTerminal) {
            this.kind = kind;
            this.ownerType = ownerType;
            this.level = level;
            this.dimension = level != null ? level.dimension().location().toString() : null;
            this.position = position;
            this.side = side;
            this.block = block;
            this.item = item;
            this.name = name;
            this.customName = customName;
            this.patternContainer = patternContainer;
            this.terminalGroup = terminalGroup;
            this.visibleInTerminal = visibleInTerminal;
        }

        static DeviceRecord fromNode(Object owner, IGridNode node, boolean gtLoaded) {
            String kind = "other";
            String ownerType = owner.getClass().getSimpleName();
            ServerLevel level = node.getLevel();
            BlockPos pos = null;
            Direction side = null;
            String block = null;
            String item = null;
            String name = null;
            String customName = null;

            if (owner instanceof AEBasePart part) {
                kind = "part";
                side = part.getSide();
                BlockEntity be = part.getBlockEntity();
                if (be != null) {
                    pos = be.getBlockPos();
                    if (be.getLevel() instanceof ServerLevel sl) {
                        level = sl;
                    }
                    ResourceLocation blockKey = ForgeRegistries.BLOCKS.getKey(be.getBlockState().getBlock());
                    block = blockKey == null ? null : blockKey.toString();
                }
                ResourceLocation itemKey = ForgeRegistries.ITEMS.getKey(part.getPartItem().asItem());
                item = itemKey == null ? null : itemKey.toString();
                Component displayName = part.getName();
                if (displayName != null) {
                    name = displayName.getString();
                }
                Component custom = part.getCustomName();
                if (custom != null) {
                    customName = custom.getString();
                }
            } else if (owner instanceof IPart part) {
                kind = "part";
                ResourceLocation itemKey = ForgeRegistries.ITEMS.getKey(part.getPartItem().asItem());
                item = itemKey == null ? null : itemKey.toString();
            } else if (owner instanceof BlockEntity be) {
                kind = "block_entity";
                pos = be.getBlockPos();
                if (be.getLevel() instanceof ServerLevel sl) {
                    level = sl;
                }
                ResourceLocation blockKey = ForgeRegistries.BLOCKS.getKey(be.getBlockState().getBlock());
                block = blockKey == null ? null : blockKey.toString();
                if (be instanceof Nameable nameable) {
                    Component displayName = nameable.getDisplayName();
                    if (displayName != null) {
                        name = displayName.getString();
                    }
                    Component custom = nameable.getCustomName();
                    if (custom != null) {
                        customName = custom.getString();
                    }
                }
            } else if (gtLoaded && GtNodeHelper.isMetaMachine(owner)) {
                GtMachineInfo gtInfo = GtNodeHelper.inspect(owner, level);
                kind = "gt_machine";
                level = gtInfo.level;
                pos = gtInfo.pos;
                block = gtInfo.block;
                name = gtInfo.name;
            }

            PatternContainer container = owner instanceof PatternContainer pc ? pc : null;
            if (container == null && gtLoaded && level != null && pos != null) {
                container = GtNodeHelper.patternContainerAt(level, pos);
            }
            String terminalGroup = null;
            Boolean visibleInTerminal = null;
            if (container != null) {
                visibleInTerminal = container.isVisibleInTerminal();
                PatternContainerGroup group = safeTerminalGroup(container);
                if (group != null && group.name() != null) {
                    terminalGroup = group.name().getString();
                    if (name == null || name.isBlank()) {
                        name = terminalGroup;
                    }
                }
            }

            return new DeviceRecord(kind, ownerType, level, pos, side, block, item, name, customName,
                    container, terminalGroup, visibleInTerminal);
        }

        void addNode(IGridNode node) {
            nodeCount++;
            boolean active = node.isActive();
            if (active) {
                online = true;
                if (craftingProvider == null) {
                    craftingProvider = node.getService(ICraftingProvider.class);
                }
            }
            AEItemKey visual = node.getVisualRepresentation();
            if (visual != null) {
                if (item == null) {
                    item = visual.getId().toString();
                }
                if (name == null || name.isBlank()) {
                    Component display = visual.getDisplayName();
                    if (display != null) {
                        name = display.getString();
                    }
                }
            }
        }

        boolean matchesQuery(String lowerNeedle) {
            return containsIgnoreCase(block, lowerNeedle)
                    || containsIgnoreCase(item, lowerNeedle)
                    || containsIgnoreCase(name, lowerNeedle)
                    || containsIgnoreCase(customName, lowerNeedle)
                    || containsIgnoreCase(terminalGroup, lowerNeedle)
                    || containsIgnoreCase(ownerType, lowerNeedle)
                    || containsIgnoreCase(kind, lowerNeedle)
                    || containsIgnoreCase(dimension, lowerNeedle);
        }

        JsonObject compactLocationJson() {
            JsonObject out = new JsonObject();
            if (dimension != null) {
                out.addProperty("dimension", dimension);
            }
            if (position != null) {
                out.add("position", MinecraftAutomationBridge.positionJson(position));
            }
            if (side != null) {
                out.addProperty("side", side.getName());
            }
            if (block != null) {
                out.addProperty("block", block);
            }
            if (item != null) {
                out.addProperty("item", item);
            }
            if (name != null) {
                out.addProperty("name", name);
            }
            if (terminalGroup != null) {
                out.addProperty("terminalGroup", terminalGroup);
            }
            return out;
        }

        JsonObject providerSummaryJson(int size, int usedSlots, int matchedPatterns) {
            JsonObject out = compactLocationJson();
            if (customName != null) {
                out.addProperty("customName", customName);
            }
            out.addProperty("kind", kind);
            out.addProperty("ownerType", ownerType);
            out.addProperty("online", online);
            if (visibleInTerminal != null) {
                out.addProperty("visibleInTerminal", visibleInTerminal);
            }
            out.addProperty("size", size);
            out.addProperty("usedSlots", usedSlots);
            out.addProperty("freeSlots", size - usedSlots);
            out.addProperty("matchedPatterns", matchedPatterns);
            return out;
        }

        JsonObject toJson() {
            JsonObject out = compactLocationJson();
            if (customName != null) {
                out.addProperty("customName", customName);
            }
            out.addProperty("kind", kind);
            out.addProperty("ownerType", ownerType);
            out.addProperty("online", online);
            out.addProperty("nodeCount", nodeCount);
            out.addProperty("isPatternContainer", patternContainer != null);
            out.addProperty("isCraftingProvider", craftingProvider != null);
            if (patternContainer != null) {
                InternalInventory inv = patternContainer.getTerminalPatternInventory();
                int used = 0;
                for (int i = 0; i < inv.size(); i++) {
                    if (!inv.getStackInSlot(i).isEmpty()) {
                        used++;
                    }
                }
                if (visibleInTerminal != null) {
                    out.addProperty("visibleInTerminal", visibleInTerminal);
                }
                out.addProperty("patternSlots", inv.size());
                out.addProperty("usedPatternSlots", used);
                out.addProperty("freePatternSlots", inv.size() - used);
            }
            return out;
        }
    }

    private record GtMachineInfo(ServerLevel level, BlockPos pos, String block, String name) {}

    private static final class GtNodeHelper {
        private GtNodeHelper() {}

        static boolean isMetaMachine(Object owner) {
            return owner instanceof MetaMachine;
        }

        static GtMachineInfo inspect(Object owner, ServerLevel fallbackLevel) {
            MetaMachine machine = (MetaMachine) owner;
            ServerLevel level = machine.getLevel() instanceof ServerLevel sl ? sl : fallbackLevel;
            BlockPos pos = machine.getPos();
            var blockState = machine.getBlockState();
            ResourceLocation blockKey = ForgeRegistries.BLOCKS.getKey(blockState.getBlock());
            String block = blockKey == null ? null : blockKey.toString();
            String name = blockState.getBlock().getName().getString();
            return new GtMachineInfo(level, pos, block, name);
        }

        static PatternContainer patternContainerAt(ServerLevel level, BlockPos pos) {
            return MetaMachine.getMachine(level, pos) instanceof PatternContainer pc ? pc : null;
        }
    }
}
