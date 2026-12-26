#version 430 core

#moj_import <minecraft:projection.glsl>
#moj_import <minecraft:globals.glsl>
#moj_import <minecraft:fog.glsl>
#moj_import <mementoinabyss:lod_view.glsl>

uniform sampler2D Sampler0;
uniform sampler2D Light0;
uniform sampler2D Light1;
uniform sampler2D Light2;
uniform sampler2D SceneDepth;

// LodBrickMap and LodMaterials own the std430 layout.
layout(std430, binding = 0) readonly buffer Directory { ivec4 directory[]; };
layout(std430, binding = 1) readonly buffer Stacks { int tags[]; };
layout(std430, binding = 2) readonly buffer Bricks { uint words[]; };
struct Layer {
    vec2 origin;
    vec2 du;
    vec2 dv;
    uint tint;
    uint light;
};
layout(std430, binding = 3) readonly buffer Materials { Layer layers[]; };
layout(std430, binding = 4) readonly buffer Occupancy { uvec2 masks[]; };

layout(std430, binding = 5) readonly buffer TintGrids { uint colors[]; };

flat in vec3 rayOffset;
noperspective in vec3 nearVector;
out vec4 fragColor;

// Selected once per visited interval. Keep the hit source for shading and all AO probes.
int activeSource;
vec3 rayOrigin;
vec4 Eye;
ivec4 Grid;
ivec4 bases;
int maskBase;

struct Ray {
    vec3 dir;
    vec3 inv;
    ivec3 stepDir;
};

struct Cursor {
    ivec3 block;
    float t;
    int axis;
};

// Move to the exact exit of an axis-aligned region. Integer ownership of the crossed face
// avoids adding an epsilon that would skip thin hits or stall at negative coordinates.
void advance(Ray ray, ivec3 lo, ivec3 hi, inout Cursor c) {
    vec3 boundary = mix(vec3(lo), vec3(hi), greaterThan(ray.stepDir, ivec3(0)));
    vec3 exits = (boundary - rayOrigin) * ray.inv;
    exits = mix(exits, vec3(1e30), equal(ray.stepDir, ivec3(0)));
    float next = min(exits.x, min(exits.y, exits.z));
    c.axis = next == exits.x ? 0 : next == exits.y ? 1 : 2;
    c.t = max(c.t, next);
    ivec3 block = ivec3(floor(rayOrigin + ray.dir * c.t));
    c.block = clamp(block, lo, hi - 1);
    for (int axis = 0; axis < 3; axis++) {
        if (exits[axis] == next)
            c.block[axis] = ray.stepDir[axis] > 0 ? hi[axis] : lo[axis] - 1;
    }
}

// The camera origin is aligned to the coarsest section. All 16³ grids
// therefore have the same parent/child boundaries, including at negative XZ.
struct Brick {
    int cell;
    int tag;
    int plane;
};

float focalPixels;
vec2 viewDepth; // clip W of origin and direction for this pixel
int currentLevel, incomingLevel, levelCount, tintBase;
float brickEntry;

ivec3 sectionAt(ivec3 p, int level) {
    return (p + ivec3(Grid.x, 0, Grid.y) * 16) >> (4 + level);
}

int lookup(ivec3 q, int level) {
    // Pack only the rows that exist in this dimension. See LodClipmap.rows.
    int n = (Grid.z >> 4) - 1;
    if (q.y < 0 || q.y > (n >> level)) return 0;
    int row = level + 2 * (n - (n >> level)) - bitCount(n & ((1 << level) - 1)) + q.y;
    ivec2 slot = (q.xz + 1920000) % Grid.w;
    int index = (row * Grid.w + slot.y) * Grid.w + slot.x;
    ivec4 entry = directory[bases.x + index];
    return all(equal(q, entry.xyz)) ? entry.w : 0;
}

Brick readBrick(ivec3 p, int level, int pointer) {
    int offset = bases.y + pointer - 1;
    ivec3 octant = (p >> (level + 3)) & 1;
    int tag = tags[offset + (octant.y * 4 + octant.z * 2 + octant.x)];
    return Brick(1 << level, tag, tags[offset + 9]);
}

// Air pages carry light too. Only a missing page may borrow another scale.
Brick brickAtLevel(ivec3 p, int level) {
    p.y = clamp(p.y, 0, Grid.z - 1);
    int pointer = lookup(sectionAt(p, level), level);
    if (pointer == 0) return Brick(0, 0, 0);
    return readBrick(p, level, pointer);
}

