package com.linmumua.mucreate.valuebox

import com.linmumua.mucreate.valuebox.ValueBoxMath.Machine
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 调值面板（[ValueBoxFeature] 托管应用里画出来的那块 GUI）的纯计算。
 *
 * 与 [ValueBoxMath] 的区别：[ValueBoxMath] 管「准星命中槽 / 拖动映射」这类世界几何；
 * 本对象只管「面板上怎么摆、数值怎么变成一根条的形态、按钮在哪、反向怎么算」，
 * 完全不依赖 Bukkit / ArcMenu，可直接单测（见 ValueBoxPanelMathTest）。
 *
 * 坐标系：面板画布像素坐标，原点在画布中心，x 向右、y 向上（与 ArcMenu 菜单 offset 一致）。
 * 布局按画布宽高比例给出，所以换分辨率不用改常量。
 *
 * @author linmumua
 */
object ValueBoxPanelMath {

    /** 拖动条的格子数（奇数 → 正中间一格代表 0 附近）。 */
    const val BAR_CELLS = 21

    // ---------------------------------------------------------------- 数值 → 位置 / 文本

    /**
     * 数值在合法区间里的归一化位置，域 [0,1]。
     *
     * 合法值域是 ±[1, 256]，没有 0；这里用对称映射 `(v + MAX) / (2·MAX)`：
     * -256 → 0，0（理论中心）→ 0.5，+256 → 1；−1 落在 0.5 左侧一点、+1 落在右侧一点。
     * 单调、直观，负值在左、正值在右。
     */
    fun barFraction(value: Int): Double {
        val v = ValueBoxMath.clamp(value)
        return (v + ValueBoxMath.MAX_VALUE).toDouble() / (2.0 * ValueBoxMath.MAX_VALUE)
    }

    /** 拖动条上「游标」所在的格子下标（0..cells-1）。 */
    fun knobIndex(value: Int, cells: Int = BAR_CELLS): Int {
        require(cells >= 1) { "cells 必须 ≥ 1" }
        val idx = (barFraction(value) * (cells - 1)).roundToInt()
        return idx.coerceIn(0, cells - 1)
    }

    /**
     * 拖动条的 ASCII 文本：`[----====|----]`。
     *
     * 中点为 0 附近的基准格，游标 `|` 落在当前值的位置，中心到游标之间用 `=` 填充表示偏离量，
     * 其余用 `-`。用纯 ASCII 是为了在默认字体下也一定渲染出来（不依赖 CE 自定义字体）。
     */
    fun barText(value: Int, cells: Int = BAR_CELLS): String {
        require(cells >= 1) { "cells 必须 ≥ 1" }
        val idx = knobIndex(value, cells)
        val center = (cells - 1) / 2
        val lo = minOf(idx, center)
        val hi = maxOf(idx, center)
        val sb = StringBuilder(cells + 2)
        sb.append('[')
        for (i in 0 until cells) {
            sb.append(
                when {
                    i == idx -> '|'
                    i in (lo + 1) until hi -> '='
                    else -> '-'
                }
            )
        }
        sb.append(']')
        return sb.toString()
    }

    /** 反向：取负并钳回合法区间（[ValueBoxMath.clamp] 保证复用同一套边界）。 */
    fun reverse(value: Int): Int = ValueBoxMath.clamp(-ValueBoxMath.clamp(value))

    /** 大字数值文本：带正负号 + RPM，例如 `+16 RPM` / `-256 RPM`。 */
    fun signedText(value: Int): String {
        val v = ValueBoxMath.clamp(value)
        val sign = if (v < 0) "-" else "+"
        return "$sign${abs(v)} RPM"
    }

    /** 方向文案：正值顺时针、负值逆时针。 */
    fun directionText(value: Int): String = if (value < 0) "逆时针" else "顺时针"

