package com.linmumua.mucreate.machine.processing

import kotlin.math.abs

/**
 * 动力压机的下压节奏（纯函数，不依赖 Bukkit）。
 *
 * 逆向自 Create 6.0.10 `PressingBehaviour`：
 * - 一次完整行程 `runningTicks` 从 0 走到 [CYCLE]（240），每 tick 加
 *   `getRunningTickSpeed = (int) lerp(clamp(|rpm|/512, 0, 1), 1, 60)`；
 * - 走到 [PRESS_AT]（120，压头触底）的那一刻对物品生效（`applyInWorld` / 传送带 / 置物台）；
 * - 超过 240 才算一轮结束，之后才会重新扫描下一件物品；
 * - 世界掉落物模式下 `canProcessInBulk` 默认 false（`bulkPressing=false`）：每轮只压**一个**物品。
 *
 * @author linmumua
 */
object PressRules {

    /** 一轮行程的总长（runningTicks 单位）。 */
    const val CYCLE = 240

    /** 压头触底、出产物的时刻。 */
    const val PRESS_AT = 120

    /** 原版每 tick 行程增量。停转为 0。 */
    fun runningTickSpeed(rpm: Double): Int {
        if (!ProcessingSpeed.isWorking(rpm)) return 0
        val t = (abs(rpm) / 512.0).coerceIn(0.0, 1.0)
        return (1.0 + t * 59.0).toInt()
    }

    /** 从开始下压到触底出产物要多少 tick；停转返回 null。 */
    fun ticksToPress(rpm: Double): Int? {
        val s = runningTickSpeed(rpm)
        if (s <= 0) return null
        return (PRESS_AT + s - 1) / s
    }

    /** 一整轮（触底后抬回）要多少 tick；停转返回 null。原版 `runningTicks > 240` 才结束。 */
    fun ticksPerCycle(rpm: Double): Int? {
        val s = runningTickSpeed(rpm)
        if (s <= 0) return null
        return CYCLE / s + 1
    }

    /**
     * 一轮行程的阶段推进。
     *
     * @param elapsed 本轮已走的 tick（开始前为 null）
     * @param delta   本次推进的 tick
     * @return [Step]：新已走 tick（一轮结束返回 null）+ 本次推进是否跨过触底时刻
     */
    fun advance(elapsed: Int?, delta: Int, rpm: Double): Step {
        val press = ticksToPress(rpm) ?: return Step(elapsed, false)
        val cycle = ticksPerCycle(rpm) ?: return Step(elapsed, false)
        val before = elapsed ?: 0
        val after = before + delta
        val pressedNow = before < press && after >= press
        return Step(if (after >= cycle) null else after, pressedNow)
    }

    data class Step(val elapsed: Int?, val pressedNow: Boolean)

    /**
     * 掉落物能否被压头压到。
     *
     * 原版 `PressingBehaviour` 只压 `onGround()` 的世界掉落物（半空中下落的不压）；
     * 传送带上的物品被本插件关了重力、贴着带面滑动，onGround 不可靠，所以带上物品不要求落地。
     */
    fun isPressable(onGround: Boolean, onBelt: Boolean): Boolean = onBelt || onGround
}
