package minecraft.automation.mcp;

import com.google.gson.JsonObject;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import com.gregtechceu.gtceu.api.machine.multiblock.WorkableElectricMultiblockMachine;
import com.gregtechceu.gtceu.common.machine.multiblock.part.*;
import com.lowdragmc.lowdraglib.side.fluid.FluidStack;
import minecraft.automation.mcp.MinecraftAutomationBridge.BridgeError;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.registries.ForgeRegistries;
import java.util.*;

// Two fixed fixtures. Only inventories created by this session are supplied.
final class FissionTest {
    // Interior of 裂变.txt in Y,Z,X order. 3=cooler, 4=fuel.
    private static final String[] PLAN = {
        "3333333 3333333 3334333 3343433 3334333 3333333 3333333",
        "4343434 3434343 4343434 3434343 4343434 3434343 4343434",
        "3434343 4343434 3434343 4333334 3434343 4343434 3434343",
        "4343434 3434343 4343434 3344433 4343434 3434343 4343434",
        "3434343 4343434 3434343 4333334 3434343 4343434 3434343",
        "4343434 3434343 4343434 3434343 4343434 3434343 4343434",
        "3333333 3333333 3334333 3343433 3334333 3333333 3333333",
    };
    private static final String[] PARTS = {"iv_input_bus", "iv_output_bus", "uhv_huge_input_hatch",
            "uhv_huge_output_hatch", "iv_energy_input_hatch", "maintenance_hatch"};
    private final ServerLevel level;
    private final BlockPos origin;
    private final boolean single, automatic;
    private WorkableElectricMultiblockMachine machine;
    private ItemBusPartMachine input, output;
    private FluidHatchPartMachine water, steam;
    private EnergyHatchPartMachine power;
    private int idle;
    private long ticks, used, peak, first, last, workingTicks;
    private int rods, minHeat = Integer.MAX_VALUE, maxHeat, maxParallel;
    private boolean running;
    private String reason = "idle";

    FissionTest(ServerLevel level, boolean single, boolean automatic) {
        this.level = level;
        this.single = single;
        this.automatic = automatic;
        origin = new BlockPos(single ? -23 : 7, 1, automatic ? 4 : -12);
    }

    private BlockPos part(int n) { return origin.offset(n < 3 ? n - 3 : n - 2, 0, 0); }

    private static BlockState state(String id) {
        Block b = ForgeRegistries.BLOCKS.getValue(ResourceLocation.tryParse(id));
        if (b == null || b == Blocks.AIR) throw new BridgeError("missing_block", id);
        var s = b.defaultBlockState();
        for (var p : s.getProperties()) {
            if (p instanceof net.minecraft.world.level.block.state.properties.DirectionProperty direction
                    && p.getName().equals("facing")) return s.setValue(direction, Direction.NORTH);
        }
        return s;
    }

    void plan(Map<BlockPos, BlockState> blocks) {
        for (int y=0; y<=8; y++) for (int z=0; z<=8; z++) for (int x=0; x<=8; x++) {
            var pos = origin.offset(x-4,y,z);
            if (!level.hasChunkAt(pos) || !level.getBlockState(pos).is(Blocks.AIR))
                throw new BridgeError("site_not_empty", pos.toString());
            String id;
            if (y==0 || y==8 || ((x==0 || x==8) && (z==0 || z==8))) id="gtlcore:fission_reactor_casing";
            else if (z==0 || z==8 || x==0 || x==8) id="gtceu:laminated_glass";
            else if (!single) id=PLAN[y-1].charAt((z-1)*8+x-1)=='4' ? "gtlcore:fission_fuel_assembly" : "gtlcore:cooler";
            else if (x==4 && y==4 && z==4) id="gtlcore:fission_fuel_assembly";
            else if ((x+y+z)%2==1) id="gtlcore:cooler";
            else continue;
            blocks.put(pos,state(id));
        }
        for (int i=0;i<PARTS.length;i++) blocks.put(part(i),state("gtceu:"+PARTS[i]));
        if (automatic) {
            blocks.put(part(4),state("gtmthings:creative_energy_hatch"));
            blocks.put(part(5),state("gtceu:auto_maintenance_hatch"));
        }
        blocks.remove(origin);
        blocks.put(origin,state("gtceu:fission_reactor"));
    }

    static FissionTest[] build(ServerLevel level, boolean automatic) {
        var tests = automatic ? new FissionTest[]{new FissionTest(level,true,true)}
                : new FissionTest[]{new FissionTest(level,true,false),new FissionTest(level,false,false)};
        var blocks = new LinkedHashMap<BlockPos,BlockState>();
        for (var t:tests) t.plan(blocks);
        var placed = new ArrayList<BlockPos>();
        try {
            for (var e:blocks.entrySet()) {
                if (!level.getBlockState(e.getKey()).is(Blocks.AIR) || !level.setBlock(e.getKey(), e.getValue(), Block.UPDATE_ALL))
                    throw new BridgeError("placement_failed",e.getKey().toString());
                placed.add(e.getKey());
            }
            for (var t:tests) t.bind();
            return tests;
        } catch (RuntimeException ex) {
            Collections.reverse(placed);
            for (var p:placed) level.setBlock(p,Blocks.AIR.defaultBlockState(),Block.UPDATE_ALL);
            throw ex;
        }
    }