Brick brickAt(ivec3 p) {
    Brick b = brickAtLevel(p, currentLevel);
    if (b.cell == 0 && currentLevel > 0) b = brickAtLevel(p, currentLevel - 1);
    if (b.cell == 0 && currentLevel + 1 < levelCount) b = brickAtLevel(p, currentLevel + 1);
    return b;
}

int voxelIndex(ivec3 p, int cell) {
    ivec3 local = (p >> findLSB(cell)) & 7;
    return (local.y * 8 + local.z) * 8 + local.x;
}

int mixedStart(int tag) {
    return bases.z + (tag & 0x003fffff) * 384;
}

uint materialAt(Brick brick, int i) {
    if (brick.tag >= 0) return uint(brick.tag & 65535);
    return (words[mixedStart(brick.tag) + (i >> 1)] >> ((i & 1) * 16)) & 65535u;
}

// Independent of LOD residency. Native sections can span multiple rings.
bool nativeSection(ivec3 p) {
    ivec3 q = sectionAt(p, 0);
    ivec3 g = q >> 2;
    int groups = Grid.w >> 2;
    int offset = maskBase + 8 * groups * groups * groups;
    uvec2 bits = masks[offset + (g.y * 32 + (g.z & 31)) * 32 + (g.x & 31)];
    int bit = (q.x & 3) | ((q.z & 3) << 2) | ((q.y & 3) << 4);
    return (bits[bit >> 5] & (1u << (bit & 31))) != 0u;
}

bool emptyGroup(ivec3 section, int level) {
    int side = Grid.w >> 2;
    ivec3 slot = ((section >> 2) + 480000) % side;
    int index = ((level * side + slot.y) * side + slot.z) * side + slot.x;
    return all(equal(masks[maskBase + index], uvec2(0xffffffffu)));
}

vec3 tintSample(ivec3 quart, int channel, vec3 fallback) {
    int pointer = lookup(sectionAt(quart << (currentLevel + 2), currentLevel), currentLevel);
    if (pointer == 0) return fallback;
    int row = tags[bases.y + pointer - 1 + 8];
    if (row == 0) return fallback;
    ivec3 v = quart & 3;
    int index = (v.y * 16 + v.z * 4 + v.x) * 4;
    return unpackUnorm4x8(colors[tintBase + row - 1 + index + channel]).bgr;
}

vec3 biomeColor(vec3 position, uint tint) {
    vec3 color = unpackUnorm4x8(tint).bgr;
    int channel = int(tint >> 24u) - 1;
    if (channel < 0 || channel >= 4) return color;
    vec3 q = position / float(4 << currentLevel);
    ivec3 nearest = ivec3(floor(q));
    vec3 center = tintSample(nearest, channel, vec3(1.0));
    if (Settings.w == 0.0) return color * center;

    ivec3 a = ivec3(floor(q - 0.5));
    vec3 w = clamp((fract(q - 0.5) - 0.5) * max(1.0, 2.0 / Settings.w) + 0.5, 0.0, 1.0);
    vec3 blended = vec3(0.0);
    for (int i = 0; i < 8; ++i) {
        ivec3 delta = ivec3(i & 1, i >> 2, (i >> 1) & 1);
        vec3 weight = mix(1.0 - w, w, vec3(delta));
        vec3 rgb = tintSample(a + delta, channel, center);
        blended += rgb * (weight.x * weight.y * weight.z);
    }
    return color * blended;
}

// Differentiate the continuous camera ray before traversal diverges. Project its
// differentials onto the hit plane, without differentiating fract(UV) or a material ID.
vec3 rayDx, rayDy;

vec2 facePlane(vec3 p, int axis) {
    return axis == 0 ? p.zy : axis == 1 ? p.xz : p.xy;
}

mat2 tileGrad(Cursor c, vec3 dir, float scale) {
    float n = dir[c.axis];
    vec3 slope = abs(n) < 1e-7 ? vec3(0.0) : dir / n;
    return mat2(facePlane(rayDx - slope * rayDx[c.axis], c.axis),
                facePlane(rayDy - slope * rayDy[c.axis], c.axis)) * (c.t * scale);
}

