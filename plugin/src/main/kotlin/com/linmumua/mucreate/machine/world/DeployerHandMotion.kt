package com.linmumua.mucreate.machine.world

import kotlin.math.abs
import kotlin.math.min

/**
 * 机械手伸缩动画的纯计算（无 Bukkit 依赖，单测钉住）。
 *
 * 对齐 Create 6.0.10 `DeployerBlockEntity.getHandOffset` / `DeployerRenderer.getHandOffset`：
 * `offset = facing.normal × min(clamp(progress, 0, 1) × (reach + poseOffset), 1.3125)`。
 * - `reach`：Create 放置时 `0.5 + min(前方命中距离, 0.75)`；前方是实心方块 ≈ 0.5，前方为空 = 1.25；
 * - `poseOffset`：手持物品（HOLDING）0.25，空手（POINTING）0，拳击（PUNCHING）0.1875。
 *
 * @author linmumua
 */
internal object DeployerHandMotion {

    /** Create 的伸出上限（格）。 */
    const val MAX_OFFSET: Float = 1.3125f

    /** 手持物品姿态偏移（Create `DEPLOYER_HAND_HOLDING`）。 */
    const val POSE_HOLDING: Float = 0.25f

    /** 空手姿态偏移（Create `DEPLOYER_HAND_POINTING`）。 */
    const val POSE_POINTING: Float = 0f

    /** 前方为实心方块时的 reach（Create：0.5 + 命中距离 0）。 */
    const val REACH_BLOCKED: Float = 0.5f

    /** 前方为空时的 reach（Create：0.5 + min(1.0, 0.75)）。 */
    const val REACH_FREE: Float = 1.25f

    /** 伸出量（格，沿 FACING）：Create `getHandOffset` 的标量部分。 */
    fun handOffset(progress: Float, reach: Float, poseOffset: Float): Float =
        min(progress.coerceIn(0f, 1f) * (reach + poseOffset), MAX_OFFSET)

    /**
     * 周期内伸出进度（0 = 收回，1 = 完全伸出）：三角波，在周期端点（= 实际放置 / 涂抹那一刻）达到 1，
     * 半周期处完全收回。等价于 Create 的 EXPANDING（1→动作）→ RETRACTING 两段各占一半。
     *
     * @param ticksInCycle 本周期已累计 tick（可 ≥ [cycleTicks]，按 1 截顶）
     */
    fun cycleProgress(ticksInCycle: Int, cycleTicks: Int): Float {
        if (cycleTicks <= 0 || cycleTicks == Int.MAX_VALUE) return 0f
        if (ticksInCycle >= cycleTicks) return 1f
        val t = ticksInCycle.coerceAtLeast(0).toFloat() / cycleTicks
        return abs(1f - 2f * t)
    }

    /** 世界偏移向量 = FACING 单位法向 × 伸出量。 */
    fun offsetVector(facing: Triple<Int, Int, Int>, offset: Float): Triple<Float, Float, Float> =
        Triple(facing.first * offset, facing.second * offset, facing.third * offset)
}
