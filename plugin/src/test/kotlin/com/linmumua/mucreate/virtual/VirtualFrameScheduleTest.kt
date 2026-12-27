package com.linmumua.mucreate.virtual

import org.bukkit.Location
import org.bukkit.block.data.BlockData
import org.joml.Quaternionf
import org.joml.Vector3f
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 「差量 / 调度 / 预算」这三块**不需要服务端**的不变式。
 *
 * 这里驱动的是**生产实现本身**，不是另写的"预算函数"：
 * - [VirtualRange]：`VirtualEntityHub.reconcile` / `reconcileOne` 唯一的距离判定；
 * - [VirtualDisplay.samePose]：`VirtualDisplay.teleport` 的同值短路判据；
 * - [VirtualDisplay.block] 的「写读都给副本」：可变载荷不能泄露内部状态；
 * - [VirtualFramePlan]：`VirtualEntityHub.flushTick` 锁内"先观众、再编码"的唯一决策；
 * - [DestroyBarrier]：destroy 未执行完之前 id 不归还（迟到的 destroy 不能杀掉新实体），
 *   以及"结清只发生一次"（停用 + 迟到回调不二次归还）；
 * - [VirtualDiagnostics]：计数维度是否**有界**（诊断自己不能变成内存泄漏）。
 *
 * ## 为什么这几条必须钉死
 *
 * - 迟滞写错 → 玩家站在边界上实体**闪烁**（每条日志都"正常"，只是 destroy/spawn 爆炸）；
 * - 同值短路写错 → 位置/文本永不更新（漏变），或每 tick 白发一堆包；
 * - 泄露可变载荷 → 调用方原地改一下就绕过脏标记，客户端永久停在旧值；
 * - 无观众闸门写错 → "没人看的时候状态停更"（实机极难复现）；
 * - destroy 无界重试 / id 不归还 → 要么每 tick 白建包，要么池占用只增不减；
 * - 诊断写入按 label/结构 id 分表 → 长跑后内存随实体数无界增长。
 */
class VirtualFrameScheduleTest {

    private val alice = UUID.randomUUID()
    private val bob = UUID.randomUUID()
    private val carol = UUID.randomUUID()

    // ── 可见距离迟滞 ─────────────────────────────────────────────────────

    @Test
    fun `未下发时按进入距离判定 边界含等号`() {
        val range = 32.0
        assertTrue(VirtualRange.shouldSend(false, 0.0, range), "距离 0 必须下发")
        assertTrue(
            VirtualRange.shouldSend(false, range * range, range),
            "正好在进入距离上必须下发（边界含等号，否则会出现永远差一点才能进的死区）",
        )
        assertFalse(
            VirtualRange.shouldSend(false, (range + 0.001) * (range + 0.001), range),
            "超出进入距离哪怕一点点也不该首次下发",
        )
    }

    @Test
    fun `已下发时用退出余量 避免边界抖动`() {
        val range = 32.0
        val exit = VirtualRange.exitDistance(range)
        assertTrue(exit > range, "退出距离必须严格大于进入距离，否则迟滞不存在")

        // 关键场景：已下发 + 距离落在 (进入, 退出] 之间 → 必须**保留**，不许销毁
        val inBand = (range + (exit - range) / 2.0)
        assertFalse(
            VirtualRange.shouldSend(false, inBand * inBand, range),
            "同一位置在未下发视角下已经超出进入距离",
        )
        assertTrue(
            VirtualRange.shouldSend(true, inBand * inBand, range),
            "但已经下发时必须保留 —— 这就是迟滞带",
        )

        // 超出退出距离才允许销毁
        assertFalse(
            VirtualRange.shouldSend(true, (exit + 0.001) * (exit + 0.001), range),
            "超过退出距离必须销毁",
        )
    }

