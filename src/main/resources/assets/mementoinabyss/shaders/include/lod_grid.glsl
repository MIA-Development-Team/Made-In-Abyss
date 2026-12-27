// One camera-relative cache per visible source. All indices are local section
// coordinates in XZY order. A missing page is distinct from a resident air page.
const int GRID_SIDE = 64;
const int GRID_VOLUME = 64 * 64 * 64;
const uint EMPTY_BOX = 1u << 30;
const uint AIR = 1u << 31;
const int SIDE = 640; // LodBrickMap.SIDE, in 8x8 tiles
const int GROUPS = 32;

// Four selected LOD paths and six 5-bit empty extents per section. Keep this
// flat: some OpenGL implementations truncate strides of large structures.
const int GRID_WORDS = 5 * GRID_VOLUME;

layout(std430, binding = 0) readonly buffer Directory { int directory[]; };
layout(std430, binding = 1) readonly buffer Stacks { int tags[]; };

// Table contains directory, stack and mask offsets, followed by the height in sections.
int page(ivec4 table, ivec3 q, int level) {
    int n = table.w - 1;
    if (q.y < 0 || q.y > (n >> level)) return 0;
    int side = SIDE >> level;
    ivec2 tile = q.xz >> 3;
    // Reduce by the constant side first so no per-ray integer division is needed.
    // The bias covers +/-30M world coordinates and is a multiple of every side.
    ivec2 slot = ivec2(((uvec2(tile + 256000) << level) % uint(SIDE)) >> level);
    int i = 4 * (table.x + side * side / 3 + slot.y * side + slot.x);
    int start = directory[i + 3];
    if (start == 0 || directory[i] != tile.x || directory[i + 2] != tile.y) return 0;
    int row = (q.y << 6) + ((q.z & 7) << 3) + (q.x & 7);
    return directory[4 * (table.x + start) + row];
}

#ifndef LOD_RESOLVE
layout(std430, binding = 4) readonly buffer Occupancy { uvec2 masks[]; };
#ifdef GRID_WRITE
layout(std430, binding = 6) buffer LocalGrids { uint gridWords[]; };
#else
layout(std430, binding = 6) readonly buffer LocalGrids { uint gridWords[]; };
#endif

bool nativeSection(ivec4 table, ivec3 q) {
    ivec3 group = q >> 2;
    int start = table.z + 8 * GROUPS * GROUPS * GROUPS;
    uvec2 bits = masks[start + (group.y * 32 + (group.z & 31)) * 32 + (group.x & 31)];
    int bit = (q.x & 3) | ((q.z & 3) << 2) | ((q.y & 3) << 4);
    return (bits[bit >> 5] & (1u << (bit & 31))) != 0u;
}

bool emptyGroup(ivec4 table, ivec3 section, int level) {
    ivec3 g = ((section >> 2) + 480000) % GROUPS;
    int i = ((level * GROUPS + g.y) * GROUPS + g.z) * GROUPS + g.x;
    ivec3 key = section >> 2;
    uvec2 stamp = uvec2(key.x + 480000, (key.z + 480000) | (key.y << 20));
    return all(equal(masks[table.z + i], stamp));
}

int gridIndex(ivec3 p) {
    return p.x + (p.z << 6) + (p.y << 12);
}

int pathIndex(int source, int index, int level) {
    return source * GRID_WORDS + 4 * index + level;
}

int boxIndex(int source, int index) {
    return source * GRID_WORDS + 4 * GRID_VOLUME + index;
}

int pathPage(ivec4 table, ivec3 q, int level, ivec4 pages) {
#ifdef GRID_WRITE
    if (level < 4) return pages[level];
#endif
    return page(table, q >> level, level);
}

// Both cache building and distant HDDA use the same missing-page policy. An
// available child takes priority over ancestors. Never jump across a finer page.
uint selectPath(ivec4 table, ivec3 q, int level, int levels, ivec4 pages) {
    int pointer = pathPage(table, q, level, pages);
    if (pointer == 0 && level > 0) {
        int child = pathPage(table, q, level - 1, pages);
        if (child != 0) {
            pointer = child;
            level--;
        }
    }
    int requested = level;
    while (pointer == 0 && level + 1 < levels) {
        level++;
        pointer = pathPage(table, q, level, pages);
    }
    bool air = pointer == 0 || tags[table.y + pointer - 1 + 8] == 0;
    int shift = air ? 4 + requested : min(4 + requested, 3 + level);
    if (air && pointer != 0 && requested == level && emptyGroup(table, q >> level, level)) shift += 2;
    // Store the one-based stack slot, not the ten-word offset.
    uint slot = pointer == 0 ? 0u : uint((pointer - 1) / 10 + 1);
    return slot | (uint(level) << 24) | (uint(shift) << 27) | (air ? AIR : 0u);
}
#endif