vec4 sampleAtlas(Layer layer, vec2 tile, mat2 grad) {
    mat2 axes = mat2(layer.du, layer.dv);
    mat2 d = axes * grad;
    vec2 size = abs(layer.du) + abs(layer.dv);
    vec2 texels = vec2(textureSize(Sampler0, 0));
    vec2 span = size * texels;
    vec2 center = layer.origin + axes * vec2(0.5);
    vec2 uv = layer.origin + axes * tile;
    vec2 dx = d[0] * texels, dy = d[1] * texels;
    vec2 footprint = sqrt(dx * dx + dy * dy);
    float major = max(footprint.x, footprint.y);
    float maxMip = min(float(textureQueryLevels(Sampler0) - 1), floor(log2(max(1.0, min(span.x, span.y))) + 0.01));
    // RGSS uses the geometric mean. For hardware filtering allow for the
    // longer gradient, especially along a grazing surface at an atlas edge.
    bool rgss = UseRgss == 1 && major > 1.0;
    float area = rgss ? length(dx) * length(dy) : max(dot(dx, dx), dot(dy, dy));
    float mip = clamp(log2(max(area, 1.0)) * 0.5, 0.0, maxMip);
    // Keep both trilinear taps within this sprite, including animated atlas entries.
    vec2 extent = max(vec2(0.0), size * 0.5 - vec2(0.5 * exp2(ceil(mip))) / texels);
    vec2 lo = center - extent, hi = center + extent;
    if (mip >= maxMip && all(lessThanEqual(extent, vec2(1e-7)))) {
        return textureLod(Sampler0, center, maxMip);
    }
    // Minecraft preserves pixel centres during magnification, then filters in texel space.
    vec2 grid = round(uv * texels);
    vec2 offset = clamp((uv * texels - grid) / max(footprint, vec2(1e-5)), -0.5, 0.5);
    vec2 snapped = clamp((grid + offset) / texels, lo, hi);
    if (!rgss) return textureGrad(Sampler0, snapped, d[0], d[1]);
    vec2 a = vec2(0.125, 0.375) / texels;
    vec2 b = vec2(0.375, -0.125) / texels;
    vec4 filtered = (textureLod(Sampler0, clamp(uv + a, lo, hi), mip)
                   + textureLod(Sampler0, clamp(uv - a, lo, hi), mip)
                   + textureLod(Sampler0, clamp(uv + b, lo, hi), mip)
                   + textureLod(Sampler0, clamp(uv - b, lo, hi), mip)) * 0.25;
    if (major >= 2.0) return filtered;
    return mix(textureGrad(Sampler0, snapped, d[0], d[1]), filtered, smoothstep(1.0, 2.0, major));
}

vec4 sampleLayer(Layer layer, vec2 tile, mat2 grad, vec3 position) {
    vec4 texel = sampleAtlas(layer, tile, grad);
    return vec4(texel.rgb * biomeColor(position, layer.tint), texel.a);
}

vec2 lightAt(ivec3 p, Brick brick, int i) {
    int value;
    if (brick.plane != 0 && (p.y < 0 || p.y >= Grid.z)) {
        i = (p.z & 15) * 16 + (p.x & 15);
        int plane = bases.z + (brick.plane - 1) * 384 + (p.y < 0 ? 0 : 64);
        value = int(words[plane + (i >> 2)]) >> ((i & 3) * 8);
    } else if (brick.tag < 0) {
        value = int(words[mixedStart(brick.tag) + 256 + (i >> 2)]) >> ((i & 3) * 8);
    } else {
        value = brick.tag >> 16;
    }
    return vec2(value & 15, (value >> 4) & 15);
}

uint properties(Brick brick, int i) {
    uint id = materialAt(brick, i);
    return id == 0u || id == 65535u ? 0u : layers[uint(bases.w) + id * 12u].light;
}

// A face's probes usually share the center brick. Across a boundary the neighbor
// may select a different mip, so resolve it using its own coordinates.
Brick neighbor(ivec3 center, Brick brick, ivec3 p) {
    int span = 8 * brick.cell;
    if (all(equal((p ^ center) & -span, ivec3(0)))) return brick;
    if (brick.cell == 0 || brick.cell == (1 << currentLevel)) return brickAt(p);
    return brickAtLevel(p, findLSB(brick.cell));
}

bool blocksLight(ivec3 center, Brick brick, ivec3 p) {
    if (p.y < 0 || p.y >= Grid.z) return false;
    Brick other = neighbor(center, brick, p);
    return other.cell != 0 && (properties(other, voxelIndex(p, other.cell)) & 8192u) != 0u;
}

