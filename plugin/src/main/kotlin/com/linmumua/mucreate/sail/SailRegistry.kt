package com.linmumua.mucreate.sail

import java.util.concurrent.ConcurrentHashMap

/**
 * 已登记帆格的运行期缓存。
 *
 * ## 它不是真相
 *
 * 权威记录是**世界里的方块本身**（CE 方块 id = 颜色，`normal` 属性 = 法线）。
 * 这张表只是把"这一格是帆、是哪一色、朝哪面"缓存起来，让传动求解与风车装配
 * 不必每次都走 CE 查询。丢了可以重建（[SailCarrier.probe]），所以它**不持久化**。
 *
 * ## 谁会写它
 *
 * - [SailCarrier.place]：放置成功；
 * - [SailCarrier.remove]：拆除；
 * - 锁定监听器 / 风车收集在需要时用 [probeOrNull] 惰性补登记。
 *
 * ## 谁会读它
 *
 * - A3 风车：装配身份来源（新帆登记表 + 旧 CE 家具 + 支持的原版方块）；
 * - A7 预览：判断四邻格是否已被帆占住；
 * - A4 锁定监听器：高频事件里只查这张表（一次 map 查询，不碰 CE）。
 *
 * ## 线程
 *
 * 用 [ConcurrentHashMap]：写在拥有该格的区域线程上，读可能来自另一条线程
 * （传动求解、收集汇总）。单次读写原子，不需要额外加锁。
 *
 * @author linmumua
 */
object SailRegistry {

    private val cells = ConcurrentHashMap<String, SailState>()

    private fun key(world: String, x: Int, y: Int, z: Int): String = "$world|$x|$y|$z"

    /** 登记（或覆盖）一格帆。 */
    fun remember(world: String, state: SailState) {
        cells[key(world, state.x, state.y, state.z)] = state
    }

    /** 忘掉一格（拆除 / 结构失效）。 */
    fun forget(world: String, x: Int, y: Int, z: Int) {
        cells.remove(key(world, x, y, z))
    }

    /** 该格登记的帆；未登记返回 null。任意线程可调。 */
    fun stateAt(world: String, x: Int, y: Int, z: Int): SailState? = cells[key(world, x, y, z)]

    /** 该格是否已登记为帆。 */
    fun isSailCell(world: String, x: Int, y: Int, z: Int): Boolean = cells.containsKey(key(world, x, y, z))

    /**
     * 取该格的帆，未登记时用 [probe] 惰性补登记。
     *
     * 为什么要惰性补：重启后缓存是空的，而世界里已经摆好的帆必须能被识别
     * （否则风车数到 0 片帆、锁定监听器也管不到它们）。**不要**用"扫描整个区块
     * 的所有方块"来预热 —— 那是一次 16×16×世界高 的遍历；按事件/按需 probe 是
     * 一次 `BlockData` 类型判断加一次 CE 查询。
     *
     * @param probe 该格的只读查询（由调用方给出，因为它需要世界对象；
     *   返回 null 表示"不是帆"或"读不到"）
     */
    fun probeOrNull(world: String, x: Int, y: Int, z: Int, probe: () -> SailState?): SailState? {
        stateAt(world, x, y, z)?.let { return it }
        val found = probe() ?: return null
        remember(world, found)
        return found
    }

    /** 该世界里已登记的全部帆（快照，供风车装配遍历）。 */
    fun all(world: String): List<SailState> {
        val prefix = "$world|"
        return cells.entries.filter { it.key.startsWith(prefix) }.map { it.value }
    }

    /** 全部世界已登记数量（诊断用）。 */
    fun size(): Int = cells.size

    /** 清空（插件停用 / reload）。 */
    fun clear() {
        cells.clear()
    }
}
