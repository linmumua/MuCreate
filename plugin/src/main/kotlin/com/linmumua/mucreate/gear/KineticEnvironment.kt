package com.linmumua.mucreate.gear

import kotlin.math.sqrt

/**
 * 动力部件的"环境输入"判定（红石充能、水车轮缘水流与流向），纯函数，不碰 Bukkit。
 *
 * 真正读世界的那一步（`isBlockIndirectlyPowered` / 方块是不是水 / 流体流动矢量）由
 * `TrackerRegistry` 在 region 线程上做，再把读数喂给这里。
 *
 * @author linmumua
 */
object KineticEnvironment {

    /** 6 个正交单位偏移。 */
    val ORTHOGONAL: List<Triple<Int, Int, Int>> = listOf(
        Triple(1, 0, 0), Triple(-1, 0, 0),
        Triple(0, 1, 0), Triple(0, -1, 0),
        Triple(0, 0, 1), Triple(0, 0, -1),
    )

    /**
     * 水车的轮缘检测格（相对水车所在格）。
     *
     * - 水车：轴向两侧以外的 4 个正交邻格（Create 原版是按轮缘每个方向单独判定水流并决定出力方向，
     *   本批简化为"有一格是水就出力"）；
     * - 大型水车：垂直于轴的平面内 3×3 外圈的 8 格。
     *   待核对：原版大水车直径 3，轮缘外侧实际是 5×5 外圈；本批按任务口径取 3×3 外圈。
     * - 其它类型：空列表。
     */
    fun rimOffsets(type: GearType, axis: GearAxis): List<Triple<Int, Int, Int>> = when (type) {
        GearType.WATER_WHEEL -> ORTHOGONAL.filter { component(axis, it) == 0 }
        GearType.LARGE_WATER_WHEEL -> buildList {
            for (a in -1..1) for (b in -1..1) {
                if (a == 0 && b == 0) continue
                add(planar(axis, a, b))
            }
        }
        else -> emptyList()
    }

    /** 水车是否出力：任一轮缘格是水即为 true。 */
    fun hasWater(type: GearType, axis: GearAxis, isWater: (Triple<Int, Int, Int>) -> Boolean): Boolean =
        rimOffsets(type, axis).any(isWater)

    // ---------------------------------------------------------------- 水流方向（flowScore）

