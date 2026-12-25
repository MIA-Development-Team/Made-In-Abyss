struct LodSource {
    vec4 eye;       // Relative to aligned origin XZ and displayed source floor, w = radius.
    ivec4 info;     // Height, mask offset (uvec2), tint offset (uint), available levels.
    ivec4 base;     // Section, stack word, brick word and material layer offsets.
    vec4 detail;    // Radius of the high-resolution region about the abyss axis.
};

layout(std140) uniform LodView {
    mat4 ViewRotation;
    ivec4 Camera;      // Aligned origin chunk XZ, directory side, visible sources.
    vec4 Settings;     // Projected first transition distance, clip-space Z in [0,1], ambient occlusion, biome blend radius.
    LodSource Sources[3]; // Bottom to top, disjoint vertical intervals.
};