// Block light, sky light and BlockState.getShadeBrightness at the sampled position.
vec3 probe(ivec3 p, Brick brick) {
    if (brick.cell == 0) return vec3(0.0, 0.0, 1.0);
    ivec3 inside = ivec3(p.x, clamp(p.y, 0, Grid.z - 1), p.z);
    int i = voxelIndex(inside, brick.cell);
    vec2 light = lightAt(p, brick, i);
    uint state = p.y < 0 || p.y >= Grid.z ? 0u : properties(brick, i);
    if (state == 0u) return vec3(light, 1.0);
    light.x = max(light.x, float((state >> 8u) & 15u));
    if ((state & 32768u) != 0u) light = vec2(15.0);
    return vec3(light, float((state >> 16u) & 255u) / 255.0);
}

vec3 neighborLight(ivec3 center, Brick brick, ivec3 p) {
    Brick other = neighbor(center, brick, p);
    return other.cell == 0 ? probe(center, brick) : probe(p, other);
}

vec3 vertexLight(vec3 value, uint flags) {
    float emission = float((flags >> 24u) & 15u);
    vec2 light = emission > 0.0 ? max(floor(value.xy), vec2(emission)) : value.xy;
    vec2 uv = (light + 0.5) / 16.0;
    if (activeSource == 0) return textureLod(Light0, uv, 0.0).rgb * value.z;
    if (activeSource == 1) return textureLod(Light1, uv, 0.0).rgb * value.z;
    return textureLod(Light2, uv, 0.0).rgb * value.z;
}

// LightCoordsUtil.smoothBlend substitutes a zero channel independently before averaging.
vec3 corner(vec3 center, vec3 a, vec3 b, vec3 diagonal) {
    if (max(center.x, center.y) > 2.0) {
        a.xy = mix(a.xy, center.xy, equal(a.xy, vec2(0.0)));
        b.xy = mix(b.xy, center.xy, equal(b.xy, vec2(0.0)));
        diagonal.xy = mix(diagonal.xy, center.xy, equal(diagonal.xy, vec2(0.0)));
    }
    return (center + a + b + diagonal) * 0.25;
}

struct FaceSamples {
    vec3 center, bl, br, tl, tr;
    vec2 uv;
};

FaceSamples sampleFace(Cursor c, int cell, int face, vec3 hit, uint flags) {
    FaceSamples samples;
    ivec3 normal = ivec3(0);
    normal[c.axis] = (face & 1) == 0 ? -1 : 1;
    ivec3 origin = c.block & -cell;
    ivec3 p = origin + cell / 2;
    p[c.axis] = origin[c.axis] + (normal[c.axis] > 0 ? cell : -1);
    Brick brick = brickAt(p);
    // When two grids disagree on a silhouette, the hit grid can have a solid
    // neighbour at the point the ray just left. Probe the actual incoming air.
    if (c.t == brickEntry && incomingLevel >= 0 && incomingLevel != currentLevel) {
        ivec3 entry = c.block + normal;
        Brick previous = brickAtLevel(entry, incomingLevel);
        if (previous.cell != 0 && (properties(previous, voxelIndex(entry, previous.cell)) & 8192u) == 0u) {
            brick = previous;
            p = entry;
            cell = previous.cell;
            origin = entry & -cell;
        }
    }
    vec3 center = brick.cell == 0 ? probe(c.block, brickAt(c.block)) : probe(p, brick);
    samples.center = center;
    if (Settings.z == 0.0 || (flags & 4096u) == 0u) return samples;

    ivec3 u = c.axis == 0 ? ivec3(0,0,cell) : ivec3(cell,0,0);
    ivec3 v = c.axis == 1 ? ivec3(0,0,cell) : ivec3(0,cell,0);
    vec3 left = neighborLight(p, brick, p - u), right = neighborLight(p, brick, p + u);
    vec3 bottom = neighborLight(p, brick, p - v), top = neighborLight(p, brick, p + v);
    ivec3 far = p + normal * cell;
    bool l = blocksLight(p, brick, far - u), r = blocksLight(p, brick, far + u);
    bool b = blocksLight(p, brick, far - v), t = blocksLight(p, brick, far + v);
    // BlockModelLighter uses AdjacencyInfo.corners[0] when both edges block a diagonal.
    vec3 first = face == 0 || face == 4 ? top : face == 1 ? bottom : face == 3 ? right : left;
    samples.bl = corner(center, left, bottom, l && b ? first : neighborLight(p, brick, p - u - v));
    samples.br = corner(center, right, bottom, r && b ? first : neighborLight(p, brick, p + u - v));
    samples.tl = corner(center, left, top, l && t ? first : neighborLight(p, brick, p - u + v));
    samples.tr = corner(center, right, top, r && t ? first : neighborLight(p, brick, p + u + v));
    vec3 local = clamp((hit - vec3(origin)) / float(cell), 0.0, 1.0);
    samples.uv = c.axis == 0 ? local.zy : c.axis == 1 ? local.xz : local.xy;
    return samples;
}

