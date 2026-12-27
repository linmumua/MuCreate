package com.linmumua.mucreate.shaderspin

import java.io.File
import java.util.Locale
import java.util.logging.Logger

/**
 * `/mucreate shaderspin` 的着色器口径：常量块、转角数学、以及把转速写回 `item.vsh`。
 *
 * ## 这一层为什么存在
 *
 * 齿轮自转完全在**客户端**完成：顶点着色器拿 `GameTime` 算角度，服务端只发一次 spawn。
 * 所以"转速"不是一个运行期协议，而是**着色器里的常量** —— 改转速必然等于改文件 + 重发资源包。
 * 本原型暂不实现通用参数协议，而采用常量块与一次 `/ce reload all`。
 * 后续运行期协议只需在参数变化时同步，并不需要每 tick 发包。
 *
 * ## 时间基（已按 26.3 客户端实现核实，不是照 1.21 猜的）
 *
 * `GameTime` 来自 Globals UBO，由 `GlobalSettingsUniform` 写入：
 * ```
 * GameTime = ((float)(gameTime % 24000L) + partialTick) / 24000.0f
 * ```
 * 即 **1.0 = 24000 tick = 1200 秒**，且含 `partialTick` —— 角度逐帧变化，比每 tick 一次
 * 元数据包平滑，且完全不占网络。
 *
 * 由此：`turnsPerDay(rpm) = rpm * 20`（1200 秒 / 60 = 20）。判据是 **`rpm × 20` 为整数**
 * （即 rpm 是 0.05 的倍数），此时一天的圈数是整数 → GameTime 在 24000 tick 处回绕时角度
 * 恰好回到同一相位，**画面上不会有跳变**。注意这不是"rpm 必须是整数"：0.5 RPM 一天 10 圈
 * 同样无缝，而 16.5 RPM 一天 330 圈也无缝。
 *
 * @author linmumua
 */
object ShaderSpinShader {

    /**
     * 标记色（RGB，与 `assets/create/items/mucreate_shaderspin_probe.json` 的 constant tint 一致）。
     *
     * 刻意选**纯洋红**：只有 0x00 / 0xFF 两个端点值在 sRGB ↔ 线性 转换下保持不变。
     * 若管线里某处把顶点色转成线性，任意中间值都会被改写（gate 静默失效、齿轮不转），
     * 而纯洋红无论转与不转都还是纯洋红。
     */
    const val MARKER_RGB: Int = 0xFF00FF

    /** 标记色 R 通道（着色器里以 vec3 常量出现，单测逐通道核对）。 */
    val MARKER_CHANNELS: List<Int> = listOf((MARKER_RGB shr 16) and 0xFF, (MARKER_RGB shr 8) and 0xFF, MARKER_RGB and 0xFF)

    /** 首次证明用的固定转速（整数 → 回绕无缝）。 */
    const val DEFAULT_RPM: Double = 16.0

    /** 每个 RPM 折算成"一天（1200 秒）多少圈"：1200 / 60。 */
    const val TURNS_PER_DAY_PER_RPM: Double = 20.0

    /** 模型空间旋转轴心：模型 (8,8,8)/16 —— 齿轮几何自身的中心。 */
    const val PIVOT: Double = 0.5

    const val TAU: Double = 6.283185307179586

    const val BEGIN = "// mucreate:spin-const-begin"
    const val END = "// mucreate:spin-const-end"

    /** CE 资源目录下的相对路径（与 [com.linmumua.mucreate.resource.CraftEngineResources] 释放的位置一致）。 */
    const val RELATIVE_PATH = "CraftEngine/resources/create/resourcepack/assets/minecraft/shaders/core/item.vsh"

    /**
     * 该着色器在 CE 资源包（`craftengine/create`）内的相对路径。
     *
     * 它是**全服所有物品共用的核心着色器**，与 ArcMenu / 其它资源包的同名文件互斥：
     * 客户端只会加载优先级最高的那一份。因此它默认**不随 CE 资源包释放**，
     * 必须显式 `/mucreate shaderspin install` 才落盘，见 [ShaderSpinInstall]。
     */
    const val BUNDLE_REL = "resourcepack/assets/minecraft/shaders/core/item.vsh"

