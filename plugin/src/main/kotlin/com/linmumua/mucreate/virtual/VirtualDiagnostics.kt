package com.linmumua.mucreate.virtual

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 发包链路的**运行时计数**（编码 / 建包 / 发送 / flush / 观众扇出 / 排队延迟）。
 *
 * ## 为什么要单独一个计数器对象
 *
 * 本模块的优化全部是"少做重复工作"，而重复工作的量在**静态代码里看不出来**：
 * - 同一实体同一帧被几个观察者各编码一次？
 * - 整包缓存到底命中了没有？
 * - 一次 flush 里实际建了几个包、发了几个包、flush 了几次？
 * - 从"取脏槽位"到"玩家区域线程真的发出去"之间隔了多少时间（队列延迟）？
 *
 * 没有这些数就只能靠"感觉快了"下结论，那正是本工作包明确禁止的。
 *
 * ## 有界性（这条是硬约束，不是风格）
 *
 * 计数维度只有两种，**都是固定枚举**：
 * - [Counter]：事件种类，数量由枚举决定；
 * - [PacketKind]：包的生产者（spawn / metadata / teleport / destroy），4 个。
 *
 * 因此这里**没有**任何按实体 label、结构 id、玩家名索引的表：那些键的数量随
 * 实体/结构数无界增长，长期跑下去会把诊断自己变成内存泄漏。要看"某个具体实体
 * 为什么没发出去"，用 [VirtualDisplay.label] + `/mucreate virtualtest` 的逐行输出，
 * 不要往这里塞 map。
 *
 * ## 不要编造带宽
 *
 * 本类**只记本插件自己的动作次数**。一个 `ENTITY_METADATA` 里塞了几个 `DataValue`、
 * 每个占多少字节，取决于序列化实现，这里不猜、不换算、不给出 bytes 字段。
 * 真正要比较收益时看 [Snapshot.buildsOf] / [Snapshot.counters] 的**增量**，
 * 以及 [Snapshot.fanoutTotal]（**成功提交发送通道**的包次数，不是带宽也不是网络 ACK）。
 *
 * 计数用 [AtomicLong]：Folia 下多个区域线程会并发累加，热点路径不能加锁。
 *
 * @author linmumua
 */
internal object VirtualDiagnostics {

    /** 可累计的事件（固定枚举 = 有界）。 */
    enum class Counter {
        /** 调用了 [VirtualMetadata.encode]（含失败）。 */
        ENCODE,

        /** 编码失败（保留脏标记等下一帧重试）。 */
        ENCODE_FAIL,

        /**
         * 因为**本帧没有任何观众**而跳过编码的实体数。
         *
         * 这是「无观众编码闸门」的唯一证据：它的增量必须是 `ENCODE` 的零增量对应的那部分。
         * 跳过是无损的 —— 值已经写在 [VirtualDisplay] 上，下一位观众走
         * `spawn + fullSlots` 拿到的是最新姿态。
         */
        ENCODE_SKIP_NO_VIEWER,

        /** 构造了新的 NMS 包对象（这是真实开销所在）。 */
        PACKET_BUILD,

        /** 整包缓存命中，省掉了一次编码 + 建包。 */
        PACKET_CACHE_HIT,

        /** 整包缓存未命中（载荷/值版本变化）。 */
        PACKET_CACHE_MISS,

        /** 单包发送成功。 */
        SEND,

        /** 单包发送失败。 */
        SEND_FAIL,

        /** 一次按玩家批量发送（一个玩家一个任务）。 */
        SEND_BATCH,

        /** 显式 flush 次数（`Connection#flushChannel` 或末包 flush=true）。与 [SEND] 分开记。 */
        FLUSH,

        /** 生成包 SPAWN_ENTITY 下发次数。 */
        SPAWN,

        /** 销毁包 DESTROY_ENTITIES 下发次数。 */
        DESTROY,

        /** 传送包 ENTITY_TELEPORT 构造次数。 */
        TELEPORT,

        /** 同值传送被短路（不建包、不重排收敛）。 */
        TELEPORT_SKIP_SAME,

        /** 同值文本被短路。 */
        TEXT_SKIP_SAME,

        /** 同值方块被短路。 */
        BLOCK_SKIP_SAME,

