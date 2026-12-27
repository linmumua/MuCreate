package com.linmumua.mucreate.hud

import java.io.File
import java.util.Locale
import java.util.logging.Logger

/**
 * 把 `hover.shader.*` 写进 CE 资源目录里那份 `text.vsh` 的常量块。
 *
 * core shader 拿不到自定义 uniform，位置 / 颜色只能编译进着色器本身，所以配置变了就重写常量块；
 * 写完需要 CraftEngine 重新打包下发（`/ce reload all`）客户端才能看到新值。
 *
 * 纯文本部分（[constBlock] / [rewrite]）不碰文件系统，单测直接调。
 *
 * @author linmumua
 */
object HudShaderWriter {

    const val BEGIN = "// mucreate:hud-const-begin"
    const val END = "// mucreate:hud-const-end"

    /** CE 资源目录下的相对路径（与 CraftEngineResources 释放的位置一致）。 */
    const val RELATIVE_PATH = "CraftEngine/resources/create/resourcepack/assets/minecraft/shaders/core/text.vsh"

    /** ARGB → GLSL `vec4(r, g, b, a)`，各分量 0..1，保留 4 位小数。 */
    fun vec4Of(argb: Int): String {
        val a = (argb ushr 24) and 0xFF
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return "vec4(${f(r)}, ${f(g)}, ${f(b)}, ${f(a)})"
    }

    private fun f(channel: Int): String = String.format(Locale.ROOT, "%.4f", channel / 255.0)

    /** 缩放值 → GLSL float 字面量（去掉多余尾零，至少保留一位小数：0.75 / 1.0 / 2.0）。 */
    private fun scaleText(v: Double): String {
        var t = String.format(Locale.ROOT, "%.4f", v).trimEnd('0')
        if (t.endsWith('.')) t += "0"
        return t
    }

    fun constBlock(s: HudSettings): String = buildString {
        append(BEGIN).append('\n')
        append("const vec2 MC_HUD_OFFSET = vec2(${s.offsetX}.0, ${s.offsetY}.0);\n")
        append("const float MC_HUD_SCALE = ${scaleText(s.scale)};\n")
        append("const vec4 MC_HUD_BACKGROUND = ${vec4Of(s.backgroundArgb)};\n")
        append("const vec4 MC_HUD_BORDER = ${vec4Of(s.borderArgb)};\n")
        append(END)
    }

    /** 替换常量块；找不到标记（文件被替换成别的着色器）返回 null，调用方不写盘。 */
    fun rewrite(text: String, s: HudSettings): String? {
        val start = text.indexOf(BEGIN)
        if (start < 0) return null
        val endIdx = text.indexOf(END, start)
        if (endIdx < 0) return null
        return text.substring(0, start) + constBlock(s) + text.substring(endIdx + END.length)
    }

    /**
     * 按配置重写磁盘上的 text.vsh。
     *
     * @param pluginsDir `plugins/` 目录
     * @return true 表示内容确实变了并已写入（需要 CE 重新打包）
     */
    fun apply(pluginsDir: File, s: HudSettings, logger: Logger): Boolean {
        val file = File(pluginsDir, RELATIVE_PATH)
        if (!file.isFile) {
            logger.warning("[hud] 找不到 ${file.path}，着色器面板的位置/颜色未写入（CE 资源未释放？）")
            return false
        }
        return runCatching {
            val old = file.readText(Charsets.UTF_8)
            val new = rewrite(old, s)
            if (new == null) {
                logger.warning("[hud] ${file.path} 里没有 $BEGIN 标记，跳过写入（文件被替换过？）")
                return false
            }
            if (new == old) return false
            file.writeText(new, Charsets.UTF_8)
            logger.info(
                "[hud] 已按 hover.shader.* 更新着色器常量（位置 ${s.offsetX},${s.offsetY}，缩放 ${scaleText(s.scale)}，" +
                    "背景 ${HudSettings.hexOf(s.backgroundArgb)}，边框 ${HudSettings.hexOf(s.borderArgb)}）；" +
                    "执行 /ce reload all 重新下发资源包后生效",
            )
            true
        }.onFailure { logger.warning("[hud] 写入着色器常量失败：${it.message}") }.getOrDefault(false)
    }
}
