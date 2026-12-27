package com.linmumua.mucreate.machine.logistics

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 机械臂取放点**状态机**的回归测试（第十九轮 P3）。
 *
 * 这里断言的是**真实状态转换与会话生命周期**，不是「源码里有没有某个字符串」：
 * 每个用例都真的跑 [ArmPointSelection.click] / [ArmPointSelectionStore] 的转换，并检查可观察结果
 * （角色序列、绑定后的 targets、会话是否清空、重复事件是否二次生效）。
 *
 * 锁定的业务结果：
 * - 右键是**两态循环**：未选 → TAKE → DEPOSIT → TAKE，**永不自动取消**（旧第三态已删）；
 * - 主副手 / 双事件链在**同一 tick 同一格**只前进一次（不能一下跳到黄）；
 * - 左键能删待选点，且删不存在的点不产生副作用；
 * - 放置**成功**绑定一次并清空会话；放置**失败**会话原样保留；
 * - 换世界清掉旧世界的待选点；退出登录清掉会话。
 */
class ArmSelectionStateTest {

    private val w = "world"
    private val a = BPos(w, 2, 64, 0)
    private val b = BPos(w, 0, 64, 3)
    private val c = BPos(w, -2, 64, 0)
    private val arm = BPos(w, 0, 64, 0)

    private fun click(state: ArmPointSelection.State, pos: BPos, tick: Long) =
        ArmPointSelection.click(state, pos, tick)

    // ---------------------------------------------------------------- 两态循环

    @Test
    fun `右键是两态循环 第三次回到输入而不是取消`() {
        var s = ArmPointSelection.State()
        s = click(s, a, 100)
        assertEquals(ArmPointSelection.Role.TAKE, s.roleOf(a), "第一次右键立刻是输入点（淡蓝）")
        s = click(s, a, 101)
        assertEquals(ArmPointSelection.Role.DEPOSIT, s.roleOf(a), "第二次右键切成输出点（淡黄）")
        s = click(s, a, 102)
        assertEquals(ArmPointSelection.Role.TAKE, s.roleOf(a), "第三次右键必须回到输入点，**不能取消**")
        assertEquals(1, s.picks.size, "两态循环不增删点，只有一个格子一个点")
    }

    @Test
    fun `同一个格子在会话里只有一个角色`() {
        var s = ArmPointSelection.State()
        s = click(s, a, 1)
        s = click(s, a, 2)
        // 旧实现允许同一格既输入又输出；新状态机一格一角色（与官方 ArmInteractionPoint 同口径）
        assertEquals(1, s.picks.count { it.pos == a })
        assertEquals(ArmPointSelection.Role.DEPOSIT, s.roleOf(a))
    }

    @Test
    fun `多个格子各自独立循环`() {
        var s = ArmPointSelection.State()
        s = click(s, a, 10)
        s = click(s, b, 10)      // 同一 tick 的不同格：都要生效
        s = click(s, b, 11)      // b 单独切到输出
        assertEquals(ArmPointSelection.Role.TAKE, s.roleOf(a))
        assertEquals(ArmPointSelection.Role.DEPOSIT, s.roleOf(b))
        assertEquals(listOf(a, b), s.picks.map { it.pos }, "保持点击顺序")
    }

    // ---------------------------------------------------------------- 双手 / 双链去重

    @Test
    fun `同一tick同一格只前进一次（主副手不翻转两次）`() {
        var s = ArmPointSelection.State()
        s = click(s, a, 42)
        assertEquals(ArmPointSelection.Role.TAKE, s.roleOf(a))
        // 副手 / 第二条事件链在同一 tick 又到一次：必须被吞掉
        s = click(s, a, 42)
        assertEquals(ArmPointSelection.Role.TAKE, s.roleOf(a), "同一 tick 重复点击不能跳到淡黄")
        // 换 tick 才允许继续循环
        s = click(s, a, 43)
        assertEquals(ArmPointSelection.Role.DEPOSIT, s.roleOf(a))
    }

    @Test
    fun `下一tick重新允许点击同一格`() {
        var s = click(ArmPointSelection.State(), a, 7)
        s = click(s, a, 8)
        s = click(s, a, 9)
        assertEquals(ArmPointSelection.Role.TAKE, s.roleOf(a))
    }

    // ---------------------------------------------------------------- 左键删除

