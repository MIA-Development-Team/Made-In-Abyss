#moj_import <mementoinabyss:lod_history.glsl>

flat in mat4 toPrevious;
flat in int fixedView;
out vec4 fragColor;

// The low 25 bits describe block material, face, source and voxel level.
const uint LIQUID = 1u << 25;
const uint VALID = 1u << 26;
const uint OCCLUDED = 1u << 27;
const uint SURFACE_MASK = VALID | (VALID - 1u);
const uint AGE_SHIFT = 28u;

int screenIndex(ivec2 p) {
    return p.y * Screen.x + p.x;
}

vec4 previousColor(ivec2 p) {
    return unpackUnorm4x8(previousPixels[screenIndex(clamp(p, ivec2(0), Screen.xy - 1))].rgba);
}

vec4 filterHistory(vec2 pixel) {
    vec2 position = pixel - 0.5;
    ivec2 p = ivec2(floor(position));
    vec2 w = fract(position);
    vec4 a = mix(previousColor(p), previousColor(p + ivec2(1, 0)), w.x);
    vec4 b = mix(previousColor(p + ivec2(0, 1)), previousColor(p + ivec2(1)), w.x);
    return mix(a, b, w.y);
}

// History states: 0 reset, 1 streaming, 2 reproject, 3 stationary center depth.
// All depth tests stay in the original scene's clip convention.
void accumulate(ivec2 pixel, inout vec4 color, inout float depth, float scene,
                uint tag, bool direct, out uint age) {
    age = 0u;
    // A sky sample can still contain accumulated edge coverage. Drop it when
    // the data changed, even if the preceding jitter sample also missed.
    if (Screen.w == 0 || (tag == 0u && (scene < 1.0 || Screen.w == 1))) return;
    vec2 uv = (vec2(pixel) + 0.5) / vec2(Screen.xy);
    float scale = mix(0.5, 1.0, Settings.y);
    vec4 prev = toPrevious * vec4(uv * 2.0 - 1.0, (depth - 1.0 + scale) / scale, 1.0);
    if (prev.w <= 0.0) return;
    vec2 oldPixel = (prev.xy / prev.w * 0.5 + 0.5) * vec2(Screen.xy);
    ivec2 addr = ivec2(floor(oldPixel));
    if (any(greaterThanEqual(uvec2(addr), uvec2(Screen.xy)))) return;

    LodPixel old = previousPixels[screenIndex(addr)];
    uint oldTag = old.tag & SURFACE_MASK;
    // A previously occluded pixel carries no reusable LOD sample.
    if ((old.tag & OCCLUDED) != 0u) return;
    uint count = 1u + (old.tag >> AGE_SHIFT);
    float weight = float(count) / float(count + 1u);
    float speed = max(length(oldPixel - vec2(pixel) - 0.5), Sampling.z * 0.18);
    bool water = ((oldTag | tag) & LIQUID) != 0u;
    float expected = 1.0 - scale + scale * prev.z / prev.w;
    float farZ = 1.0 - scale + scale * ProjMat[2][2] / ProjMat[2][3];
    float epsilon = max(2e-7, abs(expected - farZ) * 8.0 / (abs(ProjMat[1][1]) * float(Screen.y)));
    bool match = tag == oldTag && abs(old.depth - expected) <= epsilon;
    // Streaming changes only invalidate pixels that no longer match. On an
    // unchanged view, alternating coverage at silhouettes is the AA signal.
    bool stable = Screen.w == 3 || (Screen.w == 1 && match && Sampling.z < 0.008);
    if (stable && speed < 0.025 && scene >= 1.0) {
        // Keep the first unjittered depth while accumulating premultiplied coverage.
        depth = old.depth;
        if (water) weight = min(weight, 0.82);
        color = mix(color, unpackUnorm4x8(old.rgba), weight);
        age = min(15u, count);
        return;
    }

    if (tag == 0u && oldTag == 0u) return;
    if (!match && (Screen.w == 1 || scene < 1.0 || speed >= 1.05)) return;
    float cap = (direct ? 0.78 : 0.85) / (1.0 + 0.48 * speed);
    if (!match) cap *= 1.0 - smoothstep(0.1, 1.05, speed);
    if (water) cap = min(cap, 0.4);
    weight = min(weight, cap);
    float bound = 0.24 / (1.0 + 0.55 * speed);
    vec4 past = clamp(filterHistory(oldPixel), color - bound, color + bound);
    color = mix(color, past, weight);
    if (weight >= 0.2) age = min(7u, count);
}

void resolve(ivec2 pixel, vec4 color, float depth, float scene, uint tag, bool direct) {
    uint age;
    accumulate(pixel, color, depth, scene, tag, direct, age);
    if (tag == 0u && scene < 1.0) tag = OCCLUDED;
    currentPixels[screenIndex(pixel)] = LodPixel(packUnorm4x8(color), tag | (age << AGE_SHIFT), depth);
    if (color.a < 0.001) discard;
    gl_FragDepth = depth;
    fragColor = color;
}
