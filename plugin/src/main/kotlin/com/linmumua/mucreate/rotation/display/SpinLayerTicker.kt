package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.model.RotationDrive
import com.linmumua.mucreate.model.TrackerRegistry
import com.linmumua.mucreate.placement.BlockPlacement
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.event.EventHandler
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.plugin.Plugin
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * 旋转层驱动：**一个全局任务**每 2 tick 把支持整体旋转的件转到当前角度。
 *
 * ## 支持范围
 *
 * [SUPPORTED_CE_IDS] 是**几何上**可以整体旋转的完整清单（骨骼结构恰好 1 根 `_spin`、
 * 所有元素都在它下面、没有其它非 spin 动件，且元素都是 `cube` 几何）。
 * 它与 [TrackerRegistry.TAKEOVER_CE_IDS] 完全一致：清单里的每个件都有 `<id>_spin_layer`
 * 物品与 `block/<id>_spin` 模型，并由旋转层取代 模型 成为唯一渲染来源。
 *
 * ## 为什么不再创建 旧版模型 tracker，而不是事后压制
 *
 * 旧实现让 模型 建 tracker，再把每个 `ModelDisplay` 的 `viewRange` 压成 0。问题有三层：
 * - 模型 的 tracker 仍在服务端推进动画、发包、参与 `playerCount()` 巡检，白白消耗；
 * - `ModelDisplay` 会在区块加载 / `respawnAll` / `/model reload` 后重建，
 *   压制窗口只要漏一次，客户端就会看到**受光照的 模型**与**全亮的旋转层**叠在一起
 *   （用户实测：亮的那个丝滑，另一个卡顿、抽搐）；
 * - 压制代码本身还要维护一套"已压制 tracker"缓存、在途任务集合与 20 tick 重扫，复杂度高且不可证伪。
 *
 * 因此本轮从源头改：[TrackerRegistry.spawnNow] 对 [TrackerRegistry.TAKEOVER_CE_IDS] 内的件
 * 不创建承载实体、不 `getOrCreate`、不 `trackers.put`、不 `playDrive`。没有 模型，
 * 自然不需要任何隐藏 / 压制 / 重扫逻辑。
 *
 * ## 角度来源（不经过 模型）
 *
 * 角度直接读 [TrackerRegistry.driveRawAngleOf]：它返回 [RotationDrive.Drive] 的连续角快照，
 * 与 modifier 回调读的是**同一个 Clock**（含起算时刻、变速历史和 [RotationDrive.meshPhase]）。
 * 不再走 `trackerOf(anchor)` —— 接管件的 tracker 本来就是 null，也不该有。
 * 只有没有 Drive（`rotation-mode: clip` 回退 / 尚未求解）时才退回
 * `nowTicks × 倍率 × 9° + 相位` 的纯函数近似。
 *
 * **前视与追赶的区别**：本类只做**固定前视**，不做任何"检测落后再补帧"的追赶。
 * 每帧读取 `nowTicks() + 本帧插值时长`（[lodInterpolationTicksFor]，2~120 tick）的目标角，
 * 让客户端插值终点正好落在目标时刻上；除此之外不额外增加角度。
 * 同一次 Clock 生命周期内若出现小幅角度回退（理论上不应发生），只记一次警告并跳过该帧，
 * 绝不强行拉回；Clock 代际变化（网络拆分/合并后重建）或单次回退 > 180° 则视为合法重置。
 *
 * ## 每个锚点只有一个旋转层
 *
 * [spawn] 用 `ConcurrentHashMap.compute(key)` 原子化「查重 → 生成 → 放入」；key 包含
 * world/x/y/z/modelId/axis/clip/yOffset/mounted。旧实现先查后放，`ensureLayers`（全局线程）、
 * `respawnChunk`（区域线程）、`BlockPlacement.register`（区域线程）并发时会各自生成一个
 * `SpinLayerDisplay`，其中一个不再被 ticker 更新（视觉上就是第二个模型/抽搐）。
 *
 * ## 生命周期
 *
 * - 插件启用：[start] 注册区块监听并启动每 2 tick 任务；已加载区块里的支持件立即补建；
 * - 区块加载：[onChunkLoad] → [respawnChunk] 重建该区块的旋转层；
 * - 区块卸载：[onChunkUnload] → [removeChunk] 移除旋转层实体（锚点保留，加载时重建）；
 * - 方块破坏：[BlockPlacement.unregister] 调 [remove]；
 * - 插件停用：[stop] 取消任务并移除全部旋转层。
 *
 * ## 线程模型（Folia）
 *
 * 全局任务只做「读锚点 / 倍率 / 在线玩家距离」这些纯读操作；写实体变换经
 * [RegionDispatcher.runAtSmart] 派发到该方块所属区域线程。没有玩家在可见半径内时整件跳过，
 * 不发包（对应原 `playerCount() == 0` 的"无人观看跳过"语义）。
 *
 * 开关由系统属性 `-Dmucreate.spinlayer=all|cogwheel|off` 控制：
 * - `all`（默认）：允许全部 [SUPPORTED_CE_IDS]（= [TrackerRegistry.TAKEOVER_CE_IDS]）；
 * - `cogwheel`：只开 cogwheel（兼容旧行为）；
 * - `off`：全关。
 *
 * @author linmumua
 */
object SpinLayerTicker : Listener {

    /** 系统属性名：`-Dmucreate.spinlayer=all|cogwheel|off`。 */
    const val PROPERTY: String = "mucreate.spinlayer"

    /** 默认全部支持件打开。 */
    private const val DEFAULT_SWITCH = "all"

    /**
     * 判定通过、可整体旋转的 CE id 集合（几何清单）。
     *
     * 与 `tools/extract_spin_model.py` 的 `DEFAULT_MODELS` 一一对应；
     * 每个 id 都有 `<id>_spin_layer` 物品与 `block/<id>_spin` 模型。
     * 必须与 [TrackerRegistry.TAKEOVER_CE_IDS] 完全一致（单测钉住），
     * 否则会出现「支持但未接管 → 继续 模型」或「接管但无几何 → 不可见」的裂缝。
     */
    val SUPPORTED_CE_IDS: Set<String> = linkedSetOf(
        // 原有 10 个（cogwheel 灰度验证通过后全量铺开）
        "cogwheel",
        "large_cogwheel",
        "shaft",
        "hand_crank",
        "andesite_encased_cogwheel",
        "brass_encased_cogwheel",
        "andesite_encased_large_cogwheel",
        "brass_encased_large_cogwheel",
        "andesite_encased_shaft",
        "brass_encased_shaft",
        // 第 2 批：单根 _spin 的 cube 几何传动件
        "encased_chain_drive",
        "adjustable_chain_gearshift",
        "clutch",
        "gearshift",
        "mechanical_press",
        "creative_motor",
        "encased_fan",
        "mechanical_drill",
        "mechanical_saw",
        "mechanical_mixer",
        "millstone",
        "sequenced_gearshift",
        "rotation_speed_controller",
        "gantry_shaft",
        "metal_girder_encased_shaft",
        "mechanical_pump",
        "turntable",
        "deployer",
        "mechanical_crafter",
        "weighted_ejector",
        "mechanical_roller",
        "water_wheel", "large_water_wheel", "flywheel", "crushing_wheel",
        // 第 4 批：轴承双层（旋转层只含 Axis，静态层只含 Top 顶板），见 [STATIC_LAYER_CE_IDS]。
        "mechanical_bearing", "clockwork_bearing", "windmill_bearing",
    )

    /**
     * 需要「旋转层 + 静态层」双实体渲染的 CE id（轴承三件）。
     *
     * 这三件的 bbmodel 有一块 `_root` 直属、不在 `_spin` 下的静态顶板 `Top`：它只受 `_root`
     * 的固定朝向旋转，从不自转。若把它塞进旋转层会跟着轴一起转，若直接丢弃则顶板消失。
     * 因此把它们拆成两层：
     * - 旋转层：[SUPPORTED_CE_IDS] 内的 `<id>_spin_layer`（只含 Axis），由 [layers] 驱动自转；
     * - 静态层：`<id>_static_layer`（只含 Top），由 [statics] 持有、**不放入 [layers]**，
     *   生成时写一次 `baseRotationForClip` 的姿态后永不再 `updateAngle`（零持续发包）。
     *
     * 约束（单测钉住）：[STATIC_LAYER_CE_IDS] ⊆ [TrackerRegistry.TAKEOVER_CE_IDS]，
     * 且 ⊆ `BlockPlacement.SPIN_TAKEOVER_NEEDS_CASING`（轴承机身外壳仍由 casing 提供）。
     */
    val STATIC_LAYER_CE_IDS: Set<String> = linkedSetOf(
        // 轴承：bbmodel 的 `_root` 直属静态顶板 `Top`（只受固定朝向，不自转）。
        "mechanical_bearing",
        "clockwork_bearing",
        "windmill_bearing",
        // 机器「静态动件」：动件是 Create 的独立 partial 子模型（手 / 压头 / 投射臂 / 四角支架），
        // 由 extract_spin_model.py 的 PARTIAL_MERGES 并入 `<id>_static.json`。它们不随轴自转，
        // 以静止姿态显示，补上原本透明缺失的内部动件。与 extract 的 PARTIAL_MERGES[static] 一一对应。
        "deployer",
        "mechanical_press",
        "weighted_ejector",
        "rotation_speed_controller",
        // 搅拌器：杆 MECHANICAL_MIXER_POLE（只平移不转），原生姿态显示（NATIVE_POSE_STATIC_CE_IDS）。
        "mechanical_mixer",
    )

    /** 每个锚点一条记录。 */
    private class Layer(
        /**
         * 该层的唯一 key（与 [SpinLayerTicker.key] 同源）。
         *
         * 供 ticker 在 [runBatch] 里按同一 key 找到对应的静态层（[statics]），
         * 从而让静态层与旋转层走同一套 show 逻辑；也用于死层清理时同步移除静态层。
         */
        val key: String,
        /**
         * 当前锚点。
         *
         * 为什么可变：`/mucreate rate` 会先 `remove` 再 `add` 出新的 [AnimationAnchor] 实例，
         * 而 [key] 不含 rate；若缓存命中时仍返回旧 Layer，ticker 会一直读旧锚点的
         * [TrackerRegistry.appliedMultiplierOf]（旧倍率）。所以命中时必须换掉这个引用。
         */
        @Volatile var anchor: AnimationAnchor,
        val display: SpinLayerDisplay,
    ) {
        /**
         * 每层的角度推进状态（更新节拍计数 + 单调性守卫 + 上次已发角）。
         *
         * 抽成独立的 [AngleState] 是为了让 [advanceAngle] 能脱离 Bukkit 实体、纯逻辑单测
         * （见 `SpinLayerStopAlignmentTest`）；生产路径只是把它放在 Layer 里。
         */
        val angleState: AngleState = AngleState()

        /** 上一次 tick 是否可见半径内有玩家。 */
        var hadViewers: Boolean = false

        /**
         * 预留：进入可见状态时可强制下发一帧。
         *
         * 当前由 `tickCounter = -1`（移动件）与 `lastSentAngle = NaN`（任意件，含停转件）等效实现，
         * 故此处未单独使用；保留字段以对齐历史语义，避免误删将来可能要用的钩子。
         */
        var forceUpdate: Boolean = false

        /** [hasViewersCached] 是基于哪一版玩家快照算的；与 [viewerSnapshotVersion] 不等时重算。 */
        var viewerVersion: Long = -1L

        /** 按当前玩家快照算出的"可见半径内有玩家"缓存。 */
        var hasViewersCached: Boolean = false

        /** 按当前玩家快照算出的距离 LOD 系数（1 / 2 / 4，见 [lodFactorFor]）；与 [hasViewersCached] 同步刷新。 */
        var lodFactor: Int = 1

        /**
         * 按当前玩家快照算出的"最近观看玩家"距离平方（无人观看为 `+∞`）。
         *
         * 与 [lodFactor] 同步刷新。留原始距离是为了让组件聚合能取**组内最近观众**
         * （见 [tickAll] 的组件级前视窗），而不是各自按自己的档位取窗导致同组错开。
         */
        var nearestViewerSq: Double = Double.POSITIVE_INFINITY

        /** 所属批量分段（位置固定，生成时算一次，避免每 tick 拼 key）。 */
        val section: SectionKey = sectionKeyOf(
            display.location.world?.name ?: "",
            display.location.blockX,
            display.location.blockZ,
        )
    }

    /** 批量派发分段：同世界、同一块 [SECTION_SIZE_CHUNKS]×[SECTION_SIZE_CHUNKS] 区块的对齐方格。 */
    internal data class SectionKey(val world: String, val sectionX: Int, val sectionZ: Int)

    /**
     * Folia 下同一区域分段（见 [sectionKeyOf]）本 tick 要做的全部工作，合并成**一个**区域任务。
     *
     * [location] 取分段内第一个层的位置，只用来让 RegionScheduler 选线程；
     * 每个成员执行前仍会单独校验线程归属（见 [runBatch]），所以分段大小与 Folia 实际 region 不一致时也不会越线程。
     */
    private class Batch(val location: Location) {
        val shows = ArrayList<Layer>(2)
        val updates = ArrayList<Layer>()
    }

    /** world|x|y|z → 旋转层。 */
    private val layers = ConcurrentHashMap<String, Layer>()

    /**
     * 合并段 key → 合并段旋转层（第 3 步 A）。**与 [layers] 互斥**：合并段的成员不在 [layers] 里，
     * 单件的层也不在 [mergedLayers] 里。[tickAll] 两表都遍历，语义完全一样（都用 [Layer]）。
     * 合并层的实体放在整段中心、用 `_spin_xN` 压缩模型 + 轴向放大 N 的 Transformation，键值稳定便于复用。
     */
    private val mergedLayers = ConcurrentHashMap<String, Layer>()

    /** 合并段的运行时记录：成员锚点（已沿轴排序）与成员共同的角度签名。 */
    private class MergedInfo(
        val ceId: String,
        val members: List<AnimationAnchor>,
        @Volatile var signature: SpinMergePlanner.AngleSignature,
    )

    /** 合并段 key → 该段成员与签名（用于按坐标/区块精确清理、拆分与重建）。 */
    private val mergedInfos = ConcurrentHashMap<String, MergedInfo>()

    /** 有段被拆开后置位：下一次 tickAll 立即重新分组（不等 [RECONCILE_PERIOD_TICKS]）。 */
    private val mergeDirty = java.util.concurrent.atomic.AtomicBoolean(true)

