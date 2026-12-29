package minecraft.automation.mcp;

import appeng.api.config.Actionable;
import appeng.api.crafting.PatternDetailsHelper;
import appeng.api.inventories.InternalInventory;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.GenericStack;
import appeng.api.storage.MEStorage;
import appeng.blockentity.storage.DriveBlockEntity;
import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.capability.recipe.IO;
import com.gregtechceu.gtceu.api.capability.recipe.ItemRecipeCapability;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import com.gregtechceu.gtceu.api.machine.multiblock.WorkableElectricMultiblockMachine;
import com.gregtechceu.gtceu.api.recipe.GTRecipe;
import com.gregtechceu.gtceu.api.recipe.ingredient.SizedIngredient;
import com.gregtechceu.gtceu.common.machine.multiblock.part.EnergyHatchPartMachine;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraftforge.registries.ForgeRegistries;

import java.lang.reflect.Method;
import java.util.*;
import java.util.function.BooleanSupplier;

// One isolated, channel-powered grid per smelter. No player inventory or main grid.
final class MeOutputTest {
    private static final Map<String,String> OUTPUTS = Map.of(
            "normal","gtmthings:me_export_buffer", "extended","gtceu:me_extended_export_buffer",
            "async","gtceu:me_extended_async_export_buffer","super","gtladditions:me_super_pattern_buffer");
    private static final int BATCH = 64;
    private final ServerLevel level;
    private final String variant;
    private final MeCraftingOperations craft = new MeCraftingOperations();
    private final List<Rig> rigs = new ArrayList<>();
    private final Map<BlockPos,Block> plan = new LinkedHashMap<>();
    private final Map<BlockPos,BlockEntity> placed = new LinkedHashMap<>();
    private final List<Long> samples = new ArrayList<>(), delays = new ArrayList<>();
    private final GTRecipe recipe;
    private final Method route;
    private final AEItemKey key = AEItemKey.of(Items.STONE);
    private final IActionSource source = IActionSource.empty();
    private String state = "built", mode = "";
    private int age, time, duration, period, issued, returned;
    private boolean running;
    private long dispatchNanos;

    private MeOutputTest(ServerLevel level, String variant) {
        this.level = level;
        this.variant = variant;
        // The output-only path reads only ingredientActions from the recipe.
        recipe = level.getServer().getRecipeManager().getRecipes().stream()
                .filter(GTRecipe.class::isInstance).map(GTRecipe.class::cast)
                .filter(r -> r.ingredientActions == null || r.ingredientActions.isEmpty())
                .findFirst().orElseThrow(() -> new BridgeError("missing_recipe","No GT recipe"));
        try {
            route = Arrays.stream(Class.forName("org.gtlcore.gtlcore.api.recipe.RecipeRunner").getDeclaredMethods())
                    .filter(m -> m.getName().equals("handleContentsInternal") && m.getParameterCount()==7)
                    .findFirst().orElseThrow();
            route.setAccessible(true);
        } catch (ReflectiveOperationException | NoSuchElementException e) {
            throw new BridgeError("unsupported_gtl","GTL recipe dispatch unavailable");
        }
    }

    private void add(BlockPos pos, String id) {
        Block block = ForgeRegistries.BLOCKS.getValue(ResourceLocation.tryParse(id));
        if (block == null || block == Blocks.AIR) throw new BridgeError("missing_block",id);
        plan.put(pos,block);
    }

