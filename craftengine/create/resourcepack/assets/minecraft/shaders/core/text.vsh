#version 330
#extension GL_ARB_separate_shader_objects : require

/* (documentation moved to Kotlin sources; shader source must stay pure ASCII) */

#if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
#include <minecraft:fog.glsl>
#include <minecraft:sample_lightmap.glsl>
#endif

#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>

layout(location = 0) in vec3 Position;
layout(location = 1) in vec4 Color;
layout(location = 2) in vec2 UV0;
#if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
layout(location = 3) in ivec2 UV2;
#endif

#if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
uniform sampler2D Sampler2;
layout(location = 0) out float sphericalVertexDistance;
layout(location = 1) out float cylindricalVertexDistance;
#endif

layout(location = 2) out vec4 vertexColor;
layout(location = 3) out vec2 texCoord0;

// mucreate:hud-const-begin
const vec2 MC_HUD_OFFSET = vec2(40.0, 8.0);
const float MC_HUD_SCALE = 1.0;
const vec4 MC_HUD_BACKGROUND = vec4(0.0627, 0.0000, 0.0627, 0.9412);
const vec4 MC_HUD_BORDER = vec4(0.3137, 0.0000, 1.0000, 0.3137);
// mucreate:hud-const-end

const int MC_HUD_MARKER = 254;
const float MC_HUD_BORDER_WIDTH = 1.0;
const float MC_HUD_PADDING = 3.0;
const float MC_HUD_LINE_HEIGHT = 10.0;
const float MC_BOSSBAR_FIRST_TEXT_Y = 3.0;
const float MC_BOSSBAR_STEP = 19.0;

const int MC_HUD_MAX_ROWS = 8;
const float MC_HUD_MAX_HALF = 255.0;

const vec3 MC_HUD_PALETTE[8] = vec3[8](
    vec3(1.0, 1.0, 1.0),
    vec3(0.667, 0.667, 0.667),
    vec3(0.333, 0.333, 0.333),
    vec3(0.910, 0.706, 0.392),
    vec3(0.561, 0.890, 0.824),
    vec3(0.310, 0.765, 0.969),
    vec3(1.0, 0.333, 0.333),
    vec3(0.333, 1.0, 0.333)
);

/* (documentation moved to Kotlin sources; shader source must stay pure ASCII) */
bool mucreate_hud_main() {
#ifdef IS_GUI
    if (ProjMat[3][3] == 0.0) return false;
    ivec3 c = ivec3(round(Color.rgb * 255.0));
    if (c.r != MC_HUD_MARKER) return false;

    int kind = c.g >> 6;
    if (kind > 3) return false;
    int row = (c.g >> 3) & 7;
    int arg = c.g & 7;
    if (row >= MC_HUD_MAX_ROWS) return false;
    float halfW = min(float(c.b), MC_HUD_MAX_HALF);
    vec2 ui = round(2.0 / vec2(ProjMat[0][0], -ProjMat[1][1]));
    vec3 pos = Position;
    vec4 color;

    float yRel = mod(pos.y - MC_BOSSBAR_FIRST_TEXT_Y, MC_BOSSBAR_STEP);
    if (yRel > 15.0) yRel -= MC_BOSSBAR_STEP;

    vec2 outer = floor(ui * 0.5 + MC_HUD_OFFSET);
    float gap = MC_HUD_BORDER_WIDTH + MC_HUD_PADDING;

    if (kind == 0 || kind == 3) {
        float lineLeft = floor(ui.x * 0.5) - halfW;
        vec2 local = vec2(pos.x - lineLeft + gap, gap + float(row) * MC_HUD_LINE_HEIGHT + yRel);
        pos.xy = outer + local * MC_HUD_SCALE;
        if (kind == 3) {
            // image glyph (bitmap font): keep original texture colors, tint white
            color = vec4(1.0, 1.0, 1.0, Color.a);
        } else {
            color = vec4(MC_HUD_PALETTE[arg], Color.a);
        }
    } else {
        float rows = min(float(row + 1), float(MC_HUD_MAX_ROWS));
        float boxW = halfW * 2.0 + MC_HUD_PADDING * 2.0;
        float boxH = rows * MC_HUD_LINE_HEIGHT - 1.0 + MC_HUD_PADDING * 2.0;
        bool right = (gl_VertexIndex % 4) >= 2;
        bool bottom = yRel > 3.5;
        float bw = MC_HUD_BORDER_WIDTH;
        vec2 local;
        if (kind == 1) {
            local = vec2(bw) + vec2(right ? boxW : 0.0, bottom ? boxH : 0.0);
            color = MC_HUD_BACKGROUND;
        } else {
            float W = boxW + bw * 2.0;
            float H = boxH + bw * 2.0;
            vec2 lo = vec2(0.0);
            vec2 hi = vec2(W, H);
            if (arg == 0) hi.y = bw;
            else if (arg == 1) lo.y = H - bw;
            else if (arg == 2) { hi.x = bw; lo.y = bw; hi.y = H - bw; }
            else { lo.x = W - bw; lo.y = bw; hi.y = H - bw; }
            local = vec2(right ? hi.x : lo.x, bottom ? hi.y : lo.y);
            color = MC_HUD_BORDER;
        }
        pos.xy = outer + local * MC_HUD_SCALE;
    }

    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);
    vertexColor = color;
    texCoord0 = UV0;
    return true;
#else
    return false;
#endif
}

void main() {
    if (mucreate_hud_main()) return;

    vec3 position = Position;
    gl_Position = ProjMat * ModelViewMat * vec4(position, 1.0);

#if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
    sphericalVertexDistance = fog_spherical_distance(position);
    cylindricalVertexDistance = fog_cylindrical_distance(position);
    vertexColor = Color * sample_lightmap(Sampler2, UV2);
#else
    vertexColor = Color;
#endif
    texCoord0 = UV0;
}
