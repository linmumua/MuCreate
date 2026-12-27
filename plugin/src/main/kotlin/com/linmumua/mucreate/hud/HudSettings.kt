package com.linmumua.mucreate.hud

import java.util.Locale

/**
 * `config.yml` 的 `hover:` 段（纯数据 + 纯解析，单测直接调）。
 *
 * ```yaml
 * hover:
 *   mode: shader             # shader（默认）| texture | entity
 *   texture:
 *     offset-x: 0            # 整块面板相对屏幕水平居中：向右为正、向左为负（GUI 像素）
 *     offset-y: 0            # 保留键：BossBar 处于屏幕顶部固定位置，暂不能整体上移/下移
 *   shader:
 *     position: { x: 40, y: 18 }
 *     scale: 0.8
 *     background-color: "#F0100010"
 *     border-color: "#505000FF"
 * ```
 *
 * 三种模式的取舍：
 * - `shader`（默认）：资源包着色器把字形搬到准心右下（依赖 text.vsh），可自由定位、可缩放，
 *   载体是透明 BossBar；需要玩家加载了资源包，客户端 26.3。
 * - `texture`：位图字体面板 + 透明 BossBar，纯资源包、**不依赖着色器**，面板位于屏幕顶部
 *   BossBar 区域中央；水平可微调，竖直无法离开 BossBar 区域。
 * - `entity`：世界空间 [org.bukkit.entity.TextDisplay] 浮空面板（旧方案）。
 *
 * @author linmumua
 */
data class HudSettings(
    val mode: Mode = Mode.SHADER,
    /** shader 模式：面板外框左上角相对准心的偏移。 */
    val offsetX: Int = 40,
    val offsetY: Int = 8,
    /** shader 模式：以面板外框左上角为原点，对字形 / 背景 / 边框统一缩放（1.0 = 原尺寸）。 */
    val scale: Double = DEFAULT_SCALE,
    /** ARGB（shader 模式背景 / 边框）。 */
    val backgroundArgb: Int = DEFAULT_BACKGROUND,
    /** ARGB。 */
    val borderArgb: Int = DEFAULT_BORDER,
    /** texture 模式：整块面板水平偏移（正右负左）。 */
    val textureOffsetX: Int = 0,
    /** texture 模式：竖直偏移。BossBar 竖直位置固定，当前仅解析保留、暂不生效。 */
    val textureOffsetY: Int = 0,
) {
    enum class Mode {
        TEXTURE, SHADER, ENTITY;

        val id: String get() = name.lowercase(Locale.ROOT)
    }

    companion object {
        /** Create 护目镜面板同款：深紫底、紫色半透明边。 */
        const val DEFAULT_BACKGROUND: Int = 0xF0100010.toInt()
        const val DEFAULT_BORDER: Int = 0x505000FF

        /** 偏移允许范围：超出后面板必然出屏，按非法值处理。 */
        const val MAX_OFFSET = 1000

        /** shader 模式面板缩放默认值（用户要求「恢复之前 1.0 大小的 0.8 倍」，即 0.8）。 */
        const val DEFAULT_SCALE: Double = 1.0

        /** 缩放允许范围：过小看不清、过大会盖住准心，越界按非法值处理。 */
        const val MIN_SCALE: Double = 0.25
        const val MAX_SCALE: Double = 2.0

        val DEFAULT = HudSettings()

        /**
         * 解析 `hover` 段；缺项取默认，非法值取默认并往 [warn] 记一条（与 MuCreateSettings 其它键同口径）。
         */
        fun parse(section: Map<*, *>?, warn: MutableList<String>): HudSettings {
            if (section == null) return DEFAULT
            val mode = when (val raw = section["mode"]) {
                null -> Mode.SHADER
                else -> when (raw.toString().trim().lowercase(Locale.ROOT)) {
                    "texture" -> Mode.TEXTURE
                    "shader" -> Mode.SHADER
                    "entity" -> Mode.ENTITY
                    else -> {
                        warn += "hover.mode = '$raw' 无效（要求 texture / shader / entity），本次按默认值 shader 运行"
                        Mode.SHADER
                    }
                }
            }
            val shader = section["shader"] as? Map<*, *> ?: emptyMap<Any, Any>()
            val pos = shader["position"] as? Map<*, *> ?: emptyMap<Any, Any>()
            val texture = section["texture"] as? Map<*, *> ?: emptyMap<Any, Any>()
            return HudSettings(
                mode = mode,
                offsetX = offsetOf(pos["x"], "hover.shader.position.x", DEFAULT.offsetX, warn),
                offsetY = offsetOf(pos["y"], "hover.shader.position.y", DEFAULT.offsetY, warn),
                scale = scaleOf(shader["scale"], "hover.shader.scale", DEFAULT_SCALE, warn),
                backgroundArgb = colorOf(shader["background-color"], "background-color", DEFAULT_BACKGROUND, warn),
                borderArgb = colorOf(shader["border-color"], "border-color", DEFAULT_BORDER, warn),
                textureOffsetX = offsetOf(texture["offset-x"], "hover.texture.offset-x", DEFAULT.textureOffsetX, warn),
                textureOffsetY = offsetOf(texture["offset-y"], "hover.texture.offset-y", DEFAULT.textureOffsetY, warn),
            )
        }

        private fun offsetOf(raw: Any?, key: String, default: Int, warn: MutableList<String>): Int {
            if (raw == null) return default
            val v = (raw as? Number)?.toDouble() ?: raw.toString().trim().toDoubleOrNull()
            if (v == null || !v.isFinite() || kotlin.math.abs(v) > MAX_OFFSET) {
                warn += "$key = '$raw' 无效（要求 -$MAX_OFFSET..$MAX_OFFSET 的数字），本次按默认值 $default 运行"
                return default
            }
            return Math.round(v).toInt()
        }

        /** 解析缩放：非数字 / 非有限 / 超出 [MIN_SCALE]..[MAX_SCALE] 一律回落默认并告警。 */
        private fun scaleOf(raw: Any?, key: String, default: Double, warn: MutableList<String>): Double {
            if (raw == null) return default
            val v = (raw as? Number)?.toDouble() ?: raw.toString().trim().toDoubleOrNull()
            if (v == null || !v.isFinite() || v < MIN_SCALE || v > MAX_SCALE) {
                warn += "$key = '$raw' 无效（要求 $MIN_SCALE..$MAX_SCALE 的数字），本次按默认值 $default 运行"
                return default
            }
            return v
        }

        /** `#RRGGBB`（不透明）或 `#AARRGGBB`；返回 ARGB，非法返回 null。 */
        fun parseColor(text: String): Int? {
            val hex = text.trim().removePrefix("#")
            if (hex.isEmpty() || hex.any { it.digitToIntOrNull(16) == null }) return null
            return when (hex.length) {
                6 -> (0xFF000000.toInt()) or hex.toInt(16)
                8 -> hex.toLong(16).toInt()
                else -> null
            }
        }

        private fun colorOf(raw: Any?, key: String, default: Int, warn: MutableList<String>): Int {
            if (raw == null) return default
            return parseColor(raw.toString()) ?: run {
                warn += "hover.shader.$key = '$raw' 无效（要求 #RRGGBB 或 #AARRGGBB），本次按默认值 ${hexOf(default)} 运行"
                default
            }
        }

        fun hexOf(argb: Int): String = "#%08X".format(argb)
    }
}
