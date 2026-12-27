package com.linmumua.mucreate.machine.processing

import java.util.concurrent.ConcurrentHashMap

/**
 * 传送带上的压机行程（纯逻辑，不依赖 Bukkit）。
 *
 * 对应 Create 6.0.10 `BeltPressingCallbacks`：
 * - `onItemReceived`：压机空闲且物品有配方 → 开始一轮行程，物品 HOLD；行程进行中来的物品同样 HOLD；
 * - `whenItemHeld`：行程未到触底（runningTicks != 120）→ HOLD；触底那一刻压 1 个（bulk 默认关），
 *   产物继续前进、剩余堆叠留在带上；
 * - 无配方 / 停转 → PASS。
 *
 * 行程按压机坐标 [K] 记录"开始的服务器 tick"，经过的 tick 由调用方传入的当前 tick 算出，
 * 所以回调频率（带每 2 tick 一次、经过格中心才问）不影响节奏。
 * 状态迁移用 [ConcurrentHashMap.compute] 原子完成：传送带回调线程可能与压机 tick 线程不同（Folia）。
 *
 * @author linmumua
 */
class BeltPressTracker<K : Any> {

    enum class Action { PASS, HOLD, PRESS }

    private data class Stroke(val startTick: Long, val pressed: Boolean)

    private val strokes = ConcurrentHashMap<K, Stroke>()

    /**
     * 一次询问。
     *
     * @param press 压机坐标
     * @param now 当前服务器 tick
     * @param rpm 压机转速（停转 → PASS）
     * @param hasRecipe 物品是否有压制配方
     */
    fun step(press: K, now: Long, rpm: Double, hasRecipe: Boolean): Action {
        val toPress = PressRules.ticksToPress(rpm)
        val cycle = PressRules.ticksPerCycle(rpm)
        if (toPress == null || cycle == null) {
            strokes.remove(press)
            return Action.PASS
        }
        if (!hasRecipe) return Action.PASS
        var action = Action.HOLD
        strokes.compute(press) { _, s ->
            val elapsed = if (s == null) null else now - s.startTick
            when {
                // 空闲或上一轮已走完：开始新一轮
                s == null || elapsed!! >= cycle -> Stroke(now, false).also { action = Action.HOLD }
                // 触底：压一次，本轮剩余行程里后续物品继续 HOLD
                !s.pressed && elapsed >= toPress -> s.copy(pressed = true).also { action = Action.PRESS }
                else -> s.also { action = Action.HOLD }
            }
        }
        return action
    }

    /** 当前这一轮行程的开始 tick（压头动画对齐用）；空闲返回 null。 */
    fun strokeStart(press: K): Long? = strokes[press]?.startTick

    fun clear() = strokes.clear()

    companion object {
        /**
         * 触底后留在压头下继续锁定的剩余原料（原数量 - 1）；只有 1 个时返回 null（全部变成产物）。
         * 守恒：每次触底只消耗 1 个原料。
         */
        fun <T> heldAfterPress(count: Int, withCount: (Int) -> T): T? =
            if (count > 1) withCount(count - 1) else null
    }
}
