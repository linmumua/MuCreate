package com.linmumua.mucreate.rotation.display

/**
 * 自转轴：三个坐标轴方向（单位向量，右手系）。
 *
 * 为什么单独定义而不直接用 `gear/GearAxis`：本包是「方案 B」的**兜底原型**，
 * 刻意不依赖现有传动代码，纯数学层连 `org.bukkit` 都不碰，单测可以脱离服务端跑。
 * 与 `GearAxis` 的对应关系在 [com.linmumua.mucreate.rotation.display.toSpinAxis] 一处桥接。
 *
 * @author linmumua
 */
enum class SpinAxis(
    /** 单位向量分量（右手系，与 Minecraft 世界坐标系一致）。 */
    val vx: Double,
    val vy: Double,
    val vz: Double,
) {
    X(1.0, 0.0, 0.0),
    Y(0.0, 1.0, 0.0),
    Z(0.0, 0.0, 1.0),
}
