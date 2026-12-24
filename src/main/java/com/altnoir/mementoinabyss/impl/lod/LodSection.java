package com.altnoir.mementoinabyss.impl.lod;

import com.altnoir.mementoinabyss.impl.lod.network.CrossDimensionLodBatchPayload.Section;
import com.altnoir.mementoinabyss.mixin.accessor.PalettedContainerDataAccessor;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.function.IntUnaryOperator;
import java.util.function.ToIntFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;

/** Immutable local palette in Minecraft's native YZX order. Material zero is always air. */
public final class LodSection {
    // The private Data record cannot be named as the return type of an outer @Accessor.
    private static final VarHandle DATA;

    static {
        try {
            var lookup =
                    MethodHandles.privateLookupIn(PalettedContainer.class, MethodHandles.lookup());
            DATA = lookup.unreflectVarHandle(PalettedContainer.class.getDeclaredField("data"));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final byte[] DARK = {0};
    public static final LodSection AIR = uniform(16, 0);
    private final int width;
    private final int biome;
    private final byte[] light;
    private final int[] palette;
    private final BitStorage indices;
    private volatile LodSection parent;

    private LodSection(int width, int[] palette, BitStorage indices) {
        this(width, palette, indices, 0, DARK);
    }

    private LodSection(int width, int[] palette, BitStorage indices, int biome, byte[] light) {
        this.width = width;
        this.palette = palette;
        this.indices = indices;
        this.biome = biome;
        this.light = light;
    }

    public LodSection withEnvironment(int biome, byte[] light) {
        if (this == AIR) biome = 0;
        if (light.length > 1
                && Arrays.mismatch(light, 0, light.length - 1, light, 1, light.length) < 0)
            light = new byte[] {light[0]};
        if (this.biome == biome && Arrays.equals(this.light, light)) return this;
        return new LodSection(width, palette, indices, biome, light);
    }

    private static LodSection uniform(int width, int state) {
        return new LodSection(width, new int[] {state}, new ZeroBitStorage(width * width * width));
    }

    /** The caller owns the snapshot. Never walk a live chunk's mutable palette on a worker. */
    public static LodSection from(PalettedContainer<BlockState> blocks) {
        return convert(
                blocks,
                state ->
                        !state.isAir()
                                        && state.getFluidState().isEmpty()
                                        && state.isCollisionShapeFullBlock(
                                                EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
                                ? Block.getId(state)
                                : 0);
    }

    static <T> LodSection convert(PalettedContainer<T> snapshot, ToIntFunction<T> classify) {
        @SuppressWarnings("unchecked")
        var data = (PalettedContainerDataAccessor<T>) DATA.getVolatile(snapshot);
        var source = data.mia$palette();
        BitStorage storage = data.mia$storage();
        if (storage.getBits() == 0) {
            int id = classify.applyAsInt(source.valueFor(0));
            return id == 0 ? AIR : uniform(16, id);
        }
        // Local palettes have at most 256 entries. For a global palette visit only used IDs.
        if (storage.getBits() > 8) {
            var used = new Int2IntOpenHashMap();
            return pack(
                    16,
                    i ->
                            used.computeIfAbsent(
                                    storage.get(i),
                                    (int id) -> classify.applyAsInt(source.valueFor(id))));
        }
        int[] ids = new int[source.getSize()];
        boolean same = true;
        for (int i = 0; i < ids.length; i++) {
            ids[i] = classify.applyAsInt(source.valueFor(i));
            same &= ids[i] == ids[0];
        }
        if (same) return ids[0] == 0 ? AIR : uniform(16, ids[0]);
        return pack(16, i -> ids[storage.get(i)]);
    }

    static LodSection pack(int width, IntUnaryOperator material) {
        int volume = width * width * width;
        var lookup = new Int2IntOpenHashMap();
        lookup.defaultReturnValue(-1);
        int[] palette = new int[Math.min(16, volume)];
        int[] indices = new int[volume];
        for (int i = 0; i < volume; i++) {
            int state = material.applyAsInt(i);
            int index = lookup.get(state);
            if (index < 0) {
                index = lookup.size();
                lookup.put(state, index);
                if (index == palette.length) palette = Arrays.copyOf(palette, index * 2);
                palette[index] = state;
            }
            indices[i] = index;
        }
        int count = lookup.size();
        if (count == 1) return width == 16 && palette[0] == 0 ? AIR : uniform(width, palette[0]);
        int bits = Integer.SIZE - Integer.numberOfLeadingZeros(count - 1);
        return new LodSection(
                width, Arrays.copyOf(palette, count), new SimpleBitStorage(bits, volume, indices));
    }

    int state(int i) {
        return palette[indices.get(i)];
    }

    boolean sameContent(LodSection other) {
        return this == other
                || (biome == other.biome
                        && Arrays.equals(light, other.light)
                        && Arrays.equals(palette, other.palette)
                        && Arrays.equals(indices.getRaw(), other.indices.getRaw()));
    }

    // A conservative charge includes all potential coarser levels, even before they are computed.
    long bytes() {
        if (this == AIR) return 0;
        long n = 0;
        for (int w = width; w > 0; w /= 2) {
            int volume = w * w * w;
            n += 160L + 4L * Math.min(palette.length, volume);
            n +=
                    light.length == 1
                            ? 24L
                            : 16L
                                    + volume
                                    + (light.length / ((long) width * width) - width) * w * w;
            if (indices.getBits() != 0) n += 8L * Math.ceilDiv(volume, 64 / indices.getBits());
        }
        return n;
    }

    LodSection level(int cellSize) {
        LodSection result = this;
        for (int size = 1; size < cellSize; size *= 2) result = result.parent();
        return result;
    }

    /** Apply the same palette vote, light reduction and boundary planes on both sides. */
    public static Section coarser(Section fine) {
        if (fine.cellSize() == 16) return fine;
        return new LodSection(
                        16 / fine.cellSize(),
                        fine.palette(),
                        fine.indices(),
                        fine.biome(),
                        fine.light())
                .parent()
                .wire(fine.sectionY(), fine.revision());
    }

    private LodSection parent() {
        LodSection cached = parent;
        if (cached != null) return cached;
        synchronized (this) {
            if (parent == null) {
                int w = width / 2;
                int[] values = new int[4];
                var reduced =
                        palette.length == 1
                                ? uniform(w, palette[0])
                                : pack(w, i -> reduce(i, values));
                parent = reduced.withEnvironment(biome, reduceLight(w));
            }
            return parent;
        }
    }

    // Reduce channels separately. Exterior planes shrink in XZ only.
    private byte[] reduceLight(int w) {
        if (light.length == 1) return light;
        int planes = light.length / (width * width) - width;
        byte[] out = new byte[w * w * (w + planes)];
        for (int y = 0; y < w + planes; y++) {
            int baseY = y < w ? 2 * y : width + y - w;
            for (int z = 0; z < w; z++)
                for (int x = 0; x < w; x++) {
                    int sky = 0, block = 0;
                    for (int dy = 0; dy < (y < w ? 2 : 1); dy++)
                        for (int dz = 0; dz < 2; dz++)
                            for (int dx = 0; dx < 2; dx++) {
                                int v =
                                        light[
                                                ((baseY + dy) * width + 2 * z + dz) * width
                                                        + 2 * x
                                                        + dx];
                                sky = Math.max(sky, v & 240);
                                block = Math.max(block, v & 15);
                            }
                    out[(y * w + z) * w + x] = (byte) (sky | block);
                }
        }
        return out;
    }

    // Vote once per XZ column so a single layer of grass survives reduction above stone.
    private int reduce(int index, int[] values) {
        int w = width / 2;
        int x = index % w * 2, z = index / w % w * 2, y = index / w / w * 2;
        int origin = (y * width + z) * width + x;
        int n = 0;
        for (int dz = 0; dz < 2; dz++)
            for (int dx = 0; dx < 2; dx++) {
                int bottom = origin + dz * width + dx;
                int top = state(bottom + width * width);
                values[n++] = top == 0 ? state(bottom) : top;
            }
        int best = 0, most = 0;
        for (int candidate : values) {
            if (candidate == 0 || candidate == best) continue;
            int hits = 0;
            for (int value : values) if (value == candidate) hits++;
            if (hits > most) {
                most = hits;
                best = candidate;
            }
        }
        return best;
    }

    Section wire(int sectionY, long revision) {
        return new Section(sectionY, revision, biome, palette, indices, light);
    }
}