vec3 faceLight(FaceSamples samples, uint flags) {
    if (Settings.z == 0.0 || (flags & 4096u) == 0u) {
        vec3 center = samples.center;
        center.x = max(center.x, float((flags >> 8u) & 15u));
        if ((flags & 32768u) != 0u) center.xy = vec2(15.0);
        return vertexLight(vec3(center.xy, 1.0), flags);
    }

    // The terrain pass samples the lightmap at vertices, then rasterizes triangles 012 and 230.
    vec3 bl = vertexLight(samples.bl, flags), br = vertexLight(samples.br, flags);
    vec3 tl = vertexLight(samples.tl, flags), tr = vertexLight(samples.tr, flags);
    vec2 uv = samples.uv;
    float w = (flags & 16384u) == 0u ? min(uv.x, uv.y) : max(uv.x + uv.y - 1.0, 0.0);
    return bl + (br - bl) * uv.x + (tl - bl) * uv.y + (bl + tr - br - tl) * w;
}

// Geometry flags share the high bits of the first overlay's light word.
const uint CUTOUT = 0x10000000u;
const uint WATER = 0x20000000u;
const uint LAVA = 0x40000000u;

uint geometryInfo(uint id) {
    if (id == 0u || id == 65535u) return 0u;
    uint info = layers[uint(bases.w) + id * 12u + 1u].light;
    return (info & (WATER | LAVA)) == 0u ? info & CUTOUT : info;
}

vec2 faceUV(vec3 hit, int axis, int cell) {
    return fract(facePlane(hit, axis) / float(cell));
}

bool leafHit(Ray ray, Cursor c, int cell, uint id) {
    int face = 2 * c.axis + (ray.dir[c.axis] < 0.0 ? 1 : 0);
    Layer layer = layers[uint(bases.w) + id * 12u + uint(face * 2)];
    mat2 grad = tileGrad(c, ray.dir, 1.0 / float(cell));
    float footprint = max(length(grad[0]), length(grad[1]));
    vec2 uv = faceUV(rayOrigin + ray.dir * c.t, c.axis, cell);
    // Preserve distant crowns once many texels fall inside a single pixel.
    return sampleAtlas(layer, uv, grad).a >= mix(0.5, 0.15, smoothstep(0.2, 1.0, footprint));
}

vec3 fogged(vec3 color, vec3 dir, float t) {
    return apply_fog(vec4(color, 1.0), t, fog_cylindrical_distance(dir * t), FogEnvironmentalStart,
            FogEnvironmentalEnd, Eye.w * 0.8, Eye.w, FogColor).rgb;
}

// FluidRenderer uses max(light at the face, light one block up), no solid-face AO.
vec4 fluidColor(Ray ray, Cursor hit, int cell, uint id, bool exiting) {
    int face = hit.axis * 2 + ((ray.dir[hit.axis] < 0.0) != exiting ? 1 : 0);
    Layer layer = layers[uint(bases.w) + id * 12u + uint(face * 2)];
    vec3 pos = rayOrigin + ray.dir * hit.t;
    vec2 scale = hit.axis == 1 ? vec2(1.0) : vec2(0.5, -0.5);
    vec2 uv = facePlane(pos, hit.axis) * scale;
    mat2 grad = mat2(scale.x, 0.0, 0.0, scale.y) * tileGrad(hit, ray.dir, 1.0);
    vec4 texel = sampleLayer(layer, fract(uv), grad, pos - ray.dir * 0.01);
    ivec3 p = hit.block & -cell;
    if (face == 2) p.y--;
    Brick brick = brickAt(p);
    vec2 light = max(probe(p, brick).xy, neighborLight(p, brick, p + ivec3(0, cell, 0)).xy);
    light.x = max(light.x, float((layer.light >> 8u) & 15u));
    vec3 color = texel.rgb * vertexLight(vec3(light, 1.0), layer.light) * (float(layer.light & 255u) / 255.0);
    return vec4(fogged(color, ray.dir, hit.t), texel.a);
}

