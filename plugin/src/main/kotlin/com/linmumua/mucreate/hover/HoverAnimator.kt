package com.linmumua.mucreate.hover

import kotlin.math.max
import kotlin.math.min

/**
 * 悬停面板的淡入淡出状态机。
 *
 * 设计口径：**透明度由 CPU 算好传给着色器**（`uAlpha`），而不是让 shader 读时间自己算，
 * 这样菜单暂停 / 客户端卡顿时动画不会跑偏，也便于单测。
 *
 * @author linmumua
 */
class HoverAnimator(
    private val fadeInSec: Float = 0.12f,
    private val fadeOutSec: Float = 0.10f,
    /** 淡入时自下而上的位移量（像素）。 */
    private val riseEnter: Float = 6f,
    /** 淡出时向上飘的位移量（像素）。 */
    private val riseExit: Float = -4f,
) {

    enum class State { HIDDEN, FADE_IN, SHOWN, FADE_OUT }

    var state: State = State.HIDDEN
        private set

    /** 0..1 */
    var alpha: Float = 0f
        private set

    /** 当前整体竖直位移（像素），喂给顶点着色器的 uOffsetPx.y。 */
    var offsetY: Float = 0f
        private set

    /** 当前是否应该绘制。 */
    val visible: Boolean get() = state != State.HIDDEN && alpha > 0.001f

    fun toShown() {
        if (state != State.SHOWN) {
            // 从当前 alpha 继续，不跳变
            state = State.FADE_IN
        }
    }

    fun toHidden() {
        if (state != State.HIDDEN) {
            state = State.FADE_OUT
        }
    }

    /** 每帧推进；[dt] 单位秒。 */
    fun tick(dt: Float) {
        when (state) {
            State.HIDDEN -> {
                alpha = 0f
                offsetY = 0f
            }
            State.FADE_IN -> {
                alpha = min(1f, alpha + dt / max(fadeInSec, 1e-5f))
                // ease-out：起步快、收尾缓
                val e = easeOutCubic(alpha)
                offsetY = riseEnter * (1f - e)
                if (alpha >= 1f) {
                    state = State.SHOWN
                    offsetY = 0f
                }
            }
            State.SHOWN -> {
                alpha = 1f
                offsetY = 0f
            }
            State.FADE_OUT -> {
                alpha = max(0f, alpha - dt / max(fadeOutSec, 1e-5f))
                val e = easeInCubic(1f - alpha)
                offsetY = riseExit * e
                if (alpha <= 0f) {
                    state = State.HIDDEN
                    offsetY = 0f
                }
            }
        }
    }

    private fun easeOutCubic(x: Float): Float {
        val c = 1f - x
        return 1f - c * c * c
    }

    private fun easeInCubic(x: Float): Float = x * x * x
}
