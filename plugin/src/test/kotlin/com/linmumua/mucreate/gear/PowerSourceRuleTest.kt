package com.linmumua.mucreate.gear

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * "没有动力就不转"的规则，以及玩家放置 / 摇曲柄时看到的提示必须如实反映它。
 *
 * 为什么这些行为要钉死：
 * - 旧口径给无源网络兜底一个基准转速，放下一个孤零零的齿轮它也会转，玩家以为接上了；
 * - 曲柄若一直算动力源，停手后网络永远不会停，"手摇"就失去了意义；
 * - 提示里写死"32 RPM / 64 RPM / 3 秒"，与实际状态和配置脱节，玩家会被误导。
 *
 * @author linmumua
 */
class PowerSourceRuleTest {

    private val crankKey = "world|0|0|0"

    /** 曲柄 (0,0,0) 轴 X → 传动杆 (1,0,0) → 小齿轮 (2,0,0)：全是同轴 +1。 */
    private fun line(crankActive: Boolean): List<GearNetwork.Node> = listOf(
        GearNetwork.Node(0, 0, 0, GearType.CRANK, GearAxis.X, active = crankActive),
        GearNetwork.Node(1, 0, 0, GearType.SHAFT, GearAxis.X),
        GearNetwork.Node(2, 0, 0, GearType.SMALL, GearAxis.X),
    )

    @Test
    fun `只有老部件的网络没有动力源 整网 0 RPM`() {
        // 齿轮、大齿轮、传动杆、齿轮箱都不是动力源；旧口径会让字典序最小的那颗按 32 RPM 转
        val nodes = listOf(
            GearNetwork.Node(0, 0, 0, GearType.SMALL),
            GearNetwork.Node(1, 0, 0, GearType.SMALL),
            GearNetwork.Node(1, 1, 0, GearType.SHAFT, GearAxis.Y),
            GearNetwork.Node(5, 0, 0, GearType.GEARBOX),
            GearNetwork.Node(5, 1, 1, GearType.LARGE),
        )
        val speeds = GearNetwork().solve(nodes)
        assertEquals(nodes.size, speeds.size, "每个节点都要有结果（0 也是结果），不能被丢掉")
        speeds.forEach { (n, s) -> assertEquals(0.0, s.rpm, 1e-9, "${n.type} 没有动力源却在转") }
    }

    @Test
    fun `摇曲柄后窗口内同轴部件同速转 超过窗口整条停下`() {
        var now = 1_000_000L
        val window = CrankWindow({ 3_000L }) { now }

        // 没摇过：不是动力源
        assertFalse(window.isActive(crankKey))
        GearNetwork().solve(line(window.isActive(crankKey))).values.forEach { assertEquals(0.0, it.rpm, 1e-9) }

        window.crank(crankKey)
        now += 2_999
        assertTrue(window.isActive(crankKey), "3 秒内仍在供能")
        val running = GearNetwork().solve(line(window.isActive(crankKey)))
        running.values.forEach {
            assertEquals(GearType.CRANK.baseRpm, it.rpm, 1e-9, "同轴 +1：曲柄、传动杆、齿轮必须同速")
        }

        now += 2 // 共 3001 ms
        assertFalse(window.isActive(crankKey), "超过 3 秒必须停止供能，否则停手后网络永远不停")
        GearNetwork().solve(line(window.isActive(crankKey))).values.forEach {
            assertEquals(0.0, it.rpm, 1e-9, "曲柄到期后整条链都要停下")
        }
    }

    @Test
    fun `持续右键续上 窗口从最后一次摇动重新计时`() {
        var now = 0L
        val window = CrankWindow({ 3_000L }) { now }
        window.crank(crankKey)
        now = 2_500
        val end = window.crank(crankKey) // 续摇
        assertEquals(5_500L, end, "续摇刷新到期时刻（不是在旧窗口上叠加）")
        now = 5_000
        assertTrue(window.isActive(crankKey), "第一次窗口已过，但续摇后仍应供能")
        now = 5_500
        assertFalse(window.isActive(crankKey))
    }

    @Test
    fun `窗口时长取配置值`() {
        // 服主把 crank-active-seconds 改成 10，窗口必须跟着变；规则里不能残留写死的 3 秒
        var now = 0L
        var configured = 10_000L
        val window = CrankWindow({ configured }) { now }
        window.crank(crankKey)
        now = 9_999
        assertTrue(window.isActive(crankKey))
        configured = 1_000L // 运行中改配置只影响之后的摇动
        window.crank(crankKey)
        now = 11_000
        assertFalse(window.isActive(crankKey))
    }

    @Test
    fun `创造马达不受曲柄窗口影响 一直是动力源`() {
        // 马达的 active 恒为 true（gearNodes 只对曲柄和水车改写 active），不会随时间停
        val motor = GearNetwork.Node(0, 0, 0, GearType.CREATIVE_MOTOR, GearAxis.X, shaftDir = Triple(1, 0, 0))
        val shaft = GearNetwork.Node(1, 0, 0, GearType.SHAFT, GearAxis.X)
        val crankIdle = GearNetwork.Node(5, 0, 0, GearType.CRANK, GearAxis.X, active = false)
        val speeds = GearNetwork().solve(listOf(motor, shaft, crankIdle))
        assertEquals(GearType.CREATIVE_MOTOR.baseRpm, speeds.getValue(shaft).rpm, 1e-9)
        assertEquals(0.0, speeds.getValue(crankIdle).rpm, 1e-9, "旁边没被摇的曲柄照样不转")
    }

    @Test
    fun `放置提示报实际转速`() {
        val idle = DrivetrainText.placed(GearType.SMALL, rpm = 0.0)
        assertTrue("0 RPM" in idle && "无动力源" in idle, "没动力时必须如实写 0 RPM 无动力源：$idle")
        assertTrue(DrivetrainText.displayName(GearType.SMALL) in idle, "提示要说清放的是什么：$idle")

        val running = DrivetrainText.placed(GearType.SMALL, rpm = 32.0)
        assertTrue("32 RPM" in running && "当前" in running, "有动力时报当前转速：$running")
        assertFalse("基准" in running, "不能再报基准转速：$running")

        val half = DrivetrainText.placed(GearType.LARGE, rpm = 16.0)
        assertTrue("16 RPM" in half, "大齿轮带动时报的是它自己的实际转速：$half")

        // 还没求解记录：不编数字（旧实现会回落成基准 32 RPM）
        val unknown = DrivetrainText.placed(GearType.SMALL, rpm = null)
        assertFalse("RPM" in unknown, "没有求解结果时不能报一个凭空的转速：$unknown")
    }

    @Test
    fun `摇曲柄的回显报实际转速与配置秒数`() {
        val text = DrivetrainText.cranking(64.0, 5_000L)
        assertTrue("64 RPM" in text, text)
        assertTrue("5 秒" in text, "秒数要取配置值而不是写死 3：$text")
    }
}
