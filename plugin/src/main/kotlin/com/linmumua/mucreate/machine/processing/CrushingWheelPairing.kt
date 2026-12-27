package com.linmumua.mucreate.machine.processing

import com.linmumua.mucreate.gear.GearAxis
import kotlin.math.abs

/**
 * 粉碎轮配对判定（纯函数，不依赖 Bukkit）。
 *
 * ## 什么是"一组可工作的粉碎轮"
 *
 * 对标 Create 6.0.10 的 `CrushingWheelBlock.updateControllers`：粉碎发生在
 * **两个轮子之间的缝隙**里，所以一组轮必须同时满足四条，缺一条都不是"能粉碎的结构"：
 *
 * 1. **两者都是粉碎轮**（调用方保证，本对象只看几何与是否有转速）；
 * 2. **同轴平行**：两轮自转轴方向相同。轴不平行时两个轮盘是交叉的，
 *    物理上根本咬不到一起（Create 里这种摆法直接不出粉碎区）；
 * 3. **相距 1 格、中间那格是空的**：偏移向量在**垂直于自转轴**的某一个
 *    正交方向上长度为 2，其余分量为 0。中间那格就是粉碎位
 *    （[CrushingPair.crushX]/[CrushingPair.crushY]/[CrushingPair.crushZ]），
 *    物品必须能落进去，所以它必须是空气；
 * 4. **两轮都在转（有转速）**：方向不限，正转、反转、同向、反向都算。
 *    本项目不需要"必须相向转"这条限制 —— 曾经因为要求两轮转向相反，
 *    玩家把传动反转后整组轮子会停工。现在只要两轮都有转速，缝隙里就照常粉碎。
 *
 * ## 原版支持的摆法（6.0.10，见 CrushingWheelBlock / CrushingWheelControllerBlock）
 *
 * `CrushingWheelBlock` 没有覆写 `getStateForPlacement` / `rotate`，轴向完全继承
 * `RotatedPillarKineticBlock`，即 X / Y / Z 三轴都允许；配对只要求偏移轴
 * **垂直于轮轴**（`updateControllers` 的 `if (side.getAxis() == state.getValue(AXIS)) return`）。
 * 因此除了常见的"两轮水平并排、缝隙是竖直面"，还有本文件的重点：
 *
 * - **两轮竖直叠放（偏移轴 = Y），缝隙是水平面**：轮轴取 X 或 Z 即可；
 * - 轮轴 Y 的"平躺"轮子水平并排同样能形成缝隙（轮轴与偏移轴垂直即可）。
 *
 * 竖直叠放时控制器的 `FACING` 不再固定为 UP/DOWN，而是
 * `cross(轮轴, 缝隙轴正向) × sign(负端轮转速)` 得到的水平方向；产物从该方向水平吐出。
 * [CrushingPair.referenceRpm] 固定取缝隙轴**负端**那只轮，所以 `pair(a,b)` 与
 * `pair(b,a)` 推出同一个出口；[CrushingPair.gapSign] 只作诊断与测试记录。
 *
 * ## 为什么偏移必须垂直于自转轴
 *
 * 沿自转轴方向堆叠（偏移方向 == 轴方向）的两个轮子是"串在同一根轴上"，
 * 两个盘面朝同一侧、中间夹的是轴而不是缝隙，不存在把物品挤碎的对向面。
 *
 * @author linmumua
 */
object CrushingWheelPairing {

    /** 轮心间距：两轮之间恰好留一格空隙。 */
    const val PAIR_DISTANCE = 2

    /**
     * 一组已确认可工作的粉碎轮。
     *
     * @param crushX 粉碎位（两轮正中那格）的坐标
     */
    data class CrushingPair(
        val crushX: Int,
        val crushY: Int,
        val crushZ: Int,
        /** 缝隙的延伸方向所沿的轴（= 偏移方向的轴），诊断与测试用。 */
        val gapAxis: GearAxis,
        /**
         * b 相对 a 在 [gapAxis] 上的符号：+1 = b 在正方向，-1 = 负方向。
         *
         * 仅供诊断与测试记录：出口方向使用 [referenceRpm]（缝隙轴负端那只轮），
         * 该符号不参与 `outputDirection` 的计算；`pair(a,b)` 与 `pair(b,a)`
         * 因此不会因参数顺序翻转出口。
         */
        val gapSign: Int = 1,
        /**
         * 出口方向使用的参考转速：沿 [gapAxis] **负端**那只轮的 signedRpm。
         *
         * 同一组物理轮子无论调用 `pair(a,b)` 还是 `pair(b,a)`，负端轮都是同一只，
         * 所以输出方向稳定；这比"取第一只轮"更接近原版（原版要求两轮转向相反，
         * 两个轮子算出的 FACING 本来就一致）。
         */
        val referenceRpm: Double = 0.0,
    )

