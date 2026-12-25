package com.altnoir.mementoinabyss.infrastructure.worldgen.density;

import java.util.IdentityHashMap;
import java.util.Map;
import lombok.Getter;
import lombok.experimental.Accessors;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;

/** A named graph boundary with immutable, precomputed structural metadata. */
public final class DensityGraphNode implements DensityFunction {
    private record Mapping(Visitor visitor, Map<DensityGraphNode, DensityFunction> values) {}

    private static final ThreadLocal<Mapping> MAPPING = new ThreadLocal<>();
    public static final KeyDispatchDataCodec<DensityGraphNode> CODEC =
            KeyDispatchDataCodec.of(
                    DensityFunction.HOLDER_HELPER_CODEC
                            .fieldOf("argument")
                            .xmap(DensityGraphNode::new, DensityGraphNode::argument));

    @Getter
    @Accessors(fluent = true)
    private final DensityFunction argument;

    private final int hash;
    private final double min, max;

    public DensityGraphNode(DensityFunction argument) {
        this.argument = argument;
        this.hash = 31 * DensityGraphNode.class.hashCode() + argument.hashCode();
        this.min = argument.minValue();
        this.max = argument.maxValue();
    }

    @Override
    public double compute(FunctionContext context) {
        return argument.compute(context);
    }

    @Override
    public void fillArray(double[] output, ContextProvider provider) {
        argument.fillArray(output, provider);
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        Mapping mapping = MAPPING.get();
        if (mapping == null || mapping.visitor() != visitor) return mapGraph(this, visitor);
        DensityFunction known = mapping.values().get(this);
        if (known != null) return known;
        DensityFunction result = visitor.apply(new DensityGraphNode(argument.mapAll(visitor)));
        mapping.values().put(this, result);
        return result;
    }

    // Sibling cave, floor and tongue branches refer to the same named subgraphs.
    // Scope the identity table to their common root, never to a worker's lifetime.
    static DensityFunction mapGraph(DensityFunction root, Visitor visitor) {
        Mapping previous = MAPPING.get();
        if (previous != null && previous.visitor() == visitor) return root.mapAll(visitor);
        MAPPING.set(new Mapping(visitor, new IdentityHashMap<>()));
        try {
            return root.mapAll(visitor);
        } finally {
            if (previous == null) MAPPING.remove();
            else MAPPING.set(previous);
        }
    }

    @Override
    public double minValue() {
        return min;
    }

    @Override
    public double maxValue() {
        return max;
    }

    @Override
    public KeyDispatchDataCodec<DensityGraphNode> codec() {
        return CODEC;
    }

    @Override
    public int hashCode() {
        return hash;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof DensityGraphNode node
                        && hash == node.hash
                        && argument.equals(node.argument);
    }
}
