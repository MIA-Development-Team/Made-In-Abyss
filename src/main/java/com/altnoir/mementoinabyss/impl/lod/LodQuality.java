package com.altnoir.mementoinabyss.impl.lod;

/** Source fidelity is independent of voxel scale. Two bits describe each child octant. */
public enum LodQuality {
    PREVIEW,
    PREDICTED,
    GENERATED,
    AUTHORITATIVE;

    public int uniform() {
        return ordinal() * 0x5555;
    }

    private static final LodQuality[] VALUES = values();

    public static LodQuality minimum(int mask) {
        if ((mask & ~0xffff) != 0) throw new IllegalArgumentException("Invalid LOD quality");
        int min = AUTHORITATIVE.ordinal();
        for (int i = 0; i < 16; i += 2) min = Math.min(min, (mask >>> i) & 3);
        return VALUES[min];
    }

    public int replace(int mask, int child) {
        int shift = child * 2;
        return (mask & ~(3 << shift)) | ordinal() << shift;
    }
}