    @Test
    fun `左键删除待选点`() {
        var s = click(ArmPointSelection.State(), a, 1)
        s = click(s, b, 2)
        val after = ArmPointSelection.remove(s, a)
        assertNull(after.roleOf(a), "被左键删掉的格子不再有角色")
        assertEquals(ArmPointSelection.Role.TAKE, after.roleOf(b), "其它格子不受影响")
    }

    @Test
    fun `删除不存在的点不产生副作用`() {
        val s = click(ArmPointSelection.State(), a, 1)
        val after = ArmPointSelection.remove(s, c)
        assertSame(s, after, "没删到东西必须返回同一个实例（调用方可据此不拦左键）")
    }

    // ---------------------------------------------------------------- 换世界 / 清理

    @Test
    fun `换世界即作废旧世界的待选点`() {
        var s = click(ArmPointSelection.State(), a, 1)
        val other = BPos("other", 1, 70, 1)
        s = click(s, other, 2)
        assertNull(s.roleOf(a), "换世界后旧世界的点必须清掉（一次选点只针对一个世界）")
        assertEquals(ArmPointSelection.Role.TAKE, s.roleOf(other))
    }

    @Test
    fun `keepWorld只保留当前世界`() {
        var s = click(ArmPointSelection.State(), a, 1)
        s = s.copy(picks = s.picks + ArmPointSelection.Pick(BPos("other", 1, 70, 1), ArmPointSelection.Role.TAKE))
        val kept = ArmPointSelection.keepWorld(s, w)
        assertEquals(listOf(a), kept.picks.map { it.pos })
        assertTrue(ArmPointSelection.keepWorld(ArmPointSelection.State(), w).isEmpty)
    }

    @Test
    fun `cleared清空点但不动其它 会话随后为空`() {
        val s = click(ArmPointSelection.State(), a, 1)
        assertTrue(ArmPointSelection.cleared(s).isEmpty)
    }

    // ---------------------------------------------------------------- 放置绑定

    @Test
    fun `放置成功一次绑定按选取顺序写入输入输出并清空会话`() {
        var s = click(ArmPointSelection.State(), a, 1)      // TAKE
        s = click(s, b, 2)                              // TAKE
        s = click(s, b, 3)                              // b → DEPOSIT
        val binding = ArmPointSelection.bind(s, arm)
        assertEquals(listOf(a), binding.targets.inputs, "输入点按点击顺序")
        assertEquals(listOf(b), binding.targets.outputs)
        assertTrue(binding.dropped.isEmpty())
        assertTrue(binding.remaining.isEmpty, "成功放置后会话必须清空")
    }

    @Test
    fun `超距的点不绑定但会计数上报`() {
        val far = BPos(w, 0, 64, 9)                    // distSq = 81 > 25
        var s = click(ArmPointSelection.State(), a, 1)
        s = click(s, far, 2)
        val binding = ArmPointSelection.bind(s, arm)
        assertEquals(listOf(a), binding.targets.inputs)
        assertEquals(listOf(ArmPointSelection.Pick(far, ArmPointSelection.Role.TAKE)), binding.dropped)
        assertTrue(binding.remaining.isEmpty)
    }

    @Test
    fun `别世界的点不绑定`() {
        // 会话里只可能剩一个世界的点（点击别的世界时旧点已被清），这里专门锁「不跨世界绑定」
        var s = click(ArmPointSelection.State(), a, 1)
        s = click(s, BPos("other", 0, 64, 1), 2)
        val binding = ArmPointSelection.bind(s, arm)          // arm 在 world
        assertTrue(binding.targets.isEmpty, "别世界的点不能绑到这台臂上")
        assertEquals(1, binding.dropped.size, "没绑上的点要如实上报，不能静默吞掉")
    }

    @Test
    fun `放置失败会话原样保留`() {
        val s = click(ArmPointSelection.State(), a, 1)
        val after = ArmPointSelection.failed(s)
        assertSame(s, after, "失败不丢会话：玩家不用重新选点")
        assertEquals(ArmPointSelection.Role.TAKE, after.roleOf(a))
    }

    @Test
    fun `bindable要求同世界且不超距`() {
        assertTrue(ArmPointSelection.bindable(ArmPointSelection.Pick(a, ArmPointSelection.Role.TAKE), arm))
        assertFalse(ArmPointSelection.bindable(ArmPointSelection.Pick(BPos(w, 6, 64, 0), ArmPointSelection.Role.TAKE), arm))
        assertFalse(ArmPointSelection.bindable(ArmPointSelection.Pick(BPos("other", 0, 64, 0), ArmPointSelection.Role.TAKE), arm))
    }

