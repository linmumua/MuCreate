package com.linmumua.mucreate.placement

import com.linmumua.mucreate.gear.GearAxis
import kotlin.math.floor

/**
 * 瞄准点在齿轮圆面内的**象限（角）**解算 —— 纯函数，不依赖 Bukkit、不读世界。
 *
 * 单一职责：给定「被瞄准的齿轮格 + 精确命中点 + 齿轮自转轴」，回答三件事：
 * 1. 命中点落在盘面的哪个**角**（[Corner]）；
 * 2. 这个角对应的**斜向啮合偏移**（[Hint.offset]，等于
 *    [com.linmumua.mucreate.gear.GearKinematics.largeSmallMeshOffsets] 里的一个元素）；
 * 3. 命中点是否在**中轴柱之外**（[Hint.needed]）—— 在中轴柱里时放置助手会让位，
 *    不应给出「斜向隔空放置啮合齿轮」的指向提示。
 *
 * 渲染（指向箭头 / 高亮）由调用方负责，本对象只产出数值。
 *
 * ## 坐标系约定
 * - 世界坐标与 Bukkit 一致：**+X 东、+Y 上、+Z 南**（所以 −X 西、−Z 北）。
 * - 一格 `(x, y, z)` 占据 `[x, x+1] × [y, y+1] × [z, z+1]`，格心是 `(x+0.5, y+0.5, z+0.5)`；
 *   [hint] 的 `cell` 参数就是这种"方块最小角坐标"，`hit` 是射线命中点（可由
 *   [AimTrace.Aim.hitX] / `hitY` / `hitZ` 直接传入）。
 * - 所有判定都用「命中点 − 格心」的两轴偏移 `du / dv`，见下。
 *
 * ## 轴向如何决定平面
 * 齿轮的圆面**垂直于自转轴**，因此平面内只有两根轴。这两根轴的顺序固定为
 * （u = 第一根, v = 第二根），且与 [com.linmumua.mucreate.gear.GearKinematics.largeSmallMeshOffsets]
 * 里偏移三元组的分量顺序**逐位对应**：
 *
 * | 自转轴 | u（第一根平面轴） | v（第二根平面轴） | 斜位偏移的形状 |
 * |---|---|---|---|
 * | [GearAxis.X] | Y | Z | `(0, ±1, ±1)` |
 * | [GearAxis.Y] | X | Z | `(±1, 0, ±1)` |
 * | [GearAxis.Z] | X | Y | `(±1, ±1, 0)` |
 *
 * 统一规则：跳过自转轴本身，剩下的两根轴按 `X → Y → Z` 的先后顺序排成 `(u, v)`。见 [planeAxes]。
 *
 * ## 象限命名与实际世界方向
 * [Corner] 的 `EAST/WEST` 表示 **u 轴**的符号，`NORTH/SOUTH` 表示 **v 轴**的符号。
 * 只有 `axis = Y` 时这套名字才同时是地理方位（u = X → 东/西，v = Z → 南/北）；
 * 另外两个轴的平面里含 Y，没有东西南北可讲，方向和地理的对应关系逐轴写在
 * [Corner] 的表里 —— 取世界方向请直接用 [offset]。
 *
 * ## 边界规则（确定性）
 * 命中点相对格心的两个偏移 `du / dv` 都落在 `[−0.5, 0.5]`（命中点永远在格内）。
 * 符号规则是：
 * - `du > 0 → +1`，`du < 0 → −1`；`dv` 同理；
 * - `du == 0`（正好落在 v 轴中线）且 `dv != 0` → u 分量取 **−1**；
 * - `dv == 0`（正好落在 u 轴中线）且 `du != 0` → v 分量取 **−1**；
 * - `du == dv == 0`（正好是格心）→ 逐轴固定的兜底象限 [deadCenterCorner]，**与 PlacementHelper
 *   的兜底顺序完全一致**。
 *
 * 这几条不是"随便选一个"，而是 [PlacementHelper.diagonalCogTarget] 在并列时的实际取值，
 * [AimQuadrantTest] 里有一致性测试钉住（见下）。
 *
 * ## 为什么符号规则等价于 Create 的 `orderedByDistanceExceptAxis`
 * `diagonalCogTarget` 的分两步选择是：
 * 1. `closest = orderedDirections(...).first()`：先按点积 `(hit − 格心) · n` **降序**取第一个
 *    垂直于轴的方向（[PlacementHelper] 类注释里证明了「到面中心距离升序 ≡ 点积降序」）：
 *    候选只有 ±u、±v 四个，所以 `closest` 就是**两轴里绝对值更大的那根、符号取 du/dv 的符号**；
 * 2. 再在「`closest` 那一侧」的两个斜位里按同一个点积降序挑第二个分量：此时两个候选只在
 *    另一个平面轴上有差别，点积差正好是 `2·dv`（或 `2·du`），所以挑的就是 `sign(dv)`
 *    （`dv` 为 0 时并列，交给 `thenBy { first*100 + second*10 + third }` 字典序兜底）。
 *
 * 两步合起来的最终斜位就是 `(sign(du) 沿 u, sign(dv) 沿 v)` —— 也就是"命中点在哪个角"，
 * 所以本对象只用两个符号就能算出与放置助手**完全相同**的那一格，不需要重复一遍排序。
 *
 * ## 与 [PlacementHelper] 的关系
 * [PlacementHelper] 里这套逻辑是 private 且丢弃了方向信息（`PlacementTarget` 没有方向字段），
 * 本对象是它的**只读副本**，供"指向提示"这类需要方向的调用方使用。两者的一致性由
 * `AimQuadrantTest` 里对 `PlacementHelper.resolve` 的穷举/随机比对钉住：任何一侧被改动都会让测试变红。
 *
 * @author linmumua
 */