    /** 测试齿轮的物品模型 id（纯原版 item model 定义，不经过 CE 配置）。 */
    const val ITEM_MODEL = "mucreate_shaderspin_probe"

    /** 该转速一天转多少圈。 */
    fun turnsPerDay(rpm: Double): Double = rpm * TURNS_PER_DAY_PER_RPM

    /**
     * `GameTime` 与转速 → 旋转角（弧度）。
     *
     * 着色器里的表达式必须与此逐项等价（单测用同一公式反算，防止两边各改一半）。
     */
    fun angleRadians(rpm: Double, gameTime: Double): Double = TAU * turnsPerDay(rpm) * gameTime

    /** 角度折回 [0, 2π) —— 只用于测试与日志，着色器不需要（sin/cos 自带周期性）。 */
    fun angleRadiansWrapped(rpm: Double, gameTime: Double): Double {
        val a = angleRadians(rpm, gameTime) % TAU
        return if (a < 0) a + TAU else a
    }

    /** 转速 → GLSL float 字面量（去掉多余尾零，至少保留一位小数：16.0 / 0.5）。 */
    fun floatText(v: Double): String {
        var t = String.format(Locale.ROOT, "%.4f", v).trimEnd('0')
        if (t.endsWith('.')) t += "0"
        return t
    }

    private fun vec3Of(rgb: Int): String {
        fun f(channel: Int) = floatText(channel / 255.0)
        return "vec3(${f((rgb shr 16) and 0xFF)}, ${f((rgb shr 8) and 0xFF)}, ${f(rgb and 0xFF)})"
    }

    /**
     * 常量块。改转速只改这一块，其余（标记色、轴心、2π）与转速无关。
     *
     * 标记色也写在这里，是为了让"标记"只有一个来源：着色器、item model、Kotlin 三方对齐。
     */
    fun constBlock(rpm: Double): String = buildString {
        append(BEGIN).append('\n')
        append("const float MC_SPIN_TAU = 6.28318530718;\n")
        append("const float MC_SPIN_TURNS_PER_DAY = ${floatText(turnsPerDay(rpm))};\n")
        append("const vec3 MC_SPIN_MARKER = ${vec3Of(MARKER_RGB)};\n")
        append("const vec2 MC_SPIN_PIVOT = vec2(${floatText(PIVOT)}, ${floatText(PIVOT)});\n")
        append(END)
    }

    /** 替换常量块；找不到标记（文件被换成别的着色器）返回 null，调用方不写盘。 */
    fun rewrite(text: String, rpm: Double): String? {
        val start = text.indexOf(BEGIN)
        if (start < 0) return null
        val endIdx = text.indexOf(END, start)
        if (endIdx < 0) return null
        return text.substring(0, start) + constBlock(rpm) + text.substring(endIdx + END.length)
    }

    /**
     * 把转速写进磁盘上的 `item.vsh` 常量块。
     *
     * @param pluginsDir `plugins/` 目录
     * @return true 表示内容确实变了并已写入（需要 CE 重新打包）
     */
    fun apply(pluginsDir: File, rpm: Double, logger: Logger): Boolean {
        val file = File(pluginsDir, RELATIVE_PATH)
        if (!file.isFile) {
            logger.warning("[spin] 找不到 ${file.path}，转速未写入（CE 资源未释放？先执行 /mucreate reload）")
            return false
        }
        return runCatching {
            val old = file.readText(Charsets.UTF_8)
            val new = rewrite(old, rpm) ?: run {
                logger.warning("[spin] ${file.path} 里没有 $BEGIN 标记，跳过写入（文件被替换过？）")
                return false
            }
            if (new == old) return false
            file.writeText(new, Charsets.UTF_8)
            logger.info(
                "[spin] 已把测试齿轮转速写成 $rpm RPM（一天 ${floatText(turnsPerDay(rpm))} 圈）；" +
                    "执行 /ce reload all 重新下发资源包后生效",
            )
            true
        }.onFailure { logger.warning("[spin] 写入转速失败：${it.message}") }.getOrDefault(false)
    }
}
