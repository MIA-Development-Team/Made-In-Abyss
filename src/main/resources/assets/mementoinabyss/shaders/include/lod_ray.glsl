#moj_import <minecraft:projection.glsl>
#moj_import <minecraft:globals.glsl>
#moj_import <minecraft:fog.glsl>
#moj_import <mementoinabyss:lod_view.glsl>
#moj_import <mementoinabyss:lod_grid.glsl>

uniform sampler2D Sampler0;
uniform sampler2D Light0;
uniform sampler2D Light1;
uniform sampler2D Light2;
uniform sampler2D SceneDepth;

// LodBrickMap and LodMaterials own the std430 layout.
layout(std430, binding = 2) readonly buffer Bricks { uint words[]; };
struct Layer {
    vec2 origin;
    vec2 du;
    vec2 dv;
    uint tint;
    uint light;
};
layout(std430, binding = 3) readonly buffer Materials { Layer layers[]; };
// Iris interval tracing writes one water hit per pixel here. Shading rebinds the tint grid.
layout(std430, binding = 5) buffer TintOrWater { uint tintOrWater[]; };

flat in vec3 rayOffset;
noperspective in vec3 nearVector;
flat in vec3 pixelX;
flat in vec3 pixelY;

// Selected once per visited interval. Keep the hit source for shading and all AO probes.
int activeSource;
vec3 rayOrigin;
vec4 Eye;
ivec4 Grid;
ivec4 bases;
ivec4 table;
ivec3 centerSection;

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

void selectSource(int index) {
    activeSource = index;
    LodSource src = Sources[index];
    Eye = src.eye;
    Grid = ivec4(Camera.xy, src.info.x, Camera.z);
    bases = src.base;
    table = ivec4(bases.xy, src.info.y, Grid.z >> 4);
    levelCount = src.info.w;
    tintBase = src.info.z;
    rayOrigin = Eye.xyz + rayOffset;
    centerSection = ivec3(floor(Eye.xyz)) >> 4;
}

Brick readBrick(ivec3 p, int level, int pointer) {
    int offset = bases.y + pointer - 1;
    ivec3 octant = (p >> (level + 3)) & 1;
    int tag = tags[offset + (octant.y * 4 + octant.z * 2 + octant.x)];
    return Brick(1 << level, tag, tags[offset + 9]);
}

// Only missing pages may borrow lighting from a neighbor level. Follow a
// face sampled at a different level exactly to keep its corners consistent.
Brick brickAt(ivec3 p, int level) {
    p.y = clamp(p.y, 0, Grid.z - 1);
    int attempts = level == currentLevel ? 3 : 1;
    for (int i = 0; i < attempts; i++) {
        int lod = level + (i == 0 ? 0 : i == 1 ? -1 : 1);
        if (lod < 0 || lod >= levelCount) continue;
        int pointer = page(table, sectionAt(p, lod), lod);
        if (pointer != 0) return readBrick(p, lod, pointer);
    }
    return Brick(0, 0, 0);
}

int voxelIndex(ivec3 p, int cell) {
    ivec3 local = (p >> findLSB(cell)) & 7;
    return (local.y * 8 + local.z) * 8 + local.x;
}

const int BRICK_WORDS = 388;
int mixedStart(int tag) {
    return bases.z + (tag & 0x003fffff) * BRICK_WORDS;
}

uint materialAt(Brick brick, int i) {
    if (brick.tag >= 0) return uint(brick.tag & 65535);
    return (words[mixedStart(brick.tag) + (i >> 1)] >> ((i & 1) * 16)) & 65535u;
}

// Native TAA uses two half-width planes. Iris gets one hit per output pixel.
layout(std430, binding = 7) buffer HitBuffer { vec2 packJitter; uvec4 hits[]; };
const uint HAS_HIT = 1u << 12;
const uint SHADED = 1u << 28;
const uint NO_BOTTOM = 1u << 29;
const uint WET = 1u << 30;
const uint COMPLEX = 1u << 31;

int rayWidth() {
    return Sampling.w == 0.0 ? (Screen.x + 1) >> 1 : Screen.x;
}

int rayIndex(ivec2 p) {
    return p.y * rayWidth() + p.x;
}

int waterIndex(int index) {
    return index + rayWidth() * Screen.y;
}