        /** flush 时发现观众已离线，清掉它的「已下发集合」。 */
        VIEWER_OFFLINE_DROPPED,

        /** 整组帧提交成功。 */
        FRAME_COMMIT,

        /** 整组帧被守卫/预检拒绝。 */
        FRAME_REJECT,

        /** 帧水位因最后一名成员消失而回收。 */
        FRAME_WATERMARK_RECLAIM,
    }

    /**
     * **包类型**（不是 P6 生产者）。
     *
     * 名字容易误会，所以写清楚：这四个值是"造出来的是哪一类包"，用于回答
     * "建包开销花在 spawn 还是 metadata 还是 teleport/destroy 上"。
     * 它**不**表示是谁（齿轮 / 运动层 / 风车 / 机械臂…）产生的更新 ——
     * 那件事由 [VirtualProducer] × [Metric] 的固定矩阵承担。
     */
    enum class PacketKind {
        /** `SPAWN_ENTITY`。 */
        SPAWN,

        /** `ENTITY_METADATA`（逐帧差量包与完整包都算这里）。 */
        METADATA,

        /** `ENTITY_TELEPORT`。 */
        TELEPORT,

        /** `DESTROY_ENTITIES`。 */
        DESTROY,
    }

    /**
     * 按生产者汇总的**固定指标**（与 [VirtualProducer] 组成有界矩阵）。
     *
     * 只保留两条本轮验收真正需要的，且两条的口径都**只到"本插件做了什么"**：
     * - [ENTITY_UPDATE]：该生产者的实体**编码次数**（每实体每帧至多 1 次）。
     *   编码成功才计入；它证明"值真的变了、包真的建了"。
     * - [METADATA_DELIVERY]：该生产者的元数据包**成功提交到发送通道**的次数
     *   （逐包按 `sendBatch` 返回的成功前缀计数，`spawnFor` 只在两包都进通道时计 1）。
     *
     * **不是**网络 ACK、**不代表**客户端已渲染：两者都在"写进 channel"这一层就停。
     * 因此任务被取消（玩家退出/区域关停）时不会计入 —— 那些包根本没进通道。
     *
     * 不做 SPAWN / DESTROY 的逐生产者矩阵：本轮的验收问题是"动画更新与扇出花在谁身上"，
     * 首帧 spawn 与拆除是一次性动作，按包类型看总量已足够，多铺两维只会增加噪声。
     */
    enum class Metric {
        /** 编码次数：该生产者的 display 本帧被成功编码了。 */
        ENTITY_UPDATE,

        /** 成功提交发送通道：该生产者的元数据包真正交给了发送通道（非网络 ACK）。 */
        METADATA_DELIVERY,
    }

    private val counters = ConcurrentHashMap<Counter, AtomicLong>()

    /** 包构造次数，按**包类型**分解。 */
    private val builds = ConcurrentHashMap<PacketKind, AtomicLong>()

    /**
     * 生产者 × 指标 的有界汇总。
     *
     * 键只有 `VirtualProducer` 与 [Metric] 两个**固定枚举**，所以整张表的大小恒定
     * （不会随实体数、结构数、label 增长）。**不要**把它改成按 label / structureId 索引：
     * 那些键的数量是无界的，诊断会自己变成内存泄漏。
     */
    private val producerMetrics = ConcurrentHashMap<VirtualProducer, ConcurrentHashMap<Metric, AtomicLong>>()

    /** 排队延迟采样（纳秒）：总时长 / 样本数 / 峰值。 */
    private val latencyTotal = AtomicLong()
    private val latencyCount = AtomicLong()
    private val latencyMax = AtomicLong()

    /** 观众扇出：一个玩家一次 flush 实际收几个包。 */
    private val fanoutTotal = AtomicLong()
    private val fanoutSamples = AtomicLong()
    private val fanoutMax = AtomicLong()

    fun inc(counter: Counter, amount: Long = 1L) {
        if (amount == 0L) return
        counters.computeIfAbsent(counter) { AtomicLong() }.addAndGet(amount)
    }

    fun get(counter: Counter): Long = counters[counter]?.get() ?: 0L

    /** 记一次成功构造的包（按**包类型**分解），同时推进总的 [Counter.PACKET_BUILD]。 */
    fun incBuild(kind: PacketKind) {
        builds.computeIfAbsent(kind) { AtomicLong() }.incrementAndGet()
        inc(Counter.PACKET_BUILD)
    }

