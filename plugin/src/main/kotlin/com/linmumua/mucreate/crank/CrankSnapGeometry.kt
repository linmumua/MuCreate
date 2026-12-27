package com.linmumua.mucreate.crank

import org.bukkit.block.BlockFace
import org.bukkit.util.Vector
import kotlin.math.abs
import kotlin.math.floor

/**
 * 曲柄吸附点击的几何换算（纯函数，不碰服务器状态，可直接单测）。
 *
 * 为什么需要它：齿轮、传动杆、齿轮箱都是 CE 家具，碰撞箱是**只存在于客户端**的 shulker，
 * 服务端那一格是空气。右键它只会触发 CE 的 `FurnitureInteractEvent`（已验 `InteractListener`
 * 字节码），事件里只有「命中点」，没有被点的方块和面。所以「点的是哪一格、哪一面」
 * 要从命中点与视线自己换算出来。
 *
 * @author linmumua
 */
object CrankSnapGeometry {

    /**
     * 命中点沿视线推进的距离（格）。
     *
     * 远小于最薄的碰撞箱（传动杆 scale = 0.4375），推进后一定还在箱体内部，不会穿出去。
     */
    const val NUDGE: Double = 1.0e-3

    /**
     * 把箱面上的命中点沿视线推进到箱体内部，返回新点（不修改入参）。
     *
     * 满格碰撞箱（齿轮箱、大齿轮 scale = 1.0）的表面与方块边界重合：点顶面时命中点 y 恰好是
     * 整数，直接向下取整会落到**上面那一格**；东面、南面同理。推进一小段后再取整，
     * 得到的才是碰撞箱所在的格子。
     *
     * @param direction 视线方向；长度为 0 时原样返回命中点
     */
    fun insideHit(hit: Vector, direction: Vector): Vector {
        if (direction.lengthSquared() == 0.0) return hit.clone()
        return hit.clone().add(direction.clone().normalize().multiply(NUDGE))
    }

    /** 点所在方块格的整数坐标（向下取整，负坐标同样正确）。 */
    fun blockCoords(point: Vector): Triple<Int, Int, Int> = Triple(
        floor(point.x).toInt(),
        floor(point.y).toInt(),
        floor(point.z).toInt(),
    )

    /**
     * 把 CE `Direction` 的常量名换成 Bukkit 的 [BlockFace]。
     *
     * 只按名字换，不直接引用 CE 的枚举常量：两边都是 UP/DOWN/NORTH/SOUTH/EAST/WEST 六个名字，
     * 按名字转换不受 CE 版本间枚举布局变化的影响。不认识的名字返回 null。
     */
    fun faceOf(directionName: String): BlockFace? = when (directionName) {
        "UP" -> BlockFace.UP
        "DOWN" -> BlockFace.DOWN
        "NORTH" -> BlockFace.NORTH
        "SOUTH" -> BlockFace.SOUTH
        "EAST" -> BlockFace.EAST
        "WEST" -> BlockFace.WEST
        else -> null
    }

    /**
     * 只凭视线方向估算「射线从哪一面进入」（拿不到 CE 的精确命中面时的兜底）。
     *
     * 取视线分量绝对值最大的轴，进入面朝向与视线相反：往下看 → 顶面 UP，
     * 朝 +X 看 → 西面 WEST，朝 -Z 看 → 南面 SOUTH。只看方向、不看箱体形状，
     * 所以贴着棱角斜点时可能与真实命中面不同；正常对准某一面点击时结果一致。
     */
    fun entryFace(direction: Vector): BlockFace {
        val ax = abs(direction.x)
        val ay = abs(direction.y)
        val az = abs(direction.z)
        return when {
            ay >= ax && ay >= az -> if (direction.y < 0) BlockFace.UP else BlockFace.DOWN
            ax >= az -> if (direction.x > 0) BlockFace.WEST else BlockFace.EAST
            else -> if (direction.z > 0) BlockFace.NORTH else BlockFace.SOUTH
        }
    }
}
