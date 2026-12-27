package com.linmumua.mucreate.virtual

import java.util.UUID

/**
 * 「这个虚拟实体该发给谁」的策略。
 *
 * 对应现有代码的两类用法：
 * - `isVisibleByDefault = true`（机械、外壳、齿轮）→ [All]
 * - `isVisibleByDefault = false` + 逐个 `player.showEntity(...)`
 *   （放置预览、机械臂取放点、数值框）→ [Only]
 *
 * [None] 是 [Only] 的空集语义：实体已创建但谁都不发，
 * 之后可以逐个 [_Only.add] 补上 —— 这正是现有代码「先生成再 showEntity」的顺序。
 *
 * @author linmumua
 */
internal sealed interface VirtualVisibility {

    fun allows(player: UUID): Boolean

    /** 谁都能看见（仍受世界与可见距离约束，见 [VirtualEntityHub]）。 */
    data object All : VirtualVisibility {
        override fun allows(player: UUID): Boolean = true
    }

    /** 谁都不发；用来表达「创建了但先不显示」。 */
    data object None : VirtualVisibility {
        override fun allows(player: UUID): Boolean = false
    }

    /** 只发给白名单里的玩家。 */
    class Only(private val players: MutableSet<UUID> = LinkedHashSet()) : VirtualVisibility {
        override fun allows(player: UUID): Boolean = player in players

        fun add(player: UUID): Boolean = players.add(player)

        fun remove(player: UUID): Boolean = players.remove(player)

        fun snapshot(): Set<UUID> = LinkedHashSet(players)
    }
}

/**
 * 「已下发集合」与「目标集合」的差量。
 *
 * 单独提出来是因为它是可见性同步的**唯一**正确性所在：join / 换维度 / 走远走回来
 * 全都归结为「重算目标集合并取差」。纯函数，可直接单测。
 *
 * @author linmumua
 */
internal object VirtualSync {

    /**
     * @return `first` = 需要补发的 id，`second` = 需要销毁的 id
     */
    fun diff(current: Set<Int>, desired: Set<Int>): Pair<Set<Int>, Set<Int>> {
        val add = LinkedHashSet<Int>()
        for (id in desired) if (id !in current) add += id
        val remove = LinkedHashSet<Int>()
        for (id in current) if (id !in desired) remove += id
        return add to remove
    }
}

/**
 * 可见距离的**进入/退出迟滞**。
 *
 * ## 为什么必须有退出余量
 *
 * 收敛是"重算目标集合 + 取差"，而目标集合是按**距离**算的。若进入与退出用同一个
 * 半径，玩家站在边界上（走路、坐矿车、被活塞推、TPS 抖动导致一 tick 内坐标来回）时，
 * 目标集合会逐 tick 翻转 → 每翻转一次就是一对 destroy + spawn：
 * 客户端看到的是实体**反复闪烁**，而且这是最难在日志里看出来的一类问题
 * （每条日志都"正常"，只是次数爆炸）。
 *
 * 因此：
 * - **未下发**的实体按「进入距离」判定（就是 display 的 `viewRange` 换算值）；
 * - **已下发**的实体按「退出距离」= 进入距离 × (1 + [EXIT_MARGIN_RATIO]) 判定。
 *
 * 迟滞只放宽"保留"，从不放宽"首次发送"，所以不会让玩家看到本该看不见的东西
 * 超过 [EXIT_MARGIN_RATIO] 的比例（对 32 格是 4 格，对 64 格是 8 格）。
 *
 * 这是**逐 display** 的判定：结构（机械臂五件、风车各片帆）不需要另算"结构级 maxR"，
 * 每个成员按自己的 `viewRange` 进出即可，否则整组会被最远那件的半径绑住，
 * 近处成员无法提前回收。
 *
 * 纯函数、无 Bukkit 依赖，可直接单测。
 *
 * @author linmumua
 */
internal object VirtualRange {

    /** 退出余量比例（相对进入距离）。 */
    const val EXIT_MARGIN_RATIO = 0.125

    /** 进入距离：不小于 1 格（0 或负的 viewRange 只会让实体永远发不出去）。 */
    fun enterDistance(range: Double): Double {
        if (range.isNaN()) return 1.0
        return range.coerceAtLeast(1.0)
    }

    /** 退出距离：进入距离 + 余量。 */
    fun exitDistance(range: Double): Double = enterDistance(range) * (1.0 + EXIT_MARGIN_RATIO)

    /** 两点距离的平方（省一次开方；边界含等号）。 */
    fun distanceSqFrom(
        ax: Double, ay: Double, az: Double,
        bx: Double, by: Double, bz: Double,
    ): Double {
        val dx = ax - bx
        val dy = ay - by
        val dz = az - bz
        return dx * dx + dy * dy + dz * dz
    }

    /**
     * @param currentlyShown 该玩家**已经收着**这个实体（决定用进入还是退出距离）
     * @param distanceSq 玩家与实体距离的平方
     * @param range 进入距离（= [VirtualTransport.rangeOf]）
     */
    fun shouldSend(currentlyShown: Boolean, distanceSq: Double, range: Double): Boolean {
        if (distanceSq.isNaN()) return false
        val limit = if (currentlyShown) exitDistance(range) else enterDistance(range)
        return distanceSq <= limit * limit
    }
}
