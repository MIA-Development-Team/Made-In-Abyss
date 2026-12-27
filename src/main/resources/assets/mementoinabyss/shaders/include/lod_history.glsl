// Three scalar fields give a 12-byte std430 array stride. The matrix is the
// actual projection used for drawing, including bob, hurt animation and FOV.
struct LodPixel {
    uint rgba;
    uint tag;
    float depth;
};
// Reuse the occupancy and grid bindings after the last traversal barrier.
layout(std430, binding = 4) readonly buffer PreviousFrame {
    mat4 previousClip;
    LodPixel previousPixels[];
};
layout(std430, binding = 6) writeonly buffer CurrentFrame {
    mat4 currentClip;
    LodPixel currentPixels[];
};
