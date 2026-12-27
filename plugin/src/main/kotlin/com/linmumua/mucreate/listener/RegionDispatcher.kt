package com.linmumua.mucreate.listener

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.plugin.Plugin

/**
 * Folia / Paper 统一的「在拥有该位置的线程上执行」适配层。
 *
 * 为什么必需（Folia 硬约束）：
 * - 生成/回收展示实体属于**区域数据**，只能在拥有该区块的 region 线程上做；
 *   在 global 线程（例如控制台执行命令）直接 spawn 会抛
 *   `IllegalStateException: Accessing region data from a non-region thread`；
 * - 区块卸载事件本身就在 region 线程上派发，此时直接调用即可，不必再调度；
 * - 非 Folia 端没有 RegionScheduler，退化为 Bukkit 主线程执行。
 *
 * @author linmumua
 */
object RegionDispatcher {

    /** Folia（含 MUCore 等分支）会存在这个类。 */
    private val folia: Boolean by lazy {
        runCatching {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer")
        }.isSuccess
    }

    val isFolia: Boolean get() = folia

    /**
     * 在「拥有 [location] 的线程」上执行 [task]。
     * Folia：走 RegionScheduler；Paper/Spigot：走主线程调度器。
     */
    fun runAt(plugin: Plugin, location: Location, task: Runnable) {
        if (!folia) {
            // 非 Folia：主线程直接跑；若已在主线程则立即执行，避免多一跳延迟
            if (Bukkit.isPrimaryThread()) task.run() else Bukkit.getScheduler().runTask(plugin, task)
            return
        }
        // Folia：交给区域调度器，由它决定该位置属于哪个 region 线程
        Bukkit.getRegionScheduler().execute(plugin, location, task)
    }

    /**
     * 当前线程是否已经是「拥有该位置」的线程。
     * 区块事件与玩家线程里调用时可跳过调度，减少一次排队。
     */
    fun ownsCurrentThread(location: Location): Boolean {
        if (!folia) return Bukkit.isPrimaryThread()
        return runCatching {
            Bukkit.isOwnedByCurrentRegion(location)
        }.getOrDefault(false)
    }

    /** 已在正确线程就直接跑，否则调度过去。 */
    fun runAtSmart(plugin: Plugin, location: Location, task: Runnable) {
        if (ownsCurrentThread(location)) task.run() else runAt(plugin, location, task)
    }

    /** 在拥有 [location] 的区域上延后 [delayTicks]（≥1）执行。 */
    fun runLaterAt(plugin: Plugin, location: Location, delayTicks: Long, task: Runnable) {
        val delay = delayTicks.coerceAtLeast(1L)
        if (folia) {
            Bukkit.getRegionScheduler().runDelayed(plugin, location, { task.run() }, delay)
        } else {
            Bukkit.getScheduler().runTaskLater(plugin, task, delay)
        }
    }

    /** 在拥有该玩家的区域上延后 [delayTicks] 执行。 */
    fun runLater(plugin: Plugin, player: org.bukkit.entity.Player, delayTicks: Long, task: Runnable) {
        if (folia) {
            Bukkit.getRegionScheduler().runDelayed(plugin, player.location, { task.run() }, delayTicks)
        } else {
            Bukkit.getScheduler().runTaskLater(plugin, task, delayTicks)
        }
    }
}
