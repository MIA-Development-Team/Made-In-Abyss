layout(std140) uniform LodView {
    mat4 ViewRotation;
    vec4 Eye;          // Relative to the camera chunk XZ and displayed source floor, w = radius.
    ivec4 Grid;        // Camera chunk XZ, source height, directory side.
    vec4 Settings;     // Target cell pixels, clip-space Z in [0,1], ambient occlusion enabled.
};
