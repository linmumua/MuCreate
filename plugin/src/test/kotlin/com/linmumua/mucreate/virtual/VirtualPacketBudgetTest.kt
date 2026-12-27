package com.linmumua.mucreate.virtual

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.rotation.display.AnimationSampleBudget
import com.linmumua.mucreate.rotation.display.MotionLayerTicker
import com.linmumua.mucreate.rotation.display.TickClock
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * **发包预算**的离线验收：把「一个成员一帧最多更新一次」「静止不再发」「无观众不发」
 * 「组件间隔按最快成员拉齐」这几条，钉在**真实生产入口**上，而不是在测试里另写一套模拟。
 *
 * ## 用到的真实入口（都是生产代码，测试只调用）
 *
 * - [PacketFrameCommitter.FrameGuard]：`VirtualEntityHub.commitFrame` 锁内**唯一**的帧去重判定；
 *   同代旧序号 / 过期代数会被整帧拒绝 —— 这就是「同一姿态不会被重复提交」的服务端依据；
 * - [TickClock]：`MOTION_GLOBAL_PERIOD_TICKS` / `motionForesightTicks` / `segmentSafe`；
 * - [MotionLayerTicker.gearboxPortFaces]：齿轮箱 4 根半轴的真实端口数；
 * - [VirtualDiagnostics]：编码/建包/发送/flush 的**运行时计数**，也是实机验收要读的那张表。
 *
 * ## 三档证据必须分清（本文件只提供前两档）
 *
 * 1. **静态代码推导**：常数关系（如「每 2 tick 扫一次 × 4 根半轴 = 40 次/秒/观众」）；
 * 2. **离线计数**：本文件用同一批决策函数逐 tick 数出来的次数；
 * 3. **实机测量**：在服务器上读 `VirtualDiagnostics` 的 SEND/FLUSH 与真实玩家观感 —— **本文件不做**，
 *    也不把前两档包装成第三档。文件里不出现任何字节数或性能百分比结论。
 *
 * ## 与 packet 组新闸门的接线状态
 *
 * 「无观众不编码」的生产实现是 `flushTick` 的 `VirtualFramePlan.plan()`（packet 组唯一持有，
 * 落地后 counter 为 `ENCODE_SKIP_NO_VIEWER`）。本文件在其落地前**不引用**未存在的符号，
 * 只钉住「无观众 → 不提交」这条策略（[AnimationSampleBudget.shouldSubmit]）与
 * 「计数表可用」这条 seam 契约；闸门落地后应在此追加一条读 `ENCODE_SKIP_NO_VIEWER` 的断言。
 *
 * @author linmumua
 */
class VirtualPacketBudgetTest {

    // ── 1. Hub 去重：同一帧不会重复更新 ─────────────────────────────────

    @Test
    fun `同代重复序号被拒绝 静止不会产生重复帧`() {
        // 第一帧：从无到有，自增到 1
        val first = PacketFrameCommitter.FrameGuard.decide(
            generation = 2, requestedSeq = null, lastGeneration = null, lastSeq = null,
        )
        assertEquals(PacketFrameCommitter.FrameGuard.Verdict.Accept(1L), first)

        // 静止时若有人照旧提交，会拿到同一个（不大于已提交的）序号 → 必须被拒绝，0 更新
        val duplicate = PacketFrameCommitter.FrameGuard.decide(
            generation = 2, requestedSeq = 1L, lastGeneration = 2, lastSeq = 1L,
        )
        assertTrue(
            duplicate is PacketFrameCommitter.FrameGuard.Verdict.Reject,
            "同一姿态的重复帧必须被拒绝（静止后 0 更新）：$duplicate",
        )
        assertTrue((duplicate as PacketFrameCommitter.FrameGuard.Verdict.Reject).reason.contains("序号过期"))
    }

    @Test
    fun `过期代数被拒绝 重建后旧 ticker 不会改回旧姿态`() {
        val stale = PacketFrameCommitter.FrameGuard.decide(
            generation = 3, requestedSeq = null, lastGeneration = 4, lastSeq = 9L,
        )
        assertTrue(stale is PacketFrameCommitter.FrameGuard.Verdict.Reject, "旧代帧必须被拒绝：$stale")
    }

    @Test
    fun `静止且姿态未变时策略层就不提交`() {
        // 去重有两道：策略层（不生成帧）+ 守卫层（拒绝重复帧）。两道都在才叫「静止 0 更新」。
        assertFalse(AnimationSampleBudget.shouldSubmit(viewers = 2, degrees = 45.0, lastSentDegrees = 45.0))
    }

