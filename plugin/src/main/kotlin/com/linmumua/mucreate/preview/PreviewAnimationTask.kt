package com.linmumua.mucreate.preview

import com.linmumua.mucreate.listener.RegionDispatcher
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import kotlin.math.sin

/**
 * 呼吸动画曲线（0.9 ↔ 0.8，周期 2 秒）。
 *
 * 单独抽成纯函数对象，便于单测直接验证取值范围与周期，
 * 不需要起服务器、也不依赖 Bukkit 类型。
 *
 * 为什么围绕 0.85 对称：0.85 是"比真实方块略小"的预览基准尺寸，
 * 上下各 0.05 的振幅正好覆盖需求里的 0.8 ~ 0.9，视觉上是轻微的"呼吸"而不是明显缩放。
 *
 * @author linmumua
 */
object PreviewAnimation {

    /** 基准缩放（0.8 与 0.9 的中心）。 */
    const val BASE_SCALE: Float = 0.85f

    /** 振幅：0.85 ± 0.05 = 0.8 ~ 0.9。 */
    const val AMPLITUDE: Float = 0.05f

    /** 一个完整呼吸周期（毫秒）。 */
    const val PERIOD_MILLIS: Long = 2_000L

    /** 理论最小缩放。 */
    const val MIN_SCALE: Float = BASE_SCALE - AMPLITUDE

    /** 理论最大缩放。 */
    const val MAX_SCALE: Float = BASE_SCALE + AMPLITUDE

    /**
     * 取某一时刻的缩放值。
     *
     * 用全局时钟而不是每个实体自己的计时器：同一玩家的预览在目标切换后
     * 仍保持同一呼吸相位，不会因为重建实体而"跳一下"。
     *
     * @param nowMillis 当前毫秒时刻（通常是 `System.currentTimeMillis()`）
     * @return 0.8 ~ 0.9 之间的缩放
     */
    fun scaleAt(nowMillis: Long): Float {
        // 先取模再转相位：避免长时间运行后 double 精度损失
        val phase = (nowMillis % PERIOD_MILLIS).toDouble() / PERIOD_MILLIS.toDouble()
        return BASE_SCALE + (sin(phase * 2.0 * Math.PI) * AMPLITUDE).toFloat()
    }
}

/**
 * 预览驱动任务：每 tick 对每个在线玩家做一次「手持物品 + 准星目标」检测，
 * 并在同一趟里推进呼吸动画。
 *
 * 为什么需要每 tick 轮询：Bukkit 没有"准星进入某个方块面"这类事件，
 * 而预览必须跟随视线实时移动。与悬停面板 / 放置引导共用同一套思路
 * （见 [com.linmumua.mucreate.hover.HoverTicker]）。
 *
 * 为什么检测与动画放在同一个任务里：两者都需要"玩家所在区域线程"，
 * 合成一趟可以少一次跨线程调度；而且动画只在预览存在时才写实体，
 * 没有预览的玩家只付出一次手持物品判断的代价。
 *
 * Folia 兼容：全局任务只负责遍历玩家（读 [Bukkit.getOnlinePlayers] 是安全的快照），
 * 所有玩家/实体/方块访问都派发到玩家所在区域线程。
 *
 * @author linmumua
 */
class PreviewAnimationTask(private val plugin: Plugin) {

    /** 调度句柄：Folia 与 Bukkit 返回不同接口，统一用 Any? 持有（同 HoverTicker）。 */
    private var task: Any? = null

    companion object {
        /** 已经报过的消息；预览每 tick 都跑，同一个失败原因只报一次，避免刷屏。 */
        private val warned: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** 同一条消息只发一次 warning。失败不能静默（之前是 fine 级别，日志里看不到）。 */
        fun warnOnce(plugin: Plugin, message: String) {
            if (warned.add(message)) plugin.logger.warning(message)
        }
    }

    /** 启动每 tick 任务；重复调用无副作用。 */
    fun start() {
        if (task != null) return
        task = if (RegionDispatcher.isFolia) {
            Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { _ ->
                tickAll()
            }, 1L, 1L)
        } else {
            Bukkit.getScheduler().runTaskTimer(plugin, Runnable { tickAll() }, 1L, 1L)
        }
        plugin.logger.info(
            "[preview] 放置预览已启用（每 tick 检测，folia=${RegionDispatcher.isFolia}）"
        )
    }

    /** 停止任务；不负责清理实体（由 [PlacementPreview.shutdown] 统一收）。 */
    fun stop() {
        runCatching {
            when (val running = task) {
                is org.bukkit.scheduler.BukkitTask -> running.cancel()
                is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> running.cancel()
                else -> Unit
            }
        }
        task = null
    }

    private fun tickAll() {
        val now = System.currentTimeMillis()
        for (player in Bukkit.getOnlinePlayers()) {
            tickPlayer(player, now)
        }
        // 兜底：回收这一轮没被任何玩家 tick 刷新到的预览（例如玩家所在区域线程停摆）
        PlacementPreview.purgeStale(now)
    }

    /** 单个玩家的一趟检测；玩家所在区域线程上执行。 */
    private fun tickPlayer(player: Player, now: Long) {
        RegionDispatcher.runAtSmart(plugin, player.location) {
            runCatching { PlacementPreview.tick(player, now) }
                .onFailure { warnOnce(plugin, "[preview] tick 失败: ${it.javaClass.simpleName}: ${it.message}") }
        }
    }
}
