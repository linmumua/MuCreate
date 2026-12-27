package com.linmumua.mucreate.machine.processing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 加工时长公式的单测。
 *
 * 业务原因：这条公式决定「机器转得快到底有没有用」。如果它写错，
 * 玩家搭一整套高转速传动也不会更快，整个动力系统的意义就没了；
 * 反过来若忘了夹下限，高转速会在一个调度周期里连出多份产物，
 * 表现为物品凭空增殖。所以公式的比例关系与两端夹紧都必须被钉住。
 *
 * @author linmumua
 */
class ProcessingSpeedTest {

    // ============================================== 停转判定
    @Test
    fun `转速为空表示没求解过、不工作`() {
        // 业务原因：新放下的机器还没进过传动网求解，此时必须按"不转"处理，
        // 否则会拿着 null 当 0 以外的值去算时长，机器凭空开始加工。
        assertFalse(ProcessingSpeed.isWorking(null))
        assertNull(ProcessingSpeed.durationTicks(100, null))
    }

    @Test
    fun `转速为零不工作`() {
        // 业务原因：传动网过载停转与无动力源都给出 0 RPM，机器必须跟着停。
        assertFalse(ProcessingSpeed.isWorking(0.0))
        assertNull(ProcessingSpeed.durationTicks(100, 0.0))
    }

    @Test
    fun `浮点残渣级别的转速不工作`() {
        // 业务原因：求解链路会留下 1e-15 级的残渣。若不设阈值，
        // 这种"数学上非零、物理上静止"的值会让停转的机器以几十万 tick 的
        // 速度慢慢出货，玩家完全无法理解。
        assertFalse(ProcessingSpeed.isWorking(1e-15))
        assertFalse(ProcessingSpeed.isWorking(-1e-15))
    }

    @Test
    fun `恰好等于阈值的转速仍算停转、略高于阈值才开始工作`() {
        // 业务原因：需求口径是 |rpm| ≤ 0.001 一律不工作。边界必须是"严格大于"，
        // 否则恰好 0.001 RPM（浮点残渣被放大后的常见值）会让机器诡异地慢速出货。
        assertFalse(ProcessingSpeed.isWorking(ProcessingSpeed.MIN_WORKING_RPM))
        assertFalse(ProcessingSpeed.isWorking(-ProcessingSpeed.MIN_WORKING_RPM))
        assertTrue(ProcessingSpeed.isWorking(ProcessingSpeed.MIN_WORKING_RPM * 2))
    }

    @Test
    fun `转向不影响是否工作`() {
        // 业务原因：反转只是方向相反，机器照样该干活。
        // 粉碎轮甚至要求两轮转向相反，绝不能把负转速当成停转。
        assertTrue(ProcessingSpeed.isWorking(-32.0))
        assertEquals(
            ProcessingSpeed.durationTicks(100, 32.0),
            ProcessingSpeed.durationTicks(100, -32.0),
        )
    }

    // ============================================== 比例关系
    @Test
    fun `基准转速下实际时长等于配方基准时长`() {
        // 业务原因：这是整张配方表上那些 tick 数字的含义锚点——
        // "单个小齿轮直驱时就是这个时长"。锚点漂了，整表的数值都要重估。
        assertEquals(100, ProcessingSpeed.durationTicks(100, ProcessingSpeed.REFERENCE_RPM))
    }

    @Test
    fun `转速翻倍、时长减半`() {
        // 业务原因：时长 ∝ 1/RPM 是玩家对动力系统的核心预期，
        // 也是"值得去搭更高转速"的唯一理由。
        val slow = ProcessingSpeed.durationTicks(200, 32.0)!!
        val fast = ProcessingSpeed.durationTicks(200, 64.0)!!
        assertEquals(200, slow)
        assertEquals(100, fast)
        assertEquals(slow, fast * 2)
    }

    @Test
    fun `转速减半、时长翻倍`() {
        assertEquals(400, ProcessingSpeed.durationTicks(200, 16.0))
    }

    @Test
    fun `转速越高时长单调不增`() {
        // 业务原因：单调性是"提速永远不会变慢"的保证。
        // 夹紧逻辑写错（例如夹反了）最容易在这里暴露。
        var prev = Int.MAX_VALUE
        listOf(1.0, 4.0, 16.0, 32.0, 64.0, 128.0, 256.0).forEach { rpm ->
            val d = ProcessingSpeed.durationTicks(100, rpm)!!
            assertTrue(d <= prev, "转速 $rpm 的时长 $d 比更低转速的 $prev 还长")
            prev = d
        }
    }

    // ============================================== 两端夹紧
    @Test
    fun `极高转速被下限夹住、不会一周期出多份`() {
        // 业务原因：驱动每 PERIOD_TICKS 才跑一次，一次只结算一份产物。
        // 若时长能小于一个周期，高转速下的产出速率会被周期截断（表现为"提速无效"），
        // 而进度条也失去意义。夹到下限让"最快档"是一个明确可预期的值。
        val d = ProcessingSpeed.durationTicks(1, 1_000_000.0)!!
        assertEquals(ProcessingSpeed.MIN_DURATION_TICKS, d)
    }

    @Test
    fun `极低转速被上限夹住、保持有限值`() {
        // 业务原因：0.002 RPM 算出的裸时长是上百万 tick，与"永远不出货"没有区别，
        // 玩家无法分辨机器是慢还是卡死。夹到 1 小时至少是个有限、可观测的值。
        val d = ProcessingSpeed.durationTicks(100, ProcessingSpeed.MIN_WORKING_RPM * 2)!!
        assertEquals(ProcessingSpeed.MAX_DURATION_TICKS, d)
    }

    @Test
    fun `时长恒为正、不会出现零或负`() {
        // 业务原因：时长若为 0 或负，进度判定 next >= required 会恒真，
        // 机器每个周期都出一份产物 —— 直接是物品增殖漏洞。
        listOf(0.002, 0.5, 1.0, 32.0, 256.0, 1e9).forEach { rpm ->
            val d = ProcessingSpeed.durationTicks(50, rpm)!!
            assertTrue(d >= 1, "转速 $rpm 算出的时长 $d 不是正数")
        }
    }

    @Test
    fun `非整除时长向上取整、不会免费加速`() {
        // 业务原因：向下取整会让玩家白捡时间（例如 33 RPM 时比应有时长更短）。
        // 100 × 32 / 33 = 96.97 → 97。
        assertEquals(97, ProcessingSpeed.durationTicks(100, 33.0))
    }

    // ============================================== 进度推进
    @Test
    fun `停转时进度不推进但也不清零`() {
        // 业务原因：对标 Create——断电不会让磨了一半的东西白磨。
        // 返回 0 表示冻结；若返回负值或清零，玩家每次动力波动都会损失进度。
        assertEquals(0, ProcessingSpeed.progressDelta(10, 0.0))
        assertEquals(0, ProcessingSpeed.progressDelta(10, null))
    }

    @Test
    fun `转动时进度按周期推进`() {
        assertEquals(10, ProcessingSpeed.progressDelta(10, 32.0))
        assertEquals(10, ProcessingSpeed.progressDelta(10, -32.0))
    }
}
