#version 430 core

#moj_import <mementoinabyss:lod_ray.glsl>
#moj_import <mementoinabyss:lod_shading.glsl>
#moj_import <mementoinabyss:lod_temporal.glsl>

// Intersect the actual output ray with an adjacent hit's voxel. Re-evaluate
// cutout coverage and the face at the new intersection before shading it.
void candidate(Ray ray, uvec4 hit, inout float nearest, inout uvec4 result) {
    if (hit.z == 0u || (hit.z & SHADED) != 0u) return;
    int cell = 1 << levelOf(hit);
    ivec3 root = blockOf(hit) & -cell;
    vec3 origin = Sources[sourceOf(hit)].eye.xyz + rayOffset;
    vec3 low = vec3(root) - origin;
    vec3 inv = 1.0 / mix(ray.dir, vec3(1e-20), lessThan(abs(ray.dir), vec3(1e-20)));
    vec3 a = low * inv;
    vec3 b = (low + float(cell)) * inv;
    vec3 enter = min(a, b), leave = max(a, b);
    float t = max(max(enter.x, enter.y), enter.z);
    if (t < first || t > min(min(leave.x, leave.y), leave.z) || t >= nearest) return;
    int axis = t == enter.x ? 0 : t == enter.y ? 1 : 2;
    bases = Sources[sourceOf(hit)].base;
    uint id = hit.y >> 16;
    if (geometryInfo(id) == CUTOUT) {
        rayOrigin = origin;
        if (!leafHit(ray, Cursor(root, t, axis), cell, id)) return;
    }
    nearest = t;
    result = hit;
    result.w = floatBitsToUint(t);
    result.z = (hit.z & ~3u) | uint(axis);
}

uvec4 adjacent(ivec2 p) {
    return hits[rayIndex(clamp(p, ivec2(0), ivec2(rayWidth(), Screen.y) - 1))];
}

// Each output pixel contributes one premultiplied sample, including an
// explicit miss. This keeps stale pixels out of the next frame.
uint shade(ivec2 p, int offset, float scene, out vec4 color, out float depth) {
    color = vec4(0.0);
    depth = scene;
    // Native depth is unjittered, so the previous direct sample is exact
    // when the view, geometry and occlusion remain unchanged.
    if (offset != 0 && scene < 1.0 && fixedView != 0) {
        LodPixel center = previousPixels[screenIndex(ivec2(gl_FragCoord.xy))];
        if (center.depth == scene || (center.depth < scene && (center.tag & VALID) != 0u)) {
            color = unpackUnorm4x8(center.rgba);
            depth = center.depth;
            return center.tag & SURFACE_MASK;
        }
    }
    uvec4 hit = hits[rayIndex(p)];
    if ((hit.z & SHADED) != 0u) {
        float z = uintBitsToFloat(hit.y);
        if (scene < 1.0 && z >= scene) return 0u;
        if ((hit.z & NO_BOTTOM) == 0u) depth = z;
        color = unpackUnorm4x8(hit.x);
        if (offset != 0) {
            // Keep land and sky out of a water interpolation at the shore.
            vec4 sum = color;
            float count = 1.0;
            for (int i = 0; i < 3; i++) {
                ivec2 step = i == 0 ? ivec2(-offset, 0) : ivec2(0, i == 1 ? -1 : 1);
                uvec4 other = adjacent(p + step);
                if ((other.z & (SHADED | NO_BOTTOM)) == (hit.z & (SHADED | NO_BOTTOM))) {
                    sum += unpackUnorm4x8(other.x);
                    count++;
                }
            }
            color = sum / count;
        }
        return (hit.z & (LIQUID - 1u)) | VALID | LIQUID;
    }

    Ray ray = cameraRay(0.0, scene);
    if (offset != 0) {
        float nearest = 1e30;
        uvec4 best = uvec4(0u);
        for (int i = 0; i < 4; i++) {
            ivec2 step = i == 0 ? ivec2(0) : i == 1 ? ivec2(-offset, 0) : ivec2(0, i == 2 ? -1 : 1);
            candidate(ray, adjacent(p + step), nearest, best);
        }
        if (best.z != 0u) hit = best;
        else if (scene < 1.0) return 0u;
        else if (hit.z != 0u) ray = cameraRay(float(offset), scene);
    }
    if (hit.z == 0u) return 0u;

    Cursor c = unpackHit(hit);
    float z = hitDepth(c.t);
    if (scene < 1.0 && z >= scene) return 0u;
    depth = z;
    uint id = hit.y >> 16;
    color = solidColor(c, ray.dir, id);
    return surfaceTag(c, ray.dir, id) | VALID;
}

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    ivec2 p = ivec2(pixel.x >> 1, pixel.y);
    int offset = directPixel(p).x - pixel.x;
    float scene = texelFetch(SceneDepth, pixel, 0).r;
    vec4 color;
    float depth;
    uint tag = shade(p, offset, scene, color, depth);
    resolve(pixel, color, depth, scene, tag, offset == 0);
}
