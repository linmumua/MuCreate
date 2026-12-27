#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:light.glsl>
#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>
#include <minecraft:sample_lightmap.glsl>
#include <minecraft:globals.glsl>

layout(location = 0) in vec3 Position;
layout(location = 1) in vec4 Color;
layout(location = 2) in vec2 UV0;
layout(location = 3) in ivec2 UV1;
layout(location = 4) in ivec2 UV2;
#ifdef GLINT_SPECIAL
layout(location = 5) in vec2 UV3;
#endif
layout(location = 6) in vec3 Normal;

#ifndef OIT_ALPHA_ONLY
uniform sampler2D Sampler1;
uniform sampler2D Sampler2;

layout(location = 0) out float sphericalVertexDistance;
layout(location = 1) out float cylindricalVertexDistance;
#endif
layout(location = 2) out vec4 vertexColor;
#ifndef OIT_ALPHA_ONLY
layout(location = 3) out vec4 lightMapColor;
layout(location = 4) out vec4 overlayColor;
#endif

layout(location = 5) out vec2 texCoord0;
#ifdef GLINT
layout(location = 6) out vec2 texCoordGlint;
#endif

// mucreate:spin-const-begin
const float MC_SPIN_TAU = 6.28318530718;
const float MC_SPIN_TURNS_PER_DAY = 320.0;
const vec3 MC_SPIN_MARKER = vec3(1.0, 0.0, 1.0);
const vec2 MC_SPIN_PIVOT = vec2(0.5, 0.5);
// mucreate:spin-const-end

// Gate: only quads whose vertex Color equals the marker exactly are rotated.
// The marker comes from the item model "minecraft:constant" tint of the probe model,
// so ordinary items (vertex Color = white) never match.
//
// The marker is pure magenta on purpose: 0x00 and 0xFF are the only channels that
// survive an sRGB<->linear conversion unchanged, so the gate cannot silently stop
// matching if vertex colours are converted to linear somewhere in the pipeline.
bool mucreate_spin_marked(vec4 color) {
    return ivec3(round(color.rgb * 255.0)) == ivec3(round(MC_SPIN_MARKER * 255.0));
}

// Rotate marked vertices around the model-space Y axis (the gear's own shaft axis)
// through the model centre, and neutralise the marker colour back to white.
// The normal is rotated with the geometry: without it the lighting stays frozen
// while the gear turns, which reads as a flat spinning decal instead of a solid gear.
//
// GameTime comes from the client Globals UBO: ((gameTime % 24000) + partialTick) / 24000,
// i.e. 1.0 = 24000 ticks = 1200 seconds, including the partial tick, so the spin is
// smooth per frame and needs no per-tick server packet at all.
//
// GameTime is available in every pipeline that compiles core/item (verified against
// 26.3 RenderPipelines: ITEM_SNIPPET, and all three passes of OIT_ITEM - depth bounds,
// transmittance and accumulate - inherit GLOBALS through OIT_SNIPPET), so this is NOT
// guarded by OIT_ALPHA_ONLY on purpose: all passes must produce identical vertex
// positions or the OIT depth/transmittance/accumulate buffers disagree and the gear
// shows up as broken occlusion. Do not wrap this in an OIT_ALPHA_ONLY branch.
vec3 mucreate_spin_rotate(vec3 position, vec3 normal, out vec3 outNormal, out vec4 color) {
    color = Color;
    outNormal = normal;
    if (!mucreate_spin_marked(Color)) return position;
    float angle = MC_SPIN_TAU * MC_SPIN_TURNS_PER_DAY * GameTime;
    float s = sin(angle);
    float c = cos(angle);
    vec2 d = position.xz - MC_SPIN_PIVOT;
    vec3 out3 = position;
    out3.x = MC_SPIN_PIVOT.x + d.x * c - d.y * s;
    out3.z = MC_SPIN_PIVOT.y + d.x * s + d.y * c;
    vec2 dn = normal.xz;
    outNormal.x = dn.x * c - dn.y * s;
    outNormal.z = dn.x * s + dn.y * c;
    color = vec4(1.0);
    return out3;
}

void main() {
    vec4 spinColor;
    vec3 spinNormal;
    vec3 position = mucreate_spin_rotate(Position, Normal, spinNormal, spinColor);

    gl_Position = ProjMat * ModelViewMat * vec4(position, 1.0);

    #ifndef OIT_ALPHA_ONLY
    sphericalVertexDistance = fog_spherical_distance(position);
    cylindricalVertexDistance = fog_cylindrical_distance(position);
    #endif
    vertexColor = minecraft_mix_light(Light0_Direction, Light1_Direction, spinNormal, spinColor);
    #ifndef OIT_ALPHA_ONLY
    lightMapColor = sample_lightmap(Sampler2, UV2);
    overlayColor = texelFetch(Sampler1, UV1, 0);
    #endif

    texCoord0 = UV0;
    #ifdef GLINT
    #ifdef GLINT_SPECIAL
    texCoordGlint = (TextureMat * vec4(UV3, 0.0, 1.0)).xy;
    #else
    texCoordGlint = (TextureMat * vec4(UV0, 0.0, 1.0)).xy;
    #endif
    #endif
}
