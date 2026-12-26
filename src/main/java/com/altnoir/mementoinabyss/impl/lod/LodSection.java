package com.altnoir.mementoinabyss.impl.lod;

import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.altnoir.mementoinabyss.mixin.accessor.PalettedContainerDataAccessor;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.function.IntUnaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import org.jspecify.annotations.Nullable;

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

    private static final int[] EMPTY_BIOME = {0};
    private static final byte[] DARK = {0};
    public static final LodSection AIR = uniform(0);
    private final int[] biomes;
    private final byte[] light;
    private final int[] palette;
    private final BitStorage indices;

    private LodSection(int[] palette, BitStorage indices) {
        this(palette, indices, EMPTY_BIOME, DARK);
    }

    private LodSection(int[] palette, BitStorage indices, int[] biomes, byte[] light) {
        this.palette = palette;
        this.indices = indices;
        this.biomes = biomes;
        this.light = light;
    }

    public static LodSection fromSnapshot(
            LevelChunkSection[] parts, int y, PalettedContainerFactory palettes, byte[] light) {
        var part = parts[y];
        if (part == null || part.hasOnlyAir()) return AIR.withEnvironment(EMPTY_BIOME, light);
        var data = from(part.getStates(), y + 1 < parts.length ? parts[y + 1] : null);
        int[] biomes = new int[64];
        var ids = palettes.biomeStrategy().globalMap();
        for (int i = 0; i < 64; i++)
            biomes[i] = ids.getIdOrThrow(part.getNoiseBiome(i & 3, i >> 4, (i >> 2) & 3));
        return data.withEnvironment(biomes, light);
    }

    private LodSection withEnvironment(int[] biomes, byte[] light) {
        if (biomes.length > 1 && Arrays.mismatch(biomes, 0, 63, biomes, 1, 64) < 0)
            biomes = new int[] {biomes[0]};
        if (light.length > 1
                && Arrays.mismatch(light, 0, light.length - 1, light, 1, light.length) < 0)
            light = new byte[] {light[0]};
        if (this == AIR && light.length == 1 && light[0] == 0) return AIR;
        return new LodSection(palette, indices, biomes, light);
    }

    private static LodSection uniform(int state) {
        return new LodSection(new int[] {state}, new ZeroBitStorage(4096));
    }

    private static int classify(BlockState state) {
        if (state.isAir()) return 0;
        // Keep solid waterlogged blocks. A partial shape such as kelp contributes its water.
        if (state.is(BlockTags.LEAVES)
                || state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO))
            return Block.getId(state);
        var fluid = state.getFluidState();
        return fluid.isEmpty() ? 0 : LodFluid.encode(fluid);
    }

    /** The caller owns the snapshot. Never walk a live chunk's mutable palette on a worker. */
    private static LodSection from(
            PalettedContainer<BlockState> snapshot, @Nullable LevelChunkSection above) {
        @SuppressWarnings("unchecked")
        var data = (PalettedContainerDataAccessor<BlockState>) DATA.getVolatile(snapshot);
        var source = data.mia$palette();
        BitStorage storage = data.mia$storage();
        // Local palettes have at most 256 entries. For a global palette visit only used IDs.
        if (storage.getBits() > 8) {
            var used = new Int2IntOpenHashMap();
            return packFluids(
                    i ->
                            used.computeIfAbsent(
                                    storage.get(i), (int id) -> classify(source.valueFor(id))),
                    above);
        }
        int[] ids = new int[source.getSize()];
        boolean same = true;
        boolean liquid = false;
        for (int i = 0; i < ids.length; i++) {
            ids[i] = classify(source.valueFor(i));
            same &= ids[i] == ids[0];
            liquid |= LodFluid.kind(ids[i]) != 0;
        }
        if (liquid) {
            if (same && above != null && coveredBy(above, LodFluid.kind(ids[0])))
                return uniform(LodFluid.covered(ids[0]));
            return packFluids(i -> ids[storage.get(i)], above);
        }
        if (same) return ids[0] == 0 ? AIR : uniform(ids[0]);
        return pack(i -> ids[storage.get(i)]);
    }

    private static boolean coveredBy(LevelChunkSection above, int kind) {
        for (int z = 0; z < 16; z++)
            for (int x = 0; x < 16; x++)
                if (LodFluid.kind(above.getFluidState(x, 0, z)) != kind) return false;
        return true;
    }

    private static LodSection packFluids(
            IntUnaryOperator state, @Nullable LevelChunkSection above) {
        return pack(
                i -> {
                    int id = state.applyAsInt(i);
                    int kind = LodFluid.kind(id);
                    if (kind == 0) return id;
                    int up =
                            i < 15 * 256
                                    ? LodFluid.kind(state.applyAsInt(i + 256))
                                    : above == null
                                            ? 0
                                            : LodFluid.kind(
                                                    above.getFluidState(i & 15, 0, (i >> 4) & 15));
                    return up == kind ? LodFluid.covered(id) : id;
                });
    }

    private static LodSection pack(IntUnaryOperator material) {
        int volume = 4096;
        var lookup = new Int2IntOpenHashMap();
        lookup.defaultReturnValue(-1);
        int[] palette = new int[16];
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
        if (count == 1) return palette[0] == 0 ? AIR : uniform(palette[0]);
        int bits = Integer.SIZE - Integer.numberOfLeadingZeros(count - 1);
        return new LodSection(
                Arrays.copyOf(palette, count), new SimpleBitStorage(bits, volume, indices));
    }

    public Section wire(long key) {
        return wire(key, LodQuality.AUTHORITATIVE.uniform());
    }

    public Section wire(long key, int quality) {
        return new Section(key, biomes, palette, indices, light, quality);
    }

    public static LodSection unpack(Section section) {
        return new LodSection(
                section.palette(), section.indices(), section.biomes(), section.light());
    }

    public static LodSection grid(int[] voxels, int[] biomes, byte[] light) {
        if (Arrays.mismatch(voxels, 0, 4095, voxels, 1, 4096) < 0)
            return (voxels[0] == 0 ? AIR : uniform(voxels[0])).withEnvironment(biomes, light);
        return pack(i -> voxels[i]).withEnvironment(biomes, light);
    }

    private int biome(int corner) {
        if (biomes.length == 1) return biomes[0];
        int best = 0, most = 0;
        for (int i = 0; i < 8; i++) {
            int id = biomes[corner + (i & 1) + (i & 2) * 2 + (i & 4) * 4];
            if (most > 0 && id == best) continue;
            int count = 0;
            for (int j = 0; j < 8; j++)
                if (id == biomes[corner + (j & 1) + (j & 2) * 2 + (j & 4) * 4]) count++;
            if (count > most) {
                best = id;
                most = count;
            }
            if (most > 4) break;
        }
        return best;
    }

    private static final byte AIR_SAMPLE = 0, SOLID = 1, LEAVES = 2, TRANSLUCENT = 3, LIQUID = 4;

    private static byte category(int state) {
        if (state == 0) return AIR_SAMPLE;
        if (LodFluid.kind(state) != 0) return LIQUID;
        var block = Block.stateById(state);
        if (block.is(BlockTags.LEAVES)) return LEAVES;
        return block.canOcclude() ? SOLID : TRANSLUCENT;
    }

    /** Reduce just one octant. Count all eight samples for coverage, but vote for
     * surface materials using the uppermost occupied sample in each vertical pair. */
    public void reduceInto(int octant, int level, int[] states, byte[] lights, int[] colors) {
        int start = (octant & 1) * 8 + (octant & 2) * 64 + (octant & 4) * 512;
        int base = (octant & 1) * 2 + (octant & 2) * 4 + (octant & 4) * 8;
        for (int i = 0; i < 8; i++) {
            int j = (i & 1) + (i & 2) * 2 + (i & 4) * 4;
            colors[base + j] = biome(j * 2);
        }
        if (palette.length == 1 && light.length == 1) {
            int state = LodFluid.stack(palette[0], palette[0], 1 << level);
            for (int y = 0; y < 8; y++)
                for (int z = 0; z < 8; z++) {
                    int dst = start + y * 256 + z * 16;
                    Arrays.fill(states, dst, dst + 8, state);
                    Arrays.fill(lights, dst, dst + 8, light[0]);
                }
            return;
        }
        byte[] types = new byte[palette.length];
        for (int i = 0; i < palette.length; i++) types[i] = category(palette[i]);
        int[] votes = new int[4], cover = new int[5];
        byte[] surfaces = new byte[4];
        for (int y = 0; y < 8; y++)
            for (int z = 0; z < 8; z++)
                for (int x = 0; x < 8; x++) {
                    int offset = y * 256 + z * 16 + x;
                    int dst = start + offset;
                    Arrays.fill(cover, 0);
                    int sky = 0, block = 0, peak = 0, weight = 0;
                    for (int i = 0; i < 4; i++) {
                        int a = offset * 2 + (i & 1) + (i & 2) * 8;
                        int lo = indices.get(a), hi = indices.get(a + 256);
                        cover[types[lo]]++;
                        cover[types[hi]]++;
                        votes[i] = LodFluid.stack(palette[lo], palette[hi], 1 << level);
                        surfaces[i] = palette[hi] != 0 ? types[hi] : types[lo];
                        for (int j = 0; j < 2; j++) {
                            int sample = light[light.length == 1 ? 0 : a + 256 * j] & 255;
                            int w = types[j == 0 ? lo : hi] == SOLID ? 1 : 3;
                            sky += (sample >> 4) * w;
                            block += (sample & 15) * w;
                            peak = Math.max(peak, sample & 15);
                            weight += w;
                        }
                    }
                    int mean = (block + weight / 2) / weight;
                    lights[dst] =
                            (byte)
                                    ((((sky + weight / 2) / weight) << 4)
                                            | ((mean + peak * 3 + 2) >> 2));
                    int best = 0, most = 0;
                    for (int i = 0; i < 4; i++) {
                        int v = votes[i], type = surfaces[i];
                        if (v == 0 || v == best) continue;
                        // Keep a thin horizontal sheet. A single branch or an isolated speck
                        // must not grow to a solid voxel at every subsequent level.
                        if (type == LIQUID
                                ? cover[type] < 2
                                : type == SOLID ? cover[AIR_SAMPLE] > 5 : cover[type] < 3) continue;
                        int score = 0;
                        for (int u : votes)
                            if (u == v || type == LIQUID && LodFluid.kind(v) == LodFluid.kind(u))
                                score++;
                        if (score > most) {
                            best = v;
                            most = score;
                        }
                    }
                    states[dst] = best;
                }
    }
}