    /**
     * 成员锚点 key（[key] 口径）→ 所属合并段 key。[spawn] / [ensureLayers] 对其中锚点不再单独建层
     * （否则会和合并层叠成双模型）。由 [reconcileMerges] / [dissolveMerged] 维护；并发 map 兼容区域线程读写。
     */
    private val mergedMemberOf = ConcurrentHashMap<String, String>()

    /**
     * world|x|y|z → 静态层（轴承顶板）。
     *
     * 与 [layers] 用**同一个 key**（见 [key]）一一对应，但**不放进 [layers]**：
     * [tickAll] 只遍历 [layers]，静态层永远不会被 `updateAngle`，因此零持续发包。
     * 每条 增删路径都必须与 [layers] 同步增删，避免孤立顶板或重复生成（见 [remove] / [removeChunk] / [removeAll]）。
     */
    private val statics = ConcurrentHashMap<String, SpinLayerDisplay>()

    /** 角度回退判定的容差（度）。远小于正常帧间转角，只吸收浮点误差。 */
    private const val ANGLE_EPSILON = 1.0e-6

    /**
     * 单次回退超过该角度时视为**合法重置**（A1 的兜底 b）。
     *
     * 正常帧间最大转角 = 2 tick × 256 RPM/30 × 9°/tick ≈ 153.6°，远小于 180°；
     * 因此半圈以上的回退只可能来自时钟重建 / 数据源切换，不可能是正常转动。
     */
    private const val RESET_REGRESSION_DEGREES = 180.0

    /**
     * "无人观看"判定半径（格）= [SpinLayerDisplay.VIEW_RADIUS_BLOCKS]（32）。
     *
     * 与 [SpinLayerDisplay.showNearby] 的 show 半径、实体 `viewRange` 必须是同一个值：
     * 这边若更小，会出现"玩家看得见却被判定无人观看而停更"；若更大，就给客户端根本不追踪的层白算。
     * 从 64 降到 32 的原因：32 格外接管件只剩十几个像素，转动已不可辨。
     */
    private const val VIEWER_RANGE_BLOCKS = SpinLayerDisplay.VIEW_RADIUS_BLOCKS

    @Volatile
    private var plugin: Plugin? = null

    @Volatile
    private var registry: TrackerRegistry? = null

    @Volatile
    private var logger: Logger? = null

    /**
     * 组件级 LOD 迟滞缓存：`Clock 身份 → 上一 tick 该组件采用的 LOD 档位`。
     *
     * 为什么按 Clock 身份而不是坐标/ceId：组件本来就是"共享同一个 Clock 实例的一条传动网"，
     * 用同一把钥匙取，天然与 [GroupWindow] 的分组一致；Clock 被回收（网络拆解）时对应条目在
     * 下一 tick 的 [tickAll] 末尾被 retainAll 清掉，[stop] 再整体清空，不会泄漏。
     *
     * 只在全局 ticker 线程读写（`stop` 除外，那里清空），用并发容器兜底跨线程清理。
     */
    private val componentLod = ConcurrentHashMap<RotationDrive.Clock, Int>()

    /** 两套调度器返回不同接口（BukkitTask / ScheduledTask），统一用 Any? 持有。 */
    @Volatile
    private var task: Any? = null

    /**
     * 距离上次「补建缺失旋转层」过去了多少次 tickAll 调用。
     *
     * 为什么需要补建：手摇曲柄吸附到宿主轴心时走 `CrankSnapHandler` 直接 `registry.add`，
     * 不经过 `BlockPlacement.register`；只靠放置回调会漏掉它。每 [RECONCILE_PERIOD_TICKS]
     * **次 tickAll 调用**（tickAll 每 2 tick 跑一次，因此实际是 40 tick = 2 秒）对锚点表做一次
     * 轻量对账（只读快照 + 已存在判断），把任何来源新增的支持件补上旋转层。
     * 只在全局 ticker 线程读写，不需要原子类型。
     */
    private var ticksSinceReconcile = 0

    /**
     * 玩家位置快照的一项（纯数值，不持有 Location，避免每次重建时复制 Location 对象）。
     *
     * `y` 是眼睛高度；`lookX/Y/Z` 是视线单位向量（[Location.getDirection]），供 [withinViewCone] 用。
     */
    private class PlayerPos(
        val world: World,
        val x: Double, val y: Double, val z: Double,
        val lookX: Double, val lookY: Double, val lookZ: Double,
    )

    /** 最近一次重建的在线玩家快照；只在全局 ticker 线程读写。 */
    private var playerSnapshot: List<PlayerPos> = emptyList()

    /** 快照版本号：每次重建 +1；0 表示从未建过（首个 tick 必须立即建）。 */
    private var viewerSnapshotVersion: Long = 0L

    /** 距离上次重建玩家快照过去的 tick 数。 */
    private var ticksSinceViewerSnapshot = 0

    /** 是否正在运行。 */
    val isRunning: Boolean get() = task != null

    /** 当前托管的旋转层数量（诊断用）。 */
    val size: Int get() = layers.size

    /**
     * 系统属性当前值是否匹配某件。
     *
     * 语义（纯函数，单测直接钉住）：
     * - `all`：命中 [SUPPORTED_CE_IDS] 内全部件；
     * - `cogwheel`：只命中 `cogwheel`（兼容旧行为）；
     * - `off` / null / 空串：全不命中；
     * - 其他值：按具体 id 精确匹配（便于现场只开某一件排查）。
     *
     * 注意：这里只是"开关解析"，真正的灰度过滤在 [spawn] 里按 [TrackerRegistry.TAKEOVER_CE_IDS] 做。
     */
    internal fun switchMatches(value: String?, ceId: String): Boolean {
        val setting = value?.trim()?.lowercase() ?: return false
        return when (setting) {
            "all" -> ceId.lowercase() in SUPPORTED_CE_IDS
            "off", "" -> false
            "cogwheel" -> ceId.equals("cogwheel", ignoreCase = true)
            else -> setting == ceId.lowercase()
        }
    }

    /** 当前进程是否启用了至少一个旋转层件。 */
    fun isEnabled(): Boolean {
        val setting = currentSwitch().trim().lowercase()
        return setting == "all" || setting in SUPPORTED_CE_IDS
    }

