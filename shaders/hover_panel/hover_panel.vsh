#version 150

// 护目镜悬停面板 · 顶点着色器
// 整个面板是单个四边形；圆角/描边/发光全部在片元里用 SDF 算，不为形状生成几何。

in vec2 position;                 // 单位 quad 0..1
in vec2 uv;                       // 图集采样坐标 0..1

uniform mat4 uProj;               // 屏幕像素 -> NDC
uniform vec4 uRect;               // x, y, w, h（像素，左上原点）
uniform vec2 uOffsetPx;           // 淡入淡出时的整体位移（像素，可正可负）

out vec2 vLocal;                  // 面板内局部像素坐标
out vec2 vUv;

void main() {
    // 局部坐标：SDF 要用面板内像素空间
    vLocal = position * uRect.zw;
    vUv    = uv;

    // 屏幕像素坐标（左上原点），叠加动画位移
    vec2 px = uRect.xy + vLocal + uOffsetPx;

    gl_Position = uProj * vec4(px, 0.0, 1.0);
}
