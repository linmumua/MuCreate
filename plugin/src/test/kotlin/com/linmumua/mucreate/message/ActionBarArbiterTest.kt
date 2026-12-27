package com.linmumua.mucreate.message

import com.linmumua.mucreate.message.ActionBarArbiter.Step
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [ActionBarArbiter] 的多来源仲裁测试。
 *
 * 这个类存在的理由是修一个**实机问题**：指针箭头与机械臂取放反馈共用 ActionBar 单槽位，
 * 旧实现只有"一份内容"的状态机，箭头会在 100 ms 内把刚显示的操作反馈覆盖掉、或在
 * 自己不显示时发空包清屏。因此每条断言都对应一个会把它改红的实现改动：
 *
 * | 测试 | 改坏哪一条会变红 |
 * |---|---|
 * | [高优先操作反馈可以覆盖常驻指针] | `offer` 里删掉"同/高优先放行"的判断 |
 * | [低优先指针抢不走也擦不掉操作反馈] | 删掉 `current.priority > source.priority` 的提前返回 |
 * | [低优先指针不能清掉别人的内容] | `release` 里删掉 `holder != source` 的判断 |
 * | [高优先内容过期后常驻内容重新接管] | 删掉 `expireIfNeeded`（TTL 失效） |
 * | [同值去重并在保活到点时重发] | `keepAliveTicks` 的比较符号或 `sinceTick` 更新 |
 * | [持有者清屏只发一次空包] | `release` 里 `hadContent` 判断 / 清屏后的状态复位 |
 * | [没内容时清屏不发包] | `release` 里删掉 `hadContent` 提前返回 |
 * | [forget 之后同内容会重发] | `forget` 漏掉 `key = null` |
 * | [按来源 forget 只影响自己] | `forget(source)` 漏掉 `holder != source` 的判断 |
 * | [错误原因同值也重发] | 删掉 `repeatsAllowed` / `force` 分支 |
 * | [换来源的相同文本不算没变] | 把 `sameContent` 简化成只比 `key` 不比来源 |
 *
 * @author linmumua
 */
class ActionBarArbiterTest {

    /** 断言这次决策真的下发，且内容标识一致。 */
    private fun assertSends(step: Step, expected: Any?) {
        val send = assertIs<Step.Send>(step)
        assertEquals(expected, send.key)
    }

    @Test
    fun `高优先操作反馈可以覆盖常驻指针`() {
        val arbiter = ActionBarArbiter()
        assertSends(arbiter.offer(ActionBarSource.POINTER, "hud", tick = 0), "hud")

        assertSends(arbiter.offer(ActionBarSource.OPERATION, "arm", tick = 1), "arm")
        assertTrue(arbiter.isShowing(ActionBarSource.OPERATION))
        assertFalse(arbiter.isShowing(ActionBarSource.POINTER), "被抢走后指针不再是持有者")
    }

    @Test
    fun `低优先指针抢不走也擦不掉操作反馈`() {
        val arbiter = ActionBarArbiter()
        arbiter.offer(ActionBarSource.OPERATION, "arm", tick = 0)

        // 指针每 tick 都在 offer（它就是常驻的），但只要操作反馈没过期，一律什么都不做
        for (tick in 1L..30L) {
            assertEquals(Step.Idle, arbiter.offer(ActionBarSource.POINTER, "hud", tick), "tick=$tick")
        }
        assertTrue(arbiter.isShowing(ActionBarSource.OPERATION), "屏幕必须还是操作反馈")
    }

    @Test
    fun `低优先指针不能清掉别人的内容`() {
        val arbiter = ActionBarArbiter()
        arbiter.offer(ActionBarSource.OPERATION, "arm", tick = 0)

        // 箭头"这一帧不显示"时会调 release：绝不能发空包把机械臂反馈擦掉
        assertEquals(Step.Idle, arbiter.release(ActionBarSource.POINTER, tick = 1))
        assertEquals(Step.Idle, arbiter.offer(ActionBarSource.POINTER, null, tick = 2))
        assertTrue(arbiter.isShowing(ActionBarSource.OPERATION))
    }

    @Test
    fun `高优先内容过期后常驻内容重新接管`() {
        val arbiter = ActionBarArbiter()
        arbiter.offer(ActionBarSource.OPERATION, "arm", tick = 0)
        val expireAt = ActionBarSource.OPERATION.ttlTicks

        // 到期前一 tick 仍然占着
        assertEquals(Step.Idle, arbiter.offer(ActionBarSource.POINTER, "hud", expireAt - 1))
        // 到期时刻让位，常驻内容立刻接回（不需要等它主动清屏）
        assertSends(arbiter.offer(ActionBarSource.POINTER, "hud", expireAt), "hud")
        assertTrue(arbiter.isShowing(ActionBarSource.POINTER))
    }

    @Test
    fun `过期本身不发包也不残留状态`() {
        val arbiter = ActionBarArbiter()
        arbiter.offer(ActionBarSource.HINT, "hint", tick = 0)
        val after = ActionBarSource.HINT.ttlTicks

        // 过期后由低优先来源来清屏：屏幕上已经不是我们的内容了，不该再发空包
        assertEquals(Step.Idle, arbiter.release(ActionBarSource.HINT, after))
        assertFalse(arbiter.isShowing(ActionBarSource.HINT))
        assertEquals(null, arbiter.current())
    }