    private void bind() {
        machine=(WorkableElectricMultiblockMachine)MetaMachine.getMachine(level,origin);
        if (!machine.checkPatternWithLock()) throw new BridgeError("pattern_failed",origin+" "+machine.getFrontFacing());
        input=(ItemBusPartMachine)MetaMachine.getMachine(level,part(0));
        output=(ItemBusPartMachine)MetaMachine.getMachine(level,part(1));
        water=(FluidHatchPartMachine)MetaMachine.getMachine(level,part(2));
        steam=(FluidHatchPartMachine)MetaMachine.getMachine(level,part(3));
        if (automatic) {
            var creative=MetaMachine.getMachine(level,part(4));
            try {
                // GTMThings defaults to zero output. Match the original IV hatch rating.
                var voltage=creative.getClass().getDeclaredField("voltage");
                voltage.setAccessible(true);
                voltage.setLong(creative,8192L);
            } catch (ReflectiveOperationException ex) {
                throw new BridgeError("unsupported_hatch", "Cannot configure creative energy hatch");
            }
        } else {
            power=(EnergyHatchPartMachine)MetaMachine.getMachine(level,part(4));
            ((MaintenanceHatchPartMachine)MetaMachine.getMachine(level,part(5))).fixAllMaintenanceProblems();
        }
        machine.getRecipeLogic().setWorkingEnabled(false);
    }

    private int read(String name) {
        try {
            var f=machine.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.getInt(machine);
        } catch (ReflectiveOperationException ex) {throw new BridgeError("no_metric",name);}
    }

    private int batchSize() { return automatic ? 64 : (single ? 32 : 127); }

    private void check() {
        if (!machine.isFormed() || read("fuel")!=(single?1:127) || read("cooler")!=(single?172:216)
                || water.tank.getTankCapacity(0)<1_500_000 || !reason.equals("idle"))
            throw new BridgeError("not_ready",origin.toString());
        var inv=input.getInventory();
        for(int i=0;i<inv.getSlots();i++) if(!inv.getStackInSlot(i).isEmpty())
            throw new BridgeError("input_not_empty",origin.toString());
    }

    static void start(FissionTest[] pair) {
        for(var t:pair) t.check();
        var item=ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse("kubejs:reactor_mox_quad"));
        if (item==null || new ItemStack(item).isEmpty()) throw new BridgeError("missing_item","MOX");
        for(var t:pair) {
            t.supply();
            int n=t.batchSize();
            var inv=t.input.getInventory();
            for(int i=0;n>0 && i<inv.getSlots();i++) {
                int count=Math.min(n,item.getMaxStackSize());
                inv.setStackInSlot(i,new ItemStack(item,count));
                n-=count;
            }
            if(n!=0) throw new BridgeError("bus_too_small","MOX");
            t.running=true;
            t.reason="running";
            t.machine.getRecipeLogic().setWorkingEnabled(true);
        }
    }

    private void supply() {
        long missing=1_500_000-water.tank.getFluidInTank(0).getAmount();
        if(missing>0) water.tank.setFluidInTank(0,FluidStack.create(Objects.requireNonNull(
                ForgeRegistries.FLUIDS.getValue(ResourceLocation.tryParse("gtceu:distilled_water"))),1_500_000));
        if(!steam.tank.getFluidInTank(0).isEmpty()) steam.tank.setFluidInTank(0,FluidStack.empty());
        if(automatic) return;
        var e=power.energyContainer;
        e.changeEnergy(e.getEnergyCapacity()-e.getEnergyStored());
    }

    void stop(String message) {
        running=false;
        reason=message;
        machine.getRecipeLogic().setWorkingEnabled(false);
    }

    void tick() {
        if(!running) return;
        try {
            if(!level.hasChunkAt(origin) || !machine.isFormed() || MetaMachine.getMachine(level,origin)!=machine
                    || read("heat")>500 || ++ticks>45000) { stop("guard");return; }
            long consumption=1_500_000-water.tank.getFluidInTank(0).getAmount();
            used+=consumption;
            peak=Math.max(peak,consumption);
            supply();
            if(machine.getRecipeLogic().isWorking()) {
                idle=0;
                workingTicks++;
                int h=read("heat");
                minHeat=Math.min(h,minHeat);
                maxHeat=Math.max(h,maxHeat);
                maxParallel=Math.max(maxParallel,read("parallel"));
            }
            if (++idle>400) {stop("idle_timeout");return;}
            int count=0;
            var inv=output.getInventory();
            for(int i=0;i<inv.getSlots();i++) count+=inv.getStackInSlot(i).getCount();
            if(count>rods) {
                if(first==0) first=ticks;
                last=ticks;
                rods=count;
                if(rods>=batchSize()) stop("complete");
            }
        } catch(RuntimeException ex) { running=false;reason=ex.toString();machine.getRecipeLogic().setWorkingEnabled(false); }
    }

    JsonObject status() {
        var result=GtMachineOperations.nativeStatus(level,origin);
        result.remove("parts");
        for(String s:List.of("heat","fuel","cooler","heatAdjacent","coolerAdjacent","parallel","damaged"))
            result.addProperty(s,read(s));
        result.addProperty("state",reason);
        result.addProperty("capacity",water.tank.getTankCapacity(0));
        result.addProperty("ticks",ticks);
        result.addProperty("workingTicks",workingTicks);
        result.addProperty("output",rods);
        result.addProperty("firstTick",first);
        result.addProperty("lastTick",last);
        result.addProperty("maxParallel",maxParallel);
        result.addProperty("minHeat",workingTicks==0?0:minHeat);
        result.addProperty("maxHeat",maxHeat);
        result.addProperty("waterMB",used);
        result.addProperty("peakMB",peak);
        return result;
    }
}

