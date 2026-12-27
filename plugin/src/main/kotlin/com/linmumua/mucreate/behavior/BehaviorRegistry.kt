package com.linmumua.mucreate.behavior

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 方块 id → 行为的注册表。
 *
 * 两级查找（口径固定，勿随意调换）：
 * 1. 显式表 [byId]：`ids` 里逐个列举过的 id 直接命中，O(1)；
 * 2. 规则表 [behaviors]：按注册顺序逐个问 [BlockBehavior.matches]，
 *    给 `*_seat` 这类按命名规律生效的行为兜底。
 *
 * 优先级由**注册顺序**决定，显式表只是快路径：登记时若某个 id 已被先前的行为
 * 认领（不管是显式列举还是规则命中），后登记者不会再把它塞进显式表。
 * 这样「先注册功能行为、最后注册装饰兜底」就能保证 `black_seat` 归座椅行为，
 * 而不是被拿到完整家具清单的装饰行为按显式表抢走。
 *
 * 线程安全：行为查找会被任意 region 线程调用（玩家右键），
 * 注册只发生在 enable 期，但仍用并发容器，避免「注册后立刻有玩家右键」的可见性问题。
 *
 * @author linmumua
 */
class BehaviorRegistry {

    private val behaviors = CopyOnWriteArrayList<BlockBehavior>()
    private val byId = ConcurrentHashMap<String, BlockBehavior>()

    /** 登记一个行为：它的 [BlockBehavior.ids] 会进显式表，同时进入规则表。 */
    fun register(behavior: BlockBehavior) {
        // 先登记的行为拥有已认领的 id：后登记者（典型是拿到完整家具清单的装饰兜底）
        // 不能靠"显式列举"把前面按规则生效的功能行为挤掉。
        val earlier = behaviors.toList()
        behaviors.addIfAbsent(behavior)
        behavior.ids.forEach { id ->
            if (earlier.any { it.matches(id) }) return@forEach
            byId.putIfAbsent(id, behavior)
        }
    }

    /**
     * 查某个方块 id 对应的行为；没有任何行为认领则返回 null（由调用方走通用兜底）。
     *
     * 入参允许带命名空间（`create:cogwheel`），这里统一剥掉 —— 调用方拿到的
     * 往往是 CE 的完整 id，不应该让每个调用点各自去切字符串。
     */
    fun behaviorFor(blockId: String): BlockBehavior? {
        val id = blockId.substringAfter(':')
        byId[id]?.let { return it }
        return behaviors.firstOrNull { it.matches(id) }
    }

    /** 全部已注册的显式 id（用于统计/报告；规则型覆盖不在其中）。 */
    fun ids(): Set<String> = byId.keys.toSet()

    /** 已注册的行为个数。 */
    fun size(): Int = behaviors.size

    /** 已注册的行为快照（诊断用）。 */
    fun behaviors(): List<BlockBehavior> = behaviors.toList()
}
