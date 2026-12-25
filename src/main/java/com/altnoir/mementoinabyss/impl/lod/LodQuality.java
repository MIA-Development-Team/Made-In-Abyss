package com.altnoir.mementoinabyss.impl.lod;

/** Source fidelity is independent of voxel scale. Two bits describe each child octant. */
public enum LodQuality {
    // A transient first pass. GENERATED is complete at the requested scale.
    PREVIEW,
    GENERATED,
    AUTHORITATIVE;

    public int uniform() {
        return ordinal() * 0x5555;
    }

    public static LodQuality minimum(int mask) {
        if ((mask & ~0xffff) != 0 || (mask & (mask >> 1) & 0x5555) != 0)
            throw new IllegalArgumentException("Invalid LOD quality");
        if (mask == AUTHORITATIVE.uniform()) return AUTHORITATIVE;
        return ((mask | (mask >> 1)) & 0x5555) == 0x5555 ? GENERATED : PREVIEW;
    }

    public int replace(int mask, int child) {
        int shift = child * 2;
        return (mask & ~(3 << shift)) | ordinal() << shift;
    }
}
