package com.linmumua.mucreate.machine.processing

import com.linmumua.mucreate.gear.GearAxis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 粉碎轮配对判定的单测。
 *
 * 业务原因：粉碎轮是唯一需要**两个方块协作**才有功能的机器。
 * 判定一旦放宽，随便摆两个轮子就能粉碎（玩家不需要理解结构、也不需要反转装置）；
 * 判定一旦收紧过头，正确搭好的结构不工作，而玩家没有任何报错可查。
 * 所以四条成立条件（同轴平行、相距 1 格、中间空、两轮都在转）都必须各自被钉住。
 *
 * 原版 6.0.10 的 `CrushingWheelBlock.updateControllers` 只排除 `side.axis == 轮轴`
 * 的方向，因此**竖直叠放（偏移 Y，缝隙为水平面）是原版支持的摆法**：只要轮轴是 X/Z，
 * 两轮上下相距 2 格、中间空，就能形成粉碎区。这里的用例把该摆法的粉碎位、缝隙轴、
 * 参考转速都钉住，防止以后有人把 Y 偏移误判为"沿轴堆叠"而删掉。
 *
 * 注意：转向**不是**成立条件。曾经要求"两轮必须相向转"，导致传动反转后整组轮子停工；
 * 该限制已移除 —— 无论正转还是反转、同向还是反向，只要两轮都有转速就能粉碎。
 *
 * @author linmumua
 */
class CrushingWheelPairingTest {

    private fun wheel(x: Int, y: Int, z: Int, axis: GearAxis, rpm: Double) =
        CrushingWheelPairing.Wheel(x, y, z, axis, rpm)

    // ============================================== 正例
    @Test
    fun `同轴平行、相距两格、中间空、转向相反、构成一组`() {
        // 业务原因：这是 Create 里最标准的粉碎轮结构（水平并排、对向内转），
        // 必须工作，否则整台机器等于没做。
        val a = wheel(0, 64, 0, GearAxis.Z, 32.0)
        val b = wheel(2, 64, 0, GearAxis.Z, -32.0)
        val pair = CrushingWheelPairing.pair(a, b, middleIsEmpty = true)
        assertNotNull(pair)
        // 粉碎位必须是正中那格——物品要落进去，位置算错就永远吃不到东西
        assertEquals(1, pair.crushX)
        assertEquals(64, pair.crushY)
        assertEquals(0, pair.crushZ)
        assertEquals(GearAxis.X, pair.gapAxis)
    }

    @Test
    fun `上下叠放（轮轴 X）也能构成一组、缝隙是水平面`() {
        // 业务原因：原版 `CrushingWheelBlock.updateControllers` 只要求 side 轴 != 轮轴，
        // 所以 UP/DOWN 是合法配对方向。两轮上下叠放时缝隙是水平面，物品从侧面进入、
        // 产物水平吐出——不是"物品从上方落入"的竖直缝隙。
        val a = wheel(0, 64, 0, GearAxis.X, 32.0)
        val b = wheel(0, 66, 0, GearAxis.X, -32.0)
        val pair = CrushingWheelPairing.pair(a, b, middleIsEmpty = true)
        assertNotNull(pair)
        assertEquals(0, pair.crushX)
        assertEquals(65, pair.crushY)
        assertEquals(0, pair.crushZ)
        assertEquals(GearAxis.Y, pair.gapAxis)
        assertEquals(1, pair.gapSign)
        assertEquals(32.0, pair.referenceRpm)
    }

    @Test
    fun `上下叠放（轮轴 Z）也能构成一组并记录缝隙方向`() {
        // 业务原因：轮轴 Z 与轮轴 X 的 cross 结果不同（Z×Y=-X，X×Y=+Z），
        // 出口方向必须靠 gapSign + 轮轴一起算，不能只靠 gapAxis=Y 猜。
        val a = wheel(0, 64, 0, GearAxis.Z, 32.0)
        val b = wheel(0, 66, 0, GearAxis.Z, -32.0)
        val pair = CrushingWheelPairing.pair(a, b, middleIsEmpty = true)
        assertNotNull(pair)
        assertEquals(0, pair.crushX)
        assertEquals(65, pair.crushY)
        assertEquals(0, pair.crushZ)
        assertEquals(GearAxis.Y, pair.gapAxis)
    }

