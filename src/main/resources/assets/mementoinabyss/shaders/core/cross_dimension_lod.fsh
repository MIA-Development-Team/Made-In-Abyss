#version 430 core

#moj_import <minecraft:projection.glsl>
#moj_import <minecraft:fog.glsl>
#moj_import <mementoinabyss:lod_view.glsl>

uniform sampler2D Sampler0;
uniform sampler2D Sampler2;
uniform sampler2D SceneDepth;

// LodBrickMap and LodMaterials own the std430 layout.
layout(std430, binding = 0) readonly buffer Directory { ivec4 columns[]; };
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

flat in vec3 rayOrigin;
noperspective in vec3 nearVector;
out vec4 fragColor;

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

// Both HDDA and all lighting probes choose from the same two resident levels.
// The nearest point of the 16³ section is independent of which pixel hit it.
struct Brick {
    int cell;
    int tag;
    int plane;
};

float pixelsPerBlock;

Brick brickAt(ivec3 p) {
    ivec2 chunk = (p.xz >> 4) + Grid.xy;
    ivec2 slot = chunk & (Grid.w - 1);
    ivec4 column = columns[slot.y * Grid.w + slot.x];
    if (column.z == 0 || any(notEqual(column.xy, chunk))) return Brick(0, 0, 0);

    int y = clamp(p.y, 0, Grid.z - 1);
    int section = column.w + (y >> 4) * 10;
    int cell = tags[section];
    if (cell == 0) return Brick(0, 0, 0);

    vec3 lo = vec3(ivec3(p.x, y, p.z) & -16);
    vec3 delta = clamp(Eye.xyz, lo, lo + 16.0) - Eye.xyz;
    float cutoff = float(2 * cell) * pixelsPerBlock / Settings.x;
    bool coarse = cell < 16 && dot(delta, delta) >= cutoff * cutoff;
    if (coarse) cell *= 2;

    int b = cell == 1 ? ((y & 8) >> 1) | ((p.z & 8) >> 2) | ((p.x & 8) >> 3) : 0;
    int tag = tags[section + (coarse ? 9 : 1 + b)];
    int plane = column.w + (Grid.z >> 4) * 10 + (p.y < 0 ? 0 : 80) + (coarse ? 64 : 0);
    return Brick(cell, tag, plane);
}

int voxelIndex(ivec3 p, int cell) {
    // All LOD cells are powers of two. This index is shared by light and material.
    int shift = findLSB(cell);
    int edge = min(8, 16 >> shift);
    ivec3 local = (p >> shift) & (edge - 1);
    return (local.y * edge + local.z) * edge + local.x;
}

int mixedStart(int tag) {
    return (tag & 0x007fffff) * 384;
}

uint materialAt(Brick brick, int i) {
    if (brick.tag >= 0) return uint(brick.tag & 65535);
    return (words[mixedStart(brick.tag) + (i >> 1)] >> ((i & 1) * 16)) & 65535u;
}

uint trace(Ray ray, float end, inout Cursor c, out int cell) {
    // At most 447 aligned 8-block regions in a ray of length 2048.
    for (int i = 0; i < 512 && c.t < end; i++) {
        if (c.block.y < 0 || c.block.y >= Grid.z) break;
        Brick brick = brickAt(c.block);
        cell = brick.cell;
        int span = brick.cell == 1 ? 8 : 16;
        ivec3 lo = c.block & -span;
        ivec3 hi = lo + span;
        if (brick.tag >= 0) {
            uint material = uint(brick.tag & 65535);
            if (material != 0u) return material;
        }
        // The eight occupancy bits exclude light-only air, including in the coarser mip.
        int mask = (brick.tag >> 23) & 255;
        if (brick.tag >= 0 || mask == 0) {
            advance(ray, lo, hi, c);
            continue;
        }
        int halfSpan = span >> 1;
        for (int j = 0; j < 24 && c.t < end; j++) {
            ivec3 upper = ivec3(notEqual(c.block & halfSpan, ivec3(0)));
            int octant = (upper.y << 2) | (upper.z << 1) | upper.x;
            int stepSize = halfSpan;
            if ((mask & (1 << octant)) != 0) {
                uint material = materialAt(brick, voxelIndex(c.block, cell));
                if (material != 0u) return material;
                stepSize = cell;
            }
            ivec3 base = c.block & -stepSize;
            advance(ray, base, base + stepSize, c);
            if (any(lessThan(c.block, lo)) || any(greaterThanEqual(c.block, hi))) break;
        }
    }
    return 0u;
}

