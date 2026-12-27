// Combined at load time with the selected pack's own voxy_emitFragment implementation.
// Material data is resolved at output resolution. Do not filter IDs or mix lit history here.
struct VoxyFragmentParameters {
    vec4 sampledColour;
    vec2 tile;
    vec2 uv;
    uint face;
    uint modelId;
    vec2 lightMap;
    vec4 tinting;
    uint customId;
};

void voxy_emitFragment(VoxyFragmentParameters parameters);

layout(std430, binding = 6) readonly buffer MiaFront { uvec4 miaBases; uvec4 miaPadding[3]; uint miaFront[]; };
layout(std430, binding = 4) readonly buffer MiaBottom { uint miaBottom[]; };
uniform vec2 miaDepth;
layout(std430, binding = 3) readonly buffer MiaMaterials { uint miaMaterials[]; };
uniform int miaUvPlane;
vec4 miaHitCoord;

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    int index = pixel.y * int(miaBases.w) + pixel.x;
    int src = 4 * index;
    uvec4 data;
    for (int i = 0; i < 4; ++i) data[i] = miaFront[src + i];
    if (data.z == 0u) discard;
    uint uv = miaFront[miaUvPlane + index];
    bool water = (data.y & (1u << 27)) != 0u;
#ifdef MIA_WATER
    if (!water) discard;
#else
    if (water) {
        for (int i = 0; i < 4; ++i) data[i] = miaBottom[src + i];
        if (data.z == 0u) discard;
        uv = miaBottom[miaUvPlane + index];
    }
#endif
    float invW = 1.0 / uintBitsToFloat(data.z);
    // vxProj has z = A * clip.w + B, also when the camera is bobbing.
    float depth = clamp(0.5 * (miaDepth.x + miaDepth.y * invW) + 0.5, 0.0, 0.99999994);
    gl_FragDepth = depth;
    miaHitCoord = vec4(gl_FragCoord.xy, depth, invW);

    uint id = data.w & 65535u;
    VoxyFragmentParameters params;
    params.sampledColour = unpackUnorm4x8(data.x);
    params.tinting = vec4(unpackUnorm4x8(data.y).rgb, 1.0);
    params.face = (data.y >> 24) & 7u;
    params.lightMap = unpackUnorm4x8(data.w).zw;
    params.modelId = id;
    // Each BrickMap face is one tile. Its UV uses the same block atlas as sampledColour.
    params.tile = vec2(0.0);
    params.uv = unpackUnorm2x16(uv);
    uint material = miaBases[(data.y >> 28) & 3u] + 13u * (id == 65535u ? 0u : id);
    params.customId = miaMaterials[(material + 12u) * 8u + 7u];
    voxy_emitFragment(params);
}
