package com.linmumua.mucreate.placement

import org.bukkit.block.BlockFace
import kotlin.math.abs
import kotlin.math.floor

/**
 * 逐格体素遍历（Amanatides–Woo），纯函数，不碰服务器状态。
 *
 * 为什么不用 `world.rayTraceBlocks`：CE 家具的碰撞箱（shulker）只存在于客户端，服务端那一格是空气，
 * 方块射线会穿过家具打到后面的方块上。这里按格推进，由调用方判断"这一格是不是家具 / 不可穿透方块"，
 * 第一个命中即停，并给出**进入该格的那一面**。
 *
 * @author linmumua
 */
object VoxelRay {

    /**
     * 一次命中。
     *
     * @param face 射线进入该格时穿过的那一面（朝向射线来处），即"点击面"
     * @param distance 射线从起点到进入该格的长度（格）
     */
    data class Hit(val x: Int, val y: Int, val z: Int, val face: BlockFace, val distance: Double)

    /**
     * 从 (ox, oy, oz) 沿 (dx, dy, dz) 推进，最远 [maxDistance] 格。
     *
     * 起点所在格**不检测**（眼睛在里面，不可能"点到"它）。方向向量不必归一化，长度为 0 时返回 null。
     *
     * @param stop 判断某一格是否让射线停下
     */
    fun trace(
        ox: Double, oy: Double, oz: Double,
        dx: Double, dy: Double, dz: Double,
        maxDistance: Double,
        stop: (x: Int, y: Int, z: Int) -> Boolean,
    ): Hit? {
        val len = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
        if (len == 0.0) return null
        val ux = dx / len
        val uy = dy / len
        val uz = dz / len

        var x = floor(ox).toInt()
        var y = floor(oy).toInt()
        var z = floor(oz).toInt()
        val stepX = sign(ux)
        val stepY = sign(uy)
        val stepZ = sign(uz)
        val tDeltaX = if (ux == 0.0) Double.POSITIVE_INFINITY else abs(1.0 / ux)
        val tDeltaY = if (uy == 0.0) Double.POSITIVE_INFINITY else abs(1.0 / uy)
        val tDeltaZ = if (uz == 0.0) Double.POSITIVE_INFINITY else abs(1.0 / uz)
        var tMaxX = firstBoundary(ox, ux)
        var tMaxY = firstBoundary(oy, uy)
        var tMaxZ = firstBoundary(oz, uz)

        while (true) {
            val t: Double
            val face: BlockFace
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                t = tMaxX; x += stepX; tMaxX += tDeltaX
                face = if (stepX > 0) BlockFace.WEST else BlockFace.EAST
            } else if (tMaxY <= tMaxZ) {
                t = tMaxY; y += stepY; tMaxY += tDeltaY
                face = if (stepY > 0) BlockFace.DOWN else BlockFace.UP
            } else {
                t = tMaxZ; z += stepZ; tMaxZ += tDeltaZ
                face = if (stepZ > 0) BlockFace.NORTH else BlockFace.SOUTH
            }
            if (t > maxDistance) return null
            if (stop(x, y, z)) return Hit(x, y, z, face, t)
        }
    }

    private fun sign(v: Double): Int = if (v > 0) 1 else if (v < 0) -1 else 0

    /** 从坐标 [o] 沿分量 [u] 走到第一条整数边界所需的长度。 */
    private fun firstBoundary(o: Double, u: Double): Double = when {
        u > 0 -> (floor(o) + 1 - o) / u
        u < 0 -> (o - floor(o)) / -u
        else -> Double.POSITIVE_INFINITY
    }
}