    /**
     * 计算水车的 **flowScore**（转向的符号来源）。
     *
     * ## 与 Create 原版的差异（本方法有意偏离）
     *
     * Create 6.0.10 `WaterWheelBlockEntity.determineAndApplyFlowScore` 是**逐格取符号再求和**：
     * ```
     * for (pick in 轮缘格) {
     *     flow = getFlow(pick) * ((1,1,1) - 轴向单位向量)   // 去掉"沿自转轴"的分量
     *     if (|flow| == 0) continue
     *     tangent = rotate(normalize(pick), 90°, axis)
     *     dot = normalize(flow) · tangent
     *     if (|dot| > 0.5) score += signum(dot)
     * }
     * ```
     * 问题：轮缘采样点分布在轮盘两侧时，`tangent` 在相对两侧方向相反。于是**同一股水（同世界方向）**
     * 落在相对两侧会得到相反符号，`signum` 相加正好抵消 → score = 0 → 水车停转
     * （表现即"两头都有水时不转"）。这在"两侧水流同向"的配置下是错的。
     *
     * ## 新算法：净流矢量 + 叉积/投影定号
     *
     * 1. **矢量求和**（不是符号求和）：`net = Σ flow_i`（每格先投影到轮盘平面，去掉沿轴分量）。
     *    - 同一股水落在两侧 → 矢量叠加成两倍，**不抵消** → 一定转；
     *    - 两侧真反向 → 矢量相互抵消，`net ≈ 0` → 无净扭矩（停转，见下）。
     * 2. **定号**：`net` 是轮盘平面内的矢量，用它和**参考切向** `tRef = axis × refRadial` 的投影定号：
     *    `sign(net · tRef)`。
     *    - 等价表述：`axis × net` 是平面内垂直于 `net` 的矢量，把它投影到 `refRadial` 上
     *      （`(axis × net) · refRadial = -net · tRef`），二者符号相反但等价，都是"叉积/投影定号"。
     *    - 投影恰为 0（`net` 平行于参考径向）时，改用第二参考切向 `t2 = axis × tRef` 兜底，
     *      保证**只要净流非 0 就一定有 ±1**。
     *
     * 关键性质（由"只依赖净流矢量、不依赖具体哪一格"保证）：
     * - **水流反向 → 转向反向**：`sign((-net)·tRef) = -sign(net·tRef)`；
     * - **同一股水、轮盘平面内任意位置/朝向 → 一致转向**：符号只看 `net` 方向，与采样点位置无关；
     * - **竖直下落水也能驱动**：水平轴（X/Z）的轮盘平面含 Y，`(0,-1,0)` 不被清零，靠 Y 分量定号。
     *
     * ## 约定（哪个方向算"正转"）
     *
     * `refRadial` 取 `-Y`（水平轴轮盘），`tRef = axis × (-Y)`。以 axis = X 为例：`tRef = -Z`，
     * 于是 `+Z` 水流给出 −1、`-Z` 给出 +1 —— 保持"轮盘底缘被水流推向下游"的直观
     * （底缘沿 +Z 受推时，绕 +X 需负转才能让底缘朝 +Z 走）。这只是一个**符号约定**：
     * 上层只关心 `reversed = score < 0` 与"反向 → 反向"，约定本身不改变可见语义。
     *
     * @param type 水车类型（只有 [GearType.needsWater] 的类型会真正采样，其它返回 0）
     * @param axis 自转轴（轮盘平面垂直于它）
     * @param flowAt 采样格的流体读取回调：返回该格的流动矢量（世界坐标，任意长度，内部只取平面内分量）；
     *   **没有流体返回 null**；有流体但静止返回 `(0,0,0)`
     * @return flowScore ∈ {−1, 0, +1}；`0` = 无净流（无水 / 静止 / 两侧等量反向抵消）
     */
    fun flowScore(
        type: GearType,
        axis: GearAxis,
        flowAt: (Triple<Int, Int, Int>) -> Triple<Double, Double, Double>?,
    ): Int {
        if (!type.needsWater) return 0
        var nx = 0.0
        var ny = 0.0
        var nz = 0.0
        var totalMag = 0.0
        for (offset in rimOffsets(type, axis)) {
            val flow = flowAt(offset) ?: continue
            // 投影到轮盘平面：去掉沿自转轴的分量（沿轴灌入的水对轮盘不做功）
            val (fx, fy, fz) = inPlane(flow, axis)
            val mag = sqrt(fx * fx + fy * fy + fz * fz)
            if (mag == 0.0) continue // 该格无水 / 静止 → 不产生扭矩
            nx += fx
            ny += fy
            nz += fz
            totalMag += mag
        }
        if (totalMag == 0.0) return 0
        val netMag = sqrt(nx * nx + ny * ny + nz * nz)
        // 两侧等量反向 → 净流抵消 → 无净扭矩，停转（保留"反向抵消即停"的语义，见 KDoc）
        if (netMag <= NIL_NET_RATIO * totalMag) return 0
        return flowDirectionSign(nx, ny, nz, axis, netMag)
    }

    /** 把流动矢量投影到垂直于 [axis] 的轮盘平面（去掉沿自转轴的分量）。 */
    private fun inPlane(
        flow: Triple<Double, Double, Double>,
        axis: GearAxis,
    ): Triple<Double, Double, Double> = when (axis) {
        GearAxis.X -> Triple(0.0, flow.second, flow.third)
        GearAxis.Y -> Triple(flow.first, 0.0, flow.third)
        GearAxis.Z -> Triple(flow.first, flow.second, 0.0)
    }

    /** 自转轴的正向单位向量。 */
    private fun axisUnit(axis: GearAxis): Triple<Double, Double, Double> = when (axis) {
        GearAxis.X -> Triple(1.0, 0.0, 0.0)
        GearAxis.Y -> Triple(0.0, 1.0, 0.0)
        GearAxis.Z -> Triple(0.0, 0.0, 1.0)
    }

