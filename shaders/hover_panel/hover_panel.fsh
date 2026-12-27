#version 150

// 护目镜悬停面板 · 片元着色器
// 负责：圆角矩形 + 抗锯齿 + 描边 + 外发光 + 底色渐变 + 方向高光 + 时间扫光 + 文本/图标采样 + 底部渐隐
// 全部视觉由本 shader 完成，CPU 只传参数与一张文本图集。

in vec2 vLocal;                   // 面板内局部像素坐标
in vec2 vUv;
out vec4 fragColor;

uniform vec4      uRect;          // x, y, w, h（像素）
uniform vec2      uResolution;    // 屏幕像素尺寸
uniform float     uRadius;        // 圆角半径（像素），参考图约 6
uniform float     uSoft;          // 边缘软化宽度（像素）
uniform float     uBorder;        // 描边宽度（像素），参考图约 2
uniform vec4      uBgColor;       // 面板底色
uniform vec4      uBorderColor;   // 描边色
uniform vec4      uGlowColor;     // 外发光色
uniform float     uAlpha;         // 整体不透明度 0..1
uniform float     uTime;          // 秒，驱动扫光
uniform float     uSide;          // -1 面板在指针左侧 / +1 右侧
uniform float     uClipH;         // 底部渐隐起点（0..1），>=1 表示不裁剪
uniform sampler2D uTex;           // 文本/图标图集
uniform vec4      uAtlasRect;     // 文本在图集中的矩形（xy=左上, zw=宽高）
uniform vec4      uIconRect;      // 图标矩形；z<=0 表示无图标

// 圆角矩形有符号距离场：负=内部，正=外部
float sdRoundBox(vec2 p, vec2 halfSize, float r) {
    vec2 q = abs(p) - halfSize + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

void main() {
    vec2 halfSize = uRect.zw * 0.5;
    vec2 p = vLocal - halfSize;                 // 中心原点

    // 1. 形状
    float d = sdRoundBox(p, halfSize, uRadius);

    // 2. 抗锯齿：软件宽度与屏幕导数取大，避免高 DPI 锯齿
    float aa = max(uSoft * 0.5, fwidth(d));

    float bodyMask = 1.0 - smoothstep(-aa, aa, d);

    // 3. 描边：沿 SDF 的窄带，裁在面板内部
    float borderMask = smoothstep(-uBorder - aa, -uBorder + aa, d) * bodyMask;

    // 4. 外发光：面板外一圈低不透明度
    float glowMask = smoothstep(aa, 6.0 * max(uSoft, 0.5), d) * (1.0 - bodyMask) * 0.45;

    // 5. 底色竖直渐变（上浅下深）
    float grad = vLocal.y / max(uRect.w, 1.0);
    vec3 bg = uBgColor.rgb * mix(1.06, 0.92, clamp(grad, 0.0, 1.0));

    // 6. 方向高光：换边时镜像，保证亮边始终朝指针那侧
    float hx = (vLocal.x / max(uRect.z, 1.0)) - 0.5;
    bg += clamp(hx * uSide * -1.0, 0.0, 1.0) * 0.06;

    // 7. 时间扫光：幅度很小的呼吸流光
    float sweep = sin((vLocal.x / max(uRect.z, 1.0) - uTime * 0.35) * 6.2831853);
    bg += smoothstep(0.85, 1.0, sweep) * 0.03;

    // 8. 文本采样
    vec2 tUv = uAtlasRect.xy + vUv * uAtlasRect.zw;
    vec4 tex = texture(uTex, tUv);

    // 9. 图标采样（同一图集的另一块矩形）
    vec4 icon = vec4(0.0);
    if (uIconRect.z > 0.0) {
        vec2 iUv = uIconRect.xy + vUv * uIconRect.zw;
        icon = texture(uTex, iUv);
    }
    vec4 content = tex.a > 0.0 ? tex : icon;

    // 10. 合成：底 -> 文本 -> 描边
    vec3 base   = mix(bg, uBorderColor.rgb, borderMask);
    vec3 outRgb = mix(base, content.rgb, content.a);
    float outA  = bodyMask * uAlpha;

    // 发光叠加（同时抬高 alpha，避免深色背景下看不见）
    outRgb += uGlowColor.rgb * glowMask * uAlpha;
    outA = max(outA, glowMask * uAlpha);

    // 11. 底部渐隐（文本超出可用高度时）
    if (uClipH < 1.0) {
        float t = vLocal.y / max(uRect.w, 1.0);
        outA *= smoothstep(uClipH, uClipH + 0.08, t) * 0.999 + (1.0 - step(uClipH, t));
    }

    // 完全透明的像素直接丢弃，减少 overdraw
    if (outA < 0.002) discard;

    fragColor = vec4(outRgb, outA);
}