vec4 sampleLayer(Layer layer, vec2 tile, float footprint) {
    vec2 size = abs(layer.du) + abs(layer.dv);
    vec2 texels = vec2(textureSize(Sampler0, 0));
    vec2 pixelSize = size * texels;
    float maxMip = min(float(textureQueryLevels(Sampler0) - 1), log2(max(1.0, min(pixelSize.x, pixelSize.y))));
    float mip = clamp(log2(max(footprint * max(pixelSize.x, pixelSize.y), 1.0)), 0.0, maxMip);
    vec2 inset = min(size * 0.5, vec2(0.5 * exp2(ceil(mip))) / texels);
    vec2 center = layer.origin + (layer.du + layer.dv) * 0.5;
    vec2 uv = layer.origin + tile.x * layer.du + tile.y * layer.dv;
    vec2 extent = 0.5 * size - inset;
    vec4 texel = textureLod(Sampler0, clamp(uv, center - extent, center + extent), mip);
    return vec4(texel.rgb * unpackUnorm4x8(layer.tint).bgr, texel.a);
}

vec2 lightAt(ivec3 p, Brick brick, int i) {
    int value;
    if (p.y < 0 || p.y >= Grid.z) {
        int shift = findLSB(brick.cell);
        ivec2 local = (p.xz & 15) >> shift;
        i = local.y * (16 >> shift) + local.x;
        value = tags[brick.plane + (i >> 2)] >> ((i & 3) * 8);
    } else if (brick.tag < 0) {
        value = int(words[mixedStart(brick.tag) + 256 + (i >> 2)]) >> ((i & 3) * 8);
    } else {
        value = brick.tag >> 16;
    }
    return vec2(value & 15, (value >> 4) & 15);
}

uint properties(Brick brick, int i) {
    uint id = materialAt(brick, i);
    return id == 0u || id == 65535u ? 0u : layers[id * 12u].light;
}

// A face's probes usually share the center brick. Across a boundary the neighbor
// may select a different mip, so resolve it using its own coordinates.
Brick neighbor(ivec3 center, Brick brick, ivec3 p) {
    int span = brick.cell == 1 ? 8 : 16;
    if (all(equal((p ^ center) & -span, ivec3(0)))) return brick;
    return brickAt(p);
}

bool blocksLight(ivec3 center, Brick brick, ivec3 p) {
    if (p.y < 0 || p.y >= Grid.z) return false;
    Brick other = neighbor(center, brick, p);
    return other.cell != 0 && (properties(other, voxelIndex(p, other.cell)) & 8192u) != 0u;
}

// Block light, sky light and BlockState.getShadeBrightness at the sampled position.
vec3 probe(ivec3 p, Brick brick) {
    if (brick.cell == 0) return vec3(0.0, 0.0, 1.0);
    int i = voxelIndex(p, brick.cell);
    vec2 light = lightAt(p, brick, i);
    uint state = p.y < 0 || p.y >= Grid.z ? 0u : properties(brick, i);
    if (state == 0u) return vec3(light, 1.0);
    light.x = max(light.x, float((state >> 8u) & 15u));
    if ((state & 32768u) != 0u) light = vec2(15.0);
    return vec3(light, float((state >> 16u) & 255u) / 255.0);
}

vec3 neighborLight(ivec3 center, Brick brick, ivec3 p) {
    return probe(p, neighbor(center, brick, p));
}