int parity(int y) {
    return (y ^ Screen.z) & 1;
}

ivec2 directPixel(ivec2 p) {
    // The last unpaired column of an odd-width target is always traced.
    return ivec2(min(p.x * 2 + parity(p.y), Screen.x - 1), p.y);
}

vec3 rayDx, rayDy;
float first;
vec4 originClip, dirClip;
float sceneDepth(ivec2 pixel) {
    if (Sampling.w != 0.0) pixel = ivec2((vec2(pixel) + 0.5) * Sampling.xy);
    return texelFetch(SceneDepth, pixel, 0).r;
}

Ray cameraRay(float offset, float scene) {
    // The native depth was sampled at the pixel center, without our jitter.
    vec2 jitter = scene < 1.0 ? vec2(0.0) : Sampling.xy;
    // A pack's raster shift is in NDC. Inverse tracing offsets the ray oppositely.
    if (Sampling.w != 0.0) jitter = Sampling.w > 1.0 ? -0.5 * vec2(Screen.xy) * packJitter : vec2(0.0);
    vec3 point = nearVector + pixelX * (offset + jitter.x) + pixelY * jitter.y;
    first = length(point);
    rayDx = pixelX / first;
    rayDy = pixelY / first;
    vec3 dir = point / first;
    mat4 clip = ProjMat * ViewRotation;
    originClip = clip * vec4(rayOffset, 1.0);
    dirClip = clip * vec4(dir, 0.0);
    viewDepth = vec2(originClip.w, dirClip.w);
    vec2 focal = 0.5 * vec2(Screen.xy) * abs(vec2(ProjMat[0][0], ProjMat[1][1]));
    focalPixels = max(1.0, max(focal.x, focal.y));
    return Ray(dir, 1.0 / mix(dir, vec3(1.0), equal(dir, vec3(0.0))), ivec3(sign(dir)));
}

Ray traceRay(ivec2 p, out float scene) {
    bool checker = Sampling.w == 0.0;
    ivec2 pixel = checker ? directPixel(p) : p;
    scene = sceneDepth(pixel);
    return cameraRay(checker ? float(pixel.x - 2 * p.x) - 0.5 : 0.0, scene);
}

float hitDepth(float distance) {
    vec4 point = originClip + dirClip * distance;
    float ndc = point.z / point.w;
    return clamp(mix(ndc * 0.5 + 0.5, ndc, Settings.y), 0.0, 0.99999994);
}

// XZ are signed 17-bit offsets from the eye. The extra bits cover the outer
// 32768-block ring, including a sub-block camera offset at the world border.
uvec4 packHit(Cursor hit, uint id) {
    ivec2 delta = hit.block.xz - ivec2(floor(Eye.xz));
    uint position = (uint(delta.x) & 65535u) | (uint(delta.y) << 16);
    uint high = (uint(delta.x < 0) << 13) | (uint(delta.y < 0) << 14);
    int incoming = hit.t == brickEntry ? incomingLevel + 1 : 0;
    uint tag = uint(hit.axis | (currentLevel << 2) | (incoming << 6) | (activeSource << 10));
    return uvec4(position, uint(hit.block.y) | (id << 16), tag | high | HAS_HIT, floatBitsToUint(hit.t));
}

int sourceOf(uvec4 hit) {
    return int(hit.z >> 10) & 3;
}

int levelOf(uvec4 hit) {
    return int(hit.z >> 2) & 15;
}

ivec3 blockOf(uvec4 hit) {
    ivec2 delta = ivec2(hit.x & 65535u, hit.x >> 16);
    delta -= ivec2((hit.z >> 13) & 1u, (hit.z >> 14) & 1u) * 65536;
    ivec2 xz = delta + ivec2(floor(Sources[sourceOf(hit)].eye.xz));
    return ivec3(xz.x, hit.y & 65535u, xz.y);
}

Cursor unpackHit(uvec4 hit) {
    selectSource(sourceOf(hit));
    currentLevel = levelOf(hit);
    incomingLevel = (int(hit.z >> 6) & 15) - 1;
    brickEntry = uintBitsToFloat(hit.w);
    return Cursor(blockOf(hit), brickEntry, int(hit.z & 3u));
}
