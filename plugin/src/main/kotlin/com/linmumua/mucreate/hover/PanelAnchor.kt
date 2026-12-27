package com.linmumua.mucreate.hover

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 世界空间面板定位：把「被指向的方块 + 玩家朝向」算成面板应该出现的位置。
 *
 * 服务端没有鼠标坐标，但**有玩家视线方向**——用它把面板推到视线的右侧，
 * 效果等价于「指针右侧浮出面板」（参考图就是准星右侧）。
 *
 * 纯逻辑（只用三角函数，不依赖 Bukkit），便于单测。
 *
 * @author linmumua
 */
object PanelAnchor {

    /** 面板离方块中心的水平距离（格）。 */
    const val RIGHT_OFFSET = 0.95

    /** 面板相对方块中心的抬升（格）。 */
    const val UP_OFFSET = 0.55

    /** 面板离玩家的最小距离（格），避免贴脸。 */
    const val MIN_DISTANCE = 1.6

    /** 视线右偏超过该值才认为「目标在右侧」，用于确定面板方位。 */
    const val RIGHT_BIAS_THRESHOLD = 0.15

    data class Point(val x: Double, val y: Double, val z: Double)

    /**
     * 计算面板锚点。
     *
     * @param blockX/Y/Z 被指向的方块坐标（方块整数坐标）
     * @param yawDeg 玩家 yaw（MC 约定：0=南 +Z，90=西 -X，180=北 -Z，270=东 +X）
     * @param distance 玩家到方块的距离，用于决定是否贴脸
     * @param flipToLeft 是否把面板放到视线左侧（屏幕右边缘场景的等价处理）
     */
    fun solve(
        blockX: Int,
        blockY: Int,
        blockZ: Int,
        yawDeg: Float,
        distance: Double,
        flipToLeft: Boolean = false,
    ): Point {
        // MC yaw 与数学标准旋转差一个符号：这里直接按 MC 约定取视线水平方向
        val yawRad = Math.toRadians(yawDeg.toDouble())
        // 视线前方向量（水平）
        val fx = -sin(yawRad)
        val fz = cos(yawRad)
        // 右方向量 = 前方向量顺时针转 90°
        val side = if (flipToLeft) -1.0 else 1.0
        val rx = fz * side
        val rz = -fx * side

        // 距离过近时把面板往远处推一点，避免糊在脸上
        val push = (MIN_DISTANCE - distance).coerceAtLeast(0.0) * 0.35

        val px = blockX + 0.5 + rx * RIGHT_OFFSET + fx * push
        val py = blockY + UP_OFFSET + 0.6
        val pz = blockZ + 0.5 + rz * RIGHT_OFFSET + fz * push

        return Point(px, py, pz)
    }

    /**
     * 是否需要把面板换到另一侧。
     *
     * 服务端的等价判据：目标方块相对视线的横向偏移。
     * 当方块已经明显偏右（右侧没空间放面板）时换左侧。
     */
    fun shouldFlip(blockX: Int, blockZ: Int, playerX: Double, playerZ: Double, yawDeg: Float): Boolean {
        val yawRad = Math.toRadians(yawDeg.toDouble())
        val fx = -sin(yawRad)
        val fz = cos(yawRad)
        // 右方向
        val rx = fz
        val rz = -fx
        // 方块相对玩家的向量
        val dx = blockX + 0.5 - playerX
        val dz = blockZ + 0.5 - playerZ
        val rightness = dx * rx + dz * rz
        // 归一化到距离，避免远处目标永远判定为"很右"
        val dist = kotlin.math.sqrt(dx * dx + dz * dz).coerceAtLeast(1e-5)
        return rightness / dist > RIGHT_BIAS_THRESHOLD
    }

    /** 面板缩放：距离越远缩得越小，保证屏幕上的视觉大小稳定。 */
    fun scaleFor(distance: Double, base: Double = 1.0): Double {
        val s = base * (1.0 + (distance - 3.0) * 0.06)
        return s.coerceIn(0.45, 2.0)
    }

    /** 供调试断言用：水平偏移量的绝对值。 */
    fun horizontalOffset(flip: Boolean): Double = if (flip) -RIGHT_OFFSET else RIGHT_OFFSET

    /** 浮点近似比较（测试用）。 */
    fun nearly(a: Double, b: Double, eps: Double = 1e-6): Boolean = abs(a - b) < eps
}