object AimQuadrant {

    /**
     * 齿轮盘面（垂直于自转轴的平面）内的四个角。
     *
     * 命名规则：`EAST/WEST` = **u 轴**符号（第一根平面轴），`NORTH/SOUTH` = **v 轴**符号
     * （第二根平面轴，见 [planeAxes]）。逐轴的实际世界方向：
     *
     * | 常量 | (u, v) | [GearAxis.X]（u=Y, v=Z） | [GearAxis.Y]（u=X, v=Z） | [GearAxis.Z]（u=X, v=Y） |
     * |---|---|---|---|---|
     * | [NORTH_WEST] | (−, −) | 下-北 `(0, −1, −1)` | 西-北 `(−1, 0, −1)` | 西-下 `(−1, −1, 0)` |
     * | [NORTH_EAST] | (+, −) | 上-北 `(0, +1, −1)` | 东-北 `(+1, 0, −1)` | 东-下 `(+1, −1, 0)` |
     * | [SOUTH_WEST] | (−, +) | 下-南 `(0, −1, +1)` | 西-南 `(−1, 0, +1)` | 西-上 `(−1, +1, 0)` |
     * | [SOUTH_EAST] | (+, +) | 上-南 `(0, +1, +1)` | 东-南 `(+1, 0, +1)` | 东-上 `(+1, +1, 0)` |
     *
     * @param uSign u 轴上的符号（+1 / −1）
     * @param vSign v 轴上的符号（+1 / −1）
     */
    enum class Corner(val uSign: Int, val vSign: Int) {
        /** u 负、v 负（axis = Y 时是**西北角**）。 */
        NORTH_WEST(-1, -1),

        /** u 正、v 负（axis = Y 时是**东北角**）。 */
        NORTH_EAST(1, -1),

        /** u 负、v 正（axis = Y 时是**西南角**）。 */
        SOUTH_WEST(-1, 1),

        /** u 正、v 正（axis = Y 时是**东南角**）。 */
        SOUTH_EAST(1, 1),
    }

