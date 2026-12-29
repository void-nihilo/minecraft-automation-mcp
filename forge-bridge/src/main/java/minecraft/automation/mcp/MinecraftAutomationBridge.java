package minecraft.automation.mcp;

import appeng.api.stacks.AEFluidKey;
import appeng.api.stacks.AEItemKey;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.mojang.logging.LogUtils;
import minecraft.automation.mcp.CheatPermissions.Permission;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.versions.forge.ForgeVersion;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

@Mod("minecraft_automation_mcp")
public final class MinecraftAutomationBridge {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new Gson();
    private static final int BATCH_RECEIPT_LIMIT = 128;
    private static final int TEMPORARY_CHUNK_TICKS = 2400;
    private static final TicketType<ChunkPos> TEMPORARY_CHUNK_TICKET =
            TicketType.create("minecraft_automation_mcp", Comparator.comparingLong(ChunkPos::toLong), TEMPORARY_CHUNK_TICKS);
    private static final Path CONFIG_DIRECTORY = FMLPaths.CONFIGDIR.get();
    private static final Path PERMISSIONS_FILE = CONFIG_DIRECTORY.resolve(CheatPermissions.FILE_NAME);
    private static final Path TARGET_FILE = CONFIG_DIRECTORY.resolve("minecraft-automation-mcp-test-target.json");

    private final MeCraftingOperations meCrafting = new MeCraftingOperations();
    private final TreeFarmOperations treeFarm = new TreeFarmOperations();
    private final MeSpruceFarmOperations meSpruceFarm = new MeSpruceFarmOperations();
    private final Map<UUID, BatchReceipt> batchReceipts = new LinkedHashMap<>();
    private final String instanceId = UUID.randomUUID().toString();
    private FissionTest[] fissionTests;
    private MeDropJob dropJob;
    private MeOutputTest outputTest;
    private volatile MinecraftServer activeWorld;
    private JsonObject lastReload;

    public MinecraftAutomationBridge() {
        MinecraftForge.EVENT_BUS.addListener(this::onWorldStarted);
        MinecraftForge.EVENT_BUS.addListener(this::onWorldStopping);
        MinecraftForge.EVENT_BUS.addListener(this::onServerTick);
        if (FMLEnvironment.dist == Dist.CLIENT) {
            minecraft.automation.mcp.client.MarkerBoardClient.init();
        }
        createCheatPermissionsFile();
        daemon(() -> McpHttpEndpoint.start(CONFIG_DIRECTORY, this::callMcpTool, LOGGER),
                "Minecraft Automation MCP HTTP startup").start();
    }

    private JsonObject callMcpTool(String name, JsonObject arguments) {
        try {
            if ("list_game_instances".equals(name)) {
                arguments.addProperty("operation", "get_game_status");
                JsonObject instance = invoke(arguments);
                instance.addProperty("gameDirectory", CONFIG_DIRECTORY.toAbsolutePath().normalize().getParent().toString());
                instance.addProperty("pid", ProcessHandle.current().pid());
                JsonArray instances = new JsonArray();
                instances.add(instance);
                JsonObject listing = new JsonObject();
                listing.add("instances", instances);
                return McpHttpEndpoint.toolResult(listing, false);
            }
            JsonElement target = arguments.remove("instanceId");
            if (target != null && !instanceId.equals(target.getAsString())) {
                return McpHttpEndpoint.toolError("instance_changed", "The instance changed. Refresh get_game_status.");
            }
            if ("creative_give".equals(name) && target == null)
                throw new BridgeError("instance_required", "Specify the instanceId from get_game_status");
            if ("exit_world".equals(name) || "exit_game".equals(name)) {
                if (target == null || FMLEnvironment.dist != Dist.CLIENT)
                    throw new BridgeError("client_required", "Specify the current Minecraft client instanceId");
                MinecraftServer expected = activeWorld;
                String folder = optionalStringField(arguments, "worldFolder");
                if (expected == null && "exit_world".equals(name))
                    throw new BridgeError("no_world", "No singleplayer world is loaded");
                if (expected == null ? folder != null : !worldFolder(expected).equals(folder))
                    throw new BridgeError("world_changed", "Refresh get_game_status and supply the current worldFolder");
                return McpHttpEndpoint.toolResult(ClientExit.request("exit_game".equals(name),
                        expected, () -> activeWorld), false);
            }
            arguments.addProperty("operation", name);
            JsonObject result = invoke(arguments);
            boolean reloadFailed = "reload".equals(name) && !"completed".equals(result.get("state").getAsString());
            return McpHttpEndpoint.toolResult(result, reloadFailed);
        } catch (BridgeError exception) {
            return McpHttpEndpoint.toolError(exception.code, exception.getMessage());
        } catch (IllegalArgumentException exception) {
            return McpHttpEndpoint.toolError("invalid_request", "Invalid game request");
        }
    }

    private void onWorldStarted(ServerStartedEvent event) {
        if (event.getServer().isSingleplayer()) {
            activeWorld = event.getServer();
            UserMarkerStore.bindWorld(event.getServer());
        }
    }

