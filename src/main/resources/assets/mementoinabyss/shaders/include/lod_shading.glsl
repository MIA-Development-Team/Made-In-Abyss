vec3 tintSample(ivec3 quart, int channel, vec3 fallback) {
    int pointer = page(table, sectionAt(quart << (currentLevel + 2), currentLevel), currentLevel);
    if (pointer == 0) return fallback;
    int row = tags[bases.y + pointer - 1 + 8];
    if (row == 0) return fallback;
    ivec3 v = quart & 3;
    int index = (v.y * 16 + v.z * 4 + v.x) * 4;
    return unpackUnorm4x8(tintOrWater[tintBase + row - 1 + index + channel]).bgr;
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
        int plane = bases.z + (brick.plane - 1) * BRICK_WORDS + (p.y < 0 ? 0 : 64);
        value = int(words[plane + (i >> 2)]) >> ((i & 3) * 8);
    } else if (brick.tag < 0) {
        value = int(words[mixedStart(brick.tag) + 256 + (i >> 2)]) >> ((i & 3) * 8);
    } else {
        value = brick.tag >> 16;
    }
    return vec2(value & 15, (value >> 4) & 15);
}

// Six pairs of face layers followed by one metadata layer (LodMaterials).
uint materialBase(uint id) {
    return uint(bases.w) + (id == 65535u ? 0u : id) * 13u;
}

uint properties(Brick brick, int i) {
    uint id = materialAt(brick, i);
    return id == 0u || id == 65535u ? 0u : layers[materialBase(id)].light;
}

// A face's probes usually share the center brick. Across a boundary the neighbor
// may select a different mip, so resolve it using its own coordinates.
Brick neighbor(ivec3 center, Brick brick, ivec3 p) {
    int span = 8 * brick.cell;
    if (brick.cell != 0 && all(equal((p ^ center) & -span, ivec3(0)))) return brick;
    return brickAt(p, brick.cell == 0 ? currentLevel : findLSB(brick.cell));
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
#ifdef LOD_GBUFFER
    // Interpolate the light coordinates instead of sampling the vanilla lightmap.
    return vec3(uv, value.z);
#else
    if (activeSource == 0) return textureLod(Light0, uv, 0.0).rgb * value.z;
    if (activeSource == 1) return textureLod(Light1, uv, 0.0).rgb * value.z;
    return textureLod(Light2, uv, 0.0).rgb * value.z;
#endif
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
    Brick brick = brickAt(p, currentLevel);
    // When two grids disagree on a silhouette, the hit grid can have a solid
    // neighbour at the point the ray just left. Probe the actual incoming air.
    if (c.t == brickEntry && incomingLevel >= 0 && incomingLevel != currentLevel) {
        ivec3 entry = c.block + normal;
        Brick previous = brickAt(entry, incomingLevel);
        if (previous.cell != 0 && (properties(previous, voxelIndex(entry, previous.cell)) & 8192u) == 0u) {
            brick = previous;
            p = entry;
            cell = previous.cell;
            origin = entry & -cell;
        }
    }
    vec3 center = brick.cell == 0 ? probe(c.block, brickAt(c.block, currentLevel)) : probe(p, brick);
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
    uint info = layers[materialBase(id) + 1u].light;
    return (info & (WATER | LAVA)) == 0u ? info & CUTOUT : info;
}

vec2 faceUV(vec3 hit, int axis, int cell) {
    return fract(facePlane(hit, axis) / float(cell));
}

bool leafHit(Ray ray, Cursor c, int cell, uint id) {
    int face = 2 * c.axis + (ray.dir[c.axis] < 0.0 ? 1 : 0);
    Layer layer = layers[materialBase(id) + uint(face * 2)];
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
vec2 fluidSample(Ray ray, Cursor hit, int cell, int face, Layer layer, vec3 pos, out vec2 uv, out mat2 grad) {
    vec2 scale = hit.axis == 1 ? vec2(1.0) : vec2(0.5, -0.5);
    uv = fract(facePlane(pos, hit.axis) * scale);
    grad = mat2(scale.x, 0.0, 0.0, scale.y) * tileGrad(hit, ray.dir, 1.0);
    ivec3 p = hit.block & -cell;
    if (face == 2) p.y--;
    Brick brick = brickAt(p, currentLevel);
    vec2 light = max(probe(p, brick).xy, neighborLight(p, brick, p + ivec3(0, cell, 0)).xy);
    light.x = max(light.x, float((layer.light >> 8u) & 15u));
    return light;
}

vec4 fluidColor(Ray ray, Cursor hit, int cell, uint id, bool exiting) {
    int face = hit.axis * 2 + ((ray.dir[hit.axis] < 0.0) != exiting ? 1 : 0);
    Layer layer = layers[materialBase(id) + uint(face * 2)];
    vec3 pos = rayOrigin + ray.dir * hit.t;
    vec2 uv;
    mat2 grad;
    vec2 light = fluidSample(ray, hit, cell, face, layer, pos, uv, grad);
    vec4 texel = sampleLayer(layer, uv, grad, pos - ray.dir * 0.01);
    vec3 color = texel.rgb * vertexLight(vec3(light, 1.0), layer.light) * (float(layer.light & 255u) / 255.0);
    return vec4(fogged(color, ray.dir, hit.t), texel.a);
}

uint surfaceTag(Cursor c, vec3 dir, uint id) {
    int face = c.axis * 2 + (dir[c.axis] < 0.0 ? 1 : 0);
    return id | (uint(face) << 16) | (uint(activeSource) << 19) | (uint(currentLevel) << 21);
}

vec4 solidColor(Cursor c, vec3 dir, uint id) {
    int cell = 1 << currentLevel;
    vec3 hit = rayOrigin + dir * c.t;
    int face = c.axis * 2 + (dir[c.axis] < 0.0 ? 1 : 0);
    mat2 grad = tileGrad(c, dir, 1.0 / float(cell));
    vec2 uv = faceUV(hit, c.axis, cell);
    uint index = materialBase(id) + uint(face * 2);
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
    return vec4(fogged(color, dir, c.t), 1.0);
}

// Water opacity accumulates over length, independently of the number of HDDA steps.
vec4 waterColor(vec4 surface, float lengthInWater) {
    float transmission = (1.0 - surface.a) * exp(-0.085 * lengthInWater);
    return (1.0 - transmission) * vec4(surface.rgb, 1.0);
}

// A completed fluid pixel reuses its entry record. Unobstructed water only
// contributes color, so it keeps the destination pixel's original depth.
void storeFluid(int index, Ray ray, vec4 front, float surfaceDepth, uint id, Cursor c) {
    if (id == 0u) {
        hits[index] = front.a > 0.0
                ? uvec4(packUnorm4x8(front), floatBitsToUint(surfaceDepth), SHADED | NO_BOTTOM, 0u)
                : uvec4(0u);
        return;
    }
    vec4 back = (geometryInfo(id) & LAVA) != 0u
            ? vec4(fluidColor(ray, c, 1 << currentLevel, id, false).rgb, 1.0)
            : solidColor(c, ray.dir, id);
    vec4 color = front + (1.0 - front.a) * back;
    hits[index] = uvec4(packUnorm4x8(color), floatBitsToUint(hitDepth(c.t)),
            SHADED | surfaceTag(c, ray.dir, id), 0u);
}