    /** 某个生产者（包类型）构造了多少个包。 */
    fun buildCount(kind: PacketKind): Long = builds[kind]?.get() ?: 0L

    /**
     * 记一次「某个生产者编码了一次实体更新 / 成功提交了一个包到发送通道」。
     *
     * @param producer 产生这次更新的模块（来自 `VirtualDisplay.producer`，每实体一个标记）
     * @param metric 固定指标，见 [Metric]
     */
    fun observeProducer(producer: VirtualProducer, metric: Metric, amount: Long = 1L) {
        if (amount == 0L) return
        producerMetrics
            .computeIfAbsent(producer) { ConcurrentHashMap() }
            .computeIfAbsent(metric) { AtomicLong() }
            .addAndGet(amount)
    }

    /** 某个生产者某项指标的值（诊断/测试用）。 */
    fun producerCount(producer: VirtualProducer, metric: Metric): Long =
        producerMetrics[producer]?.get(metric)?.get() ?: 0L

    /** 记一次"从组帧到现在"的排队延迟（纳秒）。 */
    fun observeQueueLatency(nanos: Long) {
        if (nanos < 0L) return
        latencyCount.incrementAndGet()
        latencyTotal.addAndGet(nanos)
        latencyMax.accumulateAndGet(nanos) { a, b -> if (a > b) a else b }
    }

    /**
     * 记一次「某个玩家这一帧实际收到几个包」。
     *
     * 这是**成功提交到发送通道**的包次数（包 × 观众），不是估算：它由 flush 里
     * 区域任务的包列表长度得出。扇出高说明"同一份包被很多玩家各发一次"，
     * 这是比"建包次数"更能反映带宽成本的一层。
     */
    fun observeFanout(packetsForOnePlayer: Int) {
        if (packetsForOnePlayer <= 0) return
        fanoutTotal.addAndGet(packetsForOnePlayer.toLong())
        fanoutSamples.incrementAndGet()
        fanoutMax.accumulateAndGet(packetsForOnePlayer.toLong()) { a, b -> if (a > b) a else b }
    }

    /** 平均排队延迟（毫秒）。 */
    fun averageQueueLatencyMillis(): Double {
        val count = latencyCount.get()
        if (count <= 0L) return 0.0
        return latencyTotal.get().toDouble() / count / 1_000_000.0
    }

    /** 峰值排队延迟（毫秒）。 */
    fun maxQueueLatencyMillis(): Double = latencyMax.get().toDouble() / 1_000_000.0

    /**
     * 一份**不受后续计数影响**的快照（给回归预算/验收用）。
     *
     * 两张 map 都按固定枚举填满（缺失项补 0），所以它们的 `size` 恒等于枚举大小 ——
     * 这是"诊断不会随实体数/结构数增长"的可断言形式。
     */
    class Snapshot internal constructor(
        /** 每个 [Counter] 的当前值（固定枚举，全部键都在）。 */
        val counters: Map<Counter, Long>,
        /** 每个 [PacketKind] 的构造次数（固定 4 个键，全部都在）。 */
        val builds: Map<PacketKind, Long>,
        /**
         * 生产者 × 指标（外层键 = [VirtualProducer] 全集，内层键 = [Metric] 全集）。
         *
         * 两层都是固定枚举，所以整张表的大小是常量 —— 这是"诊断不会随实体数增长"的
         * 可断言形式（测试直接断言两个 `size`）。
         */
        val producers: Map<VirtualProducer, Map<Metric, Long>>,
        /** 成功提交发送通道的包次数总和（包 × 观众；非网络 ACK）。 */
        val fanoutTotal: Long,
        /** 单玩家单帧的最大投递包数。 */
        val fanoutMax: Int,
        /** 扇出采样次数（= 排过任务的玩家帧数）。 */
        val fanoutSamples: Long,
        val queueLatencyAvgMillis: Double,
        val queueLatencyMaxMillis: Double,
    ) {
        operator fun get(counter: Counter): Long = counters[counter] ?: 0L

        /** 某个包类型构造了多少个包。 */
        fun buildsOf(kind: PacketKind): Long = builds[kind] ?: 0L

        /** 某个生产者某项指标的值。 */
        fun producer(producer: VirtualProducer, metric: Metric): Long =
            producers[producer]?.get(metric) ?: 0L
    }