// Premultiplied front-to-back compositing. Carry the open interval across brick and source
// boundaries. Its color is sampled while the correct source atlas, lightmap and fog are active.
vec4 front = vec4(0.0);
vec4 surface;
float waterStart;
float waterEnd = -1.0;
bool underwater;

void finishWater() {
    if (waterEnd < 0.0) return;
    float transmission = (1.0 - surface.a) * exp(-0.085 * (waterEnd - waterStart));
    front += (1.0 - front.a) * (1.0 - transmission) * vec4(surface.rgb, 1.0);
    waterEnd = -1.0;
}

// Clip a cell's occupied vertical interval against this HDDA step. Only a completely
// filled brick may use the entire brick span, even when every material ID is identical.
bool clipFluid(Ray ray, uint info, int cell, inout Cursor hit, inout float exitT) {
    if ((info & 4095u) == uint(min(cell, 16) * 9)) return true;
    float base = float(hit.block.y & -cell);
    float unit = float(max(1, cell >> 4));
    float bottom = base + float((info >> 8u) & 15u) * unit;
    float top = base + float(info & 255u) * unit / 9.0;
    if (ray.stepDir.y == 0) return rayOrigin.y >= bottom && rayOrigin.y < top;
    vec2 planes = (vec2(bottom, top) - rayOrigin.y) * ray.inv.y;
    float enter = min(planes.x, planes.y);
    exitT = min(exitT, max(planes.x, planes.y));
    if (enter > hit.t) {
        hit.t = enter;
        hit.axis = 1;
    }
    return hit.t < exitT;
}

// The traversal mask skips native sections, but their retained voxels can tell us that a
// section boundary is inside the same lake. Do not draw a second water face at view distance.
bool waterBehind(Ray ray, Cursor hit) {
    ivec3 p = hit.block;
    p[hit.axis] -= ray.stepDir[hit.axis];
    if (p.y < 0 || p.y >= Grid.z || (p[hit.axis] >> 4) == (hit.block[hit.axis] >> 4)) return false;
    Brick b = brickAt(p);
    if (b.cell == 0) return false;
    uint info = geometryInfo(materialAt(b, voxelIndex(p, b.cell)));
    if ((info & WATER) == 0u) return false;
    float y = rayOrigin.y + ray.dir.y * hit.t - float(p.y & -b.cell);
    y /= float(max(1, b.cell >> 4));
    return y >= float((info >> 8u) & 15u) && y <= float(info & 255u) / 9.0;
}