    @Test
    fun `迟滞不会放大到离谱 也不会把零或NaN当有效距离`() {
        val range = 64.0
        // 余量比例有上界：64 格时退出距离必须仍在这个量级内（不是 ×2 之类的“保险值”）
        assertTrue(
            VirtualRange.exitDistance(range) <= range * 1.25,
            "退出余量必须是小比例补充，不能变成两倍范围（那样实体永远不回收）",
        )
        assertEquals(1.0, VirtualRange.enterDistance(0.0), "viewRange=0 必须收敛成 1 格，不能是死区")
        assertEquals(1.0, VirtualRange.enterDistance(Double.NaN), "NaN 不能当成有效距离")
        assertFalse(VirtualRange.shouldSend(false, Double.NaN, range), "NaN 距离必须判为不下发")
    }

    // ── teleport 同值短路 ───────────────────────────────────────────────

    @Test
    fun `位置朝向世界全同才算同值`() {
        val at = Location(null, 10.0, 64.0, -3.0, 90f, 12.5f)
        assertTrue(VirtualDisplay.samePose(at, at.clone()), "同一份坐标的拷贝必须判为同值")

        assertTrue(VirtualDisplay.samePose(at, at.clone().also { it.yaw = 90f }))
        assertFalse(
            VirtualDisplay.samePose(at, at.clone().also { it.yaw = 90.0001f }),
            "yaw 变了就不算同值：朝向是插值输入，不能被吞掉",
        )
        assertFalse(VirtualDisplay.samePose(at, at.clone().also { it.pitch = 0f }), "pitch 变了算变")
        assertFalse(VirtualDisplay.samePose(at, at.clone().also { it.y = 64.0001 }), "坐标变了算变")
    }

    @Test
    fun `NaN 坐标不会被判成同值`() {
        val a = Location(null, Double.NaN, 64.0, 0.0)
        assertFalse(
            VirtualDisplay.samePose(a, a.clone()),
            "NaN != NaN，所以必须判为「变了」——安全方向是发出去，而不是静默吞掉",
        )
    }

    // ── flush 计划：先观众、再编码 ──────────────────────────────────────

    @Test
    fun `没有观众时一个实体都不编码`() {
        val plan = VirtualFramePlan.plan(
            dirty = linkedMapOf(1 to linkedSetOf(VirtualMetadata.Slot.TRANSLATION)),
            shown = emptyMap(),
        )
        assertTrue(plan.targets.isEmpty(), "无观众时不能产出任何编码目标：${plan.targets.size}")
        assertEquals(listOf(1), plan.skippedNoViewer, "必须明确报出「因无观众被跳过」")
        assertTrue(plan.batches.isEmpty(), "没人收就不该有任何发送批次")
    }

    @Test
    fun `同实体同 tick 只产出一个目标`() {
        // markDirty 用的是 Set：同一 tick 先写 TRANSLATION 再写 SCALE，落到这里是一个 entry
        val slots = linkedSetOf(VirtualMetadata.Slot.TRANSLATION, VirtualMetadata.Slot.SCALE)
        val plan = VirtualFramePlan.plan(
            dirty = linkedMapOf(7 to slots),
            shown = mapOf(alice to setOf(7), bob to setOf(7)),
        )
        assertEquals(1, plan.targets.size, "一帧最多 1 个 metadata：不能出现两个同 id 目标")
        val target = plan.targets.single()
        assertEquals(7, target.entityId)
        assertEquals(slots, target.slots, "槽位必须是合并后的最终集合")
        assertEquals(2, target.viewers.size)
        assertEquals(listOf(7), plan.batches[alice])
        assertEquals(listOf(7), plan.batches[bob])
    }

    @Test
    fun `空槽位实体被跳过而不是编码空包`() {
        val plan = VirtualFramePlan.plan(
            dirty = linkedMapOf(3 to emptySet<VirtualMetadata.Slot>()),
            shown = mapOf(alice to setOf(3)),
        )
        assertTrue(plan.targets.isEmpty(), "槽位为空就没有可编码的字段")
        assertEquals(listOf(3), plan.skippedEmpty)
        assertTrue(plan.skippedNoViewer.isEmpty(), "这不是「无观众」，不能混为一谈")
    }

