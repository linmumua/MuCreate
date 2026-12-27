package com.linmumua.mucreate.windmill

import java.util.concurrent.ConcurrentHashMap

/**
 * 风车轴承 → 帆数的运行时缓存。
 *
 * ## 为什么要有这一层
 *
 * 传动网的求解（`TrackerRegistry.recomputeGearNetwork`）是**同步、频繁**的，
 * 而结构收集是**多波、跨 tick、跨 region**的（见 [WindmillStructureCollector]）。
 * 两者节奏完全不同，所以中间放一张缓存：求解器每轮只做一次 map 查询，
 * 收集器异步把结果写进来。
 *
 * ## 线程
 *
 * 用 [ConcurrentHashMap]：写在收集完成的那条区域线程上，读在重算传动网的那条线程上
 * （可能是另一条）。单次读写都是原子的，不需要额外加锁。
 *
 * ## 最重要的语义：**未知 = 不出力**
 *
 * [sailCount] 返回 `null` 表示"这台轴承的结构还没被收集过"。
 * 此时 [isDriving] 为 false，风车轴承在求解器里退化成"不出力的普通件"：
 *
 * - 它不会是 `sourceOf` 选中的源（[com.linmumua.mucreate.gear.GearNetwork] 只看 `isActiveSource`）；
 * - 它不会被计入容量（容量只算成功求解的活跃源）；
 * - 它落到负载分支，但 `GearType.WINDMILL_BEARING.demandSU == 0` ⇒ 需求贡献恰好为 0。
 *
 * 所以"还没收集"与"这个方块不存在"在求解上是**等价**的。
 * 这正是它可以在没有渲染、也没有收集触发器的阶段先接进传动网而不改变任何既有行为的原因。
 *
 * @author linmumua
 */
object WindmillSails {

    private val counts = ConcurrentHashMap<String, Int>()

    /** 缓存键：世界 + 坐标。 */
    private fun key(world: String, x: Int, y: Int, z: Int): String = "$world|$x|$y|$z"

    /** 记下一台风车轴承的帆数。 */
    fun remember(world: String, x: Int, y: Int, z: Int, sails: Int) {
        counts[key(world, x, y, z)] = sails
    }

    /** 忘掉一台（轴承被拆 / 结构变化时调用）。 */
    fun forget(world: String, x: Int, y: Int, z: Int) {
        counts.remove(key(world, x, y, z))
    }

    /** 清空（世界卸载 / 停用插件）。 */
    fun clear() {
        counts.clear()
    }

    /**
     * 已收集到的帆数；**尚未收集过返回 null**（语义见类注释，不等于 0）。
     */
    fun sailCount(world: String, x: Int, y: Int, z: Int): Int? = counts[key(world, x, y, z)]

    /**
     * 这台风车此刻是否应当出力。
     *
     * 两个条件都必需：结构已收集到，且帆数达到装配门槛（8 片）。
     * 不够 8 片就是 Create 的 `AssemblyException.notEnoughSails` —— 不装配、不转。
     */
    fun isDriving(world: String, x: Int, y: Int, z: Int): Boolean {
        val sails = sailCount(world, x, y, z) ?: return false
        return WindmillSpeed.isAssembled(sails)
    }

    /**
     * 这台风车此刻的输出转速（RPM，正数）；不出力返回 `null`。
     *
     * 转向（正 / 反）在 Create 里是轴承上的一个方向开关，本插件尚未实现，
     * 所以这里只给大小 —— 与 `baseRpm` 一贯的"正数"口径一致，
     * 反向由 `GearNetwork` 的 `reversed` 语义表达。
     */
    fun rpmOf(world: String, x: Int, y: Int, z: Int): Double? {
        val sails = sailCount(world, x, y, z) ?: return null
        if (!WindmillSpeed.isAssembled(sails)) return null
        return WindmillSpeed.rpmOf(sails).toDouble()
    }
}