    /**
     * 一次瞄准的象限解算结果。
     *
     * @param corner 命中点所在的角
     * @param offset 该角对应的斜向偏移（相对被瞄准格的方块偏移，等于
     *               [com.linmumua.mucreate.gear.GearKinematics.largeSmallMeshOffsets] 里的一个元素）
     * @param needed 是否需要显示"可以斜向隔空放置啮合齿轮"的指向提示：
     *               命中点在**中轴柱之外**时为 true（此时 [PlacementHelper.diagonalCogTarget] 才会接管）。
     *               它**不**回答"那个斜位是否真的能放"——落点合法性仍要走
     *               [PlacementHelper.resolve]（被占格 / 穿插校验）。
     */
    data class Hint(
        val corner: Corner,
        val offset: Triple<Int, Int, Int>,
        val needed: Boolean,
    )

    /**
     * 垂直于 [axis] 的平面里的两根轴，顺序固定为 `(u, v)`。
     *
     * 规则：跳过 [axis]，剩下的两根轴按 `X → Y → Z` 排，与
     * [com.linmumua.mucreate.gear.GearKinematics.largeSmallMeshOffsets] 的三元组分量顺序一致。
     */
    fun planeAxes(axis: GearAxis): Pair<GearAxis, GearAxis> = when (axis) {
        GearAxis.X -> GearAxis.Y to GearAxis.Z
        GearAxis.Y -> GearAxis.X to GearAxis.Z
        GearAxis.Z -> GearAxis.X to GearAxis.Y
    }

    /**
     * 某个角对应的斜向偏移（相对被瞄准格）。
     *
     * 结果一定是 [com.linmumua.mucreate.gear.GearKinematics.largeSmallMeshOffsets]`(axis)` 的元素，
     * 4 个角 → 4 个偏移，一一对应。
     *
     * @param axis 被瞄准齿轮的自转轴
     * @param corner 盘面内的角
     */
    fun offset(axis: GearAxis, corner: Corner): Triple<Int, Int, Int> = when (axis) {
        // u = Y, v = Z
        GearAxis.X -> Triple(0, corner.uSign, corner.vSign)
        // u = X, v = Z
        GearAxis.Y -> Triple(corner.uSign, 0, corner.vSign)
        // u = X, v = Y
        GearAxis.Z -> Triple(corner.uSign, corner.vSign, 0)
    }

    /**
     * 命中点是否落在**中轴柱**里（6 像素 = 0.375 格宽，两根平面轴上的格内小数都必须落在
     * `[0.3125, 0.6875]`，带 0.001 容差）。
     *
     * 口径与 [PlacementHelper] 的 `hitOnShaft`（Create 的 `AllShapes.SIX_VOXEL_POLE`）逐位一致，
     * 包括"命中点正好落在格边界时按小数部分取模回绕"这一细节 —— 保持两边同时让位/接管，
     * 否则提示会指向一个放置助手并不会选中的格子。
     *
     * @param cell 被瞄准格（方块最小角坐标）
     * @param hit 命中点世界坐标
     */
    fun onShaft(
        axis: GearAxis,
        cell: Triple<Int, Int, Int>,
        hit: Triple<Double, Double, Double>,
    ): Boolean {
        val (u, v) = planeAxes(axis)
        val a = fraction(hitComponent(u, hit) - cellComponent(u, cell))
        val b = fraction(hitComponent(v, hit) - cellComponent(v, cell))
        return a >= SHAFT_MIN - EPSILON && a <= SHAFT_MAX + EPSILON &&
            b >= SHAFT_MIN - EPSILON && b <= SHAFT_MAX + EPSILON
    }