    // ── 2. 无观众 ───────────────────────────────────────────────────────

    @Test
    fun `无观众时策略层不提交且整场为 0`() {
        assertFalse(AnimationSampleBudget.shouldSubmit(viewers = 0, degrees = 12.0, lastSentDegrees = 0.0))
        assertEquals(
            0.0,
            AnimationSampleBudget.submitsPerSecond(members = 4, viewers = 0, rpm = 32.0),
            1e-12,
            "没有观众时任何成员的提交数都必须为 0",
        )
    }

    // ── 3. 一帧一成员一次更新 ───────────────────────────────────────────

    @Test
    fun `整帧提交把同组 N 个成员算作 N 次更新而不是 N 帧`() {
        // 一帧 = 一次 commit，覆盖 members 个成员；更新次数 = members × 每秒帧数 × 观众
        val framesPerSecond = AnimationSampleBudget.updatesPerSecond(32.0)
        val submits = AnimationSampleBudget.submitsPerSecond(members = 4, viewers = 2, rpm = 32.0)
        assertEquals(4.0 * 2 * framesPerSecond, submits, 1e-9)
    }

    // ── 4. 运动层 20 tps 场景基线 ───────────────────────────────────────

    @Test
    fun `运动层齿轮箱四轴静止基线为每观众每秒四十次`() {
        // 静态代码推导：全局扫描周期 2 tick（TickClock.MOTION_GLOBAL_PERIOD_TICKS）→ 10 次/秒；
        // 齿轮箱在该轴形态下有 4 根半轴（MotionLayerTicker.gearboxPortFaces）→ 4 次更新/帧。
        val scansPerSecond = AnimationSampleBudget.TICKS_PER_SECOND / TickClock.MOTION_GLOBAL_PERIOD_TICKS
        assertEquals(10L, scansPerSecond, "运动层全局扫描必须是每秒 10 次（周期 2 tick）")
        val parts = MotionLayerTicker.gearboxPortFaces(GearAxis.Y).size
        assertEquals(4, parts, "普通齿轮箱（AXIS=Y）必须有 4 根水平半轴")
        assertEquals(40L, scansPerSecond * parts, "基线：4 轴 × 10 次/秒 = 40 次/秒/观众")

        // 竖十字形态（AXIS=X）同样是 4 根，但换成 U/D/S/N —— 数量不变，位置由 GearDirection 决定
        assertEquals(4, MotionLayerTicker.gearboxPortFaces(GearAxis.X).size)
        assertEquals(4, MotionLayerTicker.gearboxPortFaces(GearAxis.Z).size)
    }

    @Test
    fun `运动层高速仍保证单段小于一百八十度`() {
        for (rpm in listOf(1.0, 32.0, 128.0, 256.0, 512.0)) {
            val foresight = TickClock.motionForesightTicks(rpm)
            assertTrue(foresight >= TickClock.MOTION_MIN_FORESIGHT_TICKS, "rpm=$rpm 前视不得低于下限")
            // 默认上限内必须严格安全；超界转速由 visualRateScale 兜底（见 TickClockTest）
            if (rpm <= 256.0) {
                assertTrue(TickClock.segmentSafe(rpm, foresight), "rpm=$rpm 前视 $foresight 的单段必须 < 180°")
            }
        }
    }

    // ── 5. 组件间隔按最快成员拉齐（phase 组的生产口径）────────────────────