    @Test
    fun `同值去重并在保活到点时重发`() {
        val arbiter = ActionBarArbiter()
        val keepAlive = ActionBarArbiter.KEEP_ALIVE_TICKS
        assertSends(arbiter.offer(ActionBarSource.POINTER, "hud", tick = 0), "hud")

        // 沉默期内一个包都不发（这就是"不刷屏"的全部机制）
        for (tick in 1L until keepAlive) {
            assertEquals(Step.Idle, arbiter.offer(ActionBarSource.POINTER, "hud", tick), "tick=$tick")
        }
        // 到点补一次，并重新计时
        assertSends(arbiter.offer(ActionBarSource.POINTER, "hud", keepAlive), "hud")
        assertEquals(Step.Idle, arbiter.offer(ActionBarSource.POINTER, "hud", keepAlive * 2 - 1))
        assertSends(arbiter.offer(ActionBarSource.POINTER, "hud", keepAlive * 2), "hud")
    }

    @Test
    fun `换来源的相同文本不算没变`() {
        val arbiter = ActionBarArbiter()
        assertSends(arbiter.offer(ActionBarSource.POINTER, "same", tick = 0), "same")
        // 文本一模一样但来源不同：这是另一条反馈，必须下发，否则玩家看不到"这次操作生效了"
        assertSends(arbiter.offer(ActionBarSource.OPERATION, "same", tick = 1), "same")
    }

    @Test
    fun `同来源换了内容要立刻重发`() {
        val arbiter = ActionBarArbiter()
        assertSends(arbiter.offer(ActionBarSource.OPERATION, "a", tick = 0), "a")
        assertSends(arbiter.offer(ActionBarSource.OPERATION, "b", tick = 1), "b")
    }

    @Test
    fun `持有者清屏只发一次空包`() {
        val arbiter = ActionBarArbiter()
        arbiter.offer(ActionBarSource.POINTER, "hud", tick = 0)

        assertSends(arbiter.release(ActionBarSource.POINTER, tick = 1), null)
        assertEquals(Step.Idle, arbiter.release(ActionBarSource.POINTER, tick = 2), "已空就不能再发包")
        assertEquals(Step.Idle, arbiter.release(ActionBarSource.POINTER, tick = 21))
        assertFalse(arbiter.isShowing(ActionBarSource.POINTER))
    }

    @Test
    fun `没内容时清屏不发包`() {
        val arbiter = ActionBarArbiter()
        assertEquals(Step.Idle, arbiter.release(ActionBarSource.POINTER, tick = 0))
        assertEquals(Step.Idle, arbiter.offer(ActionBarSource.POINTER, null, tick = 1))
    }

    @Test
    fun `forget 之后同内容会重发`() {
        val arbiter = ActionBarArbiter()
        arbiter.offer(ActionBarSource.POINTER, "hud", tick = 0)
        assertEquals(Step.Idle, arbiter.offer(ActionBarSource.POINTER, "hud", tick = 1))

        arbiter.forget()
        // 换世界 / 死亡：客户端那一行已随场景消失，所以下一次同内容必须重发
        assertSends(arbiter.offer(ActionBarSource.POINTER, "hud", tick = 2), "hud")
    }

    @Test
    fun `forget 不发清屏包`() {
        val arbiter = ActionBarArbiter()
        arbiter.offer(ActionBarSource.OPERATION, "arm", tick = 0)
        arbiter.forget()
        assertFalse(arbiter.isShowing(ActionBarSource.OPERATION))
        assertEquals(null, arbiter.current())
    }

    /**
     * 通道切换（shader ↔ actionbar）只失效自己那一条：内容标识没变但渲染字符不同，
     * 指针必须重发；同时屏幕上的操作反馈**不能**被这次失效牵连。
     */
    @Test
    fun `按来源 forget 只影响自己`() {
        val arbiter = ActionBarArbiter()
        arbiter.offer(ActionBarSource.OPERATION, "arm", tick = 0)

        arbiter.forget(ActionBarSource.POINTER)
        assertTrue(arbiter.isShowing(ActionBarSource.OPERATION), "非持有者的 forget 不许动别人的内容")
        assertEquals(Step.Idle, arbiter.offer(ActionBarSource.POINTER, "hud", tick = 1), "仍然抢不过")

        // 轮到指针持有时，按来源 forget 会让它下一帧重发同一份内容
        val own = ActionBarArbiter()
        own.offer(ActionBarSource.POINTER, "hud", tick = 0)
        assertEquals(Step.Idle, own.offer(ActionBarSource.POINTER, "hud", tick = 1))
        own.forget(ActionBarSource.POINTER)
        assertSends(own.offer(ActionBarSource.POINTER, "hud", tick = 2), "hud")
    }

    @Test
    fun `错误原因同值也重发`() {
        val arbiter = ActionBarArbiter()
        assertSends(arbiter.offer(ActionBarSource.ALERT, "err", tick = 0), "err")
        // 同一条失败紧接着又发生一次：节流不能把它吞掉，否则玩家第二次没有任何反馈
        assertSends(arbiter.offer(ActionBarSource.ALERT, "err", tick = 1), "err")
        assertSends(arbiter.offer(ActionBarSource.ALERT, "err", tick = 2), "err")
    }

    @Test
    fun `force 让普通来源也能突破节流`() {
        val arbiter = ActionBarArbiter()
        assertSends(arbiter.offer(ActionBarSource.OPERATION, "ok", tick = 0), "ok")
        assertEquals(Step.Idle, arbiter.offer(ActionBarSource.OPERATION, "ok", tick = 1))
        assertSends(arbiter.offer(ActionBarSource.OPERATION, "ok", tick = 1, force = true), "ok")
    }

    @Test
    fun `错误原因仍然受优先级约束不会永久占屏`() {
        val arbiter = ActionBarArbiter()
        arbiter.offer(ActionBarSource.ALERT, "err", tick = 0)
        val expireAt = ActionBarSource.ALERT.ttlTicks

        // 高优先也不能永久占着：到期后常驻内容必须能回来
        assertSends(arbiter.offer(ActionBarSource.POINTER, "hud", expireAt), "hud")
    }
}