    /**
     * 解算命中点所在的角、对应的斜向偏移、以及是否需要提示。
     *
     * @param axis 被瞄准齿轮的自转轴（决定盘面 = 垂直于它的平面）
     * @param cell 被瞄准的齿轮格（方块最小角坐标，与 `Block.getX/Y/Z` 同口径）
     * @param hit 命中点世界坐标（[AimTrace.Aim.hitX] / `hitY` / `hitZ`；**不要**传格心，
     *            那样会退化成兜底象限）
     */
    fun hint(
        axis: GearAxis,
        cell: Triple<Int, Int, Int>,
        hit: Triple<Double, Double, Double>,
    ): Hint {
        val (u, v) = planeAxes(axis)
        val du = hitComponent(u, hit) - (cellComponent(u, cell) + 0.5)
        val dv = hitComponent(v, hit) - (cellComponent(v, cell) + 0.5)
        val corner = if (du == 0.0 && dv == 0.0) {
            deadCenterCorner(axis)
        } else {
            cornerOf(
                uSign = if (du > 0.0) 1 else if (du < 0.0) -1 else TIE_SIGN,
                vSign = if (dv > 0.0) 1 else if (dv < 0.0) -1 else TIE_SIGN,
            )
        }
        return Hint(corner, offset(axis, corner), needed = !onShaft(axis, cell, hit))
    }

    // ---------------------------------------------------------------- 内部工具

    /**
     * 正中点（两个平面偏移都恰好为 0）的兜底象限，逐轴不同。
     *
     * 推导：`diagonalCogTarget` 在全部点积并列时取 `DIRECTIONS`（东、西、南、北、上、下）里
     * 第一个垂直于轴的方向作为 `closest`，再按 `first*100 + second*10 + third` 升序挑第二个分量：
     * - axis = X → `closest` = 南（v 轴正方向）→ 选定 `(0, −1, +1)` = [Corner.SOUTH_WEST]；
     * - axis = Y → `closest` = 东（u 轴正方向）→ 选定 `(+1, 0, −1)` = [Corner.NORTH_EAST]；
     * - axis = Z → `closest` = 东（u 轴正方向）→ 选定 `(+1, −1, 0)` = [Corner.NORTH_EAST]。
     *
     * 格心必在中轴柱里，所以这条兜底与提示是否显示无关，只为"任何输入都有确定结果"。
     */
    private fun deadCenterCorner(axis: GearAxis): Corner = when (axis) {
        GearAxis.X -> Corner.SOUTH_WEST
        GearAxis.Y -> Corner.NORTH_EAST
        GearAxis.Z -> Corner.NORTH_EAST
    }

    /** 按符号取角。符号只可能是 ±1，四个组合与 [Corner] 一一对应。 */
    private fun cornerOf(uSign: Int, vSign: Int): Corner =
        Corner.entries.first { it.uSign == uSign && it.vSign == vSign }

    /** [cell] 在 [axis] 上的分量。 */
    private fun cellComponent(axis: GearAxis, cell: Triple<Int, Int, Int>): Int = when (axis) {
        GearAxis.X -> cell.first
        GearAxis.Y -> cell.second
        GearAxis.Z -> cell.third
    }

    /** [hit] 在 [axis] 上的分量。 */
    private fun hitComponent(axis: GearAxis, hit: Triple<Double, Double, Double>): Double = when (axis) {
        GearAxis.X -> hit.first
        GearAxis.Y -> hit.second
        GearAxis.Z -> hit.third
    }

    /** 格内小数部分，夹到 `[0, 1)`：命中点正好落在格边界时不会得到 1.0（同 PlacementHelper）。 */
    private fun fraction(v: Double): Double {
        val f = v - floor(v)
        return if (f >= 1.0) 0.0 else f
    }

    /** 中轴柱（6 像素 = 0.375 格）在格内的范围，同 `PlacementHelper.hitOnShaft`。 */
    private const val SHAFT_MIN = 0.3125
    private const val SHAFT_MAX = 0.6875

    /** 命中点比较容差（Create 用的是 0.001 的 inflate）。 */
    private const val EPSILON = 0.001

    /**
     * 某个平面偏移恰好为 0（命中点落在该轴中线上）时该分量的取值。
     *
     * 这是 `diagonalCogTarget` 在点积并列时的实际结果：并列说明另一个偏移绝对值更大，
     * 于是 `closest` 落在**另一根轴**上，本轴的分量只能由 `thenBy` 的升序字典序决定，
     * 而 `first*100 + second*10 + third` 在该轴上恰好让 `−1` 排在前。
     */
    private const val TIE_SIGN = -1
}