    @Test
    fun `私有观众只收自己的实体 且批次顺序跟随脏表顺序`() {
        val plan = VirtualFramePlan.plan(
            dirty = linkedMapOf(
                5 to linkedSetOf(VirtualMetadata.Slot.LEFT_ROTATION),
                9 to linkedSetOf(VirtualMetadata.Slot.TEXT),
                2 to linkedSetOf(VirtualMetadata.Slot.SCALE),
            ),
            // alice 只收 5 与 2；bob 只收 9；carol 什么都没收（不能凭空塞给她）
            shown = mapOf(alice to setOf(5, 2), bob to setOf(9), carol to emptySet()),
        )
        assertEquals(listOf(5, 9, 2), plan.targets.map { it.entityId }, "targets 必须保持脏表插入顺序")
        assertEquals(listOf(5, 2), plan.batches[alice])
        assertEquals(listOf(9), plan.batches[bob])
        assertFalse(plan.batches.containsKey(carol), "没有已下发记录的玩家绝不能出现在批次里")
    }

    @Test
    fun `观众已下线时实体仍然算有观众 交给 flush 清理`() {
        // shown 里留着已离线玩家的记录（quit 事件可能还没跑到这里）。
        // 计划层必须**照常**产出目标：清理由 flush 在发送时发现 getPlayer==null 再做，
        // 否则「玩家刚好在下发瞬间离线」会让实体状态永久停更。
        val plan = VirtualFramePlan.plan(
            dirty = linkedMapOf(4 to linkedSetOf(VirtualMetadata.Slot.TRANSLATION)),
            shown = mapOf(alice to setOf(4)),
        )
        assertEquals(1, plan.targets.size)
        assertEquals(listOf(4), plan.batches[alice])
    }

    // ── 诊断：有界 + 真实 ───────────────────────────────────────────────

    @Test
    fun `计数维度是固定枚举 不随实体数增长`() {
        val before = VirtualDiagnostics.snapshot()

        // 不管写入多少次、涉及多少个"实体"，诊断表的键集合大小都不变
        repeat(50) {
            VirtualDiagnostics.inc(VirtualDiagnostics.Counter.ENCODE)
            VirtualDiagnostics.inc(VirtualDiagnostics.Counter.ENCODE_SKIP_NO_VIEWER)
            VirtualDiagnostics.incBuild(VirtualDiagnostics.PacketKind.METADATA)
        }

        val after = VirtualDiagnostics.snapshot()
        assertEquals(
            VirtualDiagnostics.Counter.entries.size, after.counters.size,
            "计数的键必须恒等于枚举大小（按 label/结构 id 分表就会无界增长）",
        )
        assertEquals(
            VirtualDiagnostics.PacketKind.entries.size, after.builds.size,
            "建包分解只有 4 个生产者",
        )
        assertEquals(
            50L, after[VirtualDiagnostics.Counter.ENCODE] - before[VirtualDiagnostics.Counter.ENCODE],
        )
        assertEquals(
            50L,
            after.buildsOf(VirtualDiagnostics.PacketKind.METADATA) -
                before.buildsOf(VirtualDiagnostics.PacketKind.METADATA),
            "按生产者分解必须和 incBuild 次数一致",
        )
        assertEquals(
            50L,
            after[VirtualDiagnostics.Counter.PACKET_BUILD] -
                before[VirtualDiagnostics.Counter.PACKET_BUILD],
            "incBuild 必须同时推进总建包数（否则两套计数会互相矛盾）",
        )
    }