    @Test
    fun `啮合组件的间隔按最快成员计数而不是各自转速`() {
        // 同组：32 RPM 大齿轮 + 16 RPM 小齿轮。生产上两者共用组前视窗（由 32 RPM 决定），
        // 慢成员被拉齐到 7 tick 间隔；若按它自己的 16 RPM 算会得到 15 tick，包数会被少算一半。
        val fastRpm = 32.0
        val slowRpm = 16.0
        val slowDegreesPerTick = slowRpm * TickClock.DEGREES_PER_TICK_PER_RPM // 4.8°/tick

        // 组件间隔走生产的唯一入口 componentForesightTicks（phase 组），不是自己按 rpm 重算。
        // 注意：这里断言的是**未叠加跟手性上限**的组件窗口。生产在齿轮箱侧还会再封顶
        // MotionLayerTicker.MOTION_MAX_INTERVAL_TICKS = 4（32 RPM 实际下发 4 tick，不是 7），
        // 风车侧封顶 4（WindmillSailRender.MAX_SAIL_SAMPLE_INTERVAL_TICKS）。
        // 封顶只会让间隔更短（包更多），所以本文件的「降幅」断言是上界，不会高报。
        val ownInterval = AnimationSampleBudget.componentIntervalTicks(slowRpm)
        val groupInterval = AnimationSampleBudget.componentIntervalTicks(fastRpm)
        assertEquals(15L, ownInterval, "16 RPM 自身间隔应为 15 tick（未叠加上限）")
        assertEquals(7L, groupInterval, "32 RPM 组间隔应为 7 tick（未叠加上限；生产封顶后为 4）")

        // 薄封装不得与生产公式漂移：componentIntervalTicks 必须逐位等于
        // updateIntervalTicks(componentForesightTicks(...))
        for (rpm in listOf(1.0, 4.0, 16.0, 32.0, 128.0, 256.0)) {
            for (lod in listOf(1, 2, 4)) {
                assertEquals(
                    TickClock.updateIntervalTicks(TickClock.componentForesightTicks(rpm, lod)),
                    AnimationSampleBudget.componentIntervalTicks(rpm, lod),
                    "rpm=$rpm lod=$lod 组件间隔必须与生产公式逐位一致",
                )
            }
        }

        val ticks = 100
        val ownCount = AnimationSampleBudget.countUpdates(
            degreesPerTick = slowDegreesPerTick, viewers = 1, ticks = ticks, intervalRpm = slowRpm,
        )
        val groupCount = AnimationSampleBudget.countUpdates(
            degreesPerTick = slowDegreesPerTick, viewers = 1, ticks = ticks, intervalRpm = fastRpm,
        )
        // 按自身转速计数 = 7 次；按组件（生产）口径 = 15 次 —— 后者才是实机数字
        assertEquals(7, ownCount, "按自身转速会得到 7 次（这是会低估实机包数的错误口径）")
        assertEquals(15, groupCount, "按组件最快成员应得到 15 次（与生产拉齐后的真实提交数一致）")
        assertTrue(groupCount > ownCount, "组件口径必须不小于单件口径，否则说明把同步开销算成了下降")
    }

    @Test
    fun `组件内所有成员共用同一提交桶`() {
        val interval = AnimationSampleBudget.componentIntervalTicks(32.0)
        val bucket = AnimationSampleBudget.bucketOf(1000.0, interval)
        // 同一 tick、同一间隔 → 无论成员自身转速多少，due 判定只依赖 (nowTick, interval)
        assertEquals(bucket, AnimationSampleBudget.bucketOf(1000.0, interval))
        assertTrue(AnimationSampleBudget.dueNow(1000.0, interval, AnimationSampleBudget.NO_BUCKET))
        assertFalse(AnimationSampleBudget.dueNow(1000.0, interval, bucket), "同一桶内不得重复提交")
    }

    // ── 6. 计数 seam 契约（实机验收要读的同一张表）──────────────────────

    @Test
    fun `诊断计数器可累加可清零 且只记动作次数`() {
        VirtualDiagnostics.reset()
        assertEquals(0L, VirtualDiagnostics.get(VirtualDiagnostics.Counter.ENCODE))

        VirtualDiagnostics.inc(VirtualDiagnostics.Counter.ENCODE)
        VirtualDiagnostics.inc(VirtualDiagnostics.Counter.ENCODE)
        VirtualDiagnostics.inc(VirtualDiagnostics.Counter.SEND, 3)
        assertEquals(2L, VirtualDiagnostics.get(VirtualDiagnostics.Counter.ENCODE))
        assertEquals(3L, VirtualDiagnostics.get(VirtualDiagnostics.Counter.SEND))

        // 摘要行必须能读出来（实机 /mucreate 诊断用的就是它），且不包含任何字节字段
        val line = VirtualDiagnostics.line()
        assertTrue(line.contains("编码="), "诊断行必须包含编码计数：$line")
        assertTrue(!line.contains("字节") && !line.contains("byte"), "计数表不得声称字节数：$line")

        VirtualDiagnostics.reset()
        assertEquals(0L, VirtualDiagnostics.get(VirtualDiagnostics.Counter.ENCODE), "reset 必须清零")
        assertEquals(0L, VirtualDiagnostics.get(VirtualDiagnostics.Counter.SEND))
    }

