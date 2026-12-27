#version 430 core

#moj_import <mementoinabyss:lod_ray.glsl>
#moj_import <mementoinabyss:lod_shading.glsl>

// Iris handles temporal filtering. Reuse the two history buffers for the nearest boundary
// and, only for a visible water surface, the opaque floor. Keep visibility.comp's header.
layout(std430, binding = 6) writeonly buffer Front { uvec4 materialBases; uvec4 padding[3]; uint front[]; };
layout(std430, binding = 4) buffer Bottom { uint bottom[]; };

uvec4 materialSample(Ray ray, uvec4 hit, bool water, out uint atlasUV) {
    Cursor c = unpackHit(hit);
    if (water) incomingLevel = -1;
    int cell = 1 << currentLevel;
    bool exiting = water && (hit.z & 128u) != 0u;
    int side = (ray.dir[c.axis] < 0.0) != exiting ? 1 : 0;
    int face = 2 * c.axis + side;
    uint id = hit.y >> 16;
    uint index = materialBase(id) + uint(face * 2);
    Layer base = layers[index];
    vec3 pos = rayOrigin + ray.dir * c.t;
    vec4 texel;
    vec3 tint;
    vec2 light, uv;
    if (water || (geometryInfo(id) & LAVA) != 0u) {
        mat2 grad;
        light = (fluidSample(ray, c, cell, face, base, pos, uv, grad) + 0.5) / 16.0;
        texel = sampleAtlas(base, uv, grad);
        tint = biomeColor(pos - ray.dir * 0.01, base.tint);
    } else {
        Layer overlay = layers[index + 1u];
        overlay.light &= ~CUTOUT;
        FaceSamples probes = sampleFace(c, cell, face, pos, base.light | overlay.light);
        // Voxy passes albedo and lightmap coordinates separately. The pack supplies AO.
        light = faceLight(probes, base.light).xy;
        uv = faceUV(pos, c.axis, cell);
        mat2 grad = tileGrad(c, ray.dir, 1.0 / float(cell));
        vec3 inside = pos + ray.dir * 0.01;
        texel = base.light == 0u ? vec4(0.5, 0.5, 0.5, 1.0) : sampleAtlas(base, uv, grad);
        tint = base.light == 0u ? vec3(1.0) : biomeColor(inside, base.tint);
        if (overlay.light != 0u) {
            vec4 cover = sampleLayer(overlay, uv, grad, inside);
            texel.rgb = mix(texel.rgb * tint, cover.rgb, cover.a);
            tint = vec3(1.0);
        }
    }
    atlasUV = packUnorm2x16(base.origin + mat2(base.du, base.dv) * uv);
    if (!water) texel.a = 1.0;
    // Voxy indexes face pairs Y,Z,X. The BrickMap atlas is X,Y,Z.
    uint normal = uint(((c.axis + 2) % 3) * 2 + side);
    uint flags = (normal << 24) | (water ? 1u << 27 : 0u);
    float w = viewDepth.x + viewDepth.y * c.t;
    flags |= uint(activeSource) << 28;
    return uvec4(packUnorm4x8(texel), packUnorm4x8(vec4(tint, 0.0)) | flags,
                 floatBitsToUint(w), id | packUnorm4x8(vec4(0.0, 0.0, light)));
}

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    int outIndex = pixel.y * Screen.x + pixel.x;
    if (outIndex == 0) materialBases = uvec4(Sources[0].base.w, Sources[1].base.w, Sources[2].base.w, Screen.x);
    int dst = 4 * outIndex;
    front[dst + 2] = 0u; // The emit and visibility passes both test W before decoding.
    uvec4 hit = hits[outIndex];
    if (hit.z == 0u) return;
    Ray ray = cameraRay(0.0, 1.0);
    uvec4 sampleData = uvec4(0u);
    uint uv = 0u;
    if ((hit.z & NO_BOTTOM) == 0u) sampleData = materialSample(ray, hit, false, uv);
    if ((hit.z & WET) != 0u) {
        // Read this pixel's interval before replacing it with the shaded bottom.
        uvec4 surface = uvec4(bottom[dst], bottom[dst + 1], bottom[dst + 2], bottom[dst + 3]);
        if ((surface.z & 64u) == 0u) {
            for (int i = 0; i < 4; ++i) bottom[dst + i] = sampleData[i];
            if (Screen.w != 0) bottom[Screen.w + outIndex] = uv;
            sampleData = materialSample(ray, surface, true, uv);
        }
    }
    for (int i = 0; i < 4; ++i) front[dst + i] = sampleData[i];
    if (Screen.w != 0) front[Screen.w + outIndex] = uv;
}