vec3 vertexLight(vec3 value, uint flags) {
    float emission = float((flags >> 24u) & 15u);
    vec2 light = emission > 0.0 ? max(floor(value.xy), vec2(emission)) : value.xy;
    return textureLod(Sampler2, (light + 0.5) / 16.0, 0.0).rgb * value.z;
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
    vec3 center = probe(p, brick);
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

void main() {
    pixelsPerBlock = float(textureSize(SceneDepth, 0).y) * abs(ProjMat[1][1]) * 0.5;
    vec3 dir = normalize(nearVector);
    if (abs(dir.y) < 1e-8 && (rayOrigin.y < 0.0 || rayOrigin.y >= Grid.z)) discard;
    float enter = length(nearVector);
    float end = Eye.w;
    if (abs(dir.y) >= 1e-8) {
        vec2 planes = (vec2(0.0, Grid.z) - rayOrigin.y) / dir.y;
        enter = max(enter, min(planes.x, planes.y));
        end = min(end, max(planes.x, planes.y));
    }
    if (enter >= end) discard;

    // Limit traversal by the existing opaque scene without reading the active depth attachment.
    float scene = texelFetch(SceneDepth, ivec2(gl_FragCoord.xy), 0).r;
    mat4 clip = ProjMat * ViewRotation;
    vec4 originClip = clip * vec4(rayOrigin - Eye.xyz, 1.0);
    vec4 dirClip = clip * vec4(dir, 0.0);
    if (scene < 1.0) {
        float ndc = mix(scene * 2.0 - 1.0, scene, Settings.y);
        float stop = (ndc * originClip.w - originClip.z) / (dirClip.z - ndc * dirClip.w);
        end = min(end, stop);
        if (enter >= end) discard;
    }

    vec3 start = rayOrigin + dir * enter;
    ivec3 block = ivec3(mix(floor(start), ceil(start) - 1.0, lessThan(dir, vec3(0.0))));
    block.y = clamp(block.y, 0, Grid.z - 1);
    Cursor c = Cursor(block, enter, 1);
    Ray ray = Ray(dir, 1.0 / mix(dir, vec3(1.0), equal(dir, vec3(0.0))), ivec3(sign(dir)));
    int cell;
    uint id = trace(ray, end, c, cell);
    if (id == 0u) discard;

    vec4 hitClip = originClip + dirClip * c.t;
    float z = hitClip.z / hitClip.w;
    float depth = mix(z * 0.5 + 0.5, z, Settings.y);
    if (scene < 1.0 && depth >= scene) discard;
    gl_FragDepth = clamp(depth, 0.0, 0.99999994);

    vec3 hit = rayOrigin + dir * c.t;
    int face = c.axis * 2 + (dir[c.axis] < 0.0 ? 1 : 0);
    float footprint = c.t / max(1.0, pixelsPerBlock * abs(dir[c.axis]));
    vec2 uv = fract(c.axis == 0 ? hit.zy : c.axis == 1 ? hit.xz : hit.xy);
    uint index = (id == 65535u ? 0u : id) * 12u + uint(face * 2);
    Layer base = layers[index];
    Layer overlay = layers[index + 1u];
    FaceSamples samples = sampleFace(c, cell, face, hit, base.light | overlay.light);
    vec3 color = vec3(0.5);
    vec3 light = faceLight(samples, base.light);
    if (base.light != 0u) {
        color = sampleLayer(base, uv, footprint).rgb * light * (float(base.light & 255u) / 255.0);
        if (overlay.light != 0u) {
            vec4 cover = sampleLayer(overlay, uv, footprint);
            if (overlay.light != base.light) light = faceLight(samples, overlay.light);
            color = mix(color, cover.rgb * light * (float(overlay.light & 255u) / 255.0), cover.a);
        }
    } else color *= light;
    fragColor = apply_fog(vec4(color, 1.0), c.t, fog_cylindrical_distance(dir * c.t), FogEnvironmentalStart,
            FogEnvironmentalEnd, Eye.w * 0.8, Eye.w, FogColor);
}