    @Test
    fun `扇出统计记录真实投递次数与峰值`() {
        val before = VirtualDiagnostics.snapshot()
        VirtualDiagnostics.observeFanout(3)
        VirtualDiagnostics.observeFanout(9)
        VirtualDiagnostics.observeFanout(0) // 无效值必须被忽略，不能污染峰值
        val after = VirtualDiagnostics.snapshot()

        assertEquals(12L, after.fanoutTotal - before.fanoutTotal, "扇出总和 = 各玩家包数之和")
        assertEquals(2L, after.fanoutSamples - before.fanoutSamples, "0 不算一次采样")
        assertTrue(
            after.fanoutMax >= 9,
            "峰值必须至少是最大的那次投递（当前=${after.fanoutMax}）",
        )
    }

    @Test
    fun `同步与发送是两个独立计数`() {
        // 「实际包数」和「flush 次数」必须分开：一个包一次 flush 时两者相等，
        // 但批量路径上 flush 会显著少于包数 —— 合成一个数就看不出批处理到底有没有生效。
        val before = VirtualDiagnostics.snapshot()
        VirtualDiagnostics.inc(VirtualDiagnostics.Counter.SEND, 5L)
        VirtualDiagnostics.inc(VirtualDiagnostics.Counter.FLUSH, 1L)
        val after = VirtualDiagnostics.snapshot()
        assertEquals(5L, after[VirtualDiagnostics.Counter.SEND] - before[VirtualDiagnostics.Counter.SEND])
        assertEquals(1L, after[VirtualDiagnostics.Counter.FLUSH] - before[VirtualDiagnostics.Counter.FLUSH])
    }

    // ── 生产者归因：有界矩阵 + 结构前缀回填 ─────────────────────────────

    @Test
    fun `生产者归因矩阵是固定枚举 不随实体数增长`() {
        val before = VirtualDiagnostics.snapshot()

        // 无论有多少实体、写多少次，矩阵的行/列数都恒等于两个枚举的大小
        repeat(30) {
            VirtualDiagnostics.observeProducer(
                VirtualProducer.GEAR, VirtualDiagnostics.Metric.ENTITY_UPDATE,
            )
            VirtualDiagnostics.observeProducer(
                VirtualProducer.ARM, VirtualDiagnostics.Metric.METADATA_DELIVERY,
            )
        }
        val after = VirtualDiagnostics.snapshot()

        assertEquals(
            VirtualProducer.entries.size, after.producers.size,
            "外层键必须是完整的生产者枚举（按 label/结构 id 建 map 就会无界增长）",
        )
        assertTrue(
            after.producers.values.all { it.size == VirtualDiagnostics.Metric.entries.size },
            "内层键必须是完整的指标枚举",
        )
        assertEquals(
            30L,
            after.producer(VirtualProducer.GEAR, VirtualDiagnostics.Metric.ENTITY_UPDATE) -
                before.producer(VirtualProducer.GEAR, VirtualDiagnostics.Metric.ENTITY_UPDATE),
            "齿轮的实体更新计数必须按真实调用累加",
        )
        assertEquals(
            30L,
            after.producer(VirtualProducer.ARM, VirtualDiagnostics.Metric.METADATA_DELIVERY) -
                before.producer(VirtualProducer.ARM, VirtualDiagnostics.Metric.METADATA_DELIVERY),
            "机械臂的投递计数必须按真实调用累加",
        )
    }

    @Test
    fun `结构前缀只认实码里的 arm 与 windmill 其余归其他`() {
        // 前缀取自实码：ArmAnimator → "arm@world:x,y,z"，WindmillSailRender → "windmill@world:x,y,z"
        assertEquals(VirtualProducer.ARM, VirtualProducer.fromStructureId("arm@world:1,2,3"))
        assertEquals(VirtualProducer.WINDMILL, VirtualProducer.fromStructureId("windmill@world:1,2,3"))
        assertEquals(
            VirtualProducer.OTHER, VirtualProducer.fromStructureId("gear@world:1,2,3"),
            "认不出的结构必须落到 OTHER —— 不许按结构名猜生产者",
        )
        assertEquals(VirtualProducer.OTHER, VirtualProducer.fromStructureId("arm"))
        assertEquals(VirtualProducer.OTHER, VirtualProducer.fromStructureId(""))
    }

