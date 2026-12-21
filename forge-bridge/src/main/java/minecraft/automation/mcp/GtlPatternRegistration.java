package minecraft.automation.mcp;

import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.GenericStack;
import appeng.crafting.pattern.AEProcessingPattern;
import com.google.common.collect.BiMap;
import com.gregtechceu.gtceu.common.item.IntCircuitBehaviour;
import net.minecraft.world.item.ItemStack;

import java.lang.reflect.Field;
import java.util.Set;

/** Read GTL's effective recipe without invoking getRealPattern, which mutates circuit caches. */
final class GtlPatternRegistration {
    private static final String BUFFER =
            "org.gtlcore.gtlcore.common.machine.multiblock.part.ae.MEPatternBufferPartMachine";

    private record Access(Field patterns, Field circuits) {}
    private static final Access UNAVAILABLE = new Access(null, null);

    // GTL is optional. Resolve only on a matching buffer, including the super buffer subclass.
    private static final ClassValue<Access> ACCESS = new ClassValue<>() {
        @Override
        protected Access computeValue(Class<?> type) {
            for (Class<?> base = type; base != null; base = base.getSuperclass()) {
                if (!BUFFER.equals(base.getName())) continue;
                try {
                    Field patterns = base.getDeclaredField("patternSlotMap");
                    Field circuits = base.getDeclaredField("patternCircuitConfigs");
                    if (patterns.trySetAccessible() && circuits.trySetAccessible()) {
                        return new Access(patterns, circuits);
                    }
                } catch (NoSuchFieldException | SecurityException ignored) {
                    // Older versions retain the original exact-definition check.
                }
                break;
            }
            return UNAVAILABLE;
        }
    };

    static boolean supports(Object container) {
        return container != null && ACCESS.get(container.getClass()) != UNAVAILABLE;
    }

    static boolean matches(Object container, int slot, AEProcessingPattern original, Set<AEItemKey> definitions) {
        Access access = ACCESS.get(container.getClass());
        try {
            // GTL publishes patternSlotMap.keySet(). Its inverse excludes shadowed duplicates.
            if (!(access.patterns().get(container) instanceof BiMap<?, ?> patterns)
                    || !(patterns.inverse().get(slot) instanceof IPatternDetails registered)
                    || !(access.circuits().get(container) instanceof int[] circuits)
                    || slot < 0 || slot >= circuits.length) {
                return false;
            }
            // The caller checks the original encoded stack. GTL can strip circuits, virtual
            // ingredients and byproducts before publishing the effective definition to AE2.
            return definitions.contains(registered.getDefinition())
                    && circuits[slot] == circuitOf(original);
        } catch (IllegalAccessException | RuntimeException ignored) {
            return false;
        }
    }

    private static int circuitOf(AEProcessingPattern original) {
        for (GenericStack input : original.getSparseInputs()) {
            if (input != null && input.what() instanceof AEItemKey key) {
                ItemStack stack = key.toStack();
                if (IntCircuitBehaviour.isIntegratedCircuit(stack)) {
                    return IntCircuitBehaviour.getCircuitConfiguration(stack);
                }
            }
        }
        return -1;
    }
}