    static MeOutputTest build(ServerLevel level, BlockPos pos, String variant, int count) {
        if (count<1 || count>16 || !(OUTPUTS.containsKey(variant) ||
                Set.of("super_normal","super_extended","super_async").contains(variant)))
            throw new IllegalArgumentException();
        var test = new MeOutputTest(level,variant);
        for (int i=0; i<count; i++) {
            BlockPos p = pos.offset(i%4*6,0,i/4*8);
            for (BlockPos q:BlockPos.betweenClosed(p.offset(-2,-1,-3),p.offset(2,3,3))) {
                if (!level.isInWorldBounds(q) || !level.hasChunkAt(q) || !level.getBlockState(q).is(Blocks.AIR))
                    throw new BridgeError("site_not_clear",q.toString());
            }
            test.rigs.add(test.new Rig(p));
        }
        try {
            for (var e:test.plan.entrySet()) {
                var p=e.getKey();
                var s=e.getValue().defaultBlockState();
                var facing = e.getValue()==ForgeRegistries.BLOCKS.getValue(ResourceLocation.tryParse("gtceu:lv_muffler_hatch"))
                        ? Direction.UP : Direction.NORTH;
                for (var prop:s.getProperties())
                    if (prop instanceof DirectionProperty d && d.getName().equals("facing") && d.getPossibleValues().contains(facing))
                        s=s.setValue(d,facing);
                if (!level.getBlockState(p).is(Blocks.AIR) || !level.setBlock(p,s,Block.UPDATE_ALL))
                    throw new BridgeError("placement_failed",p.toString());
                test.placed.put(p,level.getBlockEntity(p));
                var machine=MetaMachine.getMachine(level,p);
                if (machine!=null && machine.getFrontFacing()!=facing
                        && machine.isFacingValid(facing)) machine.setFrontFacing(facing);
            }
            for (var r:test.rigs) r.bind();
            return test;
        } catch (RuntimeException | LinkageError e) {
            test.close();
            throw new BridgeError("test_build_failed",e.toString());
        }
    }

    private final class Rig {
        final BlockPos p;
        final MeOperations.Endpoint endpoint;
        final Deque<Integer> pending = new ArrayDeque<>();
        WorkableElectricMultiblockMachine machine;
        EnergyHatchPartMachine power;
        InternalInventory patterns;
        MEStorage inventory;
        UUID order;
        long seen;

        Rig(BlockPos p) {
            this.p=p;
            endpoint=new MeOperations.Endpoint(level,p.offset(1,0,-1),null);
            for (int y=0;y<3;y++) for(int x=-1;x<=1;x++) for(int z=0;z<3;z++) {
                if (x==0 && (y==1 && z==1 || y==0 && z==0)) continue;
                add(p.offset(x,y,z),y==1 ? "gtceu:cupronickel_coil_block":"gtceu:heatproof_machine_casing");
            }
            add(p.offset(0,2,0),"gtceu:auto_maintenance_hatch");
            add(p.offset(0,2,1),"gtceu:lv_muffler_hatch");
            add(p.offset(0,0,2),"gtceu:iv_energy_input_hatch");
            add(p.west(),variant.startsWith("super_") ? OUTPUTS.get("super") : "gtceu:lv_input_bus");
            add(p.east(),OUTPUTS.get(variant.replace("super_","")));
            add(p.north(),"ae2:controller");
            add(p.east().north(),"ae2:drive");
            if (variant.startsWith("super_")) add(p.west().north(),"ae2:drive");
            add(p.north(2),"ae2:creative_energy_cell");
            add(p.north().above(),"ae2:16k_crafting_storage");
            add(p,"gtceu:multi_smelter");
        }

        void bind() {
            machine=(WorkableElectricMultiblockMachine)MetaMachine.getMachine(level,p);
            if (!machine.checkPatternWithLock()) throw new BridgeError("not_formed",p.toString());
            power=(EnergyHatchPartMachine)MetaMachine.getMachine(level,p.south(2));
            machine.getRecipeLogic().setWorkingEnabled(false);
            var drive=(DriveBlockEntity)level.getBlockEntity(endpoint.position());
            var cell=Objects.requireNonNull(ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse("ae2:item_storage_cell_256k")));
            drive.getInternalInventory().setItemDirect(0,new ItemStack(cell));
        }

