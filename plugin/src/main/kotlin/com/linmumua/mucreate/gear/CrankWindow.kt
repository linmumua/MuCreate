package com.linmumua.mucreate.gear

import java.util.concurrent.ConcurrentHashMap

/**
 * 手摇曲柄的供能窗口：最后一次右键后先满速保持 [holdMillis]，再在 [decelMillis] 内线性减速到 0。
 *
 * 转速曲线（f = 当前转速 / 满速，t 为距最后一次右键的毫秒数）：
 * - `t ≤ hold`：f = 1（覆盖两次右键之间的间隔，持续右键时转速恒定）；
 * - `hold < t < hold + decel`：f = 1 - (t - hold) / decel（线性降速；角度是它的积分，表现为 ease-out）；
 * - 之后：f = 0，曲柄不再是动力源。
 *
 * 为什么单独抽出来：这条规则决定"停手后网络怎么停"，是玩家最直接能感知的行为；
 * 放在 TrackerRegistry 里要起 Bukkit 才能测。这里只依赖一个时钟函数，单测可以拨表。
 *
 * 线程：右键在玩家所在 region 线程，求解可能在别的 region 线程，所以用并发 map；
 * 每个键只存一个不可变 [Entry]，读写都是单次原子操作，不需要额外的锁。
 *
 * @param holdMillis 满速保持时长（config.yml 的 `crank-hold-seconds`）
 * @param decelMillis 减速时长（config.yml 的 `crank-decel-seconds`）
 * @param clock 当前时刻（毫秒，单调）；生产用 nanoTime 折算，单测注入
 * @author linmumua
 */
class CrankWindow(
    private val holdMillis: () -> Long,
    /** 默认 0：保持段结束即停（旧的"窗口到期骤停"行为）。 */
    private val decelMillis: () -> Long = { 0L },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    /**
     * 一次摇动的时间表（毫秒，[clock] 口径）。摇动时就把配置定下来，运行中改配置只影响之后的摇动。
     *
     * @property holdEnd 满速保持到此刻
     * @property stopAt 转速降到 0 的时刻（≥ holdEnd）
     */
    data class Entry(val holdEnd: Long, val stopAt: Long) {
        /** 时刻 [now] 的转速比例（0..1）。 */
        fun factorAt(now: Long): Double = when {
            now <= holdEnd -> 1.0
            now >= stopAt -> 0.0
            else -> (stopAt - now).toDouble() / (stopAt - holdEnd)
        }
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    /**
     * 摇一下：从现在起重新计满保持段 + 减速段（续摇不叠加，只刷新时间表）。
     *
     * @return 本次转速降到 0 的时刻，调用方据此排"停转后重算"
     */
    fun crank(key: String): Long {
        val now = clock()
        val hold = holdMillis().coerceAtLeast(0L)
        val decel = decelMillis().coerceAtLeast(0L)
        val entry = Entry(now + hold, now + hold + decel)
        entries[key] = entry
        return entry.stopAt
    }

    /** 该曲柄此刻是否还在出力（保持段或减速段）；已停的记录顺手清掉。 */
    fun isActive(key: String): Boolean = entryOf(key) != null

    /** 此刻的转速比例（0..1）；没摇过或已停为 0。 */
    fun factor(key: String): Double = entryOf(key)?.factorAt(clock()) ?: 0.0

    /** 仍在出力的时间表；已停返回 null 并清掉记录。 */
    fun entryOf(key: String): Entry? {
        val e = entries[key] ?: return null
        if (clock() < e.stopAt) return e
        entries.remove(key, e)
        return null
    }

    /** 转速降到 0 的时刻；不在出力时为 null。 */
    fun expiresAt(key: String): Long? = entryOf(key)?.stopAt

    /** 当前时刻（与 [Entry] 同口径），调用方换算成相对时长用。 */
    fun now(): Long = clock()

    /**
     * 同一网络里多个曲柄的合成时间表：取**最晚停下**的那个（时间表形状相同，最晚摇的那个
     * 在任何时刻转速都不低于其它曲柄，所以逐点取最大 = 取它）。
     *
     * @return 没有任何曲柄在出力时为 null
     */
    fun envelope(keys: Collection<String>): Entry? =
        keys.mapNotNull(::entryOf).maxWithOrNull(compareBy<Entry> { it.stopAt }.thenBy { it.holdEnd })

    /** 拆除曲柄时清掉记录。 */
    fun forget(key: String) {
        entries.remove(key)
    }
}