    private void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.getServer() != activeWorld) return;
        if (event.phase == TickEvent.Phase.START) {
            MsptProfiler.beginTick();
        } else {
            MsptProfiler.endTick(event.getServer());
            if (fissionTests!=null) for(var test:fissionTests) test.tick();
            meCrafting.tick();
            if (dropJob != null) dropJob.tick();
            if (outputTest != null) {
                outputTest.tick(() -> CheatPermissions.read(PERMISSIONS_FILE).allowMeOutputTest());
                if (outputTest.removed()) outputTest = null;
            }
            treeFarm.tick(event.getServer());
            meSpruceFarm.tick(event.getServer());
        }
    }

    private void onWorldStopping(ServerStoppingEvent event) {
        if (activeWorld == event.getServer()) {
            if (outputTest != null) outputTest.close();
            outputTest = null;
            dropJob = null;
            fissionTests=null;
            MsptProfiler.reset();
            activeWorld = null;
            lastReload = null;
            UserMarkerStore.unbindWorld();
            meCrafting.clear();
            batchReceipts.clear();
            treeFarm.stop();
            meSpruceFarm.stop();
        }
    }

    private static Thread daemon(Runnable job, String name) {
        Thread thread = new Thread(job, name);
        thread.setDaemon(true);
        return thread;
    }

    private static void createCheatPermissionsFile() {
        try {
            CheatPermissions.createDefaultFile(PERMISSIONS_FILE);
        } catch (IOException exception) {
            LOGGER.warn("Minecraft Automation MCP could not create {}.", CheatPermissions.FILE_NAME, exception);
        }
    }

    private static void requireCheatPermission(Permission permission) {
        if (permission != null && !CheatPermissions.read(PERMISSIONS_FILE).allows(permission)) {
            throw new BridgeError("cheat_permission_denied",
                    "Set " + permission.key + "=true in " + CheatPermissions.FILE_NAME + ".");
        }
    }

    private JsonObject invoke(JsonObject request) {
        String operation = stringField(request, "operation");
        Permission permission = CheatPermissions.requiredFor(operation);
        requireCheatPermission(permission);

        MinecraftServer server = activeWorld;
        if (server == null) {
            if ("get_game_status".equals(operation)) {
                return gameStatus(null);
            }
            throw new BridgeError("no_world", "Enter a singleplayer world first");
        }

        return switch (operation) {
            case "get_wireless_energy" -> {
                int limit = request.has("limit") ? coordinate(request, "limit") : 10;
                yield onServerThread(server, () -> WirelessEnergy.query(server, limit));
            }
            case "analyze_mspt" -> onServerThread(server, () -> MsptProfiler.query(server, request));
            case "get_game_status" -> onServerThread(server, () -> gameStatus(server));
            case "get_user_markers" -> {
                String dim = optionalStringField(request, "dimension");
                String group = optionalStringField(request, "group");
                if (group != null && !UserMarkerStore.isValidGroup(group)) {
                    throw new BridgeError("invalid_group", "Unknown marker group: " + group);
                }
                yield onServerThread(server, () -> UserMarkerStore.toMcpJson(server, dim, group));
            }
            case "clear_user_markers" -> {
                String dim = optionalStringField(request, "dimension");
                String group = optionalStringField(request, "group");
                if (group != null && !UserMarkerStore.isValidGroup(group)) {
                    throw new BridgeError("invalid_group", "Unknown marker group: " + group);
                }
                yield onServerThread(server, () -> {
                    var res = UserMarkerStore.clear(dim, group);
                    JsonObject out = new JsonObject();
                    out.addProperty("clearedChunks", res.clearedChunks());
                    out.addProperty("clearedPoints", res.clearedPoints());
                    out.addProperty("remainingChunks", res.remainingChunks());
                    out.addProperty("remainingPoints", res.remainingPoints());
                    return out;
                });
            }
            case "find_blocks" -> onServerThread(server, 15, () -> BlockScanOperations.findBlocks(server, request));
            case "get_gt_embeddings" -> {
                requireGt();
                yield onServerThread(server, () -> GtEmbeddings.read(server, dimension(request),
                        request.getAsJsonArray("targets")));
            }
            case "embed_gt_items" -> {
                requireGt();
                requireAe2();
                BlockLocation node = location(objectField(request, "meNode"));
                yield onServerThread(server, () -> new GtEmbeddings(server, dimension(request), position(request))
                        .change(request, node.me(server)));
            }
            case "drop_me_items" -> {
                requireAe2();
                BlockLocation node = location(objectField(request, "meNode"));
                boolean preview = booleanField(request, "preview");
                yield onServerThread(server, () -> {
                    if (!preview && dropJob != null && dropJob.active())
                        throw new BridgeError("drop_busy", "Check get_me_drop_job before starting another job");
                    var job = new MeDropJob(node.me(server), dimensionLevel(server, dimension(request)),
                            position(request), resourceId(request, "item"), request);
                    if (!preview) {
                        dropJob = job;
                        job.start();
                    }
                    return job.report();
                });
            }
            case "get_me_drop_job" -> onServerThread(server, () -> {
                if (dropJob == null) throw new BridgeError("no_drop_job", "No drop job in this session");
                return dropJob.inspect(request);
            });
            case "break_blocks_to_me", "collect_drops_to_me", "dismantle_gt_multiblock" -> {
                requireAe2();
                if (operation.equals("dismantle_gt_multiblock")) requireGt();
                BlockLocation node = location(objectField(request, "meNode"));
                yield onServerThread(server, 25, () -> new MeRecovery(
                        dimensionLevel(server, dimension(request)), node.me(server)).run(operation, request));
            }
            case "replace_blocks_from_me" -> {
                requireAe2();
                BlockLocation meNode = location(objectField(request, "meNode"));
                yield onServerThread(server, 25, () -> {
                    JsonObject result = BlockScanOperations.replaceBlocksFromMe(server, request, meNode.me(server));
                    LOGGER.info("Minecraft Automation MCP replaced {} blocks from ME {} {}",
                            result.get("replaced").getAsInt(), meNode.dimension, meNode.position);
                    return result;
                });
            }
            case "reload" -> onServerThread(server, 60, () -> reload(server));
            case "set_wandering_trader_spawning" -> {
                boolean enabled = booleanField(request, "enabled");
                yield onServerThread(server, () -> setWanderingTraderSpawning(server, enabled));
            }
            case "set_overworld_chunks_to_plains" -> {
                int minX = coordinate(request, "minChunkX");
                int maxX = coordinate(request, "maxChunkX");
                int minZ = coordinate(request, "minChunkZ");
                int maxZ = coordinate(request, "maxChunkZ");
                yield onServerThread(server, () -> setOverworldChunksToPlains(server, minX, maxX, minZ, maxZ));
            }
            case "inspect_giant_spruce", "harvest_giant_spruce_to_me" -> {
                requireAe2();
                BlockLocation site = location(request);
                BlockLocation meNode = location(objectField(request, "meNode"));
                boolean harvest = "harvest_giant_spruce_to_me".equals(operation);
                yield onServerThread(server, () -> GiantSpruceOperations.run(site.level(server), site.position,
                        meNode.me(server), harvest));
            }
            case "harvest_rubber_trunk_to_me" -> {
                requireAe2();
                BlockLocation site = location(request);
                BlockLocation meNode = location(objectField(request, "meNode"));
                yield onServerThread(server, () ->
                        RubberTreeOperations.harvest(site.level(server), site.position, meNode.me(server)));
            }
            case "list_ftb_quest_chapters", "list_ftb_quests", "get_ftb_quest" -> {
                if (!ModList.get().isLoaded("ftbquests")) {
                    throw new BridgeError("ftb_quests_unavailable", "FTB Quests is not loaded");
                }
                yield onServerThread(server, () -> FtbQuestOperations.run(server, operation, request));
            }
            case "submit_ftb_item_from_me" -> {
                requireAe2();
                if (!ModList.get().isLoaded("ftbquests")) {
                    throw new BridgeError("ftb_quests_unavailable", "FTB Quests is not loaded");
                }
                BlockLocation meNode = location(objectField(request, "meNode"));
                yield onServerThread(server, () -> FtbQuestOperations.run(server, operation, request, meNode.me(server)));
            }
            case "check_ftb_task", "claim_ftb_reward" -> {
                if (!ModList.get().isLoaded("ftbquests")) {
                    throw new BridgeError("ftb_quests_unavailable", "FTB Quests is not loaded");
                }
                yield onServerThread(server, () -> FtbQuestOperations.run(server, operation, request));
            }
            case "start_tree_farm" -> {
                BlockLocation site = location(request);
                BlockPos supply = coordinates(objectField(request, "supply"));
                BlockPos output = coordinates(objectField(request, "output"));
                Direction supplySide = optionalSide(request, "supplySide");
                Direction outputSide = optionalSide(request, "outputSide");
                String tree = stringField(request, "tree");
                yield onServerThread(server, () -> treeFarm.start(site.level(server),
                        site.position, supply, supplySide, output, outputSide, tree));
            }
            case "get_tree_farm_status" -> onServerThread(server, treeFarm::status);
            case "stop_tree_farm" -> onServerThread(server, treeFarm::stop);
            case "start_me_spruce_farm" -> {
                requireAe2();
                BlockLocation site = location(request);
                BlockLocation meNode = location(objectField(request, "meNode"));
                yield onServerThread(server, () -> meSpruceFarm.start(site.level(server), site.position, meNode.me(server)));
            }
            case "get_me_spruce_farm_status" -> onServerThread(server, meSpruceFarm::status);
            case "stop_me_spruce_farm" -> onServerThread(server, meSpruceFarm::stop);
            case "verify_tree_farm" -> {
                TestTarget target = readTestTarget(TARGET_FILE);
                yield onCheatServerThread(server, permission, () -> {
                    if (!target.worldFolder.equals(worldFolder(server))) {
                        throw new BridgeError("test_target_denied", "This world is outside the configured test target");
                    }
                    return treeFarm.verify(loadedLevel(server, target.dimension, target.position), target.position);
                });
            }
            case "get_block" -> {
                BlockLocation site = location(request);
                yield onServerThread(server, () -> blockInfo(site.level(server), site.position));
            }
            case "remove_block" -> {
                BlockLocation site = location(request);
                ResourceLocation expectedBlock = resourceId(request, "expectedBlock");
                yield onServerThread(server, () -> removeBlock(site.level(server), site.position, expectedBlock));
            }
            case "load_existing_chunks" -> {
                ResourceLocation dimension = dimension(request);
                yield onServerThread(server, () ->
                        loadExistingChunks(dimensionLevel(server, dimension), batchArray(request, "chunks", 4)));
            }
            case "check_multiblock_blocks" -> onServerThread(server, () -> checkMultiblockBlocks(server, request));
            case "get_container" -> {
                BlockLocation site = location(request);
                yield onServerThread(server, () ->
                        ItemHandlerOperations.contents(site.level(server), site.position, site.side));
            }
            case "transfer_item" -> {
                BlockLocation source = location(objectField(request, "source"));
                BlockLocation target = location(objectField(request, "target"));
                int sourceSlot = coordinate(request, "sourceSlot");
                Integer targetSlot = request.has("targetSlot") ? coordinate(request, "targetSlot") : null;
                int amount = coordinate(request, "amount");
                String expectedStackToken = stringField(request, "expectedStackToken");
                yield onServerThread(server, () -> {
                    JsonObject result = ItemHandlerOperations.transfer(
                            source.level(server), source.position, source.side, sourceSlot,
                            target.level(server), target.position, target.side, targetSlot, amount, expectedStackToken);
                    LOGGER.info("Minecraft Automation MCP transferred {} {} from {} {} slot {} to {} {}", amount,
                            result.get("item").getAsString(), source.dimension, source.position,
                            sourceSlot, target.dimension, target.position);
                    return result;
                });
            }
            case "get_tank" -> {
                BlockLocation site = location(request);
                yield onServerThread(server, () ->
                        TankOperations.contents(site.level(server), site.position, site.side));
            }
            case "transfer_fluid" -> {
                BlockLocation source = location(objectField(request, "source"));
                BlockLocation target = location(objectField(request, "target"));
                int amount = coordinate(request, "amount");
                String expectedFluidToken = stringField(request, "expectedFluidToken");
                yield onServerThread(server, () -> {
                    JsonObject result = TankOperations.transfer(
                            source.level(server), source.position, source.side,
                            target.level(server), target.position, target.side, amount, expectedFluidToken);
                    LOGGER.info("Minecraft Automation MCP transferred {} mB of {} from {} {} to {} {}", amount,
                            result.get("fluid").getAsString(), source.dimension, source.position,
                            target.dimension, target.position);
                    return result;
                });
            }
            case "get_workbench_recipe", "find_workbench_recipes" -> {
                boolean find = "find_workbench_recipes".equals(operation);
                ResourceLocation id = resourceId(request, find ? "item" : "recipe");
                yield onServerThread(server, () -> find
                        ? MeWorkbenchOperations.findByOutput(server.overworld(), id)
                        : MeWorkbenchOperations.describe(server.overworld(), id));
            }
            case "get_me_pattern_provider" -> {
                requireAe2();
                BlockLocation site = location(request);
                yield onServerThread(server, () ->
                        MeCraftingOperations.patternProviderContents(site.level(server), site.position, site.side));
            }
            case "list_me_network_devices" -> {
                requireAe2();
                BlockLocation site = location(request);
                String query = request.has("query") ? stringField(request, "query") : null;
                boolean onlyPatternContainers = request.has("onlyPatternContainers")
                        && booleanField(request, "onlyPatternContainers");
                boolean onlineOnly = request.has("onlineOnly") && booleanField(request, "onlineOnly");
                int offset = request.has("offset") ? coordinate(request, "offset") : 0;
                int limit = request.has("limit") ? coordinate(request, "limit") : 100;
                yield onServerThread(server, () -> MeNetworkOperations.listDevices(
                        site.me(server), query, onlyPatternContainers, onlineOnly, offset, limit));
            }
            case "list_me_network_patterns" -> {
                requireAe2();
                BlockLocation site = location(request);
                String query = request.has("query") ? stringField(request, "query") : null;
                String outputQuery = request.has("outputQuery") ? stringField(request, "outputQuery") : null;
                String inputQuery = request.has("inputQuery") ? stringField(request, "inputQuery") : null;
                String providerQuery = request.has("providerQuery") ? stringField(request, "providerQuery") : null;
                Boolean includeEmptyProviders = request.has("includeEmptyProviders")
                        ? booleanField(request, "includeEmptyProviders") : null;
                int offset = request.has("offset") ? coordinate(request, "offset") : 0;
                int limit = request.has("limit") ? coordinate(request, "limit") : 100;
                yield onServerThread(server, () -> MeNetworkOperations.listPatterns(
                        site.me(server), query, outputQuery, inputQuery, providerQuery,
                        includeEmptyProviders, offset, limit));
            }
            case "edit_me_provider_patterns" -> {
                requireAe2();
                yield onServerThread(server, () -> {
                    JsonObject result = MeNetworkOperations.editProviderPatterns(server, request);
                    LOGGER.info("Minecraft Automation MCP edited AE2 provider patterns: total={}, succeeded={}, failed={}",
                            result.get("total").getAsInt(), result.get("succeeded").getAsInt(), result.get("failed").getAsInt());
                    return result;
                });
            }
            case "me_recipe_buffer" -> {
                requireGt();
                requireAe2();
                BlockLocation site = location(request);
                yield onServerThread(server, () -> RecipeBufferSettings.run(site.level(server), site.position, request));
            }
            case "me_pattern_buffer_settings" -> {
                requireGt();
                requireAe2();
                ResourceLocation dim = dimension(request);
                JsonArray rows = batchArray(request, "targets", 64);
                yield onServerThread(server, () -> {
                    var targets = new java.util.ArrayList<PatternBufferSettings.Target>();
                    for (JsonElement entry : rows) {
                        JsonObject row = batchObject(entry);
                        BlockPos pos = position(row);
                        targets.add(new PatternBufferSettings.Target(loadedLevel(server, dim, pos), pos, row));
                    }
                    return PatternBufferSettings.run(targets);
                });
            }
            case "get_me_catalysts", "edit_me_catalysts" -> {
                requireGt();
                requireAe2();
                BlockLocation site = location(request);
                boolean edit = operation.equals("edit_me_catalysts");
                yield onServerThread(server, () -> MeCatalystOperations.run(
                        site.level(server), site.position, request, edit));
            }
            case "get_me_stocking_hatch" -> {
                requireGt();
                requireAe2();
                BlockLocation site = location(request);
                boolean includeEmpty = request.has("includeEmpty") && booleanField(request, "includeEmpty");
                yield onServerThread(server, () ->
                        MeStockingHatchOperations.inspect(site.level(server), site.position, includeEmpty));
            }
            case "edit_me_stocking_hatch" -> {
                requireGt();
                requireAe2();
                BlockLocation site = location(request);
                yield onServerThread(server, () -> {
                    JsonObject result = MeStockingHatchOperations.edit(site.level(server), site.position, request);
                    LOGGER.info("Minecraft Automation MCP edited ME stocking hatch at {} {}", site.dimension, site.position);
                    return result;
                });
            }
            case "get_me_storage_bus", "edit_me_storage_bus" -> {
                requireAe2();
                BlockLocation site = location(request);
                yield onServerThread(server, () -> MeStorageBusOperations.access(
                        site.level(server), site.position, site.side, operation.equals("edit_me_storage_bus") ? request : null));
            }
            case "get_me_level_emitter" -> {
                requireAe2();
                BlockLocation site = location(request);
                yield onServerThread(server, () ->
                        MeLevelEmitterOperations.inspect(site.level(server), site.position, site.side));
            }
            case "edit_me_level_emitter" -> {
                requireAe2();
                BlockLocation site = location(request);
                yield onServerThread(server, () -> {
                    JsonObject result = MeLevelEmitterOperations.edit(
                            site.level(server), site.position, site.side, request);
                    LOGGER.info("Minecraft Automation MCP edited ME level emitter at {} {} side={}",
                            site.dimension, site.position, result.has("side") ? result.get("side").getAsString() : "auto");
                    return result;
                });
            }
            case "get_me_craftable" -> {
                requireAe2();
                BlockLocation site = location(request);
                ResourceLocation item = request.has("item") ? resourceId(request, "item") : null;
                ResourceLocation fluid = request.has("fluid") ? resourceId(request, "fluid") : null;
                String query = optionalStringField(request, "query");
                int offset = request.has("offset") ? coordinate(request, "offset") : 0;
                int limit = request.has("limit") ? coordinate(request, "limit") : 100;
                yield onServerThread(server, () ->
                        MeCraftingOperations.craftables(site.me(server), item, fluid, query, offset, limit));
            }
            case "preview_me_craft" -> {
                requireAe2();
                BlockLocation site = location(request);
                ResourceLocation item = request.has("item") ? resourceId(request, "item") : null;
                ResourceLocation fluid = request.has("fluid") ? resourceId(request, "fluid") : null;
                String variant = optionalStringField(request, "variant");
                long amount = positiveLongField(request, "amount");
                yield onServerThread(server, () -> meCrafting.previews.start(site.me(server), item, fluid, variant, amount));
            }
            case "get_me_craft_preview" -> {
                requireAe2();
                UUID id = UUID.fromString(stringField(request, "previewId"));
                String view = optionalStringField(request, "view");
                String query = optionalStringField(request, "query");
                int offset = request.has("offset") ? coordinate(request, "offset") : 0;
                int limit = request.has("limit") ? coordinate(request, "limit") : 50;
                yield onServerThread(server, () -> meCrafting.previews.read(id, view, query, offset, limit));
            }
            case "order_me_craft" -> {
                requireAe2();
                BlockLocation site = location(request);
                ResourceLocation item = request.has("item") ? resourceId(request, "item") : null;
                ResourceLocation fluid = request.has("fluid") ? resourceId(request, "fluid") : null;
                UUID id = request.has("orderId") ? UUID.fromString(stringField(request, "orderId")) : null;
                String variant = optionalStringField(request, "variant");
                String cpuName = optionalStringField(request, "cpuName");
                long amount = positiveLongField(request, "amount");
                yield onServerThread(server, () ->
                        meCrafting.order(site.me(server), id, item, fluid, variant, amount, cpuName));
            }
            case "get_me_crafting_details" -> {
                requireAe2();
                BlockLocation site = location(request);
                UUID job = request.has("ae2JobId") ? UUID.fromString(stringField(request, "ae2JobId")) : null;
                Integer index = request.has("cpuIndex") ? coordinate(request, "cpuIndex") : null;
                String filter = optionalStringField(request, "filter");
                String query = optionalStringField(request, "query");
                int offset = request.has("offset") ? coordinate(request, "offset") : 0;
                int limit = request.has("limit") ? coordinate(request, "limit") : 100;
                yield onServerThread(server, () -> meCrafting.details(site.me(server), job, index, filter, query, offset, limit));
            }
            case "list_me_crafting_cpus" -> {
                requireAe2();
                BlockLocation site = location(request);
                boolean busyOnly = request.has("busyOnly") && booleanField(request, "busyOnly");
                yield onServerThread(server, () -> meCrafting.listCpus(site.me(server), busyOnly));
            }
            case "get_me_craft_order" -> {
                requireAe2();
                UUID id = UUID.fromString(stringField(request, "orderId"));
                yield onServerThread(server, () -> meCrafting.status(id, false));
            }
            case "cancel_me_craft_order" -> {
                requireAe2();
                if (request.has("orderId")) {
                    UUID id = UUID.fromString(stringField(request, "orderId"));
                    yield onServerThread(server, () -> meCrafting.status(id, true));
                }
                BlockLocation site = location(request);
                UUID ae2JobId = request.has("ae2JobId") ? UUID.fromString(stringField(request, "ae2JobId")) : null;
                Integer cpuIndex = request.has("cpuIndex") ? coordinate(request, "cpuIndex") : null;
                String cpuName = optionalStringField(request, "cpuName");
                yield onServerThread(server, () -> meCrafting.cancelCpuJob(site.me(server), ae2JobId, cpuIndex, cpuName));
            }
            case "craft_from_me" -> {
                requireAe2();
                BlockLocation site = location(request);
                ResourceLocation recipe = resourceId(request, "recipe");
                JsonArray grid = craftingGrid(request);
                yield onServerThread(server, () -> {
                    JsonObject result = MeWorkbenchOperations.craft(
                            site.me(server), recipe, grid);
                    LOGGER.info("Minecraft Automation MCP ran workbench recipe {} at ME {} {}: {}", recipe, site.dimension, site.position, result);
                    return result;
                });
            }
            case "craft_batch_from_me" -> {
                requireAe2();
                BlockLocation site = location(request);
                ResourceLocation recipe = resourceId(request, "recipe");
                JsonArray grid = craftingGrid(request);
                int repetitions = coordinate(request, "repetitions");
                if (repetitions < 1) {
                    throw new IllegalArgumentException("Choose a positive craft count");
                }
                yield onServerThread(server, () -> runBatchWrite(server, request,
                        () -> MeWorkbenchOperations.craftBatch(site.me(server), recipe, grid, repetitions)));
            }
            case "get_me_item", "get_me_fluid" -> {
                requireAe2();
                boolean item = "get_me_item".equals(operation);
                BlockLocation site = location(request);
                String field = item ? "item" : "fluid";
                Class<? extends appeng.api.stacks.AEKey> keyType = item ? AEItemKey.class : AEFluidKey.class;
                if (request.has(field)) {
                    ResourceLocation id = resourceId(request, field);
                    yield onServerThread(server, () -> MeOperations.contents(site.me(server), id, keyType, field));
                }
                String query = optionalStringField(request, "query");
                String sortBy = optionalStringField(request, "sortBy");
                int offset = request.has("offset") ? coordinate(request, "offset") : 0;
                int limit = request.has("limit") ? coordinate(request, "limit") : 100;
                yield onServerThread(server, () -> MeOperations.listStorage(site.me(server), keyType, query, sortBy, offset, limit));
            }
            case "list_me_storage" -> {
                requireAe2();
                BlockLocation site = location(request);
                String kind = optionalStringField(request, "kind");
                Class<? extends appeng.api.stacks.AEKey> keyType = "item".equals(kind) ? AEItemKey.class
                        : "fluid".equals(kind) ? AEFluidKey.class : null;
                String query = optionalStringField(request, "query");
                String sortBy = optionalStringField(request, "sortBy");
                int offset = request.has("offset") ? coordinate(request, "offset") : 0;
                int limit = request.has("limit") ? coordinate(request, "limit") : 100;
                yield onServerThread(server, () -> MeOperations.listStorage(site.me(server), keyType, query, sortBy, offset, limit));
            }
            case "get_me_machine_snapshot" -> onServerThread(server, () -> meMachineSnapshot(server, request));
            case "transfer_me_machine_batch" -> {
                requireAe2();
                yield onServerThread(server, () -> runBatchWrite(server, request,
                        () -> transferMachineBatch(server, request)));
            }
            case "get_host_inventory" -> onServerThread(server, () -> HostInventoryOperations.contents(server));
            case "transfer_host_me_item" -> {
                requireAe2();
                BlockLocation meNode = location(objectField(request, "meNode"));
                ResourceLocation item = resourceId(request, "item");
                boolean toMe = transferDirection(stringField(request, "direction"), "me", "Invalid ME transfer direction");
                int slot = coordinate(request, "slot");
                int amount = coordinate(request, "amount");
                String token = optionalStringField(request, "expectedSourceToken");
                yield onServerThread(server, () ->
                        HostInventoryOperations.transfer(server, meNode.me(server), slot, item, amount, token, toMe));
            }
            case "set_gt_machine_facing" -> {
                requireGt();
                BlockLocation site = location(request);
                ResourceLocation expected = resourceId(request, "expectedBlock");
                Direction facing = side(request, "facing");
                yield onServerThread(server, () ->
                        GtMachineOperations.setFacing(site.level(server), site.position, expected, facing));
            }
            case "place_block_from_me" -> {
                Direction facing = optionalSide(request, "facing");
                requireAe2();
                BlockLocation site = location(request);
                BlockLocation meNode = location(objectField(request, "meNode"));
                ResourceLocation item = resourceId(request, "item");
                String token = optionalStringField(request, "expectedSourceToken");
                yield onServerThread(server, () ->
                        MeBlockPlacementOperations.place(site.level(server), site.position, meNode.me(server), item, token, facing));
            }
            case "install_gt_cover_from_me" -> {
                requireAe2();
                requireGt();
                ResourceLocation item = resourceId(request, "item");
                Direction side = side(request);
                BlockLocation site = location(request);
                BlockLocation meNode = location(objectField(request, "meNode"));
                String token = optionalStringField(request, "expectedSourceToken");
                yield onServerThread(server, () -> MeGtCoverOperations.install(site.level(server), site.position, side,
                        meNode.me(server), item, token));
            }
            case "transfer_me_item" -> {
                requireAe2();
                BlockLocation container = location(objectField(request, "container"));
                BlockLocation meNode = location(objectField(request, "meNode"));
                ResourceLocation item = resourceId(request, "item");
                String direction = stringField(request, "direction");
                boolean toMe = transferDirection(direction, "me", "Invalid ME transfer direction");
                Integer slot = toMe ? coordinate(request, "sourceSlot")
                        : request.has("targetSlot") ? coordinate(request, "targetSlot") : null;
                int amount = coordinate(request, "amount");
                String token = optionalStringField(request, "expectedSourceToken");
                yield onServerThread(server, () -> {
                    JsonObject result = MeOperations.transfer(
                            container.level(server), container.position, container.side,
                            meNode.me(server), toMe, item, amount, slot, token);
                    LOGGER.info("Minecraft Automation MCP moved {} {} {} between container {} {} and ME node {} {}", amount, item,
                            direction, container.dimension, container.position, meNode.dimension, meNode.position);
                    return result;
                });
            }
            case "transfer_me_fluid" -> {
                requireAe2();
                BlockLocation tank = location(objectField(request, "tank"));
                BlockLocation meNode = location(objectField(request, "meNode"));
                ResourceLocation fluid = resourceId(request, "fluid");
                String direction = stringField(request, "direction");
                boolean toMe = transferDirection(direction, "me", "Invalid ME transfer direction");
                int amount = coordinate(request, "amount");
                String token = optionalStringField(request, "expectedSourceToken");
                yield onServerThread(server, () -> {
                    JsonObject result = MeFluidOperations.transfer(
                            tank.level(server), tank.position, tank.side,
                            meNode.me(server),
                            toMe, fluid, amount, token);
                    LOGGER.info("Minecraft Automation MCP moved {} mB of {} {} between tank {} {} and ME node {} {}", amount, fluid,
                            direction, tank.dimension, tank.position, meNode.dimension, meNode.position);
                    return result;
                });
            }
            case "fill_me_fluid_bucket" -> {
                requireAe2();
                BlockLocation meNode = location(objectField(request, "meNode"));
                ResourceLocation fluid = resourceId(request, "fluid");
                String fluidToken = optionalStringField(request, "expectedFluidToken");
                String bucketToken = optionalStringField(request, "expectedBucketToken");
                yield onServerThread(server, () ->
                        MeFluidOperations.fillBucket(meNode.me(server), fluid, fluidToken, bucketToken));
            }
            case "find_gt_recipes" -> {
                requireGt();
                boolean fluid = request.has("fluid");
                ResourceLocation expected = resourceId(request, fluid ? "fluid" : "item");
                ResourceLocation type = request.has("recipeType") ? resourceId(request, "recipeType") : null;
                yield onServerThread(server, () -> GtRecipeOperations.find(server, expected, fluid, type));
            }
            case "wireless_me_network" -> {
                requireAe2();
                String action = optionalStringField(request, "action");
                String network = optionalStringField(request, "network");
                var targets = new java.util.ArrayList<WirelessMeNetwork.Target>();
                if (request.has("targets")) {
                    ResourceLocation dim = dimension(request);
                    for (JsonElement entry : batchArray(request, "targets", 64)) {
                        JsonObject row = batchObject(entry);
                        targets.add(new WirelessMeNetwork.Target(dim, position(row), optionalSide(row),
                                optionalStringField(row, "expectedBlock")));
                    }
                }
                yield onServerThread(server, () -> WirelessMeNetwork.run(server, action, network, targets));
            }
            case "gt_machine_settings" -> {
                requireGt();
                BlockLocation site = location(request);
                BlockLocation source = request.has("networkSource") ? location(objectField(request, "networkSource")) : null;
                yield onServerThread(server, () -> GtMachineSettings.apply(site.level(server), site.position, request,
                        source == null ? null : source.level(server), source == null ? null : source.position));
            }
            case "configure_gt_machine" -> {
                requireGt();
                BlockLocation site = location(request);
                Boolean working = request.has("workingEnabled") ? booleanField(request, "workingEnabled") : null;
                Integer circuit = request.has("circuit") ? coordinate(request, "circuit") : null;
                yield onServerThread(server, () -> GtMachineOperations.configure(
                        site.level(server), site.position, working, circuit));
            }
            case "get_gt_multiblock_layout" -> {
                requireGt();
                boolean byId = request.has("structure");
                if (byId == request.has("controller")) {
                    throw new BridgeError("multiblock_target_required", "Supply either a structure ID or a controller location");
                }
                int previewIndex = request.has("previewIndex") ? coordinate(request, "previewIndex") : 0;
                var parts = multiblockParts(request);
                if (byId) {
                    ResourceLocation id = resourceId(request, "structure");
                    yield onServerThread(server, () -> GtMultiblockOperations.layout(id, previewIndex, parts));
                }
                BlockLocation controller = location(objectField(request, "controller"));
                yield onServerThread(server, () -> GtMultiblockOperations.layout(
                        controller.level(server), controller.position, previewIndex, parts));
            }
            case "build_gt_multiblock_from_me" -> {
                ResourceLocation kind = resourceId(request, "structure");
                int previewIndex = request.has("previewIndex") ? coordinate(request, "previewIndex") : 0;
                requireGt();
                requireAe2();
                BlockLocation controller = location(objectField(request, "controller"));
                BlockLocation meNode = location(objectField(request, "meNode"));
                var parts = multiblockParts(request);
                yield onServerThread(server, 25, () -> {
                    JsonObject result = GtMultiblockOperations.build(
                            controller.level(server), controller.position,
                            meNode.me(server), kind, previewIndex, parts);
                    LOGGER.info("Minecraft Automation MCP built {} at {} {} from ME {} {}", kind, controller.dimension,
                            controller.position, meNode.dimension, meNode.position);
                    return result;
                });
            }
            case "configure_gt_maintenance" -> {
                requireGt();
                ResourceLocation dimension = dimension(request);
                var targets = new LinkedHashSet<BlockPos>();
                for (JsonElement entry : batchArray(request, "positions", 64)) {
                    if (!targets.add(coordinates(batchObject(entry)))) {
                        throw new BridgeError("duplicate_position", "Each maintenance hatch must be unique");
                    }
                }
                String mainframe = optionalStringField(request, "mainframe");
                String token = optionalStringField(request, "expectedSourceToken");
                Float multiplier = request.has("multiplier") ? request.get("multiplier").getAsFloat() : null;
                Integer gravity = request.has("gravity") ? coordinate(request, "gravity") : null;
                if (mainframe != null) requireAe2();
                if (request.has("meNode") != (mainframe != null) || token != null && mainframe == null) {
                    throw new IllegalArgumentException("Supply meNode only and always with mainframe");
                }
                BlockLocation source = mainframe == null ? null : location(objectField(request, "meNode"));
                yield onServerThread(server, () -> GtMaintenanceConfiguration.apply(
                        targets.stream().map(pos -> GtMaintenanceConfiguration.inspect(
                                loadedLevel(server, dimension, pos), pos)).toList(),
                        multiplier, gravity, mainframe, source == null ? null : source.me(server), token));
            }
            case "service_gt_maintenance" -> {
                requireGt();
                requireAe2();
                BlockLocation hatch = location(objectField(request, "hatch"));
                BlockLocation meNode = location(objectField(request, "meNode"));
                String token = optionalStringField(request, "expectedSourceToken");
                yield onServerThread(server, () -> {
                    JsonObject result = GtMachineOperations.serviceMaintenance(
                            hatch.level(server), hatch.position,
                            meNode.me(server), token);
                    LOGGER.info("Minecraft Automation MCP serviced GT maintenance hatch {} using {} duct tape from ME {}",
                            hatch.position, result.get("tapeUsed").getAsInt(), meNode.position);
                    return result;
                });
            }
            case "creative_give" -> {
                requireAe2();
                BlockLocation site = location(request);
                String folder = stringField(request, "worldFolder");
                String requestId = stringField(request, "requestId");
                String kind = stringField(request, "kind");
                ResourceLocation id = resourceId(request, "id");
                long amount = positiveLongField(request, "amount");
                if (amount > Integer.MAX_VALUE) throw new IllegalArgumentException("Amount exceeds 2147483647");
                yield onCheatServerThread(server, permission, () -> {
                    if (!worldFolder(server).equals(folder))
                        throw new BridgeError("world_changed", "Refresh get_game_status");
                    return runBatchWrite(server, request, () -> {
                        JsonObject result = MeOperations.creativeGive(site.me(server), kind, id, amount);
                        LOGGER.info("Creative give {} in {} at {} {}: {} {} accepted {}/{}",
                                requestId, folder, site.dimension, site.position, kind, id, result.get("accepted"), amount);
                        return result;
                    });
                });
            }
            case "me_output_test" -> {
                requireGt();
                requireAe2();
                String action = stringField(request, "action");
                yield onCheatServerThread(server, permission, () -> {
                    if (!worldFolder(server).equals(stringField(request, "worldFolder")))
                        throw new BridgeError("world_changed", "Refresh get_game_status");
                    if ("build".equals(action)) {
                        if (outputTest != null) throw new BridgeError("already_built", "Clean up first");
                        outputTest = MeOutputTest.build(server.overworld(), position(request),
                                stringField(request, "variant"), coordinate(request, "count"));
                    }
                    if (outputTest == null) throw new BridgeError("no_test", "Build fixtures first");
                    switch (action) {
                        case "status", "build" -> {}
                        case "start" -> outputTest.start(stringField(request, "mode"),
                                coordinate(request, "ticks"), coordinate(request, "period"));
                        case "stop" -> outputTest.stop("stopped");
                        case "cleanup" -> {
                            outputTest.close();
                            var result = outputTest.status();
                            if (outputTest.removed()) outputTest = null;
                            return result;
                        }
                        default -> throw new IllegalArgumentException("Unknown action");
                    }
                    return outputTest.status();
                });
            }
            case "fission_test" -> {
                requireGt();
                String action=stringField(request,"action");
                yield onCheatServerThread(server, permission, () -> {
                    if (!"测试".equals(worldFolder(server))) throw new BridgeError("wrong_world","Only 测试");
                    if (("build".equals(action) || "build_auto".equals(action)) && fissionTests==null) {
                        fissionTests=FissionTest.build(server.overworld(), "build_auto".equals(action));
                    }
                    if (fissionTests==null) throw new BridgeError("not_built","Build fixtures first");
                    if ("start".equals(action)) FissionTest.start(fissionTests);
                    if ("stop".equals(action)) for(var test:fissionTests) test.stop("stopped");
                    JsonObject result=new JsonObject();
                    result.add("single",fissionTests[0].status());
                    if (fissionTests.length>1) result.add("blueprint",fissionTests[1].status());
                    return result;
                });
            }
            case "set_test_block" -> {
                BlockLocation site = location(request);
                BlockState expected = testState(stringField(request, "expected"));
                BlockState replacement = testState(stringField(request, "block"));
                TestTarget target = readTestTarget(TARGET_FILE);
                yield onCheatServerThread(server, permission, () -> setTestBlock(server, target, site.dimension, site.position, expected, replacement));
            }
            default -> throw new BridgeError("unknown_operation", "Unknown bridge operation");
        };
    }

    private JsonObject onCheatServerThread(MinecraftServer server, Permission permission, Supplier<JsonObject> action) {
        return onServerThread(server, () -> {
            requireCheatPermission(permission);
            return action.get();
        });
    }

    private static JsonObject meMachineSnapshot(MinecraftServer server, JsonObject request) {
        JsonObject result = new JsonObject();
        if (request.has("items")) {
            requireAe2();
            BlockLocation meNode = location(objectField(request, "meNode"));
            List<ResourceLocation> ids = new ArrayList<>();
            for (JsonElement entry : batchArray(request, "items", 128)) {
                JsonObject item = new JsonObject();
                item.add("id", entry);
                ids.add(resourceId(item, "id"));
            }
            try {
                result.add("items", MeOperations.contents(meNode.me(server), ids, AEItemKey.class, "item"));
            } catch (BridgeError exception) {
                result.add("itemsError", error(exception.code(), exception.getMessage()));
            }
        }
        if (request.has("machines")) {
            JsonArray machines = new JsonArray();
            for (JsonElement entry : batchArray(request, "machines", 32)) {
                JsonObject machine = batchObject(entry);
                BlockLocation site = location(machine);
                JsonObject row = itemLocation(site, legacyMachineLabel(machine));
                try {
                    row.add("state", ItemHandlerOperations.contents(site.level(server), site.position, site.side));
                } catch (BridgeError exception) {
                    row.add("error", error(exception.code(), exception.getMessage()));
                }
                machines.add(row);
            }
            result.add("machines", machines);
        }
        if (result.size() == 0) {
            throw new IllegalArgumentException("Supply items, machines, or both");
        }
        return result;
    }

    private static JsonArray batchArray(JsonObject request, String field, int limit) {
        JsonElement value = request.get(field);
        if (value == null || !value.isJsonArray()) {
            throw new IllegalArgumentException("Missing array: " + field);
        }
        JsonArray array = value.getAsJsonArray();
        if (array.isEmpty() || array.size() > limit) {
            throw new IllegalArgumentException("Invalid batch size: " + field);
        }
        return array;
    }

    private static JsonObject batchObject(JsonElement element) {
        if (!element.isJsonObject()) {
            throw new IllegalArgumentException("Batch entries must be objects");
        }
        return element.getAsJsonObject();
    }

    private static String legacyMachineLabel(JsonObject machine) {
        return machine.has("kind") ? stringField(machine, "kind") : null;
    }

    private static JsonObject itemLocation(BlockLocation site, String label) {
        JsonObject result = new JsonObject();
        if (label != null) {
            result.addProperty("kind", label);
        }
        result.addProperty("dimension", site.dimension.toString());
        result.add("position", positionJson(site.position));
        if (site.side != null) {
            result.addProperty("side", site.side.getName());
        }
        return result;
    }

    private JsonObject runBatchWrite(MinecraftServer server, JsonObject request, Supplier<JsonObject> write) {
        if (!request.has("requestId")) {
            return write.get();
        }
        UUID id = UUID.fromString(stringField(request, "requestId"));
        BatchReceipt receipt = batchReceipts.get(id);
        if (receipt != null) {
            if (!receipt.request.equals(request)) {
                throw new BridgeError("batch_request_conflict", "The request ID already identifies another batch");
            }
            return receipt.result;
        }
        JsonObject result;
        try {
            result = write.get();
        } catch (BridgeError | IllegalArgumentException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            LOGGER.error("Minecraft Automation MCP batch {} failed with an unknown outcome", id, exception);
            result = error("batch_outcome_unknown", "A step failed unexpectedly. Verify inventory and slots before submitting more writes.");
        }
        result.addProperty("requestId", id.toString());
        if (batchReceipts.size() == BATCH_RECEIPT_LIMIT) {
            batchReceipts.remove(batchReceipts.keySet().iterator().next());
        }
        batchReceipts.put(id, new BatchReceipt(request, result));
        return result;
    }

    private static JsonObject transferMachineBatch(MinecraftServer server, JsonObject request) {
        BlockLocation meNode = location(objectField(request, "meNode"));
        List<MachineTransfer> transfers = new ArrayList<>();
        for (JsonElement entry : batchArray(request, "transfers", Integer.MAX_VALUE)) {
            transfers.add(MachineTransfer.parse(batchObject(entry)));
        }
        var endpoint = meNode.me(server);
        var grid = endpoint.grid();
        var storage = grid.getStorageService().getInventory();
        var initial = storage.getAvailableStacks();
        appeng.api.stacks.AEKey[] sources = new appeng.api.stacks.AEKey[transfers.size()];
        JsonObject[] sourceErrors = new JsonObject[transfers.size()];
        for (int index = 0; index < transfers.size(); index++) {
            MachineTransfer transfer = transfers.get(index);
            if (transfer.toMachine) {
                try {
                    Class<? extends appeng.api.stacks.AEKey> keyType = transfer.fluid ? AEFluidKey.class : AEItemKey.class;
                    sources[index] = MeOperations.resolveMeStack(initial, keyType, transfer.resource, transfer.token);
                } catch (BridgeError exception) {
                    sourceErrors[index] = error(exception.code(), exception.getMessage());
                }
            }
        }

        JsonArray results = new JsonArray();
        for (int index = 0; index < transfers.size(); index++) {
            MachineTransfer transfer = transfers.get(index);
            JsonObject row = itemLocation(transfer.site, transfer.label);
            row.addProperty("index", index);
            row.addProperty("direction", transfer.toMachine ? "to_machine" : "from_machine");
            row.addProperty(transfer.fluid ? "fluid" : "item", transfer.resource.toString());
            if (!transfer.fluid && transfer.slot != null) {
                row.addProperty("slot", transfer.slot);
            }
            row.addProperty("requested", transfer.amount);
            if (sourceErrors[index] != null) {
                row.add("error", sourceErrors[index]);
            } else {
                try {
                    appeng.api.stacks.AEKey source = sources[index];
                    String token = source == null ? transfer.token : MeOperations.meToken(source);
                    var site = transfer.site;
                    if (transfer.fluid) {
                        row.add("transfer", MeFluidOperations.transfer(
                                site.level(server), site.position, site.side,
                                endpoint, !transfer.toMachine, transfer.resource, transfer.amount, token));
                    } else {
                        row.add("transfer", MeOperations.transfer(site.level(server), site.position, site.side,
                                endpoint, !transfer.toMachine,
                                transfer.resource, transfer.amount, transfer.slot, token));
                    }
                } catch (BridgeError exception) {
                    row.add("error", error(exception.code(), exception.getMessage()));
                }
            }
            results.add(row);
        }
        JsonObject result = new JsonObject();
        result.add("transfers", results);
        return result;
    }

    private record MachineTransfer(BlockLocation site, String label, boolean toMachine, boolean fluid, Integer slot,
                                   ResourceLocation resource, int amount, String token) {
        static MachineTransfer parse(JsonObject entry) {
            JsonObject machine = objectField(entry, "machine");
            boolean hasItem = entry.has("item");
            boolean hasFluid = entry.has("fluid");
            if (hasItem == hasFluid) {
                throw new IllegalArgumentException("Specify either 'item' or 'fluid' for each batch transfer");
            }
            int amount = coordinate(entry, "amount");
            if (amount < 1) {
                throw new IllegalArgumentException("Choose a positive transfer amount");
            }
            Integer slot = null;
            if (hasItem) {
                slot = coordinate(entry, "slot");
                if (slot < 0) {
                    throw new IllegalArgumentException("Choose a nonnegative slot");
                }
            }
            return new MachineTransfer(location(machine), legacyMachineLabel(machine),
                    transferDirection(stringField(entry, "direction"), "machine", "Invalid batch transfer direction"),
                    hasFluid, slot, resourceId(entry, hasFluid ? "fluid" : "item"), amount,
                    optionalStringField(entry, "expectedSourceToken"));
        }

    }

    private record BatchReceipt(JsonObject request, JsonObject result) {}

    private static JsonObject checkMultiblockBlocks(MinecraftServer server, JsonObject request) {
        ResourceLocation dimension = dimension(request);
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimension));
        if (level == null) {
            throw new BridgeError("unknown_dimension", "Dimension is unavailable: " + dimension);
        }
        Map<BlockPos, Block> expected = new LinkedHashMap<>();
        for (JsonElement entry : batchArray(request, "blocks", 1024)) {
            JsonObject row = batchObject(entry);
            BlockPos position = position(row);
            ResourceLocation id = resourceId(row, "block");
            if (!ForgeRegistries.BLOCKS.containsKey(id)) {
                throw new BridgeError("unknown_block", "Expected block ID is not registered: " + id);
            }
            if (expected.putIfAbsent(position, ForgeRegistries.BLOCKS.getValue(id)) != null) {
                throw new BridgeError("duplicate_position", "Provide each checked position only once");
            }
        }
        int matched = 0;
        JsonArray missing = new JsonArray();
        JsonArray mismatched = new JsonArray();
        JsonArray unavailable = new JsonArray();
        for (var entry : expected.entrySet()) {
            BlockPos position = entry.getKey();
            JsonObject row = new JsonObject();
            row.add("position", positionJson(position));
            row.addProperty("expected", ForgeRegistries.BLOCKS.getKey(entry.getValue()).toString());
            if (!level.isInWorldBounds(position) || !level.hasChunkAt(position)) {
                row.addProperty("reason", level.isInWorldBounds(position) ? "chunk_not_loaded" : "out_of_bounds");
                unavailable.add(row);
                continue;
            }
            BlockState actual = level.getBlockState(position);
            if (actual.is(entry.getValue())) {
                matched++;
            } else {
                row.addProperty("actual", ForgeRegistries.BLOCKS.getKey(actual.getBlock()).toString());
                (actual.isAir() ? missing : mismatched).add(row);
            }
        }
        JsonObject result = new JsonObject();
        result.addProperty("dimension", dimension.toString());
        result.addProperty("checked", expected.size() - unavailable.size());
        result.addProperty("matched", matched);
        result.add("missing", missing);
        result.add("mismatched", mismatched);
        result.add("unavailable", unavailable);
        return result;
    }

    private JsonObject onServerThread(MinecraftServer server, Supplier<JsonObject> action) {
        return onServerThread(server, 5, action);
    }

    private JsonObject onServerThread(MinecraftServer server, int completionTimeoutSeconds, Supplier<JsonObject> action) {
        CompletableFuture<JsonObject> result = new CompletableFuture<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        server.execute(() -> {
            if (System.nanoTime() - deadline >= 0) {
                result.completeExceptionally(new BridgeError("world_timeout", "Game server did not respond in time"));
                return;
            }
            try {
                if (activeWorld != server) {
                    throw new BridgeError("world_changed", "The singleplayer world changed");
                }
                result.complete(action.get());
            } catch (RuntimeException exception) {
                result.completeExceptionally(exception);
            }
        });
        try {
            return result.get(completionTimeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException exception) {
            throw new BridgeError("world_timeout", "Game server did not respond in time");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new BridgeError("bridge_interrupted", "Bridge request was interrupted");
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException(exception.getCause());
        }
    }

    private JsonObject reload(MinecraftServer server) {
        if (lastReload != null && "running".equals(lastReload.get("state").getAsString())) {
            throw new BridgeError("reload_in_progress", "Check lastReload in get_game_status before retrying");
        }
        JsonObject result = new JsonObject();
        result.addProperty("state", "running");
        result.addProperty("startedAt", java.time.Instant.now().toString());
        lastReload = result;
        long start = System.nanoTime();
        try {
            // Match ReloadCommand's pack discovery, including newly installed data packs.
            var repository = server.getPackRepository();
            var selected = new ArrayList<>(repository.getSelectedIds());
            repository.reload();
            var disabled = server.getWorldData().getDataConfiguration().dataPacks().getDisabled();
            for (String id : repository.getAvailableIds()) {
                if (!selected.contains(id) && !disabled.contains(id)) selected.add(id);
            }
            // 1.20.1 pumps pending tasks in reloadResources when called on the server thread.
            server.reloadResources(selected).join();
            result.addProperty("state", "completed");
            if (ModList.get().isLoaded("kubejs")) {
                addScriptDiagnostics(result);
            }
        } catch (RuntimeException failure) {
            LOGGER.warn("Server resource reload failed", failure);
            result.addProperty("state", "failed");
            result.addProperty("error", "Resource reload failed. Check the server log.");
        }
        result.addProperty("elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        if (activeWorld != server) throw new BridgeError("world_changed", "The singleplayer world changed");
        return result;
    }

    private static void addScriptDiagnostics(JsonObject result) {
        // KubeJS is optional and can report script errors without failing the reload future.
        try {
            Class<?> type = Class.forName("dev.latvian.mods.kubejs.util.ConsoleJS");
            Object console = type.getField("SERVER").get(null);
            int errors = ((java.util.Collection<?>) type.getField("errors").get(console)).size();
            int warnings = ((java.util.Collection<?>) type.getField("warnings").get(console)).size();
            result.addProperty("kubejsErrors", errors);
            result.addProperty("kubejsWarnings", warnings);
            if (errors > 0) result.addProperty("state", "script_errors");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            result.addProperty("kubejsDiagnostics", "unavailable");
        }
    }

    private JsonObject gameStatus(MinecraftServer server) {
        JsonObject status = new JsonObject();
        if (server != null && lastReload != null) status.add("lastReload", lastReload.deepCopy());
        status.addProperty("instanceId", instanceId);
        status.addProperty("connected", true);
        status.addProperty("worldLoaded", server != null);
        status.addProperty("minecraft", SharedConstants.getCurrentVersion().getName());
        status.addProperty("forge", ForgeVersion.getVersion());
        CheatPermissions cheatPermissions = CheatPermissions.read(PERMISSIONS_FILE);
        JsonObject permissions = new JsonObject();
        permissions.addProperty("allowTestFixtures", cheatPermissions.allowTestFixtures());
        permissions.addProperty("allowTestBlockWrites", cheatPermissions.allowTestBlockWrites());
        permissions.addProperty("allowCreativeGive", cheatPermissions.allowCreativeGive());
        permissions.addProperty("allowMeOutputTest", cheatPermissions.allowMeOutputTest());
        status.add("cheatPermissions", permissions);
        if (server != null) {
            status.addProperty("world", server.getWorldData().getLevelName());
            status.addProperty("worldFolder", worldFolder(server));
            status.add("mspt", MsptProfiler.stats(server.tickTimes));
            status.addProperty("doTraderSpawning", server.getGameRules().getBoolean(GameRules.RULE_DO_TRADER_SPAWNING));
            if (!server.getPlayerList().getPlayers().isEmpty()) {
                ServerPlayer player = server.getPlayerList().getPlayers().get(0);
                status.addProperty("dimension", player.serverLevel().dimension().location().toString());
                status.add("playerPosition", positionJson(player.blockPosition()));
            }
        }
        return status;
    }

    private JsonObject setWanderingTraderSpawning(MinecraftServer server, boolean enabled) {
        if (server != activeWorld) {
            throw new BridgeError("no_world", "Enter a singleplayer world first");
        }
        var rule = server.getGameRules().getRule(GameRules.RULE_DO_TRADER_SPAWNING);
        if (rule.get() != enabled) {
            rule.set(enabled, server);
            server.saveEverything(true, true, false);
        }
        return gameStatus(server);
    }

    private JsonObject setOverworldChunksToPlains(MinecraftServer server,
                                                 int minX, int maxX, int minZ, int maxZ) {
        if (server != activeWorld) {
            throw new BridgeError("no_world", "Enter a singleplayer world first");
        }
        if (minX < -1875000 || maxX > 1874999 || minZ < -1875000 || maxZ > 1874999
                || minX > maxX || minZ > maxZ || (long) (maxX - minX + 1) * (maxZ - minZ + 1) > 64) {
            throw new BridgeError("invalid_chunk_bounds", "Select between 1 and 64 Overworld chunks");
        }
        var level = server.overworld();
        var plains = level.registryAccess().registryOrThrow(Registries.BIOME).getHolderOrThrow(Biomes.PLAINS);
        var sampler = level.getChunkSource().randomState().sampler();
        List<ChunkAccess> chunks = new ArrayList<>();
        for (int z = minZ; z <= maxZ; z++) {
            for (int x = minX; x <= maxX; x++) {
                chunks.add(level.getChunk(x, z));
            }
        }
        for (ChunkAccess chunk : chunks) {
            chunk.fillBiomesFromNoise((x, y, z, climate) -> plains, sampler);
            chunk.setUnsaved(true);
        }
        level.getChunkSource().chunkMap.resendBiomesForChunks(chunks);
        JsonObject result = new JsonObject();
        result.addProperty("worldFolder", worldFolder(server));
        result.addProperty("biome", "minecraft:plains");
        result.addProperty("chunksUpdated", chunks.size());
        return result;
    }

    private static String worldFolder(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).normalize().getFileName().toString();
    }

    private static BlockLocation location(JsonObject data) {
        return new BlockLocation(dimension(data), position(data), optionalSide(data));
    }

    private static ServerLevel dimensionLevel(MinecraftServer server, ResourceLocation dimension) {
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimension));
        if (level == null) {
            throw new BridgeError("unknown_dimension", "Dimension is unavailable: " + dimension);
        }
        return level;
    }

    static ServerLevel loadedLevel(MinecraftServer server, ResourceLocation dimension, BlockPos position) {
        ServerLevel level = dimensionLevel(server, dimension);
        if (!level.isInWorldBounds(position)) {
            throw new BridgeError("out_of_bounds", "Position is outside world bounds");
        }
        if (!level.hasChunkAt(position)) {
            throw new BridgeError("chunk_not_loaded", "Position is in an unloaded chunk");
        }
        return level;
    }

    private static JsonObject loadExistingChunks(ServerLevel level, JsonArray requested) {
        var source = level.getChunkSource();
        var chunks = new LinkedHashSet<ChunkPos>();
        for (JsonElement element : requested) {
            if (!element.isJsonObject()) {
                throw new IllegalArgumentException("Invalid chunk coordinate");
            }
            JsonObject entry = element.getAsJsonObject();
            int x = coordinate(entry, "x");
            int z = coordinate(entry, "z");
            if (x < -1875000 || x >= 1875000 || z < -1875000 || z >= 1875000) {
                throw new IllegalArgumentException("Chunk is outside world bounds");
            }
            ChunkPos pos = new ChunkPos(x, z);
            if (!source.hasChunk(x, z) && source.chunkMap.read(pos).join()
                    .filter(tag -> ChunkStatus.FULL.equals(ChunkStatus.byName(tag.getString("Status"))))
                    .isEmpty()) {
                throw new BridgeError("chunk_not_generated", "The requested chunk is not fully generated: " + pos);
            }
            chunks.add(pos);
        }
        JsonArray loaded = new JsonArray();
        for (ChunkPos chunk : chunks) {
            source.addRegionTicket(TEMPORARY_CHUNK_TICKET, chunk, 0, chunk);
            level.getChunk(chunk.x, chunk.z);
            JsonObject entry = new JsonObject();
            entry.addProperty("x", chunk.x);
            entry.addProperty("z", chunk.z);
            loaded.add(entry);
        }
        JsonObject result = new JsonObject();
        result.add("loaded", loaded);
        result.addProperty("ticketTicks", TEMPORARY_CHUNK_TICKS);
        return result;
    }

    private static JsonObject removeBlock(ServerLevel level, BlockPos position, ResourceLocation expectedBlock) {
        BlockState state = level.getBlockState(position);
        ResourceLocation actualBlock = ForgeRegistries.BLOCKS.getKey(state.getBlock());
        if (!expectedBlock.equals(actualBlock)) {
            throw new BridgeError("block_changed", "Expected " + expectedBlock + " but found " + actualBlock);
        }
        if (state.isAir() || !state.getFluidState().isEmpty() || state.getDestroySpeed(level, position) < 0) {
            throw new BridgeError("block_not_removable", "The matched block cannot be removed by this tool");
        }
        if (!level.destroyBlock(position, true)) {
            throw new BridgeError("block_not_removed", "The game did not remove the matched block");
        }
        JsonObject output = blockInfo(level, position);
        output.addProperty("removed", actualBlock.toString());
        return output;
    }

    private static JsonObject blockInfo(ServerLevel level, BlockPos position) {
        BlockState state = level.getBlockState(position);
        JsonObject output = new JsonObject();
        output.addProperty("dimension", level.dimension().location().toString());
        output.add("position", positionJson(position));
        output.addProperty("block", ForgeRegistries.BLOCKS.getKey(state.getBlock()).toString());
        level.getBiome(position).unwrapKey().ifPresent(key -> output.addProperty("biome", key.location().toString()));
        JsonObject properties = new JsonObject();
        state.getValues().forEach((property, value) -> properties.addProperty(property.getName(), value.toString()));
        output.add("properties", properties);
        output.addProperty("hasBlockEntity", state.hasBlockEntity());
        return output;
    }

    private static TestTarget readTestTarget(Path path) {
        try {
            JsonObject target = GSON.fromJson(Files.readString(path), JsonObject.class);
            return new TestTarget(stringField(target, "worldFolder"), dimension(target), position(target));
        } catch (IOException | JsonParseException | IllegalArgumentException exception) {
            throw new BridgeError("test_target_unavailable", "Configure the test world and one permitted coordinate first");
        }
    }

    private static JsonObject setTestBlock(MinecraftServer server, TestTarget target, ResourceLocation dimension,
                                           BlockPos position, BlockState expected, BlockState replacement) {
        if (!target.worldFolder.equals(worldFolder(server)) ||
                !target.dimension.equals(dimension) || !target.position.equals(position)) {
            throw new BridgeError("test_target_denied", "World, dimension or position is outside the configured test target");
        }

        ServerLevel level = loadedLevel(server, dimension, position);
        BlockState before = level.getBlockState(position);
        if (!before.equals(expected)) {
            throw new BridgeError("block_changed", "Current block did not match the expected state: " + before);
        }
        boolean changed = !before.equals(replacement);
        if (changed && !level.setBlock(position, replacement, Block.UPDATE_ALL)) {
            throw new BridgeError("write_refused", "Minecraft did not apply the requested block state");
        }
        if (!level.getBlockState(position).equals(replacement)) {
            throw new BridgeError("write_mismatch", "The game reports a different block state after the write");
        }
        if (changed) {
            LOGGER.info("Minecraft Automation MCP test write in {} {} at {}: {} -> {}", target.worldFolder,
                    dimension, position, before, replacement);
        }
        JsonObject result = blockInfo(level, position);
        result.addProperty("changed", changed);
        return result;
    }

    private static BlockState testState(String state) {
        return switch (state) {
            case "minecraft:air" -> Blocks.AIR.defaultBlockState();
            case "minecraft:oak_log[axis=x]" -> Blocks.OAK_LOG.defaultBlockState().setValue(RotatedPillarBlock.AXIS, Direction.Axis.X);
            case "minecraft:oak_log[axis=y]" -> Blocks.OAK_LOG.defaultBlockState().setValue(RotatedPillarBlock.AXIS, Direction.Axis.Y);
            case "minecraft:oak_log[axis=z]" -> Blocks.OAK_LOG.defaultBlockState().setValue(RotatedPillarBlock.AXIS, Direction.Axis.Z);
            default -> throw new BridgeError("invalid_test_block", "Only air and an explicitly oriented oak log are accepted");
        };
    }

    private static ResourceLocation dimension(JsonObject data) {
        return resourceId(data, "dimension");
    }

    private static void requireGt() {
        if (!ModList.get().isLoaded("gtceu")) {
            throw new BridgeError("gt_unavailable", "GregTech CEu Modern is not loaded");
        }
    }

    private static Direction optionalSide(JsonObject data) {
        return optionalSide(data, "side");
    }

    private static Direction optionalSide(JsonObject data, String field) {
        return data.has(field) ? side(data, field) : null;
    }

    private static Direction side(JsonObject data) {
        return side(data, "side");
    }

    private static Direction side(JsonObject data, String field) {
        Direction side = Direction.byName(stringField(data, field));
        if (side == null) {
            throw new IllegalArgumentException("Invalid block side");
        }
        return side;
    }

    private static boolean transferDirection(String direction, String endpoint, String errorMessage) {
        boolean inbound = direction.equals("to_" + endpoint);
        if (!inbound && !direction.equals("from_" + endpoint)) {
            throw new IllegalArgumentException(errorMessage);
        }
        return inbound;
    }

    private static JsonArray craftingGrid(JsonObject request) {
        if (!request.has("grid") || !request.get("grid").isJsonArray()) {
            throw new IllegalArgumentException("Missing crafting grid");
        }
        return request.getAsJsonArray("grid");
    }

    static boolean booleanField(JsonObject data, String key) {
        if (!data.has(key) || !data.get(key).isJsonPrimitive() || !data.getAsJsonPrimitive(key).isBoolean()) {
            throw new IllegalArgumentException("Missing boolean: " + key);
        }
        return data.get(key).getAsBoolean();
    }

    private static void requireAe2() {
        if (!ModList.get().isLoaded("ae2")) {
            throw new BridgeError("ae2_unavailable", "Applied Energistics 2 is not loaded");
        }
    }

    static ResourceLocation resourceId(JsonObject data, String key) {
        ResourceLocation id = ResourceLocation.tryParse(stringField(data, key));
        if (id == null) {
            throw new IllegalArgumentException("Invalid resource ID: " + key);
        }
        return id;
    }

    private static JsonObject objectField(JsonObject data, String key) {
        if (data == null || !data.has(key) || !data.get(key).isJsonObject()) {
            throw new IllegalArgumentException("Missing object: " + key);
        }
        return data.getAsJsonObject(key);
    }

    private static Map<BlockPos, GtMultiblockOperations.Part> multiblockParts(JsonObject request) {
        if (!request.has("parts")) {
            return Map.of();
        }
        if (!request.get("parts").isJsonArray() || request.getAsJsonArray("parts").size() > 128) {
            throw new BridgeError("invalid_parts", "Specify at most 128 part substitutions");
        }
        var parts = new LinkedHashMap<BlockPos, GtMultiblockOperations.Part>();
        for (var element : request.getAsJsonArray("parts")) {
            if (!element.isJsonObject()) {
                throw new BridgeError("invalid_part", "Provide an offset and block for each part");
            }
            var part = element.getAsJsonObject();
            BlockPos offset = coordinates(objectField(part, "offset"));
            if (parts.putIfAbsent(offset, new GtMultiblockOperations.Part(
                    resourceId(part, "block"), optionalSide(part, "facing"))) != null) {
                throw new BridgeError("duplicate_part", "Choose distinct port offsets");
            }
        }
        return parts;
    }

    static BlockPos position(JsonObject data) {
        if (!data.has("position") || !data.get("position").isJsonObject()) {
            throw new IllegalArgumentException("Missing position");
        }
        return coordinates(data.getAsJsonObject("position"));
    }

    private static BlockPos coordinates(JsonObject coordinates) {
        return new BlockPos(coordinate(coordinates, "x"), coordinate(coordinates, "y"), coordinate(coordinates, "z"));
    }

    static long positiveLongField(JsonObject data, String key) {
        if (data == null || !data.has(key) || !data.get(key).isJsonPrimitive()
                || !data.getAsJsonPrimitive(key).isNumber()) {
            throw new IllegalArgumentException("Missing integer: " + key);
        }
        try {
            long value = data.get(key).getAsBigDecimal().longValueExact();
            if (value < 1) {
                throw new IllegalArgumentException("Specify a positive integer: " + key);
            }
            return value;
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("Invalid integer: " + key, exception);
        }
    }

    static int coordinate(JsonObject coordinates, String axis) {
        if (!coordinates.has(axis) || !coordinates.get(axis).isJsonPrimitive() ||
                !coordinates.getAsJsonPrimitive(axis).isNumber()) {
            throw new IllegalArgumentException("Missing coordinate: " + axis);
        }
        try {
            return coordinates.get(axis).getAsBigDecimal().intValueExact();
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("Invalid coordinate: " + axis, exception);
        }
    }

    static String optionalStringField(JsonObject data, String key) {
        return data != null && data.has(key) ? stringField(data, key) : null;
    }

    static String stringField(JsonObject data, String key) {
        if (data == null || !data.has(key) || !data.get(key).isJsonPrimitive() ||
                !data.getAsJsonPrimitive(key).isString() || data.get(key).getAsString().isBlank()) {
            throw new IllegalArgumentException("Missing string: " + key);
        }
        return data.get(key).getAsString();
    }

    static JsonObject positionJson(BlockPos position) {
        JsonObject json = new JsonObject();
        json.addProperty("x", position.getX());
        json.addProperty("y", position.getY());
        json.addProperty("z", position.getZ());
        return json;
    }

    private static JsonObject error(String code, String message) {
        JsonObject data = new JsonObject();
        data.addProperty("code", code);
        data.addProperty("message", message);
        return data;
    }

    private record BlockLocation(ResourceLocation dimension, BlockPos position, Direction side) {
        ServerLevel level(MinecraftServer server) {
            return loadedLevel(server, dimension, position);
        }

        MeOperations.Endpoint me(MinecraftServer server) {
            return new MeOperations.Endpoint(level(server), position, side);
        }
    }

    private record TestTarget(String worldFolder, ResourceLocation dimension, BlockPos position) {}

    static final class BridgeError extends RuntimeException {
        private final String code;

        BridgeError(String code, String message) {
            super(message);
            this.code = code;
        }

        String code() {
            return code;
        }
    }
}
