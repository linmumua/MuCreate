package com.linmumua.mucreate.machine.processing

import kotlin.math.abs
import kotlin.math.pow

/**
 * 压头下压位移（纯函数，不依赖 Bukkit）。
 *
 * 逆向自 Create 6.0.10：
 * - `PressingBehaviour.getRenderedHeadOffset`：`t = |runningTicks|`；
 *   `t < 160` → `clamp((t / 240 × 2)³, 0, 1)`（加速下压，120 触底）；
 *   否则 → `clamp((240 − t) / 240 × 3, 0, 1)`（160 后匀速抬回，240 回到顶部）；
 * - `MechanicalPressRenderer`：压头 partial 平移 `-offset × mode.headOffset` 格，
 *   `Mode.WORLD = 1.0`、`BELT = 1.1875`（传送带 / 置物台）、`BASIN = 1.375`。
 *
 * @author linmumua
 */
object PressHeadMath {

    const val WORLD_OFFSET = 1.0
    const val BELT_OFFSET = 1.1875
    const val BASIN_OFFSET = 1.375

    /** 原版 `getRenderedHeadOffset`：0 = 顶部，1 = 触底。 */
    fun renderedHeadOffset(runningTicks: Double): Double {
        val t = abs(runningTicks)
        val v = if (t < 160.0) (t / 240.0 * 2.0).pow(3) else (240.0 - t) / 240.0 * 3.0
        return v.coerceIn(0.0, 1.0)
    }

    /**
     * 行程开始后 [elapsedTicks] 个游戏 tick 时压头向下的位移（格）。
     * 停转或行程已走完（runningTicks ≥ 240）返回 0 = 停在顶部。
     */
    fun headDropBlocks(elapsedTicks: Double, rpm: Double, modeOffset: Double): Double {
        val speed = PressRules.runningTickSpeed(rpm)
        if (speed <= 0 || elapsedTicks <= 0.0) return 0.0
        val running = elapsedTicks * speed
        if (running >= PressRules.CYCLE) return 0.0
        return renderedHeadOffset(running) * modeOffset
    }

    /** 判定"目标位移未变"的容差（格）；远小于 1 像素 = 1/16 格。 */
    const val SAME_DROP_EPSILON = 1e-4

    /**
     * 是否需要向客户端下发新的压头位移。
     *
     * 目标与实体当前 translation.y（= -drop）相同时必须**不写**：写 `interpolationDelay` 会强制同步，
     * 客户端收到 delay 就把插值进度清零、从上一段的起点重新补间到同一终点，
     * 触底停留期每 2 tick 一次 → 压头在底部反复"弹回再落下"（抽搐）。
     *
     * @param currentTranslationY 实体当前 `transformation.translation.y`
     * @param drop 本次目标下压位移（格，向下为正）
     */
    fun needsUpdate(currentTranslationY: Float, drop: Double): Boolean =
        abs(currentTranslationY.toDouble() + drop) > SAME_DROP_EPSILON

    /** 行程是否已走完（动画可以收尾）。停转视为走完。 */
    fun isStrokeOver(elapsedTicks: Double, rpm: Double): Boolean {
        val speed = PressRules.runningTickSpeed(rpm)
        return speed <= 0 || elapsedTicks * speed >= PressRules.CYCLE
    }
}