    @Test
    fun `未标注的实体默认是 OTHER 不会被算到别人头上`() {
        val display = VirtualDisplay(
            kind = VirtualDisplayKind.ITEM,
            uniqueId = UUID.randomUUID(),
            initialLocation = Location(null, 0.0, 0.0, 0.0),
        )
        assertEquals(
            VirtualProducer.OTHER, display.producer,
            "默认必须是 OTHER：诊断不能把未标注的实体算给任何具体模块",
        )
        display.producer = VirtualProducer.GEAR
        assertEquals(VirtualProducer.GEAR, display.producer)
    }

    // ── 静止 = 0 更新（值版本闸门）──────────────────────────────────────

    @Test
    fun `同值变换写入不推进值版本 静止时不会产生任何元数据`() {
        // 这条是"静止齿轮箱停转后计数不增长"在**值层面**的可测形式：
        // 脏标记只由 setter 的值比较产生，值版本只在真的标脏时 +1，而整包缓存与
        // 帧内编码都挂在值版本上。所以只要调用方写的是**同一个姿态**，
        // 哪怕它每 tick 都无条件写一遍，也不会产生 ENTITY_UPDATE / 任何包。
        val display = VirtualDisplay(
            kind = VirtualDisplayKind.ITEM,
            uniqueId = UUID.randomUUID(),
            initialLocation = Location(null, 0.0, 0.0, 0.0),
        )
        val pose = org.bukkit.util.Transformation(
            Vector3f(1f, 2f, 3f),
            Quaternionf().rotationY(0.5f),
            Vector3f(1f, 1f, 1f),
            Quaternionf(),
        )

        display.transformation = pose
        val afterFirst = display.valueVersion
        assertTrue(afterFirst > 0L, "第一次写入真变化必须推进值版本")

        // 每 tick 都写一遍**等价**姿态（新实例、同分量）：不得再推进
        repeat(5) {
            display.transformation = org.bukkit.util.Transformation(
                Vector3f(1f, 2f, 3f),
                Quaternionf().rotationY(0.5f),
                Vector3f(1f, 1f, 1f),
                Quaternionf(),
            )
        }
        assertEquals(
            afterFirst, display.valueVersion,
            "同值变换必须短路：否则静止结构会每 tick 白编码一次元数据",
        )

        // 一次真变化必须能穿透（避免把"静止"写成"永不更新"）
        display.transformation = org.bukkit.util.Transformation(
            Vector3f(1f, 2f, 3.5f),
            Quaternionf().rotationY(0.5f),
            Vector3f(1f, 1f, 1f),
            Quaternionf(),
        )
        assertTrue(display.valueVersion > afterFirst, "真变化必须推进值版本")
    }

    // ── 可变载荷：写读都必须给副本 ──────────────────────────────────────

    @Test
    fun `方块的写入与读取都不泄露内部可变状态`() {
        val input = fakeBlock("minecraft:oak_stairs[facing=north]")
        val display = VirtualDisplay(
            kind = VirtualDisplayKind.BLOCK,
            uniqueId = UUID.randomUUID(),
            initialLocation = Location(null, 0.0, 0.0, 0.0),
        )
        display.block = input

        // ① 写完再原地改入参：内部快照必须不受影响（否则会"没标脏却变了"）
        input.mutate("minecraft:oak_stairs[facing=south]")
        assertEquals(
            "minecraft:oak_stairs[facing=north]",
            display.block.getAsString(),
            "setter 必须存副本：调用方原地改 BlockData 不能穿透到内部状态",
        )

        // ② 改 getter 拿到的对象：同样不能穿透（否则绕过脏标记，客户端永久停在旧值）
        display.block.mutate("minecraft:stone")
        assertEquals(
            "minecraft:oak_stairs[facing=north]",
            display.block.getAsString(),
            "getter 必须给副本：调用方就地改返回的 BlockData 不能改到内部状态",
        )
    }

