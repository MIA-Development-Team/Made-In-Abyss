#version 430 core

#moj_import <minecraft:projection.glsl>
#moj_import <mementoinabyss:lod_view.glsl>

#ifdef LOD_RESOLVE
#moj_import <mementoinabyss:lod_history.glsl>
flat out mat4 toPrevious;
flat out int fixedView;
#endif

flat out vec3 rayOffset;
flat out vec3 pixelX;
flat out vec3 pixelY;
noperspective out vec3 nearVector;

void main() {
    vec2 corner = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
    gl_Position = vec4(corner * 2.0 - 1.0, 0.0, 1.0);

    mat4 clip = ProjMat * ViewRotation;
    mat4 unproject = inverse(clip);
#ifdef LOD_RESOLVE
    if (gl_VertexID == 0) currentClip = clip;
    toPrevious = mat4(1.0);
    fixedView = int(Screen.w == 3 && previousClip == clip && EyeDelta.xyz == vec3(0.0));
    if (Screen.w != 0 && fixedView == 0) {
        mat4 movement = mat4(1.0);
        movement[3] = vec4(EyeDelta.xyz, 1.0);
        toPrevious = previousClip * movement * unproject;
    }
#elif !defined(LOD_GBUFFER)
    // Only native TAA uses two output pixels per traced column.
    if (Sampling.w == 0.0) corner.x *= 2.0;
#endif
    vec4 center = unproject * vec4(0.0, 0.0, -1.0, 0.0);
    vec4 nearPoint = unproject * vec4(corner * 2.0 - 1.0, Settings.y - 1.0, 1.0);
    rayOffset = center.xyz / center.w;
    nearVector = nearPoint.xyz / nearPoint.w - rayOffset;
    pixelX = unproject[0].xyz * (2.0 / (nearPoint.w * float(Screen.x)));
    pixelY = unproject[1].xyz * (2.0 / (nearPoint.w * float(Screen.y)));
}