    @Test
    fun `上下叠放时参数顺序不影响粉碎位与参考转速`() {
        // 业务原因：驱动遍历锚点顺序任意。竖直缝隙的出口方向靠负端轮作参考，
        // 若 pair(b,a) 取到另一只轮的转速，同一组机器会随遍历顺序左右吐。
        val a = wheel(0, 64, 0, GearAxis.X, 32.0)
        val b = wheel(0, 66, 0, GearAxis.X, -32.0)
        val ab = CrushingWheelPairing.pair(a, b, middleIsEmpty = true)
        val ba = CrushingWheelPairing.pair(b, a, middleIsEmpty = true)
        assertNotNull(ab)
        assertNotNull(ba)
        assertEquals(ab.crushX, ba.crushX)
        assertEquals(ab.crushY, ba.crushY)
        assertEquals(ab.crushZ, ba.crushZ)
        assertEquals(ab.gapAxis, ba.gapAxis)
        // 方向符号相反是正常的（同一结构从两头看），参考轮必须是同一只
        assertEquals(-ab.gapSign, ba.gapSign)
        assertEquals(ab.referenceRpm, ba.referenceRpm)
        assertEquals(
            CrushingWheelRules.outputDirection(ab.gapAxis, GearAxis.X, ab.referenceRpm),
            CrushingWheelRules.outputDirection(ba.gapAxis, GearAxis.X, ba.referenceRpm),
        )
    }

    @Test
    fun `参数顺序不影响判定结果`() {
        // 业务原因：驱动遍历锚点的顺序是任意的。若 pair(a,b) 与 pair(b,a) 结论不同，
        // 同一套结构会"有时能用有时不能用"，是最难复现的那类 bug。
        val a = wheel(0, 64, 0, GearAxis.Z, 32.0)
        val b = wheel(2, 64, 0, GearAxis.Z, -32.0)
        val ab = CrushingWheelPairing.pair(a, b, middleIsEmpty = true)
        val ba = CrushingWheelPairing.pair(b, a, middleIsEmpty = true)
        assertNotNull(ab)
        assertNotNull(ba)
        assertEquals(ab.crushX, ba.crushX)
        assertEquals(ab.crushY, ba.crushY)
        assertEquals(ab.crushZ, ba.crushZ)
        assertEquals(ab.gapSign, -ba.gapSign)
        assertEquals(ab.referenceRpm, ba.referenceRpm)
    }

    // ============================================== 条件 2：同轴平行
    @Test
    fun `轴不平行不构成一组`() {
        // 业务原因：轴交叉时两个轮盘是十字摆放，物理上没有对向的挤压面。
        // 放宽这条会让玩家乱摆也能粉碎，结构知识失去意义。
        val a = wheel(0, 64, 0, GearAxis.Z, 32.0)
        val b = wheel(2, 64, 0, GearAxis.X, -32.0)
        assertNull(CrushingWheelPairing.pair(a, b, middleIsEmpty = true))
    }

    // ============================================== 条件 3：几何
    @Test
    fun `紧贴相邻不构成一组`() {
        // 业务原因：中间没有缝隙，物品无处可落。
        val a = wheel(0, 64, 0, GearAxis.Z, 32.0)
        val b = wheel(1, 64, 0, GearAxis.Z, -32.0)
        assertNull(CrushingWheelPairing.pair(a, b, middleIsEmpty = true))
    }

    @Test
    fun `相距三格不构成一组`() {
        // 业务原因：缝隙过宽时两轮根本碰不到中间的物品。
        // 不校验距离会让隔着老远的两个轮子凭空粉碎中间的东西。
        val a = wheel(0, 64, 0, GearAxis.Z, 32.0)
        val b = wheel(3, 64, 0, GearAxis.Z, -32.0)
        assertNull(CrushingWheelPairing.pair(a, b, middleIsEmpty = true))
    }

    @Test
    fun `斜向错位不构成一组`() {
        // 业务原因：斜向摆放时两个轮面不正对，没有"正中那一格"可言。
        val a = wheel(0, 64, 0, GearAxis.Z, 32.0)
        val b = wheel(2, 66, 0, GearAxis.Z, -32.0)
        assertNull(CrushingWheelPairing.pair(a, b, middleIsEmpty = true))
    }

    @Test
    fun `沿自转轴方向堆叠不构成一组`() {
        // 业务原因：沿轴堆叠是"串在同一根轴上"，两个盘面朝同一侧，
        // 中间夹的是轴而不是缝隙。这是最容易被误判成合法的摆法，
        // 因为它在几何上同样满足"相距两格、中间空"。
        val a = wheel(0, 64, 0, GearAxis.X, 32.0)
        val b = wheel(2, 64, 0, GearAxis.X, -32.0)
        assertNull(CrushingWheelPairing.pair(a, b, middleIsEmpty = true))
    }

    @Test
    fun `中间被方块堵住不构成一组`() {
        // 业务原因：缝隙被填实时物品落不进去。若忽略这条，
        // 玩家会看到"轮子在转、物品在旁边堆着却不处理"，无从判断是结构问题。
        val a = wheel(0, 64, 0, GearAxis.Z, 32.0)
        val b = wheel(2, 64, 0, GearAxis.Z, -32.0)
        assertNull(CrushingWheelPairing.pair(a, b, middleIsEmpty = false))
    }