    @Test
    fun `方块同状态重设被短路 真变化才标脏`() {
        val display = VirtualDisplay(
            kind = VirtualDisplayKind.BLOCK,
            uniqueId = UUID.randomUUID(),
            initialLocation = Location(null, 0.0, 0.0, 0.0),
        )
        display.block = fakeBlock("state:a")

        val before = VirtualDiagnostics.get(VirtualDiagnostics.Counter.BLOCK_SKIP_SAME)
        // 同状态、但是**另一个实例**：必须按状态判等，不能按引用（比引用会把真变化判成没变）
        display.block = fakeBlock("state:a")
        assertEquals(
            before + 1,
            VirtualDiagnostics.get(VirtualDiagnostics.Counter.BLOCK_SKIP_SAME),
            "同状态重设必须短路（同值不发包），且必须按状态而不是引用比较",
        )

        // 真变化不能被吞掉
        display.block = fakeBlock("state:b")
        assertEquals("state:b", display.block.getAsString(), "状态真的变了必须落进内部快照")
        assertEquals(
            before + 1,
            VirtualDiagnostics.get(VirtualDiagnostics.Counter.BLOCK_SKIP_SAME),
            "真变化不能计入「短路」",
        )
    }

    // ── id 归还屏障：迟到的 destroy 不能杀掉复用同 id 的新实体 ────────────

    @Test
    fun `destroy 未执行完之前 旧 id 绝不回到池里`() {
        // 这条用**真实的** VirtualEntityIdPool + DestroyBarrier（生产用的是同两个类型），
        // 按父级指出的交错顺序复现「已运行的 reconcile 绕过队列」：
        //
        //   1. 玩家 P 的区域任务里 reconcile 正在跑（算完目标集合、暂停在 add 循环前）
        //   2. 另一线程 detach：提交 destroy 任务（排队，尚未执行）——此时**不归还 id**
        //   3. 另一线程新建实体并 allocate
        //   4. reconcile 恢复：displays[id] 命中……能不能命中新实体，取决于第 3 步拿到了什么 id
        //
        // 只要第 3 步拿不到旧 id，第 4 步的同步 spawn 就不可能被旧的 destroy 抹掉。
        val pool = VirtualEntityIdPool()
        val barrier = DestroyBarrier()

        val oldId = pool.allocate()                       // 旧实体
        val ticket = barrier.begin(oldId, listOf(alice))  // detach 开票（destroy 尚未执行）

        assertEquals(
            oldId, ticket.entityId,
            "票必须绑定旧 id，归还时机才可能正确",
        )
        // 第 3 步：此刻新建实体
        val newId = pool.allocate()
        assertTrue(
            newId != oldId,
            "destroy 还没执行完就把 id 归还 → 新实体会复用同一个 id，" +
                "随后队列里的旧 destroy 会把新实体抹掉。实际拿到：new=$newId old=$oldId",
        )

        // destroy 任务真正执行完 → 签收 → 此时才允许归还
        assertTrue(barrier.ack(ticket, alice), "唯一一次签收必须结清")
        pool.release(ticket.entityId)
        assertEquals(
            oldId,
            pool.allocate(),
            "结清之后旧 id 才回到池里（LIFO），这里才允许被复用",
        )
    }

    @Test
    fun `引用计数 多观众逐个签收 只在最后一次结清`() {
        val barrier = DestroyBarrier()
        val ticket = barrier.begin(77, listOf(alice, bob, carol))

        assertFalse(barrier.ack(ticket, alice), "3 个观众只签收了 1 个，不能结清")
        assertFalse(barrier.ack(ticket, bob), "2/3 也不能结清")
        assertEquals(1, ticket.remaining, "还剩 1 个观众没签收")
        assertFalse(ticket.isSettled, "还有人没签收时票不能是结清状态")
        assertTrue(barrier.ack(ticket, carol), "最后一个签收才结清（id 只在这里归还）")
        assertTrue(ticket.isSettled, "结清后标志必须为 true")
        assertEquals(0, ticket.remaining)
    }

