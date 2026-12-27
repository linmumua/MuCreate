package com.linmumua.mucreate.machine.core

import java.util.concurrent.ConcurrentHashMap

/**
 * 加工进度的内存存储（按世界坐标）。
 *
 * ## 为什么只存内存、不落盘
 *
 * 进度是"这台机器正在处理的那一份物品走到几成"，语义上是**瞬时量**：
 * 重启后机器从头开始处理同一份输入，玩家看不出区别（输入物品还在原地）。
 * 真正不能丢的是**库存**（石磨里那叠物品），那部分由各机器自己在移除时掉落
 * （见 `MillstoneInventoryStore`），不靠这里。
 *
 * ## 线程
 *
 * 不同坐标可能属于不同 region 线程，所以必须用并发容器。
 * 同一坐标的读写恒在拥有它的那个 region 线程上（由 `RegionDispatcher` 保证），
 * 因此单个条目内部不需要再加锁。
 *
 * 文件名带 `Processing` 前缀：`machine.core` 是多个 agent 共用的包，
 * 前缀用来避免与别人的公共基类撞名。
 *
 * @author linmumua
 */
object ProcessingProgressStore {

    /**
     * 一次加工的进度。
     *
     * @param ticks 已累计的加工 tick 数
     * @param signature 当前处理对象的标识（输入物品种类等）。换了输入就要重新计时，
     *                  否则"把铁锭换成铜锭"会直接继承上一份的进度白捡产物。
     */
    data class Progress(val ticks: Int, val signature: String)

    private val map = ConcurrentHashMap<ProcessingKey, Progress>()

    /**
     * 推进一台机器的进度。
     *
     * @param signature 本次看到的输入标识；与上次不同则进度归零重新开始
     * @param deltaTicks 本次调度距上次的 tick 数
     * @param requiredTicks 完成所需总 tick（由 `ProcessingSpeed.durationTicks` 算出）
     * @return true 表示本次调用刚好跨过完成线（调用方应当产出产物并消耗输入）
     */
    fun advance(key: ProcessingKey, signature: String, deltaTicks: Int, requiredTicks: Int): Boolean {
        val prev = map[key]
        val base = if (prev == null || prev.signature != signature) 0 else prev.ticks
        val next = base + deltaTicks
        if (next >= requiredTicks) {
            map.remove(key)
            return true
        }
        map[key] = Progress(next, signature)
        return false
    }

    /** 当前进度（没有在加工时返回 null）。 */
    fun progressOf(key: ProcessingKey): Progress? = map[key]

    /** 清掉一台机器的进度（停转、被拆、输入清空时调用）。 */
    fun clear(key: ProcessingKey) {
        map.remove(key)
    }

    /** 清掉某个世界的全部进度（世界卸载时调用）。 */
    fun clearWorld(world: String) {
        map.keys.removeIf { it.world == world }
    }

    /** 全清（插件 disable）。 */
    fun clearAll() {
        map.clear()
    }

    /** 当前正在加工的机器数（诊断用）。 */
    val size: Int get() = map.size
}