    /** 一个已登记的粉碎轮：坐标 + 自转轴 + 转向（有符号转速）。 */
    data class Wheel(
        val x: Int,
        val y: Int,
        val z: Int,
        val axis: GearAxis,
        /** 有符号转速：正负表示转向，绝对值表示快慢。 */
        val signedRpm: Double,
    )

    /**
     * 判定两个粉碎轮是否构成可工作的一组。
     *
     * @param middleIsEmpty 中间那格是否为空气（由调用方在区域线程上读世界后给出；
     *                      纯逻辑层不碰 Bukkit，所以这件事必须作为入参传进来）
     * @return 构成一组时返回粉碎位；否则 null
     */
    fun pair(a: Wheel, b: Wheel, middleIsEmpty: Boolean): CrushingPair? {
        // 条件 2：同轴平行
        if (a.axis != b.axis) return null

        val dx = b.x - a.x
        val dy = b.y - a.y
        val dz = b.z - a.z

        // 条件 3a：偏移只能落在单一正交方向上，且长度恰好为 PAIR_DISTANCE
        val nonZero = listOf(dx, dy, dz).count { it != 0 }
        if (nonZero != 1) return null
        val offsetAxis = when {
            dx != 0 -> GearAxis.X
            dy != 0 -> GearAxis.Y
            else -> GearAxis.Z
        }
        if (abs(dx + dy + dz) != PAIR_DISTANCE) return null

        // 条件 3b：偏移方向必须垂直于自转轴（理由见类注释）
        if (offsetAxis == a.axis) return null

        // 条件 3c：中间那格必须能让物品落进去
        if (!middleIsEmpty) return null

        // 条件 4：两轮都要真的在转（有转速即工作）。方向不参与判定：
        // 曾经要求两轮转向相反，导致传动反转后整组轮子停工；该限制已移除，
        // 无论正转还是反转、同向还是反向，只要两轮都有转速就能形成粉碎区。
        if (!ProcessingSpeed.isWorking(a.signedRpm) || !ProcessingSpeed.isWorking(b.signedRpm)) return null

        // 缝隙方向符号：b 相对 a 在 offsetAxis 上的正负。原版控制器朝向依赖它。
        val gapSign = when (offsetAxis) {
            GearAxis.X -> if (dx > 0) 1 else -1
            GearAxis.Y -> if (dy > 0) 1 else -1
            GearAxis.Z -> if (dz > 0) 1 else -1
        }
        // 固定取缝隙轴负端那只轮作为参考：pair(a,b) 与 pair(b,a) 得到同一个值。
        val referenceRpm = if (gapSign > 0) a.signedRpm else b.signedRpm
        return CrushingPair(
            crushX = a.x + dx / 2,
            crushY = a.y + dy / 2,
            crushZ = a.z + dz / 2,
            gapAxis = offsetAxis,
            gapSign = gapSign,
            referenceRpm = referenceRpm,
        )
    }

    /**
     * 在一堆粉碎轮里找出全部可工作的组。
     *
     * 每组只返回一次（两个方向的同一对不重复），所以外层循环用下三角遍历。
     *
     * @param emptyCheck 给定坐标是否为空气
     */
    fun pairsIn(
        wheels: List<Wheel>,
        emptyCheck: (x: Int, y: Int, z: Int) -> Boolean,
    ): List<CrushingPair> {
        val out = ArrayList<CrushingPair>()
        for (i in wheels.indices) {
            for (j in i + 1 until wheels.size) {
                val a = wheels[i]
                val b = wheels[j]
                // 先用几何筛一遍再去问世界：emptyCheck 会读方块，是这里最贵的一步
                val mx = a.x + (b.x - a.x) / 2
                val my = a.y + (b.y - a.y) / 2
                val mz = a.z + (b.z - a.z) / 2
                val geometryOk = a.axis == b.axis &&
                    listOf(b.x - a.x, b.y - a.y, b.z - a.z).count { it != 0 } == 1 &&
                    abs((b.x - a.x) + (b.y - a.y) + (b.z - a.z)) == PAIR_DISTANCE
                if (!geometryOk) continue
                pair(a, b, emptyCheck(mx, my, mz))?.let { out += it }
            }
        }
        return out
    }
}