    /**
     * 定号用的参考径向（轮盘平面内单位向量）。水平轴取 −Y（"地面向下"的轮盘参考点），
     * 竖直轴（Y）取 +X。选取原则只是让常见水流（水平 / 下落）都落在非零投影上；
     * 具体取哪个方向只影响"正转/反转"的全局约定，不影响"反向 → 反向""有净流就转"。
     */
    private fun referenceRadial(axis: GearAxis): Triple<Double, Double, Double> = when (axis) {
        GearAxis.X -> Triple(0.0, -1.0, 0.0)
        GearAxis.Y -> Triple(1.0, 0.0, 0.0)
        GearAxis.Z -> Triple(0.0, -1.0, 0.0)
    }

    /**
     * 把平面内净流矢量 `(nx,ny,nz)`（长度 [netMag]，保证非 0）转成转向符号 ±1。
     *
     * 以参考切向 `tRef = axis × refRadial` 的投影 `net · tRef` 定号；
     * 投影为 0（`net` 恰与参考径向平行）时改用第二参考切向 `t2 = axis × tRef` 兜底，
     * 于是对任意非零 `net` 都返回 ±1，且 `net → -net` 恒取反。
     */
    private fun flowDirectionSign(
        nx: Double,
        ny: Double,
        nz: Double,
        axis: GearAxis,
        netMag: Double,
    ): Int {
        val ax = axisUnit(axis)
        val tRef = cross(ax, referenceRadial(axis))
        val d = nx * tRef.first + ny * tRef.second + nz * tRef.third
        val eps = NIL_DOT_RATIO * netMag
        if (d > eps) return 1
        if (d < -eps) return -1
        val t2 = cross(ax, tRef)
        val d2 = nx * t2.first + ny * t2.second + nz * t2.third
        return if (d2 >= 0.0) 1 else -1
    }

    /** 叉积。 */
    private fun cross(
        a: Triple<Double, Double, Double>,
        b: Triple<Double, Double, Double>,
    ): Triple<Double, Double, Double> = Triple(
        a.second * b.third - a.third * b.second,
        a.third * b.first - a.first * b.third,
        a.first * b.second - a.second * b.first,
    )

    /** 净流相对总流量的判停阈值：`|net| <= ratio · Σ|flow_i|` 视为两侧等量反向抵消 → 停转。 */
    private const val NIL_NET_RATIO = 1.0e-9

    /** 投影相对净流长度的零判定阈值，用于触发第二参考切向兜底。 */
    private const val NIL_DOT_RATIO = 1.0e-9

    /**
     * 该部件需要关注的世界格（相对偏移）：这些格发生方块 / 红石变化时要重采样。
     *
     * 红石件：自身 + 6 邻（充能源一般贴在旁边；`isBlockIndirectlyPowered` 读的就是 6 邻）。
     * 水车：轮缘格。
     */
    fun watchOffsets(type: GearType, axis: GearAxis): List<Triple<Int, Int, Int>> = when {
        type.isRedstoneControlled -> listOf(Triple(0, 0, 0)) + ORTHOGONAL
        type.needsWater -> rimOffsets(type, axis)
        else -> emptyList()
    }

    /** 是否需要采样环境（红石或水）。 */
    fun isEnvironmentSensitive(type: GearType): Boolean = type.isRedstoneControlled || type.needsWater

    private fun component(axis: GearAxis, v: Triple<Int, Int, Int>): Int = when (axis) {
        GearAxis.X -> v.first
        GearAxis.Y -> v.second
        GearAxis.Z -> v.third
    }

    /** 垂直于 [axis] 的平面内坐标 (a, b) → 三维偏移。 */
    private fun planar(axis: GearAxis, a: Int, b: Int): Triple<Int, Int, Int> = when (axis) {
        GearAxis.X -> Triple(0, a, b)
        GearAxis.Y -> Triple(a, 0, b)
        GearAxis.Z -> Triple(a, b, 0)
    }
}