    /** 取当前快照。 */
    fun snapshot(): Snapshot = Snapshot(
        counters = Counter.entries.associateWith { get(it) },
        builds = PacketKind.entries.associateWith { buildCount(it) },
        producers = VirtualProducer.entries.associateWith { producer ->
            Metric.entries.associateWith { metric -> producerCount(producer, metric) }
        },
        fanoutTotal = fanoutTotal.get(),
        fanoutMax = fanoutMax.get().toInt(),
        fanoutSamples = fanoutSamples.get(),
        queueLatencyAvgMillis = averageQueueLatencyMillis(),
        queueLatencyMaxMillis = maxQueueLatencyMillis(),
    )

    /** 一行摘要（`/mucreate virtualtest` 与交接诊断用）。 */
    fun line(): String = buildString {
        append("编码=${get(Counter.ENCODE)}")
        append(" 编码失败=${get(Counter.ENCODE_FAIL)}")
        append(" 无观众跳过=${get(Counter.ENCODE_SKIP_NO_VIEWER)}")
        append(" 建包=${get(Counter.PACKET_BUILD)}")
        append("（spawn=${buildCount(PacketKind.SPAWN)}")
        append(" 元数据=${buildCount(PacketKind.METADATA)}")
        append(" 传送=${buildCount(PacketKind.TELEPORT)}")
        append(" 销毁=${buildCount(PacketKind.DESTROY)}）")
        append(" 整包命中=${get(Counter.PACKET_CACHE_HIT)}")
        append(" 整包未命中=${get(Counter.PACKET_CACHE_MISS)}")
        append(" 发送=${get(Counter.SEND)}")
        append(" 发送失败=${get(Counter.SEND_FAIL)}")
        append(" 批量任务=${get(Counter.SEND_BATCH)}")
        append(" flush=${get(Counter.FLUSH)}")
        append(" spawn=${get(Counter.SPAWN)}")
        append(" destroy=${get(Counter.DESTROY)}")
        append(" teleport=${get(Counter.TELEPORT)}")
        append(" 同值跳过(传送/文本/方块)=${get(Counter.TELEPORT_SKIP_SAME)}/" +
            "${get(Counter.TEXT_SKIP_SAME)}/${get(Counter.BLOCK_SKIP_SAME)}")
        append(" 观众离线清理=${get(Counter.VIEWER_OFFLINE_DROPPED)}")
        append(" 扇出=${fanoutTotal.get()}/单帧峰${fanoutMax.get()}")
        append(" 生产者[")
        append(producerLine())
        append("]")
        append(" 帧提交=${get(Counter.FRAME_COMMIT)}")
        append(" 帧拒绝=${get(Counter.FRAME_REJECT)}")
        append(" 水位回收=${get(Counter.FRAME_WATERMARK_RECLAIM)}")
        append(" 排队延迟(ms)=均%.3f/峰%.3f".format(averageQueueLatencyMillis(), maxQueueLatencyMillis()))
    }

    /**
     * 生产者矩阵的一行摘要：`齿轮 更新/投递`。
     *
     * 只列有数据的生产者（顺序仍按枚举，固定），全空时给"无" —— 这样玩家不会看到
     * 一堆 0，也不会因为实体变多而让这一行变长（键是固定枚举）。
     */
    private fun producerLine(): String {
        val parts = ArrayList<String>(VirtualProducer.entries.size)
        for (producer in VirtualProducer.entries) {
            val updates = producerCount(producer, Metric.ENTITY_UPDATE)
            val deliveries = producerCount(producer, Metric.METADATA_DELIVERY)
            if (updates == 0L && deliveries == 0L) continue
            parts += "${producer.label} $updates/$deliveries"
        }
        return if (parts.isEmpty()) "无" else parts.joinToString(" ")
    }

    /** 清零（停用/重载后重新计数）。 */
    fun reset() {
        counters.clear()
        builds.clear()
        producerMetrics.clear()
        latencyTotal.set(0L)
        latencyCount.set(0L)
        latencyMax.set(0L)
        fanoutTotal.set(0L)
        fanoutSamples.set(0L)
        fanoutMax.set(0L)
    }
}
