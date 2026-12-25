package com.altnoir.mementoinabyss.impl.lod;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;

/**
 * Tagged section palette entries. Bits 29..30 identify the liquid, 12..28 retain the bed state,
 * 8..11 and 4..7 locate the bottom and top blocks within the cell. The low nibble is vanilla
 * LEVEL (0..7 or 8 for falling), or COVERED when the next block is the same liquid.
 */
public final class LodFluid {
    public static final int WATER = 1 << 29;
    public static final int LAVA = 2 << 29;
    private static final int COVERED = 9;
    private static final int BED_MASK = (1 << 17) - 1;

    private LodFluid() {}

    public static int kind(int entry) {
        return entry & (WATER | LAVA);
    }

    static int kind(FluidState fluid) {
        if (fluid.getType().isSame(Fluids.WATER)) return WATER;
        if (fluid.getType().isSame(Fluids.LAVA)) return LAVA;
        return 0;
    }

    static int encode(FluidState fluid) {
        int kind = kind(fluid);
        if (kind == 0) return 0;
        int level = fluid.createLegacyBlock().getValue(LiquidBlock.LEVEL);
        return kind | Math.min(8, level);
    }

    public static BlockState block(int entry) {
        var block = kind(entry) == WATER ? Blocks.WATER : Blocks.LAVA;
        int level = entry & 15;
        return block.defaultBlockState().setValue(LiquidBlock.LEVEL, level == COVERED ? 0 : level);
    }

    static int covered(int entry) {
        return (entry & ~15) | COVERED;
    }

    public static int bed(int entry) {
        return (entry >> 12) & BED_MASK;
    }

    /** The shader consumes the surface in ninths and a resolved 16-bit material, not a block ID. */
    public static int interval(int entry, FluidState fluid, int bedMaterial) {
        int height = (entry & 15) == COVERED ? 9 : Math.round(fluid.getOwnHeight() * 9);
        int top = ((entry >> 4) & 15) * 9 + height;
        return kind(entry) | (bedMaterial << 12) | (entry & 0xf00) | top;
    }

    /** Above level four, intervals are measured in sixteenths of a voxel. */
    public static int column(boolean lava, int height, int cell, int floor, int bed) {
        int unit = Math.max(1, cell >> 4);
        int top = Math.clamp(Math.ceilDiv(height, unit), 1, Math.min(16, cell));
        int bottom = Math.min(top - 1, floor / unit);
        return (lava ? LAVA : WATER)
                | (bottom << 8)
                | ((bed & BED_MASK) << 12)
                | ((top - 1) << 4)
                | COVERED;
    }

    private static int half(int entry) {
        return kind(entry) == 0
                ? entry
                : (entry & ~0xff0) | (((entry >>> 9) & 7) << 8) | (((entry >>> 5) & 7) << 4);
    }

    // The upper half wins the surface vote. Only join touching intervals of the same liquid.
    static int stack(int lower, int upper, int step) {
        if (step >= 16) {
            lower = half(lower);
            upper = half(upper);
            step = 8;
        }
        if (upper == 0) return lower;
        if (kind(upper) == 0) return upper;
        int bottom = (upper >> 8) & 15;
        int bed = bed(upper);
        boolean touching = (lower & 255) == ((step - 1) << 4 | COVERED);
        if (bottom == 0 && kind(lower) == kind(upper) && touching) {
            bottom = (lower >> 8) & 15;
            bed = bed(lower);
        } else {
            // A thin river and its supporting block often collapse into the same coarse cell.
            if (bottom == 0 && lower > 0 && lower <= BED_MASK) bed = lower;
            bottom += step;
        }
        return kind(upper) | (bed << 12) | (bottom << 8) | ((upper & 255) + step * 16);
    }
}