        void ready() {
            if (!machine.isFormed()) throw new BridgeError("not_formed",p.toString());
            var grid=endpoint.grid();
            if (grid!=new MeOperations.Endpoint(level,p.east(),null).grid() ||
                    variant.startsWith("super_") && grid!=new MeOperations.Endpoint(level,p.west(),null).grid())
                throw new BridgeError("grid_mismatch",p.toString());
            inventory=grid.getStorageService().getInventory();
            if ("orders".equals(mode) && patterns==null) {
                var target=variant.equals("super") ? p.east():p.west();
                var slots=MeCraftingOperations.singleContainerAt(level,target,null).getTerminalPatternInventory();
                var input=AEItemKey.of(Items.COBBLESTONE);
                var encoded=PatternDetailsHelper.encodeProcessingPattern(
                        new GenericStack[]{new GenericStack(input,1)},new GenericStack[]{new GenericStack(key,1)});
                if (!slots.insertItem(0,encoded,false).isEmpty()) throw new BridgeError("pattern_failed",p.toString());
                patterns=slots;
                if (inventory.insert(input,8192,Actionable.MODULATE,source)!=8192)
                    throw new BridgeError("supply_failed",p.toString());
            }
            pending.clear();
            seen=stock();
            machine.getRecipeLogic().setWorkingEnabled("orders".equals(mode));
        }

        long stock() {
            return inventory.extract(key,Long.MAX_VALUE,Actionable.SIMULATE,source);
        }

        void step() throws ReflectiveOperationException {
            boolean orders="orders".equals(mode);
            if (orders) {
                var energy=power.energyContainer;
                energy.changeEnergy(energy.getEnergyCapacity()-energy.getEnergyStored());
                if (order!=null) {
                    // Standalone AE job links may stay "running" after the CPU releases
                    // the result. Only count a delivery once the new item is in this grid.
                    long now=stock();
                    if (now==seen+1) {
                        seen=now;
                        order=null;
                        complete();
                    } else if (now!=seen) {
                        throw new IllegalStateException("Unexpected order stock at "+p);
                    } else if (time-pending.getFirst()>200) {
                        throw new IllegalStateException("Order stalled: "+craft.status(order,false));
                    }
                }
            } else if (!pending.isEmpty()) {
                long current=stock();
                if (current<seen || current>seen+(long)pending.size()*BATCH)
                    throw new IllegalStateException("Unexpected stock at "+p);
                while (current-seen>=BATCH) { seen+=BATCH; complete(); }
            }
            if (time>=duration || time%period!=0 || (!"passive".equals(mode) && !pending.isEmpty())) return;
            if (orders) {
                order=UUID.randomUUID();
                craft.order(endpoint,order,ResourceLocation.tryParse("minecraft:stone"),null,null,1,null);
            } else {
                var outputs=new Reference2ObjectOpenHashMap<Object,List<Object>>();
                outputs.put(ItemRecipeCapability.CAP,new ArrayList<>(List.of(SizedIngredient.create(new ItemStack(Items.STONE,BATCH)))));
                long start=System.nanoTime();
                boolean ok=(boolean)route.invoke(null,IO.OUT,recipe,machine,outputs,false,null,null);
                dispatchNanos+=System.nanoTime()-start;
                if (!ok) throw new IllegalStateException("Rejected output at "+p);
            }
            pending.addLast(time);
            issued++;
        }