    // ============================================== 条件 4：两轮都在转（方向不限）
    @Test
    fun `两轮同向正转仍构成一组`() {
        // 业务原因：转向不再是限制。只要两轮都有转速就能粉碎，
        // 否则玩家把传动方向调成同向就无法工作（旧逻辑的 bug）。
        val a = wheel(0, 64, 0, GearAxis.Z, 32.0)
        val b = wheel(2, 64, 0, GearAxis.Z, 32.0)
        assertNotNull(CrushingWheelPairing.pair(a, b, middleIsEmpty = true))
    }

    @Test
    fun `两轮同时反转（同号）仍构成一组`() {
        // 业务原因：用户反馈"粉碎轮反转时会停工"。两轮同为反转（都 < 0）也必须工作。
        // 若把"转向相反"的限制加回来，这条会立刻变红。
        val a = wheel(0, 64, 0, GearAxis.Z, -32.0)
        val b = wheel(2, 64, 0, GearAxis.Z, -32.0)
        assertNotNull(CrushingWheelPairing.pair(a, b, middleIsEmpty = true))
    }

    @Test
    fun `正转加反转（一正一负）仍构成一组`() {
        // 业务原因：原本就支持的相向转当然要保留。
        val a = wheel(0, 64, 0, GearAxis.Z, 32.0)
        val b = wheel(2, 64, 0, GearAxis.Z, -32.0)
        assertNotNull(CrushingWheelPairing.pair(a, b, middleIsEmpty = true))
    }

    @Test
    fun `其中一轮停转不构成一组`() {
        // 业务原因：方向不限，但两轮都必须真的在转。一侧没有转速时不存在挤压，
        // 这同时覆盖了传动网过载停转的情况——过载后机器必须真的停下，否则应力系统失去约束力。
        val a = wheel(0, 64, 0, GearAxis.Z, 32.0)
        val b = wheel(2, 64, 0, GearAxis.Z, 0.0)
        assertNull(CrushingWheelPairing.pair(a, b, middleIsEmpty = true))
    }

    @Test
    fun `两轮都反向但快慢不同仍构成一组`() {
        // 业务原因：Create 不要求两轮同速，也不要求方向，只要都在转即可。
        // 多加一条"必须同速"或"必须相向转"会让玩家正确的结构莫名不工作。
        val a = wheel(0, 64, 0, GearAxis.Z, -64.0)
        val b = wheel(2, 64, 0, GearAxis.Z, -8.0)
        assertNotNull(CrushingWheelPairing.pair(a, b, middleIsEmpty = true))
    }

    // ============================================== 批量查找
    @Test
    fun `一对轮子只被返回一次`() {
        // 业务原因：同一组被返回两次会让粉碎位每周期结算两遍，
        // 产物直接翻倍——这是物品增殖。
        val wheels = listOf(
            wheel(0, 64, 0, GearAxis.Z, 32.0),
            wheel(2, 64, 0, GearAxis.Z, -32.0),
        )
        val pairs = CrushingWheelPairing.pairsIn(wheels) { _, _, _ -> true }
        assertEquals(1, pairs.size)
    }

    @Test
    fun `多组轮子各自独立成组`() {
        // 业务原因：一座工厂里会有多套粉碎轮，必须全部各自工作。
        val wheels = listOf(
            wheel(0, 64, 0, GearAxis.Z, 32.0),
            wheel(2, 64, 0, GearAxis.Z, -32.0),
            wheel(0, 70, 0, GearAxis.X, 32.0),
            wheel(0, 72, 0, GearAxis.X, -32.0),
        )
        val pairs = CrushingWheelPairing.pairsIn(wheels) { _, _, _ -> true }
        assertEquals(2, pairs.size)
    }

    @Test
    fun `无法配对的轮子不产生任何组`() {
        // 业务原因：几何不成立的轮子（轴不同 / 距离过远）不能凭空配对。
        // 注意方向已不参与判定，所以这里用"轴不同"和"太远"来构造无法配对的情形，
        // 而不是用"同向转"——同向转现在也能配对了。
        val wheels = listOf(
            wheel(0, 64, 0, GearAxis.Z, 32.0),
            wheel(2, 64, 0, GearAxis.X, 32.0),
            wheel(9, 64, 9, GearAxis.Z, -32.0),
        )
        assertEquals(0, CrushingWheelPairing.pairsIn(wheels) { _, _, _ -> true }.size)
    }

    @Test
    fun `空列表与单个轮子不报错`() {
        // 业务原因：驱动每周期都会调用它，世界里只有一个粉碎轮是常态
        // （玩家刚放下第一个）。这里抛异常会打断整个加工周期。
        assertEquals(0, CrushingWheelPairing.pairsIn(emptyList()) { _, _, _ -> true }.size)
        val one = listOf(wheel(0, 64, 0, GearAxis.Z, 32.0))
        assertEquals(0, CrushingWheelPairing.pairsIn(one) { _, _, _ -> true }.size)
    }
}