    @Test
    fun `同一观众重复签收只算一次 否则票会提前归零`() {
        val barrier = DestroyBarrier()
        val ticket = barrier.begin(5, listOf(alice, bob))

        // 场景：区域任务真的跑完了（ack），退出事件也替他签收（再 ack）——
        // 若按次数扣，两次 ack 会让票在 bob 还没签收时就归零 → id 提前归还 → 迟到 destroy 杀新实体。
        assertFalse(barrier.ack(ticket, alice), "还有 bob 没签收")
        assertFalse(barrier.ack(ticket, alice), "alice 重复签收不能再扣一次")
        assertEquals(1, ticket.remaining, "重复签收不得减少待签收人数")
        assertTrue(barrier.ack(ticket, bob), "bob 签收后才结清")
    }

    @Test
    fun `结清之后迟到的签收与放弃都不会二次归还`() {
        val barrier = DestroyBarrier()

        // 场景 A：正常结清后，迟到的回调又签收一次
        val a = barrier.begin(1, listOf(alice))
        assertTrue(barrier.ack(a, alice))
        assertFalse(barrier.ack(a, alice), "结清后的重复签收必须返回 false —— 否则会二次 release 同一个 id")
        assertFalse(barrier.retire(a), "结清后再放弃也必须返回 false")

        // 场景 B：停用时先放弃，之后迟到的回调再签收
        val b = barrier.begin(2, listOf(alice, bob))
        assertTrue(barrier.retire(b), "停用时放弃即结清")
        assertFalse(barrier.ack(b, alice), "放弃之后迟到的签收不能再结清一次")
        assertFalse(barrier.ack(b, bob))
        assertFalse(barrier.retire(b))
    }

    @Test
    fun `观众离线或退出 视为完成 不会把票卡住`() {
        val barrier = DestroyBarrier()
        val ticket = barrier.begin(9, listOf(alice, bob))

        // alice 退出 → quit 路径替他签收（客户端重连会重建实体表，不存在残留）
        assertFalse(barrier.ack(ticket, alice), "离线视为完成，但 bob 还没签收，不能结清")
        assertTrue(barrier.ack(ticket, bob), "bob 的任务执行完就结清")
        assertTrue(ticket.isSettled)
    }

    // ── 假 BlockData（不需要服务端）──────────────────────────────────────

    /**
     * 一个**可变**的假 `BlockData`：只实现本模块真正用到的 4 个方法
     * （`getAsString` / `matches` / `clone` / `equals`），其余返回默认值。
     *
     * 用动态代理而不是手写实现接口：`BlockData` 的方法集合随 Bukkit 版本增删，
     * 手写会让测试在升级时编译失败，而这里只想验证"写读是否都给了副本"。
     */
    private inner class MutableFakeBlock(var state: String) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? =
            when (method.name) {
                "getAsString" -> state
                "clone" -> fakeBlock(state)
                "matches", "equals" -> (args?.getOrNull(0) as? BlockData)?.getAsString() == state
                "hashCode" -> state.hashCode()
                "toString" -> "FakeBlockData($state)"
                "isSupported" -> true
                "isPlaced" -> false
                else -> if (method.returnType == java.lang.Boolean.TYPE) false else null
            }
    }

    private fun fakeBlock(state: String): BlockData = Proxy.newProxyInstance(
        BlockData::class.java.classLoader,
        arrayOf(BlockData::class.java),
        MutableFakeBlock(state),
    ) as BlockData

    /** 原地改这个假方块的状态（模拟 `Directional#setFacing` 这类可变写）。 */
    private fun BlockData.mutate(newState: String) {
        (Proxy.getInvocationHandler(this) as MutableFakeBlock).state = newState
    }
}