        void complete() {
            delays.add((long)(time-pending.removeFirst()));
            returned++;
        }
    }

    void start(String mode,int ticks,int period) {
        if (running || !state.equals("built")) throw new BridgeError("rebuild","Use a fresh fixture per run");
        if (!Set.of("idle","passive","chained","orders").contains(mode) || ticks<100 || ticks>6000 ||
                period<1 || period>200 || mode.equals("orders") && !variant.startsWith("super"))
            throw new IllegalArgumentException();
        this.mode=mode;
        this.duration=ticks;
        this.period=period;
        checkSite();
        try {
            for (var r:rigs) r.ready();
            time=-80;
            running=true;
            state="warming";
        } catch (RuntimeException e) {
            stop("setup failed");
            throw e;
        }
    }

    private void checkSite() {
        for (var e:placed.entrySet()) {
            var p=e.getKey();
            if (!level.hasChunkAt(p) || level.getBlockEntity(p)!=e.getValue() || !level.getBlockState(p).is(plan.get(p)))
                throw new BridgeError("site_changed",p.toString());
        }
    }

    void tick(BooleanSupplier enabled) {
        if (placed.isEmpty()) return;
        try {
            if (++age%20==0 && !enabled.getAsBoolean()) { close(); return; }
            if (!running) return;
            if ("orders".equals(mode)) craft.tick();
            if (time%40==0) checkSite();
            if (time<0) { time++; return; }
            var server=level.getServer();
            if (time>0 && time<=duration)
                samples.add(server.tickTimes[Math.floorMod(server.getTickCount()-1,server.tickTimes.length)]);
            state=time<duration?"running":"draining";
            if (!"idle".equals(mode)) for (var r:rigs) r.step();
            if (time>=duration && issued==returned) stop("completed");
            else if (time>=duration+400) stop("timeout");
            else time++;
        } catch (Exception | LinkageError e) {
            stop("error: "+(e.getCause()==null?e:e.getCause()));
        }
    }

    void stop(String reason) {
        running=false;
        state=reason;
        for (var r:rigs) {
            try {
                if (r.order!=null) { craft.status(r.order,true); r.order=null; }
                if (r.machine!=null && level.hasChunkAt(r.p) && MetaMachine.getMachine(level,r.p)==r.machine)
                    r.machine.getRecipeLogic().setWorkingEnabled(false);
            } catch (RuntimeException e) { state="stop failed: "+e; }
        }
    }

    boolean removed() { return placed.isEmpty(); }

    void close() {
        stop("cleaned");
        for (var r:rigs) if (r.patterns!=null) {
            var p=variant.equals("super") ? r.p.east():r.p.west();
            if (level.hasChunkAt(p) && level.getBlockEntity(p)==placed.get(p)) {
                try { r.patterns.setItemDirect(0,ItemStack.EMPTY); }
                catch (RuntimeException e) { state="pattern cleanup failed: "+e; }
            }
        }
        craft.clear();
        var positions=new ArrayList<>(placed.keySet());
        Collections.reverse(positions);
        for (var p:positions) {
            try {
                if (!level.hasChunkAt(p) || level.getBlockEntity(p)!=placed.get(p) ||
                        !level.getBlockState(p).is(plan.get(p))) continue;
                if (placed.get(p) instanceof DriveBlockEntity drive)
                    drive.getInternalInventory().setItemDirect(0,ItemStack.EMPTY);
                if (level.setBlock(p,Blocks.AIR.defaultBlockState(),Block.UPDATE_ALL | Block.UPDATE_SUPPRESS_DROPS))
                    placed.remove(p);
            } catch (RuntimeException e) { state="cleanup failed: "+e; }
        }
        if (!removed()) state="cleanup incomplete";
    }

    static void stats(JsonObject result,String name,List<Long> data,double scale) {
        if (data.isEmpty()) return;
        var sorted=data.stream().mapToLong(Long::longValue).sorted().toArray();
        result.addProperty(name+"Mean",Arrays.stream(sorted).average().orElseThrow()/scale);
        result.addProperty(name+"P95",sorted[(int)Math.ceil(sorted.length*0.95)-1]/scale);
        result.addProperty(name+"Max",sorted[sorted.length-1]/scale);
    }

    JsonObject status() {
        var result=new JsonObject();
        result.addProperty("state",state);
        result.addProperty("variant",variant);
        result.addProperty("count",rigs.size());
        result.addProperty("blocks",placed.size());
        result.addProperty("mode",mode);
        result.addProperty("time",time);
        result.addProperty("period",period);
        result.addProperty("samples",samples.size());
        result.addProperty("issued",issued);
        result.addProperty("returned",returned);
        if (dispatchNanos>0 && issued>0) result.addProperty("dispatchUsPerBatch",dispatchNanos/1000.0/issued);
        stats(result,"mspt",samples,1_000_000);
        stats(result,"delayTicks",delays,1);
        return result;
    }
}