    @Test
    fun `排队延迟样本不影响计数语义`() {
        VirtualDiagnostics.reset()
        VirtualDiagnostics.observeQueueLatency(2_000_000L) // 2ms
        VirtualDiagnostics.observeQueueLatency(4_000_000L) // 4ms
        assertEquals(3.0, VirtualDiagnostics.averageQueueLatencyMillis(), 1e-6)
        assertEquals(4.0, VirtualDiagnostics.maxQueueLatencyMillis(), 1e-6)
        // 延迟采样是墙钟观测，不是包数；两者不能互相污染
        assertEquals(0L, VirtualDiagnostics.get(VirtualDiagnostics.Counter.SEND))
        VirtualDiagnostics.reset()
    }

    // ── 7. 真实编码闸门 VirtualFramePlan（packet 组落盘，flushTick 的生产决策点）──

    private val slotA = VirtualMetadata.Slot.TRANSLATION
    private val slotB = VirtualMetadata.Slot.SCALE

    @Test
    fun `无观众时计划里没有任何编码目标`() {
        val plan = VirtualFramePlan.plan(
            dirty = mapOf(1 to listOf(slotA)),
            shown = emptyMap(),
        )
        assertTrue(plan.targets.isEmpty(), "没有观众时不得有任何编码目标：${plan.targets.size}")
        assertEquals(listOf(1), plan.skippedNoViewer, "被跳过的实体必须被记下（脏标记可安全丢弃）")
        assertTrue(plan.batches.isEmpty(), "没有观众就没有发送批次")
    }

    @Test
    fun `部分实体无观众时只跳过它们其余照常`() {
        val alice = UUID.randomUUID()
        val plan = VirtualFramePlan.plan(
            dirty = mapOf(1 to listOf(slotA), 2 to listOf(slotA)),
            shown = mapOf(alice to setOf(2)),
        )
        assertEquals(listOf(2), plan.targets.map { it.entityId }, "只有实体 2 有观众，实体 1 必须被跳过")
        assertEquals(listOf(1), plan.skippedNoViewer)
        assertEquals(mapOf(alice to listOf(2)), plan.batches)
    }

    @Test
    fun `同一实体一帧只产出一个编码目标且槽位合并`() {
        // 同一 tick 先后写 TRANSLATION 与 SCALE：脏表已合并成一份集合 → 一个 Target
        val alice = UUID.randomUUID()
        val plan = VirtualFramePlan.plan(
            dirty = mapOf(1 to linkedSetOf(slotA, slotB)),
            shown = mapOf(alice to setOf(1)),
        )
        assertEquals(1, plan.targets.count { it.entityId == 1 }, "一帧最多 1 个 metadata")
        assertEquals(setOf(slotA, slotB), plan.targets.single().slots, "两个槽位必须合并进同一帧")
        assertEquals(listOf(1), plan.batches[alice], "该观众本帧只收到实体 1 一条")
    }

    @Test
    fun `空槽位被丢弃不产生空包`() {
        val alice = UUID.randomUUID()
        val plan = VirtualFramePlan.plan(
            dirty = mapOf(1 to emptyList(), 2 to listOf(slotA)),
            shown = mapOf(alice to setOf(1, 2)),
        )
        assertEquals(listOf(2), plan.targets.map { it.entityId }, "空槽位实体不得进入编码")
        assertEquals(listOf(1), plan.skippedEmpty)
    }

    @Test
    fun `多观众按已下发集合扇出 私有实体不泄露`() {
        val alice = UUID.randomUUID()
        val bob = UUID.randomUUID()
        val plan = VirtualFramePlan.plan(
            dirty = mapOf(1 to listOf(slotA), 2 to listOf(slotA)),
            shown = mapOf(alice to setOf(1, 2), bob to setOf(2)),
        )
        assertEquals(mapOf(alice to listOf(1, 2), bob to listOf(2)), plan.batches)
        // 私有性：bob 没收到实体 1，绝不能出现在他的批次里
        assertTrue(plan.batches[bob]!!.none { it == 1 }, "bob 不该收到实体 1")
        // 扇出守恒：每个 target 的观众数之和 == 所有批次长度之和
        assertEquals(
            plan.targets.sumOf { it.viewers.size },
            plan.batches.values.sumOf { it.size },
            "扇出必须守恒",
        )
    }

    @Test
    fun `观众顺序保持脏表插入顺序`() {
        val alice = UUID.randomUUID()
        val plan = VirtualFramePlan.plan(
            dirty = linkedMapOf(7 to listOf(slotA), 3 to listOf(slotA), 9 to listOf(slotA)),
            shown = mapOf(alice to setOf(7, 3, 9)),
        )
        assertEquals(listOf(7, 3, 9), plan.batches[alice], "批次顺序必须与脏表插入顺序一致（不重排）")
    }
}