    /** 机器显示名。 */
    fun machineName(machine: Machine): String = when (machine) {
        Machine.CREATIVE_MOTOR -> "创造马达"
        Machine.SPEED_CONTROLLER -> "调速器"
    }

    // ---------------------------------------------------------------- 按钮布局 / 命中

    /** 画布上的一个矩形（中心 + 半宽半高），用于按钮点击命中。 */
    data class Rect(val cx: Double, val cy: Double, val halfW: Double, val halfH: Double) {
        fun contains(px: Double, py: Double): Boolean =
            abs(px - cx) <= halfW && abs(py - cy) <= halfH
    }

    enum class Button { CONFIRM, REVERSE, CLOSE }

    data class ButtonSlot(val button: Button, val rect: Rect)

    /** 面板各元素的画布 y 坐标 + 三个按钮的命中矩形。 */
    data class Layout(
        val titleY: Double,
        val valueY: Double,
        val barY: Double,
        val buttonY: Double,
        val hintY: Double,
        val buttons: List<ButtonSlot>,
    ) {
        /** 指针点落在哪个按钮上；都不在返回 null。 */
        fun hit(px: Double, py: Double): Button? =
            buttons.firstOrNull { it.rect.contains(px, py) }?.button
    }

    // ---------------------------------------------------------------- 面板幂等：表面签名 → 重建决策

    /**
     * 面板元素在图表面变化时该做什么（纯决策，便于单测）。
     *
     * 修复「右键点一下跳出很多个面板」的根因：旧实现每次 `onSurfaceChanged` 都完整重建实体，
     * 而会话打开 / 指针移动 / 画布刷新会短时间内多次触发该回调 → 每次整块重建成一堆实体。
     * 现在只按「画布表面签名（宽高）」判断：
     * - 尚未构建 → [PanelAction.BUILD]（首次构建，唯一一次 spawn）；
     * - 已构建且宽高一致 → [PanelAction.UPDATE_ONLY]（只改文本/移动实体，绝不重建）；
     * - 已构建但宽高变了 → [PanelAction.REBUILD]（仅这一种情况允许重建一次）。
     */
    enum class PanelAction { BUILD, REBUILD, UPDATE_ONLY }

    /** 两个画布表面是否等价（宽、高在容差内相等）。 */
    fun sameSurface(w1: Double, h1: Double, w2: Double, h2: Double): Boolean =
        abs(w1 - w2) < 1e-6 && abs(h1 - h2) < 1e-6

    /**
     * 根据「是否已构建 + 已构建时的画布宽高 + 本次画布宽高」决定面板动作。
     * 见 [PanelAction] 说明。任何情况下同尺寸刷新都不会返回 BUILD/REBUILD。
     */
    fun decidePanelAction(
        built: Boolean,
        builtW: Double,
        builtH: Double,
        width: Double,
        height: Double,
    ): PanelAction = when {
        !built -> PanelAction.BUILD
        sameSurface(builtW, builtH, width, height) -> PanelAction.UPDATE_ONLY
        else -> PanelAction.REBUILD
    }

    /** 按画布宽高生成布局（比例布局，分辨率无关）。 */
    fun layout(canvasW: Double, canvasH: Double): Layout {
        val btnHalfW = 0.11 * canvasW
        val btnHalfH = 0.07 * canvasH
        val btnY = -0.30 * canvasH
        val xs = mapOf(
            Button.CONFIRM to -0.30 * canvasW,
            Button.REVERSE to 0.0,
            Button.CLOSE to 0.30 * canvasW,
        )
        val buttons = Button.values().map { b ->
            ButtonSlot(b, Rect(xs.getValue(b), btnY, btnHalfW, btnHalfH))
        }
        return Layout(
            titleY = 0.32 * canvasH,
            valueY = 0.10 * canvasH,
            barY = -0.10 * canvasH,
            buttonY = btnY,
            hintY = -0.46 * canvasH,
            buttons = buttons,
        )
    }
}
