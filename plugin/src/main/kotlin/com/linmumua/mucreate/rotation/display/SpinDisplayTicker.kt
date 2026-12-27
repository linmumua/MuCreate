package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.listener.RegionDispatcher
import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger

/**
 * 全局驱动：**一个**任务遍历所有 [SpinDisplay]，每 tick 把角度写进各自的实体。
 *
 * 为什么是「一个全局任务 + 按区域派发」而不是每个 display 各自一条调度：
 * - 角度必须用**同一个** tick 才同步（同 tick + 同转速 ⇒ 同角度，啮合的件才咬得住），
 *   单一驱动源最省心；
 * - Folia 下全局线程不能碰实体（区域数据），所以真正写变换的那一步经
 *   [RegionDispatcher.runAtSmart] 派发到该方块所属区域线程；
 *   非 Folia 端主线程本身就是「全局任务线程」，派发退化为**直接内联执行**，零额外开销。
 *
 * 规模提示（原型阶段的取舍）：每 tick 每个 display 派发一次任务，Folia 上这等于
 * 「每 tick 每件一个区域任务」。与悬停面板（hover/HoverTicker）同样的模式，几百件无压力；
 * 若将来上千件，可按区块/区域分组，一次任务批处理同区的一批 display（接口不变）。
 *
 * 与现有流程的关系：本类**不接入**任何现有调用链（放置、区块事件、命令都不碰），
 * 由调用方显式 [start] / [spawn] / [stop]。
 *
 * @author linmumua
 */
object SpinDisplayTicker {

    /** 托管的全部 display（写少读多：只在生成/移除时改，每 tick 全量遍历）。 */
    private val displays = CopyOnWriteArrayList<SpinDisplay>()

    @Volatile
    private var plugin: Plugin? = null

    @Volatile
    private var logger: Logger? = null

    /** 两套调度器返回不同接口（BukkitTask / ScheduledTask），统一用 Any? 持有。 */
    @Volatile
    private var task: Any? = null

    /** 是否已在运行。 */
    val isRunning: Boolean get() = task != null

    /** 当前托管的 display 数量。 */
    val size: Int get() = displays.size

    /** 当前全局 tick（未启动时返回 0）。 */
    fun currentTick(): Long = plugin?.server?.currentTick?.toLong() ?: 0L

    /**
     * 启动驱动任务（幂等）。应在插件启用时调用一次。
     *
     * @param plugin 宿主插件（调度器归属，同时用于取全局 tick）
     * @param logger 日志
     */
    fun start(plugin: Plugin, logger: Logger) {
        if (task != null) return
        this.plugin = plugin
        this.logger = logger
        task = if (RegionDispatcher.isFolia) {
            // Folia：全局区域调度器，每 tick 触发一次（全局线程不能碰实体，tickAll 内部再派发）
            Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { _ -> tickAll() }, 1L, 1L)
        } else {
            Bukkit.getScheduler().runTaskTimer(plugin, Runnable { tickAll() }, 1L, 1L)
        }
        logger.info("[spin] SpinDisplay 驱动已启动（每 tick，folia=${RegionDispatcher.isFolia}）")
    }

    /** 停止驱动并移除**全部**实体（插件停用 / 调试用）。 */
    fun stop() {
        runCatching {
            when (val t = task) {
                is org.bukkit.scheduler.BukkitTask -> t.cancel()
                is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> t.cancel()
                else -> Unit
            }
        }
        task = null
        removeAll()
        plugin = null
        logger = null
    }

    /**
     * 在锚点方块上生成一个自转展示，并纳入每 tick 更新。
     *
     * 内部按区域线程异步生成实体；返回的对象立刻可用（可以马上 [SpinDisplay.speed]）。
     *
     * @param key 标识（建议用锚点 label），只用于日志/诊断
     * @param world 世界
     * @param x/y/z 方块整数坐标（内部 +0.5 落到方块中心）
     * @return 句柄；未 [start] 时返回 null 并记一次警告（原型阶段不抛异常，避免拖垮调用方）
     */
    fun spawn(
        key: String,
        world: World,
        x: Int,
        y: Int,
        z: Int,
        item: ItemStack,
        axis: SpinAxis,
        degreesPerTick: Double,
        direction: Int = 1,
        phaseDegrees: Double = 0.0,
        base: Transformation? = null,
        yOffset: Double = 0.0,
        viewRange: Float = 1.0f,
    ): SpinDisplay? {
        val p = plugin
        val log = logger
        if (p == null || log == null) {
            Logger.getLogger("MuCreate").warning("[spin] SpinDisplayTicker 未 start，忽略生成请求：$key")
            return null
        }
        val display = SpinDisplay.create(
            plugin = p,
            logger = log,
            key = key,
            world = world,
            x = x,
            y = y,
            z = z,
            item = item,
            axis = axis,
            degreesPerTick = degreesPerTick,
            direction = direction,
            phaseDegrees = phaseDegrees,
            base = base,
            yOffset = yOffset,
            viewRange = viewRange,
        )
        displays += display
        return display
    }

    /** 纳入驱动（一般由 [spawn] 完成；已有 display 但被移除过时不要再加）。 */
    fun add(display: SpinDisplay) {
        if (!displays.contains(display)) displays += display
    }

    /** 停止驱动某个 display 并移除其实体。 */
    fun remove(display: SpinDisplay) {
        displays.remove(display)
        display.remove()
    }

    /** 只从驱动里摘掉、保留实体（例如上层要自己接管该实体）。 */
    fun detach(display: SpinDisplay) {
        displays.remove(display)
    }

    /** 移除全部 display 与实体。 */
    fun removeAll() {
        val snapshot = displays.toList()
        displays.clear()
        snapshot.forEach { runCatching { it.remove() } }
    }

    /** display 的只读视图（诊断 / 命令输出用）。 */
    fun snapshot(): List<SpinDisplay> = displays.toList()

    // ──────────────────────────────────────────────────────────────────
    // 每 tick
    // ──────────────────────────────────────────────────────────────────

    private fun tickAll() {
        val p = plugin ?: return
        // 同一个 tick 值发给所有 display：同转速的两个实例角度必然相同（啮合相位才不会漂）
        val tick = p.server.currentTick.toLong()
        for (d in displays) {
            if (d.isDead) {
                displays.remove(d)
                continue
            }
            d.pendingTick = tick
            if (!d.isSpawned) {
                // 还没生成（首帧 / 上次失败）：再试一次，失败次数超限会在内部标死
                d.ensureSpawned()
                continue
            }
            // 虚拟实体：setter 是纯内存写，任意线程可调用，直接内联省掉区域调度。
            // 真实实体（降级路径）：Folia 必须派发到该方块所属区域线程；非 Folia 直接内联执行。
            if (!d.needsRegionThread) {
                runCatching { d.tickTask.run() }
                continue
            }
            RegionDispatcher.runAtSmart(p, d.anchor, d.tickTask)
        }
    }
}