    // ---------------------------------------------------------------- 会话表（真实存储）

    @Test
    fun `会话表按玩家隔离`() {
        ArmPointSelectionStore.clearAll()
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        ArmPointSelectionStore.click(p1, a, 1)
        assertTrue(ArmPointSelectionStore.picksOf(p2).isEmpty(), "另一个玩家看不到我的待选点")
        assertEquals(1, ArmPointSelectionStore.picksOf(p1).size)
        ArmPointSelectionStore.clearAll()
    }

    @Test
    fun `会话表 左键只删一次 之后的点击不再报删除`() {
        ArmPointSelectionStore.clearAll()
        val p = UUID.randomUUID()
        ArmPointSelectionStore.click(p, a, 1)
        assertTrue(ArmPointSelectionStore.remove(p, a), "第一次确实删掉了")
        assertFalse(ArmPointSelectionStore.remove(p, a), "第二次必须报没删到（否则会拦掉正常拆块）")
        ArmPointSelectionStore.clearAll()
    }

    @Test
    fun `会话表 一次放置只绑定一次 重复事件拿到空会话`() {
        ArmPointSelectionStore.clearAll()
        val p = UUID.randomUUID()
        ArmPointSelectionStore.click(p, a, 1)
        ArmPointSelectionStore.click(p, a, 2)          // a → DEPOSIT
        val first = ArmPointSelectionStore.bind(p, arm)
        assertEquals(1, first.targets.outputs.size)
        assertTrue(first.targets.inputs.isEmpty())

        // 旧家具链与新方块链同时到达时，第二次必须是空绑定，不能把点再写一次
        val second = ArmPointSelectionStore.bind(p, arm)
        assertTrue(second.targets.isEmpty, "重复的放置事件不得二次绑定")
        assertTrue(ArmPointSelectionStore.picksOf(p).isEmpty())
        ArmPointSelectionStore.clearAll()
    }

    @Test
    fun `会话表 放置失败保留 之后仍可继续绑定`() {
        ArmPointSelectionStore.clearAll()
        val p = UUID.randomUUID()
        ArmPointSelectionStore.click(p, b, 1)
        assertNotNull(ArmPointSelectionStore.keepOnFailure(p).roleOf(b), "失败后会话还在")
        val binding = ArmPointSelectionStore.bind(p, arm)
        assertEquals(listOf(b), binding.targets.inputs, "失败后重新放一次仍能绑上")
        ArmPointSelectionStore.clearAll()
    }

    @Test
    fun `会话表 clear与keepWorld的清理路径`() {
        ArmPointSelectionStore.clearAll()
        val p = UUID.randomUUID()
        ArmPointSelectionStore.click(p, a, 1)
        ArmPointSelectionStore.keepWorld(p, "other")
        assertTrue(ArmPointSelectionStore.picksOf(p).isEmpty(), "换世界后旧世界的点被清")
        ArmPointSelectionStore.click(p, a, 2)
        ArmPointSelectionStore.clear(p)
        assertTrue(ArmPointSelectionStore.picksOf(p).isEmpty(), "退出登录/停用清会话")
        assertEquals(0, ArmPointSelectionStore.size())
    }

    // ---------------------------------------------------------------- targetsOf

    @Test
    fun `targetsOf输入在前输出在后并保持顺序`() {
        val picks = listOf(
            ArmPointSelection.Pick(a, ArmPointSelection.Role.TAKE),
            ArmPointSelection.Pick(b, ArmPointSelection.Role.DEPOSIT),
            ArmPointSelection.Pick(c, ArmPointSelection.Role.TAKE),
        )
        val t = ArmPointSelection.targetsOf(picks)
        assertEquals(listOf(a, c), t.inputs)
        assertEquals(listOf(b), t.outputs)
        assertEquals(ArmMode.DEFAULT, t.mode, "绑定不能顺手改分配方法")
    }

    @Test
    fun `refsOf与pointsOf同口径`() {
        val picks = listOf(
            ArmPointSelection.Pick(a, ArmPointSelection.Role.TAKE),
            ArmPointSelection.Pick(b, ArmPointSelection.Role.DEPOSIT),
        )
        val refs = ArmPointSelection.refsOf(picks)
        assertEquals(ArmTargets(listOf(a), listOf(b)).let { ArmPointMath.pointsOf(it) }, refs)
        assertTrue(refs[0].input, "输入点在前面且 input=true（淡蓝）")
    }

