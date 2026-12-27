#version 430 core

#moj_import <mementoinabyss:lod_ray.glsl>
#moj_import <mementoinabyss:lod_shading.glsl>

// Shade a single water interval and its optional bottom. Complex rays keep
// their original entry until the next pass.
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    int index = rayIndex(p);
    uvec4 bottom = hits[index];
    if ((bottom.z & (WET | COMPLEX)) != WET) return;

    float scene;
    Ray ray = checkerRay(p, scene);
    uvec4 water = hits[waterIndex(index)];
    Cursor c = unpackHit(water);
    float surfaceDepth = hitDepth(c.t);
    vec4 surface = fluidColor(ray, c, 1 << currentLevel, water.y >> 16, (water.z & 128u) != 0u);
    if ((water.z & 64u) != 0u) surface.a = 0.0;
    vec4 front = waterColor(surface, unpackHalf2x16(water.z).y);
    uint id = 0u;
    if ((bottom.z & NO_BOTTOM) == 0u) {
        c = unpackHit(bottom);
        id = bottom.y >> 16;
    }
    storeFluid(index, ray, front, surfaceDepth, id, c);
}
