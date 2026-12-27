package com.linmumua.mucreate.gear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 「曲柄吸附在转动件轴心上」的传动回归测试。
 *
 * 吸附的实现口径是：曲柄与宿主**共用同一个方块坐标**（曲柄不占独立方块位），
 * 但在传动网里是两个节点（类型不同），由 [GearKinematics.ratio] 的「共位安装」
 * 规则以 +1 连成同一根轴。
 *
 * 锁定的**为什么**：
 * - 只按坐标去重会把曲柄或宿主其中一个丢掉 —— 丢了曲柄就没动力源，丢了宿主就断掉啮合；
 * - 共位边必须是 +1（同轴刚性）：-1 或半径比会让"手摇 32 转"变成宿主 16 转之类的虚构结果；
 * - 同坐标但不是曲柄的组合必须仍是 0：旧存档里的重复锚点不能凭空连边。
 *
 * @author linmumua
 */
class CrankMountTest {

    private val network = GearNetwork()

    // ------------------------------------------------------------- 共位连边

    @Test
    fun `曲柄与宿主共位 速度比为正一`() {
        assertEquals(
            1.0,
            ratio(GearType.CRANK, GearAxis.Y, GearType.SMALL, GearAxis.Y),
            "曲柄装在齿轮轴心上：同一根轴，转速与方向都不变",
        )
        assertEquals(
            1.0,
            ratio(GearType.SMALL, GearAxis.Y, GearType.CRANK, GearAxis.Y),
            "方向反过来同样是 +1（无向刚性连接）",
        )
        assertEquals(
            1.0,
            ratio(GearType.CRANK, GearAxis.X, GearType.SHAFT, GearAxis.X),
            "卧式曲柄吸附在传动杆上",
        )
    }

    @Test
    fun `共位但轴向不同 不连边`() {
        assertEquals(
            0.0,
            ratio(GearType.CRANK, GearAxis.Y, GearType.SMALL, GearAxis.X),
            "轴向不一致装不上去；即便数据里出现，也不能连边",
        )
    }

    @Test
    fun `共位但不是曲柄组合 不连边`() {
        assertEquals(
            0.0,
            ratio(GearType.SMALL, GearAxis.Y, GearType.SMALL, GearAxis.Y),
            "同坐标的两颗齿轮只可能是旧存档的重复锚点，不能凭空连边",
        )
        assertEquals(
            0.0,
            ratio(GearType.CRANK, GearAxis.Y, GearType.CRANK, GearAxis.Y),
            "两个曲柄共位不是合法的安装形态",
        )
    }

    // ------------------------------------------------------------- 整网求解

    @Test
    fun `吸附曲柄作为源 带动宿主与整条链`() {
        // 曲柄与宿主小齿轮共位 (0,0,0)，宿主再与 (1,0,0) 的小齿轮外啮合。
        // 期望：曲柄 32 正转 → 宿主 +1 同速同向 → 邻居 -1 反向。
        val crank = node(0, 0, GearType.CRANK)
        val host = node(0, 0, GearType.SMALL)
        val neighbour = node(1, 0, GearType.SMALL)

        val result = network.solveDetailed(listOf(crank, host, neighbour))

        assertEquals(3, result.speeds.size, "共位的曲柄与宿主都必须留在求解结果里")
        assertEquals(32.0, result.speeds.getValue(crank).rpm, 1e-9)
        assertFalse(result.speeds.getValue(crank).reversed, "曲柄是手摇输入，必须正转")
        assertEquals(32.0, result.speeds.getValue(host).rpm, 1e-9, "宿主跟随曲柄同速")
        assertFalse(result.speeds.getValue(host).reversed, "共位边 +1 不翻转")
        assertEquals(32.0, result.speeds.getValue(neighbour).rpm, 1e-9)
        assertTrue(result.speeds.getValue(neighbour).reversed, "宿主与邻居是外啮合，翻转一次")
        assertTrue(result.conflicts.isEmpty(), "这条链没有环，不能报冲突")
    }

    @Test
    fun `吸附在大齿轮上时 整网按曲柄输入转速转动`() {
        // 大齿轮单独放置时基准 16 RPM，但曲柄与它同轴：手摇输入 32 RPM 就是这根轴的转速，
        // 大齿轮的"自身基准"只用于它单独当源的情形，不能反过来把曲柄降速。
        val crank = node(0, 0, GearType.CRANK)
        val large = node(0, 0, GearType.LARGE)

        val result = network.solve(listOf(crank, large))

        assertEquals(32.0, result.getValue(crank).rpm, 1e-9)
        assertEquals(32.0, result.getValue(large).rpm, 1e-9)
    }

    @Test
    fun `同坐标完全重复的锚点仍按槽位去重`() {
        // 旧的同坐标重复锚点历史问题：完全相同的 (坐标,类型,轴向) 只能算一个节点，
        // 否则重复节点会被当成分量里的另一颗齿轮，转速/冲突判定都会失真。
        val a = node(0, 0, GearType.SMALL)
        val duplicate = node(0, 0, GearType.SMALL)
        val crank = node(0, 0, GearType.CRANK)

        val result = network.solve(listOf(a, duplicate, crank))

        assertEquals(2, result.size, "重复的小齿轮应合并，曲柄必须保留")
        assertTrue(result.containsKey(crank))
    }

    // ------------------------------------------------------------- 辅助

    private fun node(
        x: Int,
        z: Int,
        type: GearType,
        y: Int = 0,
        axis: GearAxis = GearAxis.Y,
    ) = GearNetwork.Node(x, y, z, type, axis)

    private fun ratio(a: GearType, aAxis: GearAxis, b: GearType, bAxis: GearAxis) =
        GearKinematics.ratio(a, aAxis, b, bAxis, Triple(0, 0, 0))
}
