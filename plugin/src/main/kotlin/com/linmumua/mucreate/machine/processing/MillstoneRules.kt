package com.linmumua.mucreate.machine.processing

import kotlin.math.abs
import kotlin.math.ceil

/**
 * 石磨的转速 → 研磨速度换算（纯函数，不依赖 Bukkit）。
 *
 * ## 为什么石磨不能沿用 [ProcessingSpeed] 的通用公式
 *
 * [ProcessingSpeed] 的口径是「时长 ∝ 1/RPM，32 RPM 时正好等于配方基准时长」，
 * 那是一个便于理解的**统一近似**。但 Create 的石磨有自己的一条硬公式
 * （6.0.10 `MillstoneBlockEntity.getProcessingSpeed()`）：
 *
 * ```java
 * return Mth.clamp((int) ((int) Math.abs(this.getSpeed() / 16.0f)), 1, 512);
 * ```
 *
 * 也就是**每 tick 扣掉 `trunc(|RPM| / 16)` 的计时量，最少 1、最多 512**。
 * 与通用公式的差别不是"快一点慢一点"，而是两处结构性差异：
 *
 * - 32 RPM（小齿轮直驱）时进度是 **2/tick**，即基准时长的一半 ——
 *   通用公式在这里给出的是"正好等于基准时长"，**慢一倍**；
 * - 低于 16 RPM 时进度被夹到 **1/tick**，转速再低也不会更慢。
 *   通用公式在 1 RPM 时会把时长放大 32 倍，玩家看到的是"石磨在转但半天不出东西"。
 *
 * 粉碎轮已经在 [CrushingWheelRules.processTicks] 里按上游公式逐 tick 模拟，
 * 石磨这里同理：**逐台机器用各自的公式**才是忠实的，不要为了"统一"把它们合并。
 *
 * ## 停转
 *
 * 原版 `tick()` 在 `getSpeed() == 0` 时直接 return（计时冻结、不清零），
 * 所以这里停转返回 0 / null，由调用方决定"冻结"而不是"清零"。
 *
 * @author linmumua
 */
object MillstoneRules {

    /** 上游的转速除数：`|RPM| / 16`。 */
    const val SPEED_DIVISOR = 16.0

    /** 上游 `Mth.clamp(..., 1, 512)` 的上限。 */
    const val MAX_PROGRESS_PER_TICK = 512

    /**
     * 每 tick 推进的计时量。
     *
     * @return 1..512；停转返回 0（表示"不工作"，由调用方冻结进度）
     */
    fun progressPerTick(rpm: Double?): Int {
        if (!ProcessingSpeed.isWorking(rpm)) return 0
        // 与上游同为 float 截断：31.9 RPM 得 1，32 RPM 才得 2
        val raw = (abs(rpm!!) / SPEED_DIVISOR).toInt()
        return raw.coerceIn(1, MAX_PROGRESS_PER_TICK)
    }

    /**
     * 磨完一份输入要多少 tick。
     *
     * 等价于原版"每 tick 从 `timer` 里扣 [progressPerTick]"直到扣到 0，
     * 所以时长 = `ceil(基准时长 / 每 tick 进度)`。
     *
     * @param baseDurationTicks 配方的 `processing_time`（≥1）
     * @return 实际时长（tick）；停转返回 null
     */
    fun durationTicks(baseDurationTicks: Int, rpm: Double?): Int? {
        require(baseDurationTicks >= 1) { "基准时长必须 ≥ 1 tick：$baseDurationTicks" }
        val progress = progressPerTick(rpm)
        if (progress <= 0) return null
        return ceil(baseDurationTicks.toDouble() / progress).toInt()
    }
}
