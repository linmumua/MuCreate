package com.linmumua.mucreate.virtual

/**
 * 虚拟实体 ID 池：给「发包实体」分配客户端实体 ID。
 *
 * 为什么必须与真实实体 ID 分段：
 * 客户端用实体 ID 索引**同一张**实体表。一旦虚拟 ID 撞上某个真实实体，
 * 客户端就会把两个完全无关的东西当成同一个对象（假实体抢走真实体的位置/外观，
 * 或者被真实体的移动包拖着跑），表现为「有实体莫名乱跳 / 消失」，
 * 而且从服务端日志完全复现不出来。真实实体 ID 由各世界从 0 起自增
 * （`ServerLevel.ENTITY_COUNTER`），长期运行也远达不到 [BASE]（100 万），
 * 因此虚拟段从 [BASE] 起步即可确保与真实段不重叠。
 *
 * 并发：Folia 下多个区域线程会同时创建/销毁虚拟实体，所以
 * [allocate] / [release] / [isAllocated] 全部在同一把锁内完成。
 * 分配优先复用回收的 ID，避免长跑把水位推到无谓的高度。
 *
 * @author linmumua
 */
class VirtualEntityIdPool(private val base: Int = BASE) {

    private val lock = Any()

    /** 已回收、可复用的 ID（后进先出，最近释放的最先被拿回去）。 */
    private val free = ArrayDeque<Int>()

    /** 当前在用的 ID，用于挡住重复分配与重复回收。 */
    private val inUse = HashSet<Int>()

    /** 下一个**未使用过**的 ID；只增不减（回收走 [free]）。 */
    private var next = base

    /**
     * 分配一个虚拟实体 ID。
     *
     * @throws IllegalStateException 池已耗尽（[LIMIT]）
     */
    fun allocate(): Int = synchronized(lock) {
        val id = if (free.isNotEmpty()) {
            free.removeLast()
        } else {
            check(next <= LIMIT) { "虚拟实体 ID 池已耗尽（上限 $LIMIT）" }
            next++
        }
        inUse += id
        id
    }

    /**
     * 回收一个虚拟实体 ID，供后续 [allocate] 复用。
     *
     * 幂等：未分配过、或已经回收过的 ID 返回 `false`，不抛异常
     * （销毁路径常常重复触发，让它抛异常只会逼调用方到处吞异常）。
     */
    fun release(id: Int): Boolean = synchronized(lock) {
        if (!inUse.remove(id)) return@synchronized false
        free.addLast(id)
        true
    }

    /** 该 ID 当前是否处于已分配状态。 */
    fun isAllocated(id: Int): Boolean = synchronized(lock) { id in inUse }

    /** 当前在用的 ID 数量。 */
    val allocatedCount: Int get() = synchronized(lock) { inUse.size }

    /** 水位：已发放过的最大 ID + 1（只增不减），诊断/日志用。 */
    val highWater: Int get() = synchronized(lock) { next }

    /** 可回收的空位数（诊断用）。 */
    val freeCount: Int get() = synchronized(lock) { free.size }

    companion object {

        /**
         * 虚拟段起点。
         *
         * 100 万：真实实体 ID 是每世界各自从 0 起自增的计数，单个世界要累积到 100 万个
         * 实体 ID 才可能撞上（正常玩法下不可能），而 int 上限还剩 20 亿，够用。
         */
        const val BASE = 1_000_000

        /** 可用上界（留出 1 的余量，避免 `next++` 溢出成负数）。 */
        const val LIMIT = Int.MAX_VALUE - 1
    }
}
