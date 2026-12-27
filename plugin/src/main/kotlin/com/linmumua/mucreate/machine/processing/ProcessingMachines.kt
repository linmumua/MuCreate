package com.linmumua.mucreate.machine.processing

import com.linmumua.mucreate.behavior.BehaviorRegistry
import com.linmumua.mucreate.machine.core.ProcessingProgressStore
import com.linmumua.mucreate.model.TrackerRegistry
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.world.WorldUnloadEvent
import org.bukkit.plugin.Plugin

/**
 * 加工类机器模块的唯一入口。
 *
 * 本模块给四台机器接上实际功能（在此之前它们只会转）：
 * - **粉碎轮** `crushing_wheel`：两轮同轴平行、相距 1 格、且两轮都在转时，
 *   中间那格的掉落物被粉碎，产物从下方掉出（方向不限，见 [CrushingWheelPairing]）；
 * - **石磨** `millstone`：右键放入 / 漏斗投入，转动时研磨，右键取产物
 *   （见 [MillstoneBehavior]、[MillstoneInventoryStore]）；
 * - **辊压机** `mechanical_press`：压下方容器内或下方方块上的掉落物；
 * - **搅拌器** `mechanical_mixer`：对下方容器 / 掉落物做多输入混合。
 *
 * 加工速度随转速提升：粉碎轮 / 压机 / 搅拌器按 [ProcessingSpeed]（时长 ∝ 1/RPM），
 * 石磨按自己的原版公式（[MillstoneRules]，每 tick 扣 |RPM|/16、夹 1..512）。
 * 配方来自代码内常量表（见 [ProcessingRecipes]）。
 *
 * ## 接线
 *
 * 在 `MuCreatePlugin.onEnable` 里，**在注册 `DrivetrainBehavior` 之前**调用
 * [install]；在 `onDisable` 里、`registry.clear()` **之前**调用 [shutdown]。
 * 注册顺序是硬要求，理由见 [MillstoneBehavior] 的类注释。
 *
 * @author linmumua
 */
object ProcessingMachines {

    /** 石磨右键行为的单例（注册进 [BehaviorRegistry]，也供诊断引用）。 */
    val millstoneBehavior = MillstoneBehavior()

    private var installed = false

    /**
     * 装配本模块：注册石磨右键行为 + 启动周期驱动。
     *
     * 重复调用无副作用。
     *
     * @param plugin   插件实例（周期任务与区域派发的宿主）
     * @param registry 锚点与转速的唯一来源
     */
    fun install(plugin: Plugin, registry: TrackerRegistry) {
        if (installed) return
        installed = true
        // YAML 配方覆盖层（plugins/MuCreate/recipes/processing.yml）；读失败只降级为内置表
        runCatching { com.linmumua.mucreate.machine.recipe.RecipeConfig.load(plugin) }
            .onFailure { plugin.logger.warning("[recipes] 加载失败，仅用内置配方：${it.message}") }
        // 破坏收尾（清进度 + 石磨掉落库存）：现有破坏链路不派发 onRemoved，由本模块自带监听器补上
        org.bukkit.Bukkit.getPluginManager().registerEvents(ProcessingBreakListener(), plugin)
        // 世界卸载：清掉该世界的加工进度与石磨内存库存（否则残留数据会一直占用内存 / 误配到同名坐标）
        org.bukkit.Bukkit.getPluginManager().registerEvents(WorldUnloadCleanup(), plugin)
        ProcessingDriver.start(plugin, registry)
    }

    /**
     * 世界卸载清理监听器。
     *
     * 只调 [ProcessingDriver.clearWorld]：进度与库存都是纯内存、按世界坐标索引，
     * 世界卸载后这些坐标不可能再被同一台机器命中，留着就是泄漏。
     * 这里只清内存、不掉落（区块已经不在了，掉落无意义）。
     */
    private class WorldUnloadCleanup : Listener {
        @EventHandler
        fun onWorldUnload(event: WorldUnloadEvent) {
            ProcessingDriver.clearWorld(event.world)
        }
    }

    /**
     * 装配本模块并同时注册石磨右键行为。
     *
     * 与 [install] 分成两个方法是因为任务约定的入口签名只有 `(plugin, registry)`，
     * 而行为注册需要 [BehaviorRegistry]。接线时**优先用这个重载**，
     * 否则石磨的右键交互不会生效（只有自动研磨能跑）。
     */
    fun install(plugin: Plugin, registry: TrackerRegistry, behaviors: BehaviorRegistry) {
        // 必须先注册行为再启动驱动：注册表按注册顺序定优先级，
        // 本行为要抢在 DrivetrainBehavior 之前拿到 millstone 这个 id。
        behaviors.register(millstoneBehavior)
        install(plugin, registry)
    }

    /**
     * 卸载本模块：停周期任务 + 清空内存状态。
     *
     * 必须在 `TrackerRegistry.clear()` 之前调用（同 `ActuatorDriver.stop` 的理由：
     * 锚点清空后再派发区域任务只会操作到已失效的对象）。
     *
     * 石磨库存在这里**只清不掉落**：disable 时掉一地物品远比"重启后库存清空"更糟，
     * 而且 disable 期间派发区域任务本身就不可靠。库存不持久化是已知简化点。
     */
    fun shutdown() {
        installed = false
        ProcessingDriver.stop()
        ProcessingProgressStore.clearAll()
        MillstoneInventoryStore.clearAll()
        com.linmumua.mucreate.machine.recipe.RecipeConfig.clear()
    }

    /** 诊断：当前有进度的机器数 + 有库存的石磨数。 */
    fun diagnose(): String =
        "加工机器：驱动=${if (ProcessingDriver.isRunning) "运行" else "停止"}" +
            "，进行中=${ProcessingProgressStore.size}" +
            "，石磨库存=${MillstoneInventoryStore.size}"
}