    /**
     * 启动驱动（幂等）。属性为 `off` 时只记一条日志，不注册任务/监听器。
     *
     * @param plugin 宿主插件
     * @param registry 传动注册表（读锚点、倍率、Drive 角度）
     */
    fun start(plugin: Plugin, registry: TrackerRegistry) {
        if (task != null) return
        this.plugin = plugin
        this.registry = registry
        this.logger = plugin.logger
        ticksSinceReconcile = 0
        if (!isEnabled()) {
            plugin.logger.info(
                "[spinlayer] 未启用（-D$PROPERTY=all 开启全部支持件，cogwheel 只开小齿轮，当前=${currentSwitch()}）",
            )
            return
        }
        task = if (RegionDispatcher.isFolia) {
            Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { _ -> tickAll() }, 1L, 1L)
        } else {
            Bukkit.getScheduler().runTaskTimer(
                plugin,
                Runnable { tickAll() },
                1L,
                1L,
            )
        }
        Bukkit.getPluginManager().registerEvents(this, plugin)
        // 启动时已加载区块：按锚点补建（区块未加载的等 ChunkLoad）。
        rebuildLoaded()
        plugin.logger.info(
            "[spinlayer] 旋转层驱动已启动（开关=${currentSwitch()}，接管=${TrackerRegistry.TAKEOVER_CE_IDS.joinToString(",")}，" +
                "每 ${SpinLayerDisplay.UPDATE_INTERVAL_TICKS} tick，插值 ${SpinLayerDisplay.INTERPOLATION_DURATION_TICKS} tick，" +
                "已建 ${layers.size} 个）",
        )
    }

    /** 停止驱动并移除全部旋转层（插件停用）。 */
    fun stop() {
        runCatching {
            when (val t = task) {
                is org.bukkit.scheduler.BukkitTask -> t.cancel()
                is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> t.cancel()
                else -> Unit
            }
        }
        task = null
        runCatching { HandlerList.unregisterAll(this) }
        removeAll()
        ticksSinceReconcile = 0
        playerSnapshot = emptyList()
        viewerSnapshotVersion = 0L
        ticksSinceViewerSnapshot = 0
        plugin = null
        registry = null
        logger = null
    }

    /**
     * 是否允许为某 ceId 生成旋转层（灰度闸门的纯函数，单测直接钉住）。
     *
     * 只有 [TrackerRegistry.TAKEOVER_CE_IDS] 里的件能通过；其余件继续由 模型 渲染。
     * 抽成单独函数是为了让"接管集合"这条约束可离线验证，不依赖 Bukkit 世界。
     */
    internal fun isTakeoverCeId(ceId: String): Boolean = TrackerRegistry.isTakeoverCeId(ceId)

    /**
     * 为一个锚点生成旋转层（只接受 [SUPPORTED_CE_IDS] 与 [TrackerRegistry.TAKEOVER_CE_IDS]，
     * 并受系统属性过滤）。重复调用幂等。
     *
     * @return 新生成或已存在的旋转层；未启用/未接管/不支持/世界未加载/物品取不到时返回 null
     */
    fun spawn(anchor: AnimationAnchor): SpinLayerDisplay? = spawn(anchor, 0.0)

    /**
     * 同 [spawn]，但新实体以 [initialAngleDegrees] 为生成姿态（合并段拆开回退单件时用，角度连续不跳 0°）。
     * 已被合并段接管的锚点直接返回合并层实体，不再单独建层（否则双模型）。
     */
    internal fun spawn(anchor: AnimationAnchor, initialAngleDegrees: Double): SpinLayerDisplay? {
        if (!isEnabled()) return null
        mergedMemberOf[key(anchor)]?.let { mkey -> mergedLayers[mkey]?.let { return it.display } }
        val ceId = BlockPlacement.ceIdOf(anchor) ?: return null
        if (!switchMatches(currentSwitch(), ceId)) return null
        // 灰度闸门：只有 TAKEOVER_CE_IDS 里的件才有旋转层。其余件继续由 模型 渲染；
        // 如果这里也给它们建旋转层，又没有 模型 压制（本轮已删除），就会直接变成两个模型。
        if (!isTakeoverCeId(ceId)) {
            logger?.fine("[spinlayer] $ceId 尚未纳入接管集合，继续由 模型 渲染")
            return null
        }
        val p = plugin ?: return null
        val world = Bukkit.getWorld(anchor.world) ?: return null
        if (!world.isChunkLoaded(anchor.x shr 4, anchor.z shr 4)) return null
        val key = key(anchor)
        layers[key]?.takeIf { !it.display.isDead }?.let { existing ->
            // 重复请求是常态：BlockPlacement.register、ensureLayers、respawnChunk 都会调这里。
            // 这里只做 FINE（现场排查时打开），避免每 20 次 tickAll 刷一行 INFO。
            // key 不含 rate：/mucreate rate 重建锚点后必须把 Layer.anchor 换成新实例，
            // 否则 ticker 永远读旧锚点的 appliedMultiplierOf（旧 rate）。
            existing.anchor = anchor
            logger?.fine("[spinlayer] 忽略重复 spawn：$key 已有旋转层 ${existing.display.key}")
            return existing.display
        }

        // CE 物品 → 带客户端模型键的展示副本（与 CasingDisplay 同一口径）。
        val itemId = "${ceId}_spin_layer"
        val base = runCatching {
            CraftEngineItems.byId(Key.of("create", itemId))?.buildBukkitItem()
        }.getOrNull() ?: run {
            logger?.fine("[spinlayer] 取不到物品 create:$itemId（CE 未 reload？）")
            return null
        }
        val item = CasingDisplay.displayItem(base, itemId)

        // 关键：用 ConcurrentHashMap.compute 把「判断已有 → 生成 → 放入」做成原子操作。
        // 旧写法是先 layers[key] 判断、再在函数末尾 layers[key] = ...；ensureLayers（全局线程）、
        // respawnChunk（区域线程）、BlockPlacement.register（区域线程）并发时都能通过判断，
        // 于是同一 key 会生成两个 SpinLayerDisplay，其中一个永远不会再被 ticker 更新（看起来静止），
        // 与转动的那个叠在一起就是「两个模型 + 抽搐」。
        var created: SpinLayerDisplay? = null
        val layer = layers.compute(key) { _, existing ->
            if (existing != null && !existing.display.isDead) {
                // 同上：即使并发路径抢先放入，也要把锚点引用更新为本次传入的实例。
                existing.anchor = anchor
                existing
            } else {
                // 旧 display 已死：先让它的实体走 remove 流程，再在同一把 key 锁里生成新实例。
                existing?.display?.remove()
                val newDisplay = SpinLayerDisplay.spawn(
                    world = world,
                    x = anchor.x,
                    y = anchor.y,
                    z = anchor.z,
                    item = item,
                    axis = anchor.axis.toSpinAxis(),
                    clip = anchor.clip,
                    key = "$ceId@${anchor.x},${anchor.y},${anchor.z}",
                    yOffset = anchor.yOffset,
                    initialAngleDegrees = initialAngleDegrees,
                    // 机械手的轴垂直于 FACING（Create DirectionalAxisKineticBlock），不能按 clip 摆到接轴端方向。
                    baseRotationOverride = if (ceId == DEPLOYER_CE_ID) deployerSpinRotation(anchor) else null,
                )                 ?: return@compute null
                created = newDisplay
                Layer(key, anchor, newDisplay)
            }
        } ?: return null

        // 轴承三件在旋转层生成成功后，补建**同一 key** 的静态层（顶板）。原子化：statics.compute
        // 保证并发 spawn 只生成一个静态实体；静态层不放进 layers，永不被 updateAngle。
        if (ceId in STATIC_LAYER_CE_IDS) {
            ensureStaticLayer(key, layer, anchor, ceId)
            // 防并发 remove(key) 在「旋转层已入 map → 静态层刚生成」之间抢先删掉旋转层：
            // 若当前 layers 里已不是本 layer，则清掉刚补的静态层，避免孤立顶板。
            if (layers[key] !== layer) {
                statics.remove(key)?.let { runCatching { it.remove() } }
            }
        }

        if (created != null) {
            p.logger.fine("[spinlayer] 已生成旋转层 ${layer.display.key}（模型 create:block/${ceId}_spin）")
        } else {
            logger?.fine("[spinlayer] 并发 spawn 已合并：$key 复用已有旋转层 ${layer.display.key}")
        }
        return layer.display
    }

    /**
     * 原子补建某旋转层对应的**静态层**（轴承顶板），幂等。已存在且存活则复用。
     *
     * 姿态只用 [SpinLayerDisplay] 生成时写入的 `baseRotation`（= 旋转层角度 0 时的 `_root` 朝向），
     * 之后永不 `updateAngle`：静态层不放进 [layers]，[tickAll] 不会碰它。
     *
     * @param key 与旋转层相同的 key（同一格同一锚点）
     * @param layer 该 key 对应的旋转层（仅用于日志与位置；不再写回引用，静态层由 [statics] 独占）
     */
    private fun ensureStaticLayer(key: String, layer: Layer, anchor: AnimationAnchor, ceId: String) {
        val world = layer.display.location.world ?: return
        val itemId = staticLayerItemIdOf(ceId)
        val display = statics.compute(key) { _, existing ->
            if (existing != null && !existing.isDead) {
                existing
            } else {
                existing?.remove()
                val base = runCatching {
                    CraftEngineItems.byId(Key.of("create", itemId))?.buildBukkitItem()
                }.getOrNull() ?: run {
                    logger?.fine("[spinlayer] 取不到静态层物品 create:$itemId（CE 未 reload？）")
                    return@compute null
                }
                val item = CasingDisplay.displayItem(base, itemId)
                SpinLayerDisplay.spawn(
                    world = world,
                    x = anchor.x,
                    y = anchor.y,
                    z = anchor.z,
                    item = item,
                    axis = anchor.axis.toSpinAxis(),
                    clip = anchor.clip,
                    key = "$ceId@static:${anchor.x},${anchor.y},${anchor.z}",
                    yOffset = anchor.yOffset,
                    baseRotationOverride = if (ceId == DEPLOYER_CE_ID) deployerStaticRotation(anchor)
                        else staticBaseRotationOverride(ceId, anchor.axis),
                ) ?: return@compute null
            }
        }
        if (display == null) {
            logger?.fine("[spinlayer] 静态层生成失败或物品缺失：$key（create:$itemId）")
        }
    }

    internal const val DEPLOYER_CE_ID: String = "deployer"

    /**
     * 机械手静态层（`deployer_static` = 上游 partial `hand_punching` + `pole`，Create 原生坐标：
     * 手朝 +Z、背板在 -Z）的世界朝向。
     *
     * Create `DeployerRenderer.transform` 对 partial 做 `rotateCentered(Y, horizontalAngle) ·
     * rotateCentered(X, UP→270/DOWN→90) · rotateCentered(Z, roll)`，与方块状态给机身模型
     * `deployer/horizontal` 的旋转完全相同（同一 FACING / AXIS_ALONG_FIRST 口径）。
     * 我们的机身外壳正是 `deployer/horizontal` 原生模型，所以动件只要**与外壳同一世界旋转**
     * 就与机身逐像素对齐（含绕 FACING 的滚转），不能用 [SpinLayerDisplay.baseRotationForClip]
     * （那是把模型 +Y 摆到接轴方向的旋转层口径，会让手始终朝 ±Z 横躺）。
     *
     * @return 取不到家具元素（CE 资源未释放）时 null → 退回 clip 朝向（与修复前相同）
     */
    internal fun deployerStaticRotation(anchor: AnimationAnchor): org.joml.Quaternionf? {
        val (variant, yaw) = BlockPlacement.casingOrientation(DEPLOYER_CE_ID, anchor.clip, anchor.axis, null, anchor.casingYaw)
        val dataRoot = BlockPlacement.casingDataRoot(com.linmumua.mucreate.MuCreatePlugin.plugin.dataFolder) ?: return null
        val e = com.linmumua.mucreate.placement.FurnitureVisuals.element(dataRoot, DEPLOYER_CE_ID, CasingPose.normalizeVariant(variant))
            ?: return null
        return casingWorldRotation(yaw, e.rx, e.ry, e.rz)
    }

    /**
     * 机械手旋转层（`deployer_spin`，只含沿模型局部 +Y 的 Axis）的世界朝向。
     *
     * Create 机械手是 `DirectionalAxisKineticBlock`：转轴 = `getRotationAxis(FACING, AXIS_ALONG_FIRST)`，
     * **垂直于 FACING**。外壳用的 `deployer/horizontal` 原生姿态是 `facing=south, axis_along_first=true`，
     * 其转轴为 X。所以旋转层 = 外壳世界旋转 × (局部 +Y → 原生 +X)，轴就横穿机身、与外壳轴孔对齐。
     * 旧实现走 [SpinLayerDisplay.baseRotationForClip]（+Y → 接轴端方向 = 沿 FACING），轴竖着插进手里。
     *
     * @return 取不到外壳元素时 null → 退回 clip 朝向
     */
    internal fun deployerSpinRotation(anchor: AnimationAnchor): org.joml.Quaternionf? =
        deployerStaticRotation(anchor)?.let { deployerSpinFromCasing(it) }

    /** 纯函数：外壳世界旋转 → 旋转层世界旋转（右乘绕 Z -90°，把局部 +Y 摆到原生转轴 +X）。 */
    internal fun deployerSpinFromCasing(casing: org.joml.Quaternionf): org.joml.Quaternionf =
        org.joml.Quaternionf(casing).mul(org.joml.Quaternionf().rotationZ(Math.toRadians(-90.0).toFloat()))

    /**
     * 把机械手静态层（手 + 杆）沿世界方向平移 ([dx],[dy],[dz]) 格，客户端在 [interpolationTicks] 内插值过去。
     * 只改 Transformation 的 translation，旋转 / 缩放保持生成时的值；静态层不被 updateAngle，写入不会被覆盖。
     *
     * **只允许在锚点所属区域线程调用**（WorldMachines.tickDeployer 已在该线程）。
     * @return 是否真的写到了实体（静态层尚未生成 / 已失效时 false，调用方下次重试）
     */
    internal fun applyDeployerHandOffset(anchor: AnimationAnchor, dx: Float, dy: Float, dz: Float, interpolationTicks: Int): Boolean {
        val d = statics[key(anchor)] ?: return false
        if (SpinLayerDisplay.ceIdOfKey(d.key) != DEPLOYER_CE_ID) return false
        return d.applyHandOffset(dx, dy, dz, interpolationTicks)
    }

    /** 外壳实体的世界旋转：实体 yaw（`rotationY(-yaw)`）× CE 元素左旋转（XYZ，度）。纯函数，单测用。 */
    internal fun casingWorldRotation(yaw: Float, rx: Float, ry: Float, rz: Float): org.joml.Quaternionf =
        org.joml.Quaternionf().rotationY(Math.toRadians(-CasingPose.snapYaw(yaw).toDouble()).toFloat())
            .mul(org.joml.Quaternionf().rotationXYZ(
                Math.toRadians(rx.toDouble()).toFloat(),
                Math.toRadians(ry.toDouble()).toFloat(),
                Math.toRadians(rz.toDouble()).toFloat(),
            ))

    /**
     * 按 Create 原生方块坐标（竖直朝上、轴沿 Z）制作的静态层，不跟随 clip 朝向：
     * 轴沿 Z → 单位；轴沿 X → 绕 Y 转 90°（两件绕 Y 180° 对称，正负等价）。其余件返回 null（沿用 clip 朝向）。
     */
    internal val NATIVE_POSE_STATIC_CE_IDS: Set<String> = setOf("mechanical_press", "rotation_speed_controller", "mechanical_mixer")

    internal fun staticBaseRotationOverride(ceId: String, axis: com.linmumua.mucreate.gear.GearAxis): org.joml.Quaternionf? {
        if (ceId !in NATIVE_POSE_STATIC_CE_IDS) return null
        return when (axis) {
            com.linmumua.mucreate.gear.GearAxis.X -> org.joml.Quaternionf().rotationY(Math.toRadians(90.0).toFloat())
            else -> org.joml.Quaternionf()
        }
    }

    /**
     * 移除某坐标的全部旋转层（方块破坏 / 手动清理）。
     *
     * 同坐标可能有宿主与吸附曲柄两条锚点（[AnimationAnchor.mounted]），所以按坐标前缀
     * 全部清掉，不能只删一个复合 key。
     */
    fun remove(world: String, x: Int, y: Int, z: Int) {
        // 条件 6：成员被拆 → 所在整段立即拆开；被拆的这件不回退，其余成员按当前角回退单件、下一 tick 重分组。
        dissolveMergedWhere { it.world == world && it.x == x && it.y == y && it.z == z }
        val prefix = "$world|$x|$y|$z|"
        layers.keys.filter { it.startsWith(prefix) }.forEach { key ->
            layers.remove(key)?.let { runCatching { it.display.remove() } }
        }
        // 同步移除该坐标的静态层（顶板），否则方块破坏 / 区块卸载后顶板会留下变成孤立实体。
        statics.keys.filter { it.startsWith(prefix) }.forEach { key ->
            statics.remove(key)?.let { runCatching { it.remove() } }
        }
    }

    /**
     * 按锚点**精确**移除对应的旋转层。
     *
     * 与坐标重载的区别：`remove(world,x,y,z)` 会清掉同坐标的所有层（宿主 + 吸附曲柄），
     * 而 [TrackerRegistry.remove] 可能只删其中一条锚点（例如只拆吸附曲柄）。用 key 精确匹配
     * 才不会误删宿主还在用的旋转层。
     */
    fun remove(anchor: AnimationAnchor) {
        val k = key(anchor)
        dissolveMergedWhere { key(it) == k }
        layers.remove(k)?.let { runCatching { it.display.remove() } }
        // 按同一 key 精确移除对应静态层，避免只拆一条锚点时在宿主格留下孤立顶板。
        statics.remove(k)?.let { runCatching { it.remove() } }
    }

    /** 移除某区块内的旋转层（区块卸载）。旋转层与静态层一起清，加载时由 [respawnChunk] 重建。 */
    fun removeChunk(world: String, chunkX: Int, chunkZ: Int) {
        // 条件 6：区块卸载 → 含该区块成员的段整段拆开；卸载区块里的成员不回退（加载时由 respawnChunk 重建）。
        dissolveMergedWhere { it.world == world && (it.x shr 4) == chunkX && (it.z shr 4) == chunkZ }
        val prefix = "$world|"
        // 收集本区块涉及的坐标（同时看 layers 与 statics，防止某层先被单独移除后残留另一层）。
        val coords = HashSet<Triple<Int, Int, Int>>()
        (layers.keys + statics.keys).filter { it.startsWith(prefix) }.forEach { key ->
            val parts = key.split('|')
            val x = parts[1].toIntOrNull() ?: return@forEach
            val z = parts[3].toIntOrNull() ?: return@forEach
            if ((x shr 4) == chunkX && (z shr 4) == chunkZ) coords += Triple(x, parts[2].toIntOrNull() ?: 0, z)
        }
        coords.forEach { (x, y, z) -> remove(world, x, y, z) }
    }

    /** 重建某区块内的旋转层（区块加载）。新实体按当前显示角生成，避免从 0° 甩过来。 */
    fun respawnChunk(world: String, chunkX: Int, chunkZ: Int) {
        val reg = registry ?: return
        val now = RotationDrive.nowTicks()
        for (anchor in reg.snapshot()) {
            if (anchor.world != world || anchor.chunkKey != (chunkX to chunkZ)) continue
            spawn(anchor, respawnInitialAngle(reg, anchor, now))
        }
    }

    /** 按锚点表重建所有已加载区块的旋转层（启动 / reload）。按当前显示角生成，避免跳 0°。 */
    fun rebuildLoaded() {
        val reg = registry ?: return
        val now = RotationDrive.nowTicks()
        for (anchor in reg.snapshot()) {
            val world = Bukkit.getWorld(anchor.world) ?: continue
            if (!world.isChunkLoaded(anchor.x shr 4, anchor.z shr 4)) continue
            spawn(anchor, respawnInitialAngle(reg, anchor, now))
        }
    }

    /** 移除全部旋转层与静态层。 */
    fun removeAll() {
        removeAllMerged()
        val layerSnapshot = layers.values.toList()
        layers.clear()
        layerSnapshot.forEach { runCatching { it.display.remove() } }
        val staticSnapshot = statics.values.toList()
        statics.clear()
        staticSnapshot.forEach { runCatching { it.remove() } }
        // 全部层移除后组件已不存在，LOD 迟滞缓存一并清空（停用/重载不会带着旧档位复活）。
        componentLod.clear()
    }

    /** 只读快照（诊断命令用）。 */
    fun snapshot(): List<SpinLayerDisplay> = layers.values.map { it.display }

    // ---------------------------------------------------------------- 区块生命周期

    @EventHandler(ignoreCancelled = true)
    fun onChunkUnload(event: ChunkUnloadEvent) {
        removeChunk(event.world.name, event.chunk.x, event.chunk.z)
    }

    @EventHandler(ignoreCancelled = true)
    fun onChunkLoad(event: ChunkLoadEvent) {
        respawnChunk(event.world.name, event.chunk.x, event.chunk.z)
    }

    @EventHandler(ignoreCancelled = true)
    fun onPlayerJoin(event: PlayerJoinEvent) {
        // 旋转层与静态层都是 isVisibleByDefault=false，后进服的玩家需要补 show（两条路径都要覆盖，否则顶板看不到）。
        layers.values.forEach { runCatching { it.display.showTo(event.player) } }
        mergedLayers.values.forEach { runCatching { it.display.showTo(event.player) } }
        statics.values.forEach { runCatching { it.showTo(event.player) } }
    }

    // ---------------------------------------------------------------- 每 2 tick

    private fun tickAll() {
        val p = plugin ?: return
        val reg = registry ?: return
        // 每 RECONCILE_PERIOD_TICKS 次 tickAll 对账一次锚点表，补建任何来源新增但还没建旋转层的支持件（典型：吸附曲柄）。
        ticksSinceReconcile++
        if (ticksSinceReconcile >= RECONCILE_PERIOD_TICKS) {
            ticksSinceReconcile = 0
            ensureLayers()
        }
        val now = RotationDrive.nowTicks()
        // 玩家快照每 VIEWER_SNAPSHOT_PERIOD_TICKS 才重建一次（旧实现每 tick 重建 + 每层每 tick 重算距离）。
        // 快照版本号变化时，每层才重算一次"有没有人看"，其余 tick 直接读缓存。
        ticksSinceViewerSnapshot++
        if (ticksSinceViewerSnapshot >= VIEWER_SNAPSHOT_PERIOD_TICKS || viewerSnapshotVersion == 0L) {
            ticksSinceViewerSnapshot = 0
            rebuildPlayerSnapshot()
        }
        val players = playerSnapshot
        val version = viewerSnapshotVersion
        // 第 3 步 A：段被拆开（成员拆除/签名变化/实体死亡）后立即重新分组，平时随对账周期。
        if (mergeDirty.getAndSet(false) || ticksSinceReconcile == 0) reconcileMerges(reg, now)

        // ---- 第 1 遍：清死层 / 过期合并段（只做结构维护，不碰角度） ----
        // 合并层先校验"成员角度函数仍完全相同"（条件 6：转速/方向/相位一变立即拆开），再与单件层同口径处理。
        for ((mkey, layer) in mergedLayers) {
            val info = mergedInfos[mkey]
            if (layer.display.isDead || info == null || !membersStillIdentical(reg, info)) {
                dissolveMerged(mkey, excluded = emptySet(), reg = reg, now = now)
            }
        }
        // ConcurrentHashMap 的迭代器是弱一致的，允许边遍历边 remove；不再每 2 tick 复制 1000 项
        // 的 `entries.toList()`。新增 / 删除的层最多晚一轮看到，视觉无影响。
        for ((key, layer) in layers) {
            if (layer.display.isDead) {
                layers.remove(key, layer)
                // 旋转层实体已死（区块卸载 / 外力清掉）：对应静态层也一并清，交给区块事件重建。
                statics.remove(key)?.let { runCatching { it.remove() } }
                continue
            }
            // 并发 spawn 在合并建立之后抢先补了单件层：成员已由合并层渲染，清掉单件层防双模型。
            if (mergedMemberOf.containsKey(key)) {
                if (layers.remove(key, layer)) runCatching { layer.display.remove() }
            }
        }

        // ---- 第 2 遍：刷新可见性 / LOD 缓存，并按共享 Clock 聚合出组件级采样参数 ----
        // 组件 = 同一条传动网共享的同一个 RotationDrive.Clock 实例（按对象身份分组，不用 generation
        // 整数当全局唯一 ID：generation 是"时钟重建断点"的语义，不是组件标识）。
        // 只有共享同一 Clock 的件才互为啮合关系，才必须同步；未连接的两组齿轮即使 generation 巧合
        // 也不会被并到一起（对象身份不相等），因此不会把不相干的齿轮拉成同一节拍。
        val groups = HashMap<RotationDrive.Clock, GroupWindow>()
        for (layer in mergedLayers.values) aggregateGroup(layer, reg, players, version, groups)
        for (layer in layers.values) aggregateGroup(layer, reg, players, version, groups)
        // 组件级 LOD 迟滞：按 Clock 身份缓存上一 tick 的档位，只影响**降档**（升档立即生效），
        // 避免观众在 16 / 32 格边界来回移动时把整组前视窗反复重定时（0.5~4 RPM 时 1↔2 档
        // 前视窗差 60 tick，整组重定时会造成明显的速度跳变与 holdMonotone 钉住抖动）。
        for ((clock, g) in groups) {
            g.computeBeat(componentLod[clock])
            componentLod[clock] = g.lod
        }
        // 每 tick 只保留本 tick 仍存在的组件：Clock 被回收（网络拆解）后其缓存条目随之清掉，不泄漏。
        componentLod.keys.retainAll(groups.keys)

        // ---- 第 3 遍：按组件统一前视窗 / 分桶 / 死区触发算角度并派发 ----
        // 本 tick 要派发的工作按区域分段合并：同一分段只投递一个区域任务。懒分配，空闲 tick 零分配。
        var batches: HashMap<SectionKey, Batch>? = null
        for (layer in mergedLayers.values) {
            batches = considerLayer(layer, reg, now, groups, batches)
        }
        for (layer in layers.values) {
            batches = considerLayer(layer, reg, now, groups, batches)
        }
        val ready = batches ?: return
        for (batch in ready.values) {
            RegionDispatcher.runAtSmart(p, batch.location) { runBatch(p, batch) }
        }
    }

    /**
     * 一个共享 [RotationDrive.Clock] 的**传动组件**的采样聚合结果（第 2 遍产出，第 3 遍消费）。
     *
     * 只放"取窗需要"的三个量：组内最大视觉转速（最快成员约束 < 180°）、组内最近观众距离
     * （决定整组 LOD）、以及最终算出的统一节拍 [beat]。纯值对象，单线程（ticker）内使用。
     *
     * `internal` 而非 private：组件级 LOD 迟滞（[computeBeat] 的 `cachedLod`）与"同组同窗"
     * 这两条不变式要能被单测直接钉住，不能只靠读源码。
     */
    internal class GroupWindow {
        /** 组内最大视觉转速（RPM，含视觉降速缩放）；0 表示整组停转。 */
        var maxRpm: Double = 0.0

        /** 组内最近观看玩家距离平方（无人观看为 `+∞`）。 */
        var nearestSq: Double = Double.POSITIVE_INFINITY

        /** 本次算出的组 LOD 档位（1 / 2 / 4）；[computeBeat] 后可用，供跨 tick 迟滞缓存读回。 */
        var lod: Int = 1

        /** 统一节拍（前视窗 + 是否"在动"）；[computeBeat] 后可用。 */
        var beat: SharedBeat = SharedBeat(TickClock.MOTION_BASE_FORESIGHT_TICKS, false)

        /**
         * 并入一个成员：累计组内最大转速与最近观众距离。
         *
         * 取 **min** 距离（最近观众）而不是各自档位：能看见整组的地方整组一起用最精细的档，
         * 不出现"半组近看、半组远看"而把同一组件的成员拆成不同前视窗。
         */
        fun addMember(visualRpm: Double, nearestSq: Double) {
            if (visualRpm > maxRpm) maxRpm = visualRpm
            if (nearestSq < this.nearestSq) this.nearestSq = nearestSq
        }

        /**
         * 用聚合出的 maxRpm / nearestSq 算出本组统一节拍。
         *
         * @param cachedLod 上一 tick 该组件（按 Clock 身份）用过的 LOD 档位；`null` 表示新组件
         *   （首次观察，直接用名义档，不做迟滞）。见 [lodWithHysteresis]：迟滞只作用于**降档**，
         *   升档立即生效，避免观众在 16 / 32 格边界移动时把整组前视窗来回重定时。
         */
        fun computeBeat(cachedLod: Int?) {
            lod = if (cachedLod == null) {
                SpinLayerTicker.lodFactorFor(nearestSq)
            } else {
                SpinLayerTicker.lodWithHysteresis(nearestSq, cachedLod)
            }
            val lookAhead = TickClock.componentForesightTicks(maxRpm, lod)
            val interval = TickClock.updateIntervalTicks(lookAhead)
            // 组件是否"在动"：最快成员在一个更新间隔内转过的角度是否超过角度死区。
            // 在动 → 死区整组不生效（所有成员按同一分桶一起发，绝不出现"快的发了、慢的被死区吞掉"）；
            // 近静止 → 全体一起被死区跳过（都停在同一个冻结角上，画面无差别）。
            val active = maxRpm * TickClock.DEGREES_PER_TICK_PER_RPM * interval >= SpinLayerTicker.ANGLE_SKIP_DEGREES
            beat = SharedBeat(lookAhead, active)
        }
    }

    /**
     * 一个传动组件**统一**的采样节拍：所有成员共用同一前视窗、同一更新间隔（= 前视窗/2）、同一分桶。
     *
     * 只有这样才能保证"同一组件的所有件在同一个 tick 下发、采样同一目标时刻"，从而在停/启、
     * 变速等瞬态里保持啮合（见 [TickClock.componentForesightTicks] 的推导）。
     *
     * @param lookAheadTicks 组统一前视窗（tick），= 客户端插值时长
     * @param active 组件是否"在动"（决定是否整组忽略角度死区）
     */
    internal class SharedBeat(
        @JvmField val lookAheadTicks: Int,
        @JvmField val active: Boolean,
    )

    /**
     * 第 2 遍：刷新该层的可见性 / LOD 缓存，并把它的转速与最近观众距离并入所属组件的 [GroupWindow]。
     *
     * 可见性缓存只在玩家快照版本变化时重算（每 [VIEWER_SNAPSHOT_PERIOD_TICKS]），其余 tick 直接读缓存，
     * 与旧实现同口径；无人观看时清掉已发角标记，下次有人看强制重发一帧。
     */
    private fun aggregateGroup(
        layer: Layer,
        reg: TrackerRegistry,
        players: List<PlayerPos>,
        version: Long,
        groups: HashMap<RotationDrive.Clock, GroupWindow>,
    ) {
        if (layer.viewerVersion != version) {
            layer.viewerVersion = version
            // 距离与 LOD 只在玩家快照重建时（每 VIEWER_SNAPSHOT_PERIOD_TICKS）算一次，不每 tick 读 player.location。
            // 合并层的 display.location 就是整段中心，所以可见性 / LOD 按整段中心算。
            val nearestSq = nearestViewerDistanceSq(layer, players)
            layer.nearestViewerSq = nearestSq
            layer.hasViewersCached = nearestSq.isFinite()
            layer.lodFactor = lodFactorFor(nearestSq)
        }
        if (!layer.hasViewersCached) {
            layer.hadViewers = false
            // 下次有人看时必须强制重发一次（期间角度早已走远，也可能实体已重建）。
            layer.angleState.lastSentAngle = Double.NaN
            return
        }
        // 未求解（快照缺失）的件不并入任何组件：它按停转处理（见 computeUpdate），不需要取窗。
        val applied = reg.appliedOf(layer.anchor) ?: return
        val drive = applied.drive
        val actualRpm = kotlin.math.abs(applied.multiplier) * 30.0
        val visualRpm = actualRpm * SpinLayerDisplay.visualRateScaleFor(actualRpm, applied.highSpeed)
        val g = groups.getOrPut(drive.clock) { GroupWindow() }
        g.addMember(visualRpm, layer.nearestViewerSq)
    }

    /**
     * 单件层与合并层共用的每 tick 处理：show → 角度（可见性/LOD 已在 [aggregateGroup] 刷新）。
     * 返回（可能新建的）批次表；懒分配，空闲 tick 零分配。
     *
     * @param groups 本 tick 的组件聚合表；按该层驱动所属 Clock 取统一节拍
     */
    private fun considerLayer(
        layer: Layer,
        reg: TrackerRegistry,
        now: Double,
        groups: HashMap<RotationDrive.Clock, GroupWindow>,
        current: HashMap<SectionKey, Batch>?,
    ): HashMap<SectionKey, Batch>? {
        // 无人观看：没有玩家在可见半径内就跳过角度计算与发包（原 playerCount()==0 的语义）。
        if (!layer.hasViewersCached) return current
        var show = false
        if (!layer.hadViewers) {
            // 玩家刚进入可见范围 / 首次有观看者：补一次 show，之后只更新 transformation。
            layer.hadViewers = true
            show = true
            // 进入可见范围要立即补一帧角度（否则按转速节流可能要再等 1~2 tick，"看到了但不动"）：
            // lastSentAngle 是 NaN（aggregateGroup 在无人观看时清掉），不会被死区/分桶跳过。
            layer.angleState.tickCounter = -1L
        }
        // 该层所属组件（同一 Clock 实例）的统一节拍；未求解 / 无驱动时为 null，退回逐层旧口径。
        val beat = reg.appliedOf(layer.anchor)?.drive?.let { groups[it.clock]?.beat }
        val update = computeUpdate(layer, reg, now, beat)
        if (!show && !update) return current
        val map = current ?: HashMap()
        val batch = map.getOrPut(layer.section) { Batch(layer.display.location) }
        if (show) batch.shows += layer
        if (update) batch.updates += layer
        return map
    }

    /**
     * 算本 tick 该层要不要写角度；要写时把角度/转速放进 display 的 pending 字段并返回 true。
     *
     * 只在全局 ticker 线程调用（[Layer] 的计数与 gate 都是单线程状态）。
     */
    private fun computeUpdate(layer: Layer, reg: TrackerRegistry, now: Double, beat: SharedBeat?): Boolean {
        // 一帧只取**一次**快照：驱动 / 倍率 / 高速档必须来自同一次求解发布。
        // 旧实现分三次查找（appliedMultiplierOf + driveOf + isHighSpeedAnchor），重算在两次查找之间
        // 发布时就会读到「新驱动 + 旧倍率」——方向与前视窗都错，角度随即被判成回退。
        val applied = reg.appliedOf(layer.anchor)
        // 未求解（整份快照缺失）一律按停转处理：绝不能回退到 anchor.rate（恒 1.0 = 30 RPM），
        // 否则区块重载后、首轮重算前的无源件会自己转起来。
        val multiplier = applied?.multiplier ?: 0f
        val phase = RotationDrive.meshPhase(
            GearType.byModelId(layer.anchor.modelId),
            layer.anchor.axis,
            layer.anchor.x, layer.anchor.y, layer.anchor.z,
        )
        val drive = applied?.drive
        // 视觉转速映射（修复"创造马达轴恒慢"）：默认上限内(<= SAFE_VISUAL_RPM=256)按真实转速显示
        // (rateScale=1)；仅在服主把 max-rotation-speed 调过 256 时才对超界件做**单调压缩**，
        // 只缩放角速度分量，不改真实 phase/offset/clock。
        // 前视量 / 更新间隔 / 下发插值时长 / pendingRpm 必须全部用同一个缩放后的值（下同）。
        val actualRpm = kotlin.math.abs(multiplier) * 30.0
        val rateScale = SpinLayerDisplay.visualRateScaleFor(actualRpm, applied?.highSpeed == true)
        val angle = advanceAngle(
            state = layer.angleState,
            drive = drive,
            multiplier = multiplier,
            phase = phase,
            now = now,
            lodFactor = layer.lodFactor,
            label = layer.display.key,
            rateScale = rateScale,
            // 组件统一节拍：同一条传动网的每个成员用同一个前视窗 / 分桶 / 死区口径，
            // 停启与变速瞬态才不会各走各的（见 TickClock.componentForesightTicks）。
            sharedBeat = beat,
        ) ?: return false
        layer.display.pendingAngle = angle
        // 必须把本帧转速一并交给 updateAngle：它用这个值算 interpolationTicksFor(rpm)。
        // 停转帧的转速为 0，updateAngle 会按 [SpinLayerDisplay.interpolationTicksFor] 取最长插值。
        layer.display.pendingRpm = actualRpm * rateScale
        // 插值时长必须与前视量同值（含 LOD 与视觉降速缩放），否则客户端插值终点与目标时刻错位。
        layer.display.pendingInterpolationTicks = layer.angleState.lastSentInterpolationTicks
        return true
    }

    /**
     * 纯逻辑：推进一步该层“要下发的连续角”，返回 null 表示本 tick 不发。
     *
     * 抽出来是为了能脱离 Bukkit/实体单测（见 `SpinLayerStopAlignmentTest`）。角度来源、节流、
     * 单调性守卫、死区跳过的口径与生产完全一致。
     *
     * ## 停转分支的相位冻结口径（两个 bug 的根因修复）
     *
     * 停转（[multiplier] ≈ 0）时**必须把旋转层冻结到驱动时钟的冻结角 F**，而不是：
     * 1. 直接 `return null`（旧行为）——那样每层会停在它“上一次移动时”下发的目标角上，而那个
     *    目标角是在 `now + 前视量` 采样的（前视量因转速/LOD 而异），往往不等于时钟真正冻结的
     *    F：同一传动链上相邻两件会因此停在**不同角度**（截面错位），且比 F **超前**（可预测停转）
     *    或**滞后**（减速停转）。这是 bug 1 的根因。
     * 2. 用回退公式 `angleAt(now, 0, phase)`（= phase，通常 0）——那会把件**拽到 0°**，而它真实
     *    该停在 F；重启时时钟从 F 继续、客户端却停在 0，于是先“回转”一段再正向转。这是 bug 2。
     *
     * 正确做法：下发一帧 `drive.rawAngleAt(now + 插值上限)`（正常停转时 Clock 已 rate=0，恒等于 F；
     * 冲突冻结也把时钟冻结在 `now + 插值上限`，同样等于 F）。这样同链所有件都落到同一个 F：
     * 停转对齐（bug 1），重启从 F 连续正转（bug 2）。用死区 [shouldSkipAngleWrite] 去重后，这一帧
     * 只在“与上次已发角不同 / 插值时长变化”时发一次，不会每 tick 重复触发客户端抽动。
     *
     * @param state 该层的可变态（节拍计数 / 守卫 / 上次已发）
     * @param drive 该锚点当前的 modifier 驱动；null 表示 clip 回退（无 Clock）
     * @param multiplier 带符号网络倍率（[TrackerRegistry.appliedMultiplierOf]）
     * @param phase 啮合相位（[RotationDrive.meshPhase]）
     * @param now 全局 tick（[RotationDrive.nowTicks] 口径）
     * @param lodFactor 距离 LOD 系数（1/2/4）
     * @param label 日志标识（旋转层 key）
     * @param rateScale 角速度缩放（`0..1`，1 = 原速）：默认上限内恒为 1；仅在超 [SpinLayerDisplay.SAFE_VISUAL_RPM]
     *   的高转速下 < 1（见 [SpinLayerDisplay.visualRateScaleFor]）。只缩放驱动里随时间增长的分量；
     *   前视量与插值时长也随之缩短/拉长，使单段角位移仍 < 180°。
     * @param sharedBeat 组件统一节拍（同一 Clock 的所有成员共用）；`null` = 退回逐层各自取窗的旧口径。
     *   生产路径总是传入（见 [computeUpdate]），单测默认不传即可复现旧行为。
     * @return 要下发的连续角；null = 本 tick 不发
     */
    internal fun advanceAngle(
        state: AngleState,
        drive: RotationDrive.Drive?,
        multiplier: Float,
        phase: Double,
        now: Double,
        lodFactor: Int,
        label: String = "spinlayer",
        rateScale: Double = 1.0,
        sharedBeat: SharedBeat? = null,
    ): Double? {
        val rpmForLookAhead = kotlin.math.abs(multiplier) * 30.0 * rateScale
        if (rpmForLookAhead <= 1.0e-3) return stoppedFreezeAngle(state, drive, multiplier, phase, now, label)
        // 重新转起来了：解除停转钉住状态（下一次停转要按当时的时钟重新判断）。
        state.stopHeldAngle = Double.NaN
        state.stopHeldGeneration = Long.MIN_VALUE
        // 前视量优先取**组件统一**值（同一条传动网的所有成员必须同窗、同间隔、同分桶，否则停/启瞬态
        // 各层爬向冻结角的速率比不等于传动比，啮合被破坏）。没有组件节拍时才退回逐层自算（单测/旧口径）。
        // 前视量 / 间隔 / 分桶 / 目标时刻全部来自 [TickClock]，与运动层同一套口径。
        val lookAheadTicks = sharedBeat?.lookAheadTicks ?: TickClock.foresightTicksFor(rpmForLookAhead, lodFactor)
        val interval = TickClock.updateIntervalTicks(lookAheadTicks)
        state.tickCounter++
        // 节拍对齐到全局 tick（错位修复）：旧实现用每层自己的 tickCounter 取模，相邻件因生成/进入视野时刻
        // 不同而在不同 tick 下发；一旦时钟变速（曲柄滑行、重算），各层客户端补间的追赶误差不同步，
        // 同轴相邻件就会错开，低速时间隔可达 30 tick、要好几秒才收敛。改为 floor(now / interval) 分桶：
        // 同间隔的层在同一 tick 触发、目标角相同，客户端补间逐帧一致。每桶最多一次，发包频率不变。
        // lastSentAngle 为 NaN（首次 / 刚进入视野）时立即发一帧，替代原 tickCounter = -1 的强制命中。
        val bucket = TickClock.bucketOf(now, interval)
        if (!state.lastSentAngle.isNaN() && bucket == state.lastFireBucket) return null
        state.lastFireBucket = bucket
        val targetTick = TickClock.targetTick(now, lookAheadTicks)
        val rawAngle = drive?.scaledRawAngleAt(targetTick, rateScale)
            ?: angleAt(targetTick, (multiplier.toDouble() * rateScale).toFloat(), phase)
        // 单调守卫：重算换倍率/换驱动的瞬态里，前视采样的结果可能落在上一帧已发出的前视角之后，
        // 见 [holdMonotone]（这里不退帧、不放宽阈值，而是把角度钉住等新驱动角追上来）。
        val monotone = holdMonotone(state, rawAngle, multiplier)
        val angle = acceptAngle(state.gate, monotone, multiplier, drive?.generation ?: 0L, label) ?: return null
        // 极低转速死区：与上次**已发出**的角度差 < 0.25° 且插值时长未变 → 整次跳过（不写 metadata、不派发任务）。
        // 因为基准是"上次已发"而不是"上次算出"，被跳过的增量会累积，下一次一定会发出去，不会漂移。
        // 组件"在动"时**整组忽略死区**（每个成员都按同一分桶发）：若让慢成员被死区单独吞掉、快成员照发，
        // 同组的下发 tick 集合就不再相同，停/启时会重新错开——这正是死区必须统一触发的原因。
        // 组件近静止时所有成员的帧间增量都低于死区，会**一起**被跳过，画面无差别。
        val skipByDeadband = sharedBeat?.active != true &&
            shouldSkipAngleWrite(state.lastSentAngle, angle, state.lastSentInterpolationTicks, lookAheadTicks)
        if (skipByDeadband) {
            return null
        }
        state.lastSentAngle = angle
        state.lastSentInterpolationTicks = lookAheadTicks
        return angle
    }

    /**
     * 停转帧：把该层冻结到驱动时钟的**冻结角 F**（见 [advanceAngle] 的停转口径说明）。
     *
     * 前视量取 [SpinLayerDisplay.INTERPOLATION_DURATION_TICKS]（= conflict 冻结用的同一前视量）：
     * 正常停转时 Clock 早已 rate=0，`rawAngleAt(now + 该值)` 恒为 F；conflict 恰好把时钟冻结在
     * `now + 该值`，也等于 F。无 Drive（clip 回退）时退回旧回退公式（保持原行为）。
     */
    private fun stoppedFreezeAngle(
        state: AngleState,
        drive: RotationDrive.Drive?,
        multiplier: Float,
        phase: Double,
        now: Double,
        label: String,
    ): Double? {
        val freezeLookAhead = SpinLayerDisplay.INTERPOLATION_DURATION_TICKS.toDouble()
        val rawAngle = drive?.rawAngleAt(now + freezeLookAhead) ?: angleAt(now, multiplier, phase)
        // 冻结角落在上一帧已发角之后（时钟早于本帧就已冻结）时不许下发它：那会让画面往回补间。
        val held = holdStopMonotone(state, drive, rawAngle, now)
        // 方向传 0（停转）：acceptAngle 把“方向切换”当合法重置，接受这一帧并重建基准。
        val angle = acceptAngle(state.gate, held, 0f, drive?.generation ?: 0L, label) ?: return null
        if (shouldSkipAngleWrite(state.lastSentAngle, angle, state.lastSentInterpolationTicks, freezeLookAhead.toInt())) {
            return null
        }
        state.lastSentAngle = angle
        state.lastSentInterpolationTicks = freezeLookAhead.toInt()
        return angle
    }

    /**
     * 纯函数：停转帧的**不回退**守卫（"停转瞬间反向回转"的修复核心）。
     *
     * ## 为什么会回退
     *
     * 停转帧下发的是驱动时钟的冻结角 `F = rawAngleAt(now + 插值上限)`，正常停转时时钟早已
     * `rate = 0`，恒等于 `F`。而上一帧（移动帧）下发的是**前视角** `angle(上一帧 + lookAhead)`。
     * 两者的差可以拆成两段，性质完全不同：
     *
     * - **前视量**（`该件角速度 × (上一帧 + lookAhead − 冻结 tick)`）：客户端在收到停转帧的这一刻
     *   还没走到那个前视角，它只是"承诺过的未来姿态"。下发 `F` 抹掉这段承诺，**画面上看不见**
     *   —— 客户端此刻的位置本来就是 `F` 附近。
     * - **冻结滞后**（`该件角速度 × (本帧 − 冻结 tick)`）：重算线程把时钟冻结在 `stopTick`，展示
     *   线程每 2 tick 才跑一次，所以要晚 0~2 tick 才看到倍率变 0。这段时间里客户端已经按前视承诺
     *   **越过了** `F`；下发 `F` 就是把它往回拽 —— 256 RPM 下 2 tick 就是 153.6°，客户端四元数走
     *   最短路径，画面上是明确的倒转。
     *
     * ## 处理口径
     *
     * 只有第二种（冻结滞后 > 0）才拦：把该层钉在上一帧已发角上，并记住这个角一直沿用到重新转起来。
     * 第一种（冻结就在本帧）不拦：那时客户端刚好走到 `F`，按"同链所有件冻结到同一个 F"的
     * 对齐口径下发冻结角才是对的（见 [stoppedFreezeAngle] 与 `SpinLayerStopAlignmentTest`）。
     *
     * 与"取消高速解耦"无关：这里只看时钟的冻结时刻与已发角，不碰任何啮合/offset 逻辑。
     *
     * @param state 该层状态（读 [AngleState.lastSentAngle] / 写 [AngleState.stopHeldAngle]）
     * @param drive 该锚点当前的驱动；null（clip 回退）时不拦，保持原行为
     * @param freezeAngle 本帧冻结角（连续角）
     * @param now 本帧时刻（全局 tick）
     * @return 本帧实际应下发的连续角
     */
    internal fun holdStopMonotone(
        state: AngleState,
        drive: RotationDrive.Drive?,
        freezeAngle: Double,
        now: Double,
    ): Double {
        val last = state.lastSentAngle
        if (last.isNaN()) return freezeAngle
        val generation = drive?.generation ?: return freezeAngle
        // 换时钟是合法断点（网络拆分/合并），交给 acceptAngle 重置基准，绝不在这里拦。
        if (state.gate.lastClockGeneration != generation) return freezeAngle
        // 已经钉住且还是同一个时钟：沿用同一个角，避免每 tick 重算冻结角又被同一个判断挡回来。
        if (!state.stopHeldAngle.isNaN() && state.stopHeldGeneration == generation) return state.stopHeldAngle
        val direction = state.gate.lastDirection
        // 本来就没在转（首帧 / 一直停着）：没有"往回走"可言。
        if (direction == 0) return freezeAngle
        if (!isAngleRegression(last, freezeAngle, direction)) return freezeAngle
        // 半圈以上的单次回退是合法重置（见 [isAngleReset]），与 [holdMonotone] 同口径放行。
        if (isAngleReset(last, freezeAngle, direction)) return freezeAngle
        // 冻结就发生在本帧：客户端还没越过冻结角，下发它是"停在对的角度上"，不是回退。
        val stoppedAt = drive.clock.stoppedSince(now) ?: return freezeAngle
        if (now - stoppedAt <= RotationDrive.Clock.TIME_EPSILON) return freezeAngle
        state.stopHeldAngle = last
        state.stopHeldGeneration = generation
        return last
    }

    /**
     * 在分段所属区域线程上依次执行本 tick 的 show 与角度写入。
     *
     * 分段是按坐标对齐的 [SECTION_SIZE_CHUNKS] 方格，正常情况下整块落在同一个 Folia region 内；
     * 但 grid-exponent 被服主调得比分段还小时可能跨 region，所以每个成员先校验线程归属，
     * 不属于当前线程的单独再派发一次（正确性优先，只在罕见配置下多一次调度）。
     */
    private fun runBatch(p: Plugin, batch: Batch) {
        for (layer in batch.shows) {
            // 虚拟实体：可见性由 VirtualEntityHub 在每个玩家自己的区域线程上收敛，
            // 既不需要逐个 showEntity，也不需要借道区域线程（省一次调度 + 一次跨区读玩家坐标）。
            if (!layer.display.needsRegionThread) continue
            val loc = layer.display.location
            if (RegionDispatcher.ownsCurrentThread(loc)) {
                runCatching { layer.display.showNearby() }
                // 静态层（顶板）与旋转层同可见规则：旋转层补 show 时同步补静态层的 show。
                statics[layer.key]?.let { runCatching { it.showNearby() } }
            } else {
                RegionDispatcher.runAt(p, loc) {
                    layer.display.showNearby()
                    statics[layer.key]?.let { runCatching { it.showNearby() } }
                }
            }
        }
        for (layer in batch.updates) {
            // 虚拟实体：setter 是纯内存写，任意线程可调用，直接内联省掉区域调度
            if (!layer.display.needsRegionThread) {
                runCatching { layer.display.tickTask.run() }
                continue
            }
            val loc = layer.display.location
            if (RegionDispatcher.ownsCurrentThread(loc)) {
                runCatching { layer.display.tickTask.run() }
            } else {
                RegionDispatcher.runAt(p, loc, layer.display.tickTask)
            }
        }
    }

    /** 重建在线玩家快照（世界名 + 坐标，纯数值，不持有 Location）并递增版本号。 */
    private fun rebuildPlayerSnapshot() {
        val onlinePlayers = Bukkit.getOnlinePlayers()
        val snapshot = ArrayList<PlayerPos>(onlinePlayers.size)
        for (player in onlinePlayers) {
            if (!player.isOnline) continue
            val loc = player.eyeLocation
            val dir = loc.direction
            snapshot += PlayerPos(player.world, loc.x, loc.y, loc.z, dir.x, dir.y, dir.z)
        }
        playerSnapshot = snapshot
        viewerSnapshotVersion++
    }

    /**
     * 可见半径内**最近观看玩家**的距离平方；无人观看返回 `+∞`（供 [lodFactorFor] 选档）。
     *
     * 为什么不再用 `tracker.playerCount()`：本轮接管件根本不创建 旧版模型 tracker，
     * `trackerOf` 恒为 null。这里沿用在线的玩家快照 + 距离判断，语义与
     * [SpinLayerDisplay.showNearby] 的 32 格（[SpinLayerDisplay.VIEW_RADIUS_BLOCKS]）一致：
     * 有人可能看见才更新，没人看就整件跳过。
     *
     * 线程：全局任务只读在线玩家列表与位置，与 `HoverTicker` 的全局巡检口径一致；
     * 真正的实体写入仍然经 [RegionDispatcher.runAtSmart] 回到区域线程。
     *
     * ## 视线剔除：距离 + 视锥，不做遮挡射线
     *
     * 判定 = 32 格距离闸门 && [withinViewCone]；结果按玩家快照版本缓存，每
     * [VIEWER_SNAPSHOT_PERIOD_TICKS]（10 tick）复核一次，中间 tick 只读缓存。
     *
     * 为什么不调 `player.hasLineOfSight(entity)`：它是逐方块射线，要读沿途区块，Folia 下只能在
     * **玩家所在**区域线程调用，而本方法跑在全局线程；要用就得每层每玩家投递一次实体任务再回收
     * 结果，调度成本比它省下的发包还贵。被墙挡住但在视锥内的层仍会更新，这是有意的取舍。
     */
    private fun nearestViewerDistanceSq(layer: Layer, players: List<PlayerPos>): Double {
        val loc = layer.display.location
        val world = loc.world ?: return Double.POSITIVE_INFINITY
        var best = Double.POSITIVE_INFINITY
        for (pp in players) {
            if (pp.world !== world) continue
            // 目标 - 眼睛：先用距离做快速闸门，再用视线夹角剔除背后的层。
            val dx = loc.x - pp.x
            val dy = loc.y - pp.y
            val dz = loc.z - pp.z
            if (!withinViewRange(dx, dy, dz) || !withinViewCone(dx, dy, dz, pp.lookX, pp.lookY, pp.lookZ)) continue
            val d = dx * dx + dy * dy + dz * dz
            if (d < best) best = d
        }
        return best
    }

    /**
     * 纯函数：按到最近观看玩家的距离平方选 LOD 档位系数。
     *
     * - `< 16 格` → ×1（近处观感不变，结果与无 LOD 逐位相同）；
     * - `16 ~ 32 格` → ×2；
     * - `≥ 32 格`（32~64）→ ×4。当前可见半径为 32，所以这一档只在边界上命中，保留它是为了半径将来放宽时口径不变。
     *
     * 距离来自玩家快照（每 [VIEWER_SNAPSHOT_PERIOD_TICKS] 重建），不在每 tick 读 `player.location`。
     * 非有限值（无人观看）返回 1，不会被使用。
     */
    internal fun lodFactorFor(distanceSq: Double): Int = when {
        !distanceSq.isFinite() -> 1
        distanceSq < LOD_NEAR_BLOCKS * LOD_NEAR_BLOCKS -> 1
        distanceSq < LOD_MID_BLOCKS * LOD_MID_BLOCKS -> 2
        else -> 4
    }

    /**
     * 纯函数：**组件级** LOD 档位的迟滞选择（只作用于降档，升档立即生效）。
     *
     * ## 为什么需要迟滞
     *
     * LOD 是**按组件统一**施加的（见 [GroupWindow.computeBeat]），所以一次档位变化会把整条传动网
     * 的所有成员一起重定时。而前视窗在 1↔2 档之间的差在低速时非常大（0.5~4 RPM 差 60 tick，
     * 见 `TickClock.foresightTicksFor`）。观众在 16 格边界附近走动时，每 [VIEWER_SNAPSHOT_PERIOD_TICKS]
     * （10 tick）重建一次快照，距离在 `16 ± 0.2 格` 抖动就会让整组在 60 / 120 tick 之间反复跳变：
     * 每次升窗目标时刻后移、每次降窗目标时刻前移 60 tick，画面表现为反复的速度抽动，
     * 降档时还会触发 [holdMonotone] 的钉住。
     *
     * ## 口径
     *
     * - **升档（变近，档位更精细）立即采用**：近观众必须及时看到更平滑的画面，不能因为迟滞而迟钝；
     * - **降档（变远）需要越过"当前档位的下一档门槛 + [LOD_HYSTERESIS_BLOCKS]"** 才生效：
     *   观众要在新档位区间里稳定待够一段距离才降频，避免边界抖动；
     * - 迟滞只改变"何时降档"，不改变档位数值本身（1/2/4 与 [lodFactorFor] 完全一致），
     *   因此不会把同一组件的成员拆成不同前视窗。
     *
     * @param distanceSq 组内最近观众的距离平方
     * @param cachedLod 上一 tick 该组件采用的档位（1 / 2 / 4）
     */
    internal fun lodWithHysteresis(distanceSq: Double, cachedLod: Int): Int {
        val nominal = lodFactorFor(distanceSq)
        // 变近或不变：立即采用（近观众及时升级）。
        if (nominal <= cachedLod) return nominal
        // 变远：必须越过"当前档位的下一档门槛 + 余量"才降档。
        if (!distanceSq.isFinite()) return nominal
        val distance = kotlin.math.sqrt(distanceSq)
        val downgradeAt = when (cachedLod) {
            1 -> LOD_NEAR_BLOCKS + LOD_HYSTERESIS_BLOCKS
            2 -> LOD_MID_BLOCKS + LOD_HYSTERESIS_BLOCKS
            else -> Double.POSITIVE_INFINITY
        }
        return if (distance > downgradeAt) nominal else cachedLod
    }

    /**
     * 纯函数：含距离 LOD 的插值时长（tick）。更新间隔 = 本值 / 2，前视量 = 本值。
     *
     * 远处把间隔放大 [lodFactor] 倍，插值时长随之放大，**单段角位移也同倍放大**。
     * 四元数走最短路径，单段 ≥ 180° 会反向，所以放大受两道上限约束，取较小值：
     * 1. 角度上限：`floor(LOD_MAX_SEGMENT_DEGREES / (0.3 × rpm))`（170°，< 180° 留 10° 余量）；
     * 2. 时长上限：[LOD_MAX_INTERPOLATION_TICKS]（120 tick，限制远处变速滞后 ≤ 6 秒）。
     *
     * 结果再与基础值 [SpinLayerDisplay.interpolationTicksFor] 取较大值：LOD 只能放大、不能缩短；
     * 基础值本身已经 ≥ 角度上限的件（如 256 RPM 的 2 tick），LOD 不再放大。
     * 因此 `lodFactor = 1` 时恒等于基础值，近处观感不受影响。
     *
     * 例：4 RPM 远档 60×4=240 → 角度上限 141 → 时长上限 120 → 120 tick（单段 144°）；
     * 32 RPM 中档 15×2=30 → 角度上限 17 → 17 tick（单段 163.2°）；
     * 128 RPM 中档 3×2=6 → 角度上限 4 → 4 tick（单段 153.6°）。
     */
    internal fun lodInterpolationTicksFor(rpm: Double, lodFactor: Int): Int =
        TickClock.foresightTicksFor(rpm, lodFactor)

    /**
     * 纯函数：目标是否在玩家视锥内（含近身豁免）。
     *
     * - `|d| ≤` [NEAR_ALWAYS_VISIBLE_BLOCKS]：一律算可见。大件（大水车半径 1.5 格）中心可能在背后、
     *   边缘却在屏幕里；近处转身也最快，0.5 秒复核延迟在近处最显眼。
     * - 否则要求 `cos(视线, d) ≥` [VIEW_CONE_COS]（半角 100°）。原版 FOV 上限 110° 是**竖直**视角，
     *   宽屏下对角半视角可到约 75°；再留 25° 给 [VIEWER_SNAPSHOT_PERIOD_TICKS] 内的转头余量。
     *
     * 不做遮挡射线（`hasLineOfSight`）的原因见 [hasNearbyViewers]。
     *
     * @param dx 目标相对玩家眼睛的位移 X（`look` 必须是单位向量）
     */
    internal fun withinViewCone(
        dx: Double, dy: Double, dz: Double,
        lookX: Double, lookY: Double, lookZ: Double,
    ): Boolean {
        val distSq = dx * dx + dy * dy + dz * dz
        if (distSq <= NEAR_ALWAYS_VISIBLE_BLOCKS * NEAR_ALWAYS_VISIBLE_BLOCKS) return true
        val dot = dx * lookX + dy * lookY + dz * lookZ
        // dot / |d| ≥ cos  ⇔  dot ≥ cos·|d|（cos 为负时两边不能直接平方，保持开方形式）
        return dot >= VIEW_CONE_COS * kotlin.math.sqrt(distSq)
    }

    /** 纯函数：相对位移是否在 [VIEWER_RANGE_BLOCKS] 内。 */
    internal fun withinViewRange(dx: Double, dy: Double, dz: Double): Boolean =
        dx * dx + dy * dy + dz * dz <= VIEWER_RANGE_BLOCKS * VIEWER_RANGE_BLOCKS

    /**
     * 纯函数：本次角度写入能否整次跳过。
     *
     * 条件同时满足才跳过：
     * - 之前已经发过（[lastSentAngle] 非 NaN）；
     * - 插值时长没变（变了必须重发，前视量依赖它）；
     * - 与上次已发角度之差 < [ANGLE_SKIP_DEGREES]。
     *
     * 为什么 0.25° 看不出：最大的接管件（大水车）半径约 1.5 格 = 24 像素纹理，
     * 0.25° 对应弧长 24 × 0.25 × π / 180 ≈ 0.1 个纹理像素，低于一个纹素。
     * 正常转速下单次更新角远大于 0.25°（1 RPM、3 tick 间隔已有 0.9°），这条只在
     * 曲柄滑行尾段等 < 0.28 RPM 的情形触发。
     */
    internal fun shouldSkipAngleWrite(
        lastSentAngle: Double,
        angle: Double,
        lastInterpolationTicks: Int,
        interpolationTicks: Int,
    ): Boolean {
        if (lastSentAngle.isNaN()) return false
        if (lastInterpolationTicks != interpolationTicks) return false
        return kotlin.math.abs(angle - lastSentAngle) < ANGLE_SKIP_DEGREES
    }

    /**
     * 纯函数：方块坐标所属的批量分段。
     *
     * 分段 = [SECTION_SIZE_CHUNKS]×[SECTION_SIZE_CHUNKS] 区块的对齐方格（`shr` 对负坐标向下取整，
     * 与 Folia 的 section 对齐方式一致）。Folia 默认 grid-exponent=4（16×16 区块），
     * 4×4 区块的对齐方格必然整块落在一个 region section 里。
     */
    internal fun sectionKeyOf(world: String, blockX: Int, blockZ: Int): SectionKey =
        SectionKey(world, (blockX shr 4) shr SECTION_SHIFT_CHUNKS, (blockZ shr 4) shr SECTION_SHIFT_CHUNKS)

    /**
     * 每层的角度推进状态：更新节拍计数 + 单调性守卫 + 上次已发角/插值时长。
     *
     * 纯状态，不依赖 Bukkit / 实体，单测可直接构造（[advanceAngle] 的入参）。
     * 从 [Layer] 里抽出来，是为了让停转冻结/重启连续性的逻辑能脱离真实实体离线钉住。
     */
    internal class AngleState {
        /** 每层自己的更新节拍计数（按转速/LOD 节流；见 [advanceAngle]）。 */
        var tickCounter: Long = 0L

        /** 上次触发下发的全局节拍桶 `floor(now / interval)`；同桶内不再触发（见 [advanceAngle]）。 */
        var lastFireBucket: Long = Long.MIN_VALUE

        /** 角度单调性状态机（见 [acceptAngle]）。 */
        var gate: AngleGate = AngleGate()

        /**
         * 上一次真正派发给实体的角度（连续角）；NaN 表示还没发过 / 需要强制重发。
         *
         * 用于 [shouldSkipAngleWrite]：与"上一次发出去的值"比较（而不是上一次算出来的值），
         * 所以被跳过的微小增量会累积，最终误差恒 < [ANGLE_SKIP_DEGREES]，不会漂移。
         */
        var lastSentAngle: Double = Double.NaN

        /** 上一次派发时对应的插值时长（tick）；时长变化时必须重发。 */
        var lastSentInterpolationTicks: Int = -1

        /**
         * 停转后**钉住**的已承诺角（连续角）；NaN = 没有钉住。
         *
         * 见 [holdStopMonotone]：时钟在展示线程看到"倍率变 0"之前就已冻结时，冻结角落在上一帧
         * 已发角之后，下发它会让客户端反向补间。此时把这一层钉在已承诺角上，并一直沿用（而不是
         * 每 tick 重算一遍冻结角再被同一个判断挡回来），直到该层重新转起来才清空。
         */
        var stopHeldAngle: Double = Double.NaN

        /** [stopHeldAngle] 所属的 Clock 代际；换时钟（合法断点）时必须重新判断。 */
        var stopHeldGeneration: Long = Long.MIN_VALUE
    }

    /**
     * 角度接收状态机：纯状态，不依赖 Bukkit / 实体，单测可直接构造。
     *
     * 抽出来的目的：A1 的三个关键边界（首帧、同代小幅回退、Clock 重建）必须能离线钉住，
     * 不需要真的生成 [SpinLayerDisplay]。
     */
    internal class AngleGate {
        /** 上一次接受的角度（连续角，可超过 360°）；null 表示还没收到第一帧。 */
        var lastRawAngle: Double? = null

        /** 上一次的方向（+1 / -1 / 0），用于区分"真实反转"和"角度回退"。 */
        var lastDirection: Int = 0

        /** 上一次接受的 Clock 代际；null 表示还没收到第一帧。 */
        var lastClockGeneration: Long? = null

        /** 该层是否已经就角度回退告过警（只告一次，避免刷屏）。 */
        var warnedBackward: Boolean = false
    }

    /**
     * 单调性守卫：返回要下发的角度；检测到异常回退时返回 null（跳过该帧）。
     *
     * 判定顺序（A1 的修复核心）：
     * 1. **Clock 代际变化** → 重置基准并接受本帧。网络拆分/合并时 `claimClock` 会
     *    `new Clock(start % 360)`，连续角从例如 1000° 掉到 280°；若不看代际，之后每帧
     *    都会被判成回退、`lastRawAngle` 永不更新，齿轮永久不动。
     * 2. 首帧 / 方向改变 → 接受并建立基准。
     * 3. 同代 Clock 内的回退：单次 > 180° 视为合法重置（兜底，覆盖调用方漏传新代际的
     *    旧路径）；小幅回退仍判异常，只告一次警并跳过该帧。
     *
     * @param gate 层自己的状态机
     * @param rawAngle 本帧连续角（不取模）
     * @param multiplier 带符号网络倍率（决定方向）
     * @param generation 本帧 Drive 的 Clock 代际；没有 Drive（clip 回退）时传 0
     * @param label 日志标识（旋转层 key）
     */
    internal fun acceptAngle(
        gate: AngleGate,
        rawAngle: Double,
        multiplier: Float,
        generation: Long,
        label: String = "test",
    ): Double? {
        val direction = directionOf(multiplier)
        val previousGeneration = gate.lastClockGeneration
        if (previousGeneration == null || previousGeneration != generation) {
            gate.lastClockGeneration = generation
            gate.lastRawAngle = rawAngle
            gate.lastDirection = direction
            // 新时钟是新生命周期：允许重新告警，避免第一代的问题把新一代的告警吞掉。
            gate.warnedBackward = false
            return rawAngle
        }
        val previous = gate.lastRawAngle
        if (previous == null || direction != gate.lastDirection) {
            gate.lastRawAngle = rawAngle
            gate.lastDirection = direction
            return rawAngle
        }
        if (isAngleRegression(previous, rawAngle, direction)) {
            if (isAngleReset(previous, rawAngle, direction)) {
                // 兜底（a 之外的 b）：单次回退超过半圈不可能是正常的帧间误差。
                // 即便代际号没变，也按合法重置处理，让角度基准重新建立。
                gate.lastRawAngle = rawAngle
                gate.lastDirection = direction
                return rawAngle
            }
            if (!gate.warnedBackward) {
                gate.warnedBackward = true
                logger?.warning(
                    "[spinlayer] $label 检测到角度回退" +
                        "（上一帧 ${"%.3f".format(previous)}°，本帧 ${"%.3f".format(rawAngle)}°，方向=$direction），" +
                        "已跳过该帧；不会强行拉回，请检查传动网时钟",
                )
            }
            return null
        }
        gate.lastRawAngle = rawAngle
        return rawAngle
    }

    /**
     * 纯函数：**前视采样时刻与实际转速不匹配**时的单调守卫（"重算瞬间角度回退"的修复核心）。
     *
     * ## 为什么会回退
     *
     * 展示层下发的是**前视角**：目标时刻 = `now + lookAheadTicks`，而 `lookAheadTicks` 由
     * [SpinLayerDisplay.interpolationTicksFor] 按"单段角位移 < 150°"反推，量级是 `rate × 窗宽 ≈ 150°`
     * ——也就是说上一帧承诺给客户端的是一个**领先当前约 150° 的未来姿态**。
     *
     * 重算把新驱动钉在 `now`（[RotationDrive.Drive.offset] 保证 `rawAngleAt(now)` 与重算前一致），
     * 于是重算之后每一帧仍在 `now + 窗` 上采样。只要倍率变了、窗宽跟着变，两次采样覆盖的
     * **时刻不同**，同一驱动在不同时刻的角就会往回走：
     *
     * - 256 RPM → 1 RPM：窗宽 2 tick → 60 tick，前视图从"未来 153.6°"缩到"未来 18°"，
     *   新的采样角比上一帧已发出的**小一百多度**（实测日志 −114.75° 即此量级）；
     * - 1 RPM → 256 RPM：窗宽反向收缩，采样时刻倒退，同样出现负增量。
     *
     * 与"时钟被重置"无关：[RotationDrive.Clock.retime] 承前角续走、`generation` 也没变，
     * 所以代际判定与半圈兜底都不会命中也**不应该**命中——这是前视窗口本身的瞬态。
     *
     * ## 处理口径
     *
     * 不删告警、不放宽阈值、也不丢帧，而是把这一帧**钉在上次已发角**：
     * 角度不倒退、方向不翻转；等新的（更慢的）驱动角追上已发出的角之后自动恢复推进
     * （自愈，不留永久相位偏移，也不影响同网啮合的稳态关系）。
     *
     * `> 180°` 的单次回退仍按 [acceptAngle] 的"合法重置"口径放行（网络拆分/时钟重建）。
     *
     * @param state 该层状态（读 [AngleState.lastSentAngle]）
     * @param rawAngle 本帧前视采样得到的连续角
     * @param multiplier 本帧带符号倍率（决定运动方向）
     * @return 本帧实际应采用的连续角
     */
    internal fun holdMonotone(state: AngleState, rawAngle: Double, multiplier: Float): Double {
        val last = state.lastSentAngle
        if (last.isNaN()) return rawAngle
        val direction = directionOf(multiplier)
        // 方向真的变了（源反转）：这是新一轮运动，交给 [acceptAngle] 的"方向切换 = 合法重置"处理。
        // 这里若也钉住，齿轮会僵在反转起点上，等驱动角绕回来才动 —— 那是另一个 bug。
        if (direction != state.gate.lastDirection) return rawAngle
        if (!isAngleRegression(last, rawAngle, direction)) return rawAngle
        if (isAngleReset(last, rawAngle, direction)) return rawAngle
        return last
    }

    /**
     * 纯函数：角度是否发生了与当前方向相反的回退。
     *
     * @param previous 上一帧连续角
     * @param current 本帧连续角
     * @param direction +1 正转、-1 反转、0 停转
     */
    internal fun isAngleRegression(previous: Double, current: Double, direction: Int): Boolean = when (direction) {
        1 -> current < previous - ANGLE_EPSILON
        -1 -> current > previous + ANGLE_EPSILON
        else -> false
    }

    /**
     * 纯函数：本次回退是否大到只能解释为**合法重置**（单次 > 180°）。
     *
     * 为什么兜底要保留：代际号覆盖了所有 `claimClock` 新建 Clock 的路径，但角度来源
     * 今后若新增别的 Drive 生成方式（例如外部直接替换 Slot.drive）、或旧调用方漏传代际，
     * 单次半圈以上的跳变都不可能是"正常帧间误差"。把阈值放在 180°：正常帧间转角
     * 在 2 tick 内最大也只有 2 × 8.53 × 9 ≈ 154°（默认 256 RPM 上限），不会误判。
     */
    internal fun isAngleReset(previous: Double, current: Double, direction: Int): Boolean = when (direction) {
        1 -> previous - current > RESET_REGRESSION_DEGREES
        -1 -> current - previous > RESET_REGRESSION_DEGREES
        else -> false
    }

    /** 倍率 → 方向（+1 / -1 / 0）。 */
    private fun directionOf(multiplier: Float): Int = when {
        multiplier > 1.0e-6f -> 1
        multiplier < -1.0e-6f -> -1
        else -> 0
    }

    /**
     * 旋转层的唯一 key：`world|x|y|z|modelId|axis|clip|yOffset|mounted`。
     *
     * 必须带上 modelId / mounted：手摇曲柄吸附在宿主轴心上时与宿主共用方块坐标
     * （[AnimationAnchor.mounted]），只按坐标会互相覆盖；同坐标的宿主与挂载件都要各自有一层。
     * axis / clip / yOffset 也进 key：同一个模型 ID 在不同轴向或 clip 下的姿态不同，
     * 若共用 key 会把其中一层的实体顶掉（视觉上同样表现为“少一个/两个模型”）。
     */
    private fun key(anchor: AnimationAnchor): String =
        "${anchor.world}|${anchor.x}|${anchor.y}|${anchor.z}|${anchor.modelId}|${anchor.axis}|${anchor.clip}|${anchor.yOffset}|${anchor.mounted}"

    /**
     * 静态层（轴承顶板）的物品 id（不含 `create:` 命名空间）：`<ceId>_static_layer`。
     *
     * 与旋转层的 `<ceId>_spin_layer` 对称；纯函数，单测钉住（防拼错前缀导致顶板取不到物品静默不显示）。
     */
    internal fun staticLayerItemIdOf(ceId: String): String = "${ceId}_static_layer"

    /** 该 ceId 是否需要静态层（顶板）。纯函数，大小写不敏感。 */
    internal fun isStaticLayerCeId(ceId: String): Boolean = ceId.lowercase() in STATIC_LAYER_CE_IDS

    /**
     * 静态层的 key：与旋转层**完全同一个** [key]（同格同锚点一一对应）。
     *
     * 抽成纯函数是为了让单测能钉住「静态层与旋转层 key 一致」这条不变式 —— 一旦两者 key 不同，
     * 静态层就不会随旋转层的增删一起被清理，出现孤立顶板或重复生成。
     */
    internal fun staticLayerKeyOf(anchor: AnimationAnchor): String = key(anchor)

    /**
     * 纯角度函数：`nowTicks × 倍率 × 9°/tick + 相位`。
     *
     * 这是**无 Drive 的 clip 模式**回退公式；有 modifier Drive 时直接读
     * [TrackerRegistry.driveOf] 的 `rawAngleAt`（同一个 Clock，含变速历史）。本函数本身
     * 只做纯计算，不包含任何前视/追赶逻辑 —— 前视量由调用方传进来的 [nowTicks] 表达
     * （旋转层会传 `当前时刻 + 插值时长`）。
     *
     * @param nowTicks 全局 tick（[RotationDrive.nowTicks] 口径）
     * @param multiplier 带符号网络倍率（[TrackerRegistry.appliedMultiplierOf]）
     * @param phaseDegrees 啮合相位（[RotationDrive.meshPhase]）
     */
    internal fun angleAt(nowTicks: Double, multiplier: Float, phaseDegrees: Double): Double =
        nowTicks * multiplier.toDouble() * RotationDrive.DEGREES_PER_TICK_AT_1X + phaseDegrees

    // ---------------------------------------------------------------- 第 3 步 A：同轴连续堆叠合并（运行层）

    /** 合并段增删的互斥锁：全局 ticker（对账）与区域线程（方块破坏 / 区块卸载）都会改合并表。 */
    private val mergeLock = Any()

    /**
     * 某锚点的角度函数签名（[SpinMergePlanner.AngleSignature]，条件 4）。
     *
     * 读的字段与 [computeUpdate] / [advanceAngle] 实际用到的完全一致：Drive（代际 / ratio / phase / offset）、
     * `appliedMultiplier`（带符号）、高速档标记（决定视觉降速系数）。offset 按 360° 取模后量化
     * （见 [SpinMergePlanner.normalizedOffset]）：相差整圈的两件画面完全相同。
     *
     * **不含 LOD**：LOD 随玩家距离每帧变化，若进签名会让跨 LOD 边界的同一柱水车断段；
     * LOD 只按已合并段的**段中心**统一计算（见 [tickAll]）。
     */
    private fun signatureOf(reg: TrackerRegistry, anchor: AnimationAnchor): SpinMergePlanner.AngleSignature {
        // 一次快照：Drive / 倍率 / 高速档必须同源，否则签名会把撕裂读当成"角度函数变了"而反复断段。
        val applied = reg.appliedOf(anchor)
        val drive = applied?.drive
        val multiplier = applied?.multiplier ?: 0f
        val phase = drive?.phase ?: RotationDrive.meshPhase(
            GearType.byModelId(anchor.modelId), anchor.axis, anchor.x, anchor.y, anchor.z,
        )
        return SpinMergePlanner.AngleSignature(
            clockGeneration = drive?.generation,
            ratio = SpinMergePlanner.quantize(drive?.ratio ?: 0.0),
            phase = SpinMergePlanner.quantize(phase),
            offset = SpinMergePlanner.normalizedOffset(drive?.offset ?: 0.0),
            multiplier = multiplier,
            highSpeed = applied?.highSpeed == true,
        )
    }

    /**
     * 某锚点**此刻**的显示角（含视觉降速，与 [computeUpdate] 同口径，但不前视）。
     *
     * 合并 / 拆分时新实体用它作为生成姿态（[SpinLayerDisplay.spawnAtCenter] 的 `initialAngleDegrees`），
     * 保证新实体从当前角接着转，不从 0° 甩过去（条件 6 的"重新分组后角度连续"）。
     */
    private fun currentAngleOf(reg: TrackerRegistry, anchor: AnimationAnchor, now: Double): Double {
        val applied = reg.appliedOf(anchor)
        val multiplier = applied?.multiplier ?: 0f
        val rateScale = SpinLayerDisplay.visualRateScaleFor(
            kotlin.math.abs(multiplier) * 30.0,
            applied?.highSpeed == true,
        )
        val phase = RotationDrive.meshPhase(GearType.byModelId(anchor.modelId), anchor.axis, anchor.x, anchor.y, anchor.z)
        return applied?.drive?.scaledRawAngleAt(now, rateScale)
            ?: angleAt(now, (multiplier.toDouble() * rateScale).toFloat(), phase)
    }

    /**
     * 区块重载 / 启动重建 / 对账补建时，新生成实体应采用的初始显示角。
     *
     * **必须取该锚点此刻的驱动角（[currentAngleOf]，与 [computeUpdate] 同口径），绝不能写死 0°。**
     *
     * 为什么：拆掉动力源后整网停转，驱动时钟会冻结在一个**非零**的冻结角 F（例如半圈累积角
     * 归一化后 ≈ 177°）。旧实现重建时把新实体生成在 0°（`spawn(anchor)` 默认
     * `initialAngleDegrees = 0.0`），再由 [computeUpdate]/[stoppedFreezeAngle] 把它补间到 F，
     * 而展示实体的 `interpolationDuration` 高达 60 tick（3 秒）——于是每走远导致区块卸载、
     * 再走回来重建时，客户端都会看到"传动件自己又转了大半圈才停"。
     *
     * 这是展示实体化重写（原先 BetterModel 的模型动画不会重建到 0°）后引入的回归：
     * 合并段的拆/建路径 [createMergedLocked]/[dissolveLocked] 早已按当前角生成，
     * 只有区块重建这几条路径漏掉了。
     *
     * 从 F 生成时首帧姿态即等于驱动当前角，[updateAngle] 再写同一角度，客户端无位移 → 静止。
     *
     * @return 该锚点当前连续显示角（度；无驱动时退化为 [angleAt] 公式）；由
     *         [SpinLayerDisplay.spawn] 内部再取模，故直接返回连续角即可。
     */
    internal fun respawnInitialAngle(reg: TrackerRegistry, anchor: AnimationAnchor, now: Double): Double =
        currentAngleOf(reg, anchor, now)

    /**
     * 每 tick 校验合并段成员的角度函数是否仍**两两相同**（条件 6）。
     *
     * - 有成员与其它成员不同（转速 / 方向 / 相位补偿 / 代际单独变化）→ 返回 false，调用方立即拆段；
     * - 全体成员**同步**变化（整网重算换了 Clock / 换挡）→ 分组结果与拆开再重分完全相同，
     *   这里直接更新段签名、不重建实体（避免无意义的实体销毁重建；角度由合并层自己的单调守卫按代际重置）。
     */
    private fun membersStillIdentical(reg: TrackerRegistry, info: MergedInfo): Boolean {
        val first = signatureOf(reg, info.members.first())
        for (i in 1 until info.members.size) {
            if (signatureOf(reg, info.members[i]) != first) return false
        }
        info.signature = first
        return true
    }

    /**
     * 重新分组：把当前所有可合并的单件层与已有合并段成员交给 [SpinMergePlanner.plan]，
     * 让实际的合并表与规划结果一致。规划不变的段原样保留（不重建实体）。
     *
     * 只在全局 ticker 线程调用（每 [RECONCILE_PERIOD_TICKS] 一次，或有段被拆后的下一 tick）。
     */
    private fun reconcileMerges(reg: TrackerRegistry, now: Double) {
        synchronized(mergeLock) {
            val candidates = ArrayList<SpinMergePlanner.MergeCandidate>()
            for ((k, layer) in layers) {
                if (layer.display.isDead || mergedMemberOf.containsKey(k)) continue
                val a = layer.anchor
                if (a.mounted) continue
                val ceId = BlockPlacement.ceIdOf(a) ?: continue
                if (!SpinMergePlanner.isMergeableCeId(ceId)) continue
                candidates += SpinMergePlanner.MergeCandidate(a, ceId, sectionKeyOf(a.world, a.x, a.z), signatureOf(reg, a))
            }
            for (info in mergedInfos.values) {
                // 已合并段成员的签名与 LOD 无关（LOD 不参与合并判定）；LOD 只在该段实体上按段中心算。
                for (a in info.members) {
                    candidates += SpinMergePlanner.MergeCandidate(a, info.ceId, sectionKeyOf(a.world, a.x, a.z), signatureOf(reg, a))
                }
            }
            val desired = LinkedHashMap<String, SpinMergePlanner.MergeChunk>()
            for (chunk in SpinMergePlanner.plan(candidates)) {
                if (chunk.size >= 2) desired[SpinMergePlanner.segmentKey(chunk)] = chunk
            }
            val covered = HashSet<String>()
            desired.values.forEach { c -> c.members.forEach { covered += key(it.anchor) } }
            // 不再出现在规划里的段（或实体已死的段）先拆；将进入新段的成员不回退成单件层（马上会被新段接管）。
            for (mkey in mergedInfos.keys.toList()) {
                val alive = mergedLayers[mkey]?.display?.isDead == false
                if (mkey !in desired || !alive) dissolveLocked(mkey, covered, reg, now, markDirty = false)
            }
            for ((mkey, chunk) in desired) {
                if (mergedInfos.containsKey(mkey)) {
                    mergedInfos[mkey]?.signature = chunk.first.signature
                    continue
                }
                createMergedLocked(mkey, chunk, reg, now)
            }
        }
    }

    /** 生成一个合并段实体（整段中心、`<ceId>_spin_layer_x<N>` 物品、轴向放大 N）。失败时成员回退成单件层。 */
    private fun createMergedLocked(mkey: String, chunk: SpinMergePlanner.MergeChunk, reg: TrackerRegistry, now: Double) {
        val first = chunk.first.anchor
        fun fallback() {
            for (m in chunk.members) if (layers[key(m.anchor)] == null) spawn(m.anchor, currentAngleOf(reg, m.anchor, now))
        }
        val world = Bukkit.getWorld(first.world) ?: return fallback()
        val itemId = "${chunk.ceId}_spin_layer_x${chunk.size}"
        val base = runCatching {
            CraftEngineItems.byId(Key.of("create", itemId))?.buildBukkitItem()
        }.getOrNull() ?: run {
            logger?.fine("[spinlayer] 取不到合并物品 create:$itemId（CE 未 reload？），该段保持单件")
            return fallback()
        }
        val item = CasingDisplay.displayItem(base, itemId)
        val (cx, cy, cz) = SpinMergePlanner.segmentCenter(chunk)
        val display = SpinLayerDisplay.spawnAtCenter(
            world = world,
            cx = cx,
            cy = cy,
            cz = cz,
            item = item,
            axis = first.axis.toSpinAxis(),
            clip = first.clip,
            // `@` 前必须是 ceId：SpinLayerDisplay.modelScaleFor 按它叠加大水车的 XZ 0.64 补偿。
            key = "${chunk.ceId}@merged:${first.x},${first.y},${first.z}x${chunk.size}",
            axialScale = chunk.size,
            initialAngleDegrees = currentAngleOf(reg, first, now),
        ) ?: return fallback()
        mergedLayers[mkey] = Layer(mkey, first, display)
        mergedInfos[mkey] = MergedInfo(chunk.ceId, chunk.members.map { it.anchor }, chunk.first.signature)
        for (m in chunk.members) {
            val k = key(m.anchor)
            mergedMemberOf[k] = mkey
            layers.remove(k)?.let { runCatching { it.display.remove() } }
        }
        logger?.fine("[spinlayer] 已合并 ${chunk.size} 件 ${chunk.ceId} → $mkey")
    }

    /**
     * 拆开一个合并段：移除合并实体，成员（[skipRespawn] 之外）按**当前角**重建单件层。
     * 调用方必须持有 [mergeLock]。
     */
    private fun dissolveLocked(
        mkey: String,
        skipRespawn: Set<String>,
        reg: TrackerRegistry?,
        now: Double,
        markDirty: Boolean,
    ) {
        val layer = mergedLayers.remove(mkey)
        val info = mergedInfos.remove(mkey)
        layer?.let { runCatching { it.display.remove() } }
        if (markDirty) mergeDirty.set(true)
        if (info == null) return
        for (a in info.members) mergedMemberOf.remove(key(a), mkey)
        for (a in info.members) {
            if (key(a) in skipRespawn) continue
            spawn(a, reg?.let { currentAngleOf(it, a, now) } ?: 0.0)
        }
        logger?.fine("[spinlayer] 已拆开合并段 $mkey（${info.members.size} 件）")
    }

    /** 拆开一个合并段并标记下一 tick 重新分组（tickAll 发现成员不再相同 / 实体已死时用）。 */
    private fun dissolveMerged(mkey: String, excluded: Set<String>, reg: TrackerRegistry?, now: Double) {
        synchronized(mergeLock) { dissolveLocked(mkey, excluded, reg, now, markDirty = true) }
    }

    /**
     * 拆开所有含有满足 [predicate] 成员的合并段；命中的成员不重建单件层（它正被拆除 / 区块正在卸载），
     * 其余成员按当前角回退成单件层，下一 tick 重新分组。
     */
    private fun dissolveMergedWhere(predicate: (AnimationAnchor) -> Boolean) {
        if (mergedInfos.isEmpty()) return
        val reg = registry
        val now = RotationDrive.nowTicks()
        synchronized(mergeLock) {
            for ((mkey, info) in mergedInfos.entries.toList()) {
                val hit = info.members.filter(predicate)
                if (hit.isEmpty()) continue
                dissolveLocked(mkey, hit.mapTo(HashSet()) { key(it) }, reg, now, markDirty = true)
            }
        }
    }

    /** 移除全部合并段（插件停用 / reload）。 */
    private fun removeAllMerged() {
        synchronized(mergeLock) {
            val snapshot = mergedLayers.values.toList()
            mergedLayers.clear()
            mergedInfos.clear()
            mergedMemberOf.clear()
            snapshot.forEach { runCatching { it.display.remove() } }
            mergeDirty.set(true)
        }
    }

    /** 诊断：当前合并段数与被合并的成员数。 */
    fun mergedStats(): Pair<Int, Int> = mergedLayers.size to mergedMemberOf.size


    /**
     * 对账锚点表：给所有支持件补建缺失的旋转层。
     *
     * 只做「缺了就建」，不删除已存在的层（删除仍由方块破坏 / 区块卸载驱动）。
     * `spawn` 内部会按系统属性、支持集合与接管集合过滤，所以这里不需要重复判断。
     */
    private fun ensureLayers() {
        val reg = registry ?: return
        val now = RotationDrive.nowTicks()
        for (anchor in reg.snapshot()) {
            val key = key(anchor)
            val existing = layers[key]
            if (existing != null && !existing.display.isDead) {
                // 旋转层已在：轴承件若静态层缺失（实体被外力清掉等）补建一次。
                // ensureStaticLayer 幂等，对已存活的静态层只做一次 isDead 判断，开销可忽略。
                val ceId = BlockPlacement.ceIdOf(anchor)
                if (ceId != null && ceId in STATIC_LAYER_CE_IDS) ensureStaticLayer(key, existing, anchor, ceId)
                continue
            }
            // 缺失层按当前显示角补建（不是 0°）：停转件不会因补建再"转一下"。
            spawn(anchor, respawnInitialAngle(reg, anchor, now))
        }
    }

    /** 给诊断：当前是否启用（避免命令层重复解析系统属性）。 */
    fun currentSwitch(): String = System.getProperty(PROPERTY, DEFAULT_SWITCH)

    /** 补建缺失旋转层的对账周期：20 次 tickAll 调用 = 40 tick = 2 秒（tickAll 每 2 tick 一次）。 */
    private const val RECONCILE_PERIOD_TICKS = 20

    /**
     * 玩家快照重建周期：10 tick（0.5 秒）。
     *
     * 只影响"有没有人在 32 格内"（及 LOD 档位）这一判定的时效：玩家走进范围最多晚 0.5 秒开始收到更新，
     * 而此时客户端刚开始追踪该实体，本来就要先收一次 show + 首帧；走出范围最多多发 0.5 秒。
     */
    internal const val VIEWER_SNAPSHOT_PERIOD_TICKS = 10

    /** 近身豁免半径（格）：此距离内不看视线方向一律算可见，见 [withinViewCone]。 */
    internal const val NEAR_ALWAYS_VISIBLE_BLOCKS = 4.0

    /** 视锥半角 100° 的余弦（≈ -0.1736）；见 [withinViewCone]。 */
    internal val VIEW_CONE_COS: Double = kotlin.math.cos(Math.toRadians(100.0))

    /**
     * 角度写入死区：与上次已发角度差小于它就整次跳过（度）。
     *
     * 推导见 [shouldSkipAngleWrite]：0.25° 在最大接管件上 ≈ 0.1 纹素，不可见。
     */
    internal const val ANGLE_SKIP_DEGREES = 0.25

    /** LOD 近档边界（格）：此距离内 ×1，近处观感不变。 */
    internal const val LOD_NEAR_BLOCKS = 16.0

    /** LOD 中档边界（格）：16~32 格 ×2，之外 ×4。 */
    internal const val LOD_MID_BLOCKS = 32.0

    /**
     * 组件级 LOD **降档余量**（格）：档位只升不降时要求距离再往外 [LOD_HYSTERESIS_BLOCKS] 格。
     *
     * 取 4 格：玩家行走约 0.215 格/tick、快照每 10 tick 重建一次，一次快照最多移动约 2.15 格；
     * 4 格要求连续两次快照都稳定在外侧才降档，足以吸收边界抖动，又不会让"真正走远"降档太迟钝。
     * 只影响降档时机，不改档位数值；见 [lodWithHysteresis]。
     */
    internal const val LOD_HYSTERESIS_BLOCKS = 4.0

    /**
     * LOD 放大后的单段角位移上限（度）：< 180° 四元数歧义线，留 10° 余量。
     *
     * 真正的数值定义在 [TickClock.MAX_SEGMENT_DEGREES]（旋转层与运动层同源），
     * 这里保留同名常量只是为了不破坏既有测试与调用方。
     */
    internal const val LOD_MAX_SEGMENT_DEGREES = TickClock.MAX_SEGMENT_DEGREES

    /**
     * LOD 放大后的插值时长上限（tick）：120 = 6 秒，限制远处变速滞后。
     *
     * 同 [LOD_MAX_SEGMENT_DEGREES]：数值定义在 [TickClock.LOD_MAX_FORESIGHT_TICKS]。
     */
    internal const val LOD_MAX_INTERPOLATION_TICKS = TickClock.LOD_MAX_FORESIGHT_TICKS

    /** 批量分段边长的位移量：`1 shl 2` = 4 区块（64 格）。 */
    private const val SECTION_SHIFT_CHUNKS = 2

    /** 批量分段边长（区块）。Folia 默认 region section 是 16 区块，4 能整除它。 */
    internal const val SECTION_SIZE_CHUNKS = 1 shl SECTION_SHIFT_CHUNKS

    /** 单测用：旋转层 key 的稳定口径（同 key 必须只产生一个 SpinLayerDisplay）。 */
    internal fun layerKeyOf(anchor: AnimationAnchor): String = key(anchor)
}