uint trace(Ray ray, float first, float end, inout Cursor c, out int cell) {
    // Perspective projection scales one camera-parallel block by focalPixels / clip.w.
    // Select the coarsest voxel fitting the pixel budget, even on oblique rays.
    vec2 maxEdge = viewDepth * (Settings.x / focalPixels);
    currentLevel = -1;
    for (int i = 0; i < 640 && c.t < end; i++) {
        if (c.block.y < 0 || c.block.y >= Grid.z) break;
        if (c.t < 1152.0 && nativeSection(c.block)) {
            currentLevel = 0;
            ivec3 low = c.block & -16;
            advance(ray, low, low + 16, c);
            continue;
        }
        float edge = max(1.0, maxEdge.x + c.t * maxEdge.y);
        int level = min(levelCount - 1, findMSB(int(edge)));
        // Dither at the parent voxel scale, anchored to integer world space.
        // One traversal per ray. A missing child can borrow any resident ancestor.
        if (level + 1 < levelCount) {
            float coverage = edge / float(2 << level);
            if (coverage > 0.80) {
                ivec3 world = c.block + ivec3(Grid.x,0,Grid.y) * 16;
                uvec3 cellPos = uvec3(world >> (level + 1));
                uint h = cellPos.x * 0x8da6b343u ^ cellPos.y * 0xd8163841u ^ cellPos.z * 0xcb1ab31fu;
                h ^= h >> 16u;
                if (float(h & 65535u) < smoothstep(0.80, 1.0, coverage) * 65536.0) level++;
            }
        }
        ivec3 q = sectionAt(c.block, level);
        int pointer = lookup(q, level);
        // Near-first streaming and a wide FOV can leave only the child resident.
        if (pointer == 0 && level > 0) {
            ivec3 child = sectionAt(c.block, level - 1);
            int fine = lookup(child, level - 1);
            if (fine != 0) {
                q = child;
                pointer = fine;
                level--;
            }
        }
        int requested = level;
        while (pointer == 0 && level + 1 < levelCount) {
            level++;
            q >>= 1;
            pointer = lookup(q, level);
        }
        incomingLevel = currentLevel;
        brickEntry = c.t;
        currentLevel = pointer == 0 ? -1 : level;
        if (pointer == 0 || tags[bases.y + pointer - 1 + 8] == 0) {
            int skip = 16 << requested;
            if (pointer != 0 && requested == level && emptyGroup(q, level)) skip *= 4;
            ivec3 low = c.block & -skip;
            advance(ray, low, low + skip, c);
            continue;
        }
        Brick brick = readBrick(c.block, level, pointer);
        cell = brick.cell;
        int span = 8 * cell;
        ivec3 lo = c.block & -span;
        ivec3 hi = lo + span;
        // A borrowed brick can be larger than the missing page. Never step past
        // a neighbouring finer page just because the borrowed parent is empty.
        if (level > requested + 1) {
            span = 16 << requested;
            lo = c.block & -span;
            hi = lo + span;
        }
        int mask = (brick.tag >> 23) & 255;
        bool same = brick.tag >= 0 || (brick.tag & 0x00400000) != 0;
        if (brick.tag >= 0 ? (brick.tag & 65535) == 0 : mask == 0) {
            advance(ray, lo, hi, c);
            continue;
        }
        int halfSpan = 4 * cell;
        for (int j = 0; j < 24 && c.t < end; j++) {
            ivec3 upper = ivec3(notEqual(c.block & halfSpan, ivec3(0)));
            int octant = (upper.y << 2) | (upper.z << 1) | upper.x;
            int stepSize = halfSpan;
            uint id = 0u, info = 0u;
            if (same || (mask & (1 << octant)) != 0) {
                id = materialAt(brick, voxelIndex(c.block, cell));
                info = geometryInfo(id);
                if (id != 0u && info == 0u) return id;
                if (info == CUTOUT) {
                    if (leafHit(ray, c, cell, id)) return id;
                    info = 0u;
                }
                stepSize = same && (info & 4095u) == uint(min(cell, 16) * 9) ? span : cell;
            }
            Cursor hit = c;
            float entryT = c.t;
            stepSize = min(stepSize, span);
            ivec3 base = c.block & -stepSize;
            advance(ray, base, base + stepSize, c);
            float exitT = min(c.t, end);
            uint bed = (info >> 12u) & 65535u;
            if (bed != 0u) {
                float floorY = float((hit.block.y & -cell) + int((info >> 8u) & 15u) * max(1, cell >> 4));
                if (rayOrigin.y + hit.t * ray.dir.y < floorY) {
                    c = hit;
                    return bed;
                }
                if (ray.stepDir.y >= 0 || (floorY - rayOrigin.y) * ray.inv.y >= exitT) bed = 0u;
            }
            if (info != 0u && clipFluid(ray, info, cell, hit, exitT)) {
                if ((info & LAVA) != 0u) {
                    c = hit;
                    return id;
                }
                if (hit.t > waterEnd + 0.00025) {
                    finishWater();
                    waterStart = hit.t;
                    underwater = hit.t == first || (hit.t == entryT && waterBehind(ray, hit));
                    surface = fluidColor(ray, hit, cell, id, false);
                    if (underwater) surface.a = 0.0;
                }
                // From inside a lake, the visible surface is the exit through the top plane.
                if (underwater && ray.stepDir.y > 0 && exitT < min(c.t, end)) {
                    surface = fluidColor(ray, Cursor(hit.block, exitT, 1), cell, id, true);
                }
                waterEnd = exitT;
                // Below one 8-bit display step of transmission, background detail is invisible.
                if (waterEnd - waterStart > 66.0 || front.a >= 0.996) {
                    finishWater();
                    return 0u;
                }
            }
            if (bed != 0u) {
                c = hit;
                c.t = exitT;
                c.axis = 1;
                return bed;
            }
            if (any(lessThan(c.block, lo)) || any(greaterThanEqual(c.block, hi))) break;
        }
    }
    return 0u;
}

Cursor beginInterval(Ray ray, float enter) {
    vec3 start = rayOrigin + ray.dir * enter;
    ivec3 block = ivec3(mix(floor(start), ceil(start)-1.0, lessThan(ray.dir,vec3(0.0))));
    block.y = clamp(block.y,0,Grid.z-1);
    return Cursor(block, enter, 1);
}