    // ---------------------------------------------------------------- 换世界：不许出现幽灵框

    @Test
    fun `持臂换世界后展示侧拿不到旧世界的点`() {
        // 玩家在 world 选了点，然后换到 other 世界（手里还拿着机械臂）
        val s = click(ArmPointSelection.State(), a, 1)
        assertEquals(ArmPointSelection.Role.TAKE, s.roleOf(a))

        // 展示侧只取当前世界 → other 世界一个点都取不到（否则会在 other 按 world 的坐标 spawn 幽灵框）
        val inOther = ArmPointSelection.picksIn(s.picks, "other")
        assertTrue(inOther.isEmpty(), "别的世界不能显示旧世界的待选点")
        assertTrue(ArmPointSelection.refsOf(inOther).isEmpty(), "幽灵框必须在展示入口就没有")

        // 原世界的点没被"顺手改世界"，只是被过滤
        assertEquals(ArmPointSelection.Role.TAKE, s.roleOf(a))
        assertEquals(1, ArmPointSelection.picksIn(s.picks, w).size)
    }

    @Test
    fun `keepWorld清库后 持臂换世界不再有旧点可取`() {
        ArmPointSelectionStore.clearAll()
        val p = UUID.randomUUID()
        ArmPointSelectionStore.click(p, a, 1)

        // tick 无条件 keepWorld：换世界即清库（不再只在"未持臂"分支清）
        ArmPointSelectionStore.keepWorld(p, "other")
        assertTrue(ArmPointSelectionStore.picksOf(p).isEmpty(), "换世界后旧世界的待选点必须清掉")
        assertTrue(
            ArmPointSelection.refsOf(
                ArmPointSelection.picksIn(ArmPointSelectionStore.picksOf(p), "other"),
            ).isEmpty(),
            "换世界后展示侧没有任何点可画",
        )
        ArmPointSelectionStore.clearAll()
    }

    // ---------------------------------------------------------------- 重复放置：一次绑定

    @Test
    fun `重复bind不覆盖已绑定的点`() {
        ArmPointSelectionStore.clearAll()
        val p = UUID.randomUUID()
        ArmPointSelectionStore.click(p, a, 1)
        ArmPointSelectionStore.click(p, b, 2)
        ArmPointSelectionStore.click(p, b, 3)          // b → DEPOSIT

        val first = ArmPointSelectionStore.bind(p, arm)
        val registered = ArmPointSelection.applyBinding(null, first)
        assertNotNull(registered, "首次放置要建立登记")
        assertEquals(listOf(a), registered.inputs)
        assertEquals(listOf(b), registered.outputs)

        // 第二个放置事件（或重入）：会话已空 → 空绑定
        val second = ArmPointSelectionStore.bind(p, arm)
        assertTrue(second.targets.isEmpty, "第二次 bind 拿到空会话")

        // 关键：空绑定 + 已登记 → 不覆盖
        val after = ArmPointSelection.applyBinding(registered, second)
        assertNull(after, "重复的放置事件不得把已绑定的点覆盖成空")
        assertEquals(listOf(a), registered.inputs, "已有点必须还在")
        assertEquals(listOf(b), registered.outputs)
        ArmPointSelectionStore.clearAll()
    }

    @Test
    fun `首次空放置仍然建立空臂`() {
        // 没选任何点就放机械臂：必须建一条空登记（否则这台臂在表里不存在）
        val empty = ArmPointSelectionStore.bind(UUID.randomUUID(), arm)
        val registered = ArmPointSelection.applyBinding(null, empty)
        assertNotNull(registered, "首次空放置要建空臂")
        assertTrue(registered.isEmpty)
    }

    @Test
    fun `新的非空绑定可以替换旧登记`() {
        // 先有旧点，再选新点放一次（拆掉重放 / 重新绑定）：新绑定生效
        val old = ArmTargets(listOf(a), emptyList())
        val s = click(click(ArmPointSelection.State(), c, 1), c, 2)   // c → DEPOSIT
        val binding = ArmPointSelection.bind(s, arm)
        val next = ArmPointSelection.applyBinding(old, binding)
        assertNotNull(next)
        assertTrue(next.inputs.isEmpty(), "旧输入点应被新绑定替换")
        assertEquals(listOf(c), next.outputs)
    }
}
