#version 430 core

#moj_import <minecraft:projection.glsl>
#moj_import <mementoinabyss:lod_view.glsl>

flat out vec3 rayOrigin;
noperspective out vec3 nearVector;

void main() {
    vec2 corner = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
    gl_Position = vec4(corner * 2.0 - 1.0, 0.0, 1.0);

    // The projection uniform also contains the camera's hurt and bob transforms.
    mat4 unproject = inverse(ProjMat * ViewRotation);
    vec4 center = unproject * vec4(0.0, 0.0, -1.0, 0.0);
    vec4 nearPoint = unproject * vec4(gl_Position.xy, Settings.y - 1.0, 1.0);
    vec3 offset = center.xyz / center.w;
    rayOrigin = Eye.xyz + offset;
    nearVector = nearPoint.xyz / nearPoint.w - offset;
}