void main() {
    vec2 focal = 0.5 * vec2(textureSize(SceneDepth, 0)) * abs(vec2(ProjMat[0][0], ProjMat[1][1]));
    focalPixels = max(1.0, max(focal.x, focal.y));
    vec3 dir = normalize(nearVector);
    float first = length(nearVector);
    rayDx = dFdx(nearVector) / first;
    rayDy = dFdy(nearVector) / first;
    float limit = 1e30;

    // Limit traversal by the existing opaque scene without reading the active depth attachment.
    float scene = texelFetch(SceneDepth, ivec2(gl_FragCoord.xy), 0).r;
    mat4 clip = ProjMat * ViewRotation;
    vec4 originClip = clip * vec4(rayOffset, 1.0);
    vec4 dirClip = clip * vec4(dir, 0.0);
    viewDepth = vec2(originClip.w, dirClip.w);
    if (scene < 1.0) {
        float ndc = mix(scene * 2.0 - 1.0, scene, Settings.y);
        limit = (ndc * originClip.w - originClip.z) / (dirClip.z - ndc * dirClip.w);
        if (first >= limit) discard;
    }

    Ray ray = Ray(dir, 1.0 / mix(dir, vec3(1.0), equal(dir, vec3(0.0))), ivec3(sign(dir)));
    Cursor c;
    int cell;
    uint id = 0u;
    // Continue through water across disjoint source intervals until an opaque hit.
    for (int i = 0; i < Camera.w; i++) {
        activeSource = dir.y < 0.0 ? Camera.w - 1 - i : i;
        LodSource src = Sources[activeSource];
        Eye = src.eye;
        Grid = ivec4(Camera.xy, src.info.x, Camera.z);
        maskBase = src.info.y;
        tintBase = src.info.z;
        levelCount = src.info.w;
        bases = src.base;
        rayOrigin = Eye.xyz + rayOffset;

        float enter = first;
        float end = min(Eye.w, limit);
        if (abs(dir.y) < 1e-8) {
            if (rayOrigin.y < 0.0 || rayOrigin.y >= Grid.z) continue;
        } else {
            vec2 planes = (vec2(0.0, Grid.z) - rayOrigin.y) / dir.y;
            enter = max(enter, min(planes.x, planes.y));
            end = min(end, max(planes.x, planes.y));
        }
        if (enter >= end) continue;
        c = beginInterval(ray, enter);
        id = trace(ray, first, end, c, cell);
        if (id != 0u || front.a >= 0.996) break;
    }
    finishWater();
    if (id == 0u) {
        if (front.a == 0.0) discard;
        // Preserve the existing opaque depth, including the sky clear value.
        gl_FragDepth = scene;
        fragColor = front;
        return;
    }

    vec4 hitClip = originClip + dirClip * c.t;
    float z = hitClip.z / hitClip.w;
    float depth = mix(z * 0.5 + 0.5, z, Settings.y);
    if (scene < 1.0 && depth >= scene) discard;
    gl_FragDepth = clamp(depth, 0.0, 0.99999994);

    if ((geometryInfo(id) & LAVA) != 0u) {
        fragColor = front + (1.0 - front.a) * vec4(fluidColor(ray, c, cell, id, false).rgb, 1.0);
        return;
    }

    vec3 hit = rayOrigin + dir * c.t;
    int face = c.axis * 2 + (dir[c.axis] < 0.0 ? 1 : 0);
    mat2 grad = tileGrad(c, dir, 1.0 / float(cell));
    vec2 uv = faceUV(hit, c.axis, cell);
    uint index = uint(bases.w) + (id == 65535u ? 0u : id) * 12u + uint(face * 2);
    Layer base = layers[index];
    Layer overlay = layers[index + 1u];
    overlay.light &= ~CUTOUT;
    vec3 tintPos = hit + dir * 0.01;
    FaceSamples samples = sampleFace(c, cell, face, hit, base.light | overlay.light);
    vec3 color = vec3(0.5);
    vec3 light = faceLight(samples, base.light);
    if (base.light != 0u) {
        color = sampleLayer(base, uv, grad, tintPos).rgb * light * (float(base.light & 255u) / 255.0);
        if (overlay.light != 0u) {
            vec4 cover = sampleLayer(overlay, uv, grad, tintPos);
            if (overlay.light != base.light) light = faceLight(samples, overlay.light);
            color = mix(color, cover.rgb * light * (float(overlay.light & 255u) / 255.0), cover.a);
        }
    } else color *= light;
    fragColor = front + (1.0 - front.a) * vec4(fogged(color, dir, c.t), 1.0);
}
