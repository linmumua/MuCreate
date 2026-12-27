package com.linmumua.mucreate

import com.linmumua.mucreate.behavior.BehaviorRegistry
import com.linmumua.mucreate.behavior.FurnitureCatalog
import com.linmumua.mucreate.behavior.behaviors.DecorativeBehavior
import com.linmumua.mucreate.behavior.behaviors.DrivetrainBehavior
import com.linmumua.mucreate.behavior.behaviors.SeatBehavior
import com.linmumua.mucreate.behavior.behaviors.StorageBehavior
import com.linmumua.mucreate.command.TestCommand
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.hover.BlockLoreProvider
import com.linmumua.mucreate.hover.HoverPanelRenderer
import com.linmumua.mucreate.hover.HoverTicker
import com.linmumua.mucreate.hover.ScreenPointerTicker
import com.linmumua.mucreate.listener.AnchorListener
import com.linmumua.mucreate.listener.BlockBehaviorListener
import com.linmumua.mucreate.listener.FurniturePlaceListener
import com.linmumua.mucreate.listener.FurniturePlacementListener
import com.linmumua.mucreate.listener.KineticEnvironmentListener
import com.linmumua.mucreate.listener.PlacementListener
import com.linmumua.mucreate.listener.SnowPlacementListener
import com.linmumua.mucreate.model.TrackerRegistry
import com.linmumua.mucreate.placement.FurniturePlacementPlan
import com.linmumua.mucreate.placement.FurniturePlacer
import com.linmumua.mucreate.placement.PlacementGuide
import com.linmumua.mucreate.preview.PlacementPreview
import com.linmumua.mucreate.resource.CraftEngineResources
import com.linmumua.mucreate.rotation.display.MotionLayerTicker
import com.linmumua.mucreate.rotation.display.SpinLayerTicker
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.block.BlockFace
import org.bukkit.entity.Player
import taboolib.common.platform.Plugin
import taboolib.common.platform.function.console
import taboolib.common.platform.function.submit
import taboolib.common.platform.function.warning
import taboolib.platform.BukkitPlugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * 第 1 阶段的最小桥接插件：只做「资源已托管 → 模型能转起来」的验证。
 *
 * 范围守则（本阶段不做）：
 * - 不做配方 / 掉落 / 动力运算 / 机械联动；
 * - 不做方块朝向与放置逻辑；
 * - 不接管 CE 的家具与物品生命周期，只在被要求时按坐标起一个视觉锚点。
 *
 * @author linmumua
 */
object MuCreatePlugin : Plugin() {

    lateinit var plugin: BukkitPlugin
        private set

    lateinit var registry: TrackerRegistry
        private set

    /** 悬停面板的内容来源（方块 → lore）。 */
    lateinit var loreProvider: BlockLoreProvider
        private set

    /** 悬停面板渲染器与驱动。 */
    lateinit var hoverRenderer: HoverPanelRenderer
        private set

    private var hoverTicker: HoverTicker? = null

    /** `/mucreate config reload` 后把 hover.shader.* 重新写进 text.vsh 常量块。 */
    fun refreshHudShader() {
        hoverTicker?.applyHudShader()
    }

    /**
     * 重新读取数据目录 messages 下的玩家可见文案（YAML 章节文件）。
     *
     * 旧实现里三份文案类各自 `by lazy` 缓存一次，改文案必须重启服务器；
     * 现在一条命令就能生效。命令层（`/mucreate reload`）调用本方法并把
     * [com.linmumua.mucreate.message.MuText.Stats.summary] 回给执行者即可。
     *
     * 解析失败不会让整层失效：单份文件坏掉只回落那一份，其余章节照常生效。
     */
    fun reloadMessages(): com.linmumua.mucreate.message.MuText.Stats =
        com.linmumua.mucreate.message.MuText.reload()

    /**
     * 斜位啮合指向箭头（ActionBar + `create:pointer` 字体）。
     *
     * 与悬停面板/放置引导各自轮询射线（本组件独立成 ticker，便于单独停用）。
     */
    private var screenPointer: ScreenPointerTicker? = null

    /** 放置引导：瞄准齿轮时在轴向空位显示箭头，点击即沿该方向延伸放置。 */
    lateinit var placementGuide: PlacementGuide
        private set

    /** 方块行为表：右键 → 行为（见 behavior 包）。 */
    lateinit var behaviorRegistry: BehaviorRegistry
        private set

    // ------------------------------------------------------- 右键消费标记

    /**
     * 「这次右键已被放置引导消费」的短时标记：玩家 UUID → 打点时刻（毫秒）。
     *
     * 为什么需要：`BlockBehaviorListener`（NORMAL）命中 [PlacementGuide.tryExtend] 后会取消事件，
     * 而 `PlacementListener`（MONITOR）**故意不 ignoreCancelled**（CE 家具放置会自己取消事件，
     * 我们仍需跑兜底登记），于是同一次右键会被两条路径各登记一次 ——
     * 箭头那一格既被延伸放置登记，又被常规路径在 `block.getRelative(face)` 登记，
     * 产生同坐标重复锚点（其中一个没有 CE 壳体）。
     *
     * 为什么用显式标记而不是看 `event.isCancelled`：CE 自己也会取消事件，
     * 按 isCancelled 拦截会把正常的 CE 家具放置也一起挡掉。
     *
     * 为什么带时刻：标记必须在同一 tick 内有效。若消费方没有后续事件（例如玩家下线），
     * 标记不能永久残留，否则该玩家下一次正常右键会被误吞。
     */
    private val guideConsumed = ConcurrentHashMap<UUID, Long>()

    /** 引导消费标记的有效期：50ms ≈ 1 tick，够跨过同一事件的所有监听器，又不会误伤下一次点击。 */
    private const val GUIDE_MARK_MILLIS = 50L

    /** 打标记：本 tick 这次右键已被放置引导消费（由 [BlockBehaviorListener] 调用）。 */
    fun markGuideConsumed(player: Player) {
        guideConsumed[player.uniqueId] = System.currentTimeMillis()
    }

    /**
     * 取走并清除标记：本次右键是否刚被放置引导消费。
     *
     * 语义是「取走」（remove），所以同一个标记只可能消费一次；
     * 过期的标记同样在此清除，避免在 map 里积累。
     */
    fun takeGuideConsumed(player: Player): Boolean {
        val stamp = guideConsumed.remove(player.uniqueId) ?: return false
        return System.currentTimeMillis() - stamp <= GUIDE_MARK_MILLIS
    }

    /** 已注册的日常交互权限（停用时注销）。 */
    private var preservePermission: org.bukkit.permissions.Permission? = null

    override fun onLoad() {
        // TabooLib 的 BukkitPlugin 实例在 onLoad 阶段即可拿到
        plugin = BukkitPlugin.getInstance()
    }

    override fun onEnable() {
        // 配置要先读：pause-idle / max-rotation-speed 在重算时被读取
        MuCreateSettings.load(plugin)
        // 消息层：玩家可见文案的唯一出口。必须在任何模块产出第一条提示之前就绪
        // （否则首个 tick 的播报会走代码兜底而不是服主覆盖的 messages 章节文件）。
        // 只读不写：服主没建 plugins/MuCreate/messages/ 时全部走 jar 内置值。
        com.linmumua.mucreate.message.MuText.install(plugin.dataFolder)
        // 动作栏统一出口：注册断线 / 换世界释放（否则仲裁状态会跟着 UUID 一直留着）。
        com.linmumua.mucreate.message.ActionBarOut.install(plugin)
        registry = TrackerRegistry(plugin, Logger.getLogger("MuCreate"))

        // 锚点持久化：必须先于 respawnAll 加载，否则重启后锚点表是空的，
        // 已摆好的机械会全部静止（传动网、箭头、摆放校验一起失忆）。
        registry.loadAnchors()
        registry.startAutoSave()

        // 释放 CE 资源必须早于 CraftEngine 扫描；CE 是 Paper 插件且本插件 load=STARTUP，
        // 若此处 CE 尚未加载，资源落盘后仍需一次 `/ce reload all` 才会被识别（命令里会提示）。
        val ceResult = CraftEngineResources.release(plugin, plugin.logger)

        // 发包后端必须在任何依赖视觉的模块之前显式初始化：失败原因一次性落在
        // VirtualEntityHub.unavailableReason，各模块通过 requireAvailable 明确失败，
        // 不再等"第一个展示实体创建失败"才暴露，也不会回退真实 Display 兜底。
        val virtualOk = com.linmumua.mucreate.virtual.VirtualEntityHub.init(plugin)
        if (!virtualOk) {
            warning(
                "发包后端不可用（" + com.linmumua.mucreate.virtual.VirtualEntityHub.unavailableReason + "）；" +
                    "依赖该视觉的结构会明确失败且不扣物品，不会生成真实实体兜底",
            )
        }
        // 保留家具目录（6 家族：座椅/工具箱/邮箱/桌布/窗/栅栏）：放置、点击、拆除、迁移全部依赖它。
        // 未绑定（EMPTY）时所有入口一律拒绝，不会把"目录里没有"当成"可以随便放"。
        runCatching {
            val catalog = com.linmumua.mucreate.preserve.PreserveCatalog.load(plugin, plugin.logger)
            com.linmumua.mucreate.preserve.PreserveCatalog.install(catalog)
            plugin.logger.info(
                "[preserve] 保留家具目录已装载：${catalog.size} 条，" +
                    "各家族计数（自动遍历 Family.entries，新增家族自动纳入） = " +
                    com.linmumua.mucreate.preserve.PreserveCatalog.Family.entries.joinToString("/") { f ->
                        "${f.name.lowercase()}:${catalog.ids.count { com.linmumua.mucreate.preserve.PreserveCatalog.familyOf(it) == f }}"
                    },
            )
        }.onFailure { plugin.logger.warning("[preserve] 保留家具目录装载失败：${it.message}") }

        // 日常家具交互权限（默认 true、服主可 deny）：必须显式注册，否则 hasPermission 恒 false，
        // 普通玩家永远拆不掉桌布。与命令权限 mucreate.use 分开，避免放开管理能力。
        runCatching {
            // 说明写在 KDoc / 文档里：Bukkit 的 Permission 没有"描述"字符串构造重载，
            // 只有 (name) / (name, default) / (name, children) 等，硬塞字符串会编译不过。
            val permission = org.bukkit.permissions.Permission(
                com.linmumua.mucreate.listener.FurnitureMigrationListener.PERMISSION,
                org.bukkit.permissions.PermissionDefault.TRUE,
            )
            Bukkit.getPluginManager().addPermission(permission)
            preservePermission = permission
        }.onFailure { plugin.logger.warning("[preserve] 注册权限失败：${it.message}") }
        // 家具托管记录恢复：必须在各业务模块重建之前，否则它们会先按世界方块重建一份、再被旧记录覆盖。
        // 恢复只按记录里的 ownerTag / rootUuid 认领，不按物品名或附近位置猜测归属。
        val hostRestored = runCatching {
            com.linmumua.mucreate.resource.FurnitureHostStore.restore(plugin, plugin.logger)
        }.getOrElse { e ->
            plugin.logger.warning("[host] 家具托管记录恢复异常：${e.message}")
            0
        }
        if (hostRestored > 0) plugin.logger.info("[host] 已恢复 $hostRestored 条家具托管记录")
        // 旧帆迁移：载入**持久归属清单**（托管记录 ∪ 管理员清单）与迁移进度。
        // 没有清单时迁移一律不执行、兼容定义必须保留（历史未知不等于无主）。
        runCatching {
            val claims = com.linmumua.mucreate.resource.SailClaims.load(plugin, plugin.logger)
            val done = com.linmumua.mucreate.resource.SailMigrationGate.loadProgress(plugin, plugin.logger)
            plugin.logger.info(
                "[sail-gate] ${com.linmumua.mucreate.resource.SailClaims.statusLine()}；已完成进度 $done 条",
            )
            if (claims == 0) {
                plugin.logger.info(
                    "[sail-gate] 未提供旧帆归属清单（${com.linmumua.mucreate.resource.SailClaims.FILE_NAME}），" +
                        "不做任何自动迁移，兼容定义 legacy_sail_compat.yml 必须保留",
                )
            }
        }.onFailure { plugin.logger.warning("[sail-gate] 旧帆归属/进度载入失败：${it.message}") }
        // 保留家具旧存量归属与进度（与帆**分开记账**，互不拖累）。
        runCatching {
            val carrierClaims = com.linmumua.mucreate.resource.CarrierClaims.load(plugin, plugin.logger)
            val carrierDone = com.linmumua.mucreate.resource.CarrierMigrationProgress.load(plugin, plugin.logger)
            plugin.logger.info(
                "[carrier-gate] ${com.linmumua.mucreate.resource.CarrierClaims.statusLine()}；已完成进度 $carrierDone 条",
            )
            if (carrierClaims == 0) {
                plugin.logger.info(
                    "[carrier-gate] 未提供保留家具归属（托管记录或 ${com.linmumua.mucreate.resource.CarrierClaims.FILE_NAME}），" +
                        "不做任何自动迁移，兼容层 legacy_carrier_compat.yml 必须保留",
                )
            }
        }.onFailure { plugin.logger.warning("[carrier-gate] 归属/进度载入失败：${it.message}") }

        Bukkit.getPluginManager().registerEvents(AnchorListener(), plugin)
        Bukkit.getPluginManager().registerEvents(PlacementListener(), plugin)
        // 手持 create:* 家具右键已登记的家具：按面放置 / 沿轴延伸（家具碰撞箱不触发 PlayerInteractEvent）
        Bukkit.getPluginManager().registerEvents(FurniturePlacementListener(), plugin)
        // CE 用物品放下家具后的唯一登记入口（变体 / 原点 / yaw 都取 CE 实际放出的实例）
        Bukkit.getPluginManager().registerEvents(FurniturePlaceListener(), plugin)
        // 传动件 CE 方块（id = create:<ceId>）放置 / 破坏 / 交互
        Bukkit.getPluginManager().registerEvents(com.linmumua.mucreate.listener.CustomBlockListener(), plugin)
        // 传动件格子守卫：手持非传动件方块不能放到传动件上 / 覆盖传动件格
        Bukkit.getPluginManager().registerEvents(com.linmumua.mucreate.placement.PartCellGuardListener(), plugin)
        // 雪层修正：在 CE 放置家具前把落点从「雪面高度」改回「雪格底面」，
        // 与 placementTarget() 的锚点/预览口径保持一致（8 层雪不处理）。
        Bukkit.getPluginManager().registerEvents(SnowPlacementListener(), plugin)
        // 红石 / 水流变化 → 重采样离合器、换挡器、可调链盒、水车的环境状态并重算传动网
        Bukkit.getPluginManager().registerEvents(KineticEnvironmentListener(), plugin)
        // 帆：专用锁定（红石/流体/活塞不改形）+ 统一 SailPlacement 放置/拆除（只有 Placed 扣物品）。
        // 所有权只认 SailCarrier.probe，不接管全服普通活版门。
        Bukkit.getPluginManager().registerEvents(com.linmumua.mucreate.listener.SailLockListener(), plugin)
        // 世界卸载公共清理：家具托管记录 + 帆视觉/登记跟虚拟实体一起摘（否则世界重载后残留幽灵）
        Bukkit.getPluginManager().registerEvents(com.linmumua.mucreate.listener.VirtualCleanupListener(), plugin)
        // P4 保留家具托管：椅子/桌面/工具箱/邮箱等仍由 CE 渲染，这里按**确切 UUID + ownerTag**登记，
        // 拆除按精确归属回收；不拦 CE 掉落、不取消交互（座椅/储物行为原样保留）。
        Bukkit.getPluginManager().registerEvents(com.linmumua.mucreate.listener.FurnitureMigrationListener(), plugin)

        // 悬停面板：服务端实现（展示实体）。着色器版需要客户端 Mod，见 docs/06
        // 应力：取该件所在连通网络的需求侧应力（NetworkStress.demandSU），无求解记录时为 null → 面板显示未接入
        loreProvider = BlockLoreProvider(stressOf = { w, x, y, z -> registry.networkStressAt(w, x, y, z)?.demandSU })
        hoverRenderer = HoverPanelRenderer(loreProvider)

        // 放置引导：与悬停面板共用同一套射线轮询（都靠"准星指向"驱动，没有对应事件）。
        // lookup 直接查 tracker 锚点（已含类型与轴向），保证箭头与真实传动网一致。
        placementGuide = PlacementGuide(plugin, plugin.logger).also { guide ->
            guide.setLookup { world, x, y, z ->
                registry.gearAt(world, x, y, z)?.let { placed ->
                    PlacementGuide.GearQuery(
                        type = placed.type,
                        axis = placed.axis,
                        // 必须用锚点的**真实** CE id：encased 变体的家具 id 与基础类型不同，
                        // 拿 type.id 拼会把 `andesite_encased_cogwheel` 降级成裸 `cogwheel`。
                        ceId = ceIdAt(world, x, y, z, placed.axis) ?: placed.type.id,
                    )
                }
            }
            // 延伸放置：真正落地 CE 家具并接入传动网，与常规放置同一套步骤
            guide.setPlacer { player, target, ceId, _, face -> extendPlace(player, target, ceId, face) }
            guide.setFurnitureLookup(::isFurnitureCell)
        }

        // 数值框（创造马达 / 调速器）：显示由 HoverTicker 驱动，调值走 ArcMenu 托管应用
        com.linmumua.mucreate.valuebox.ValueBoxFeature.install(plugin)

        hoverTicker = HoverTicker(hoverRenderer, placementGuide).also {
            Bukkit.getPluginManager().registerEvents(it, plugin)
            it.start()
        }

        // 放置预览：手持 create:* 物品瞄准方块时，在落点显示"放置后"的模型（仅本人可见）。
        // 自带每 tick 驱动与生命周期监听，与悬停面板/放置引导共用同一套射线口径。
        PlacementPreview.start(plugin)

        // 斜位指向箭头：瞄准齿轮盘面的某个角时，用 ActionBar 提示"这一侧可以斜向隔空放啮合齿轮"。
        // 只查锚点表与家具登记表，不认识 CE 物品；手持物不参与判定（空手也提示"这个斜位是空的"）。
        screenPointer = ScreenPointerTicker().also { pointer ->
            pointer.setGearLookup { w, x, y, z -> registry.gearAt(w, x, y, z) }
            pointer.setFurnitureLookup(::isFurnitureCell)
            Bukkit.getPluginManager().registerEvents(pointer, plugin)
            pointer.start(plugin)
        }

        // 方块行为：右键 → 行为。id 清单取自打进 jar 的 CE 配置本身（FurnitureCatalog），
        // 读不到时只降级（装饰行为认领不到 id），不影响其它行为按规则生效。
        val catalog = FurnitureCatalog.load(plugin, plugin.logger)
        // 世界交互机器：钻头 / 锯 / 鼓风机 / 机械手
        com.linmumua.mucreate.machine.world.WorldMachines.install(plugin, registry)
        behaviorRegistry = BehaviorRegistry().also { reg ->
            // 机器行为必须先于 DrivetrainBehavior 注册：注册表以先注册者认领 id（deployer / millstone 也在 GearType 里）
            reg.register(com.linmumua.mucreate.machine.world.WorldDeployerBehavior())
            com.linmumua.mucreate.machine.processing.ProcessingMachines.install(plugin, registry, reg)
            reg.register(DrivetrainBehavior())
            reg.register(StorageBehavior())
            reg.register(SeatBehavior())
            reg.register(DecorativeBehavior(catalog.ids, catalog::nameOf))
        }
        Bukkit.getPluginManager().registerEvents(BlockBehaviorListener(), plugin)
        // 工作盆 + 烈焰人燃烧室：家具右键 / 放置 / 拆除 + 燃料时间戳（盆配方由 ProcessingDriver 调用）
        com.linmumua.mucreate.machine.basin.BasinMachines.install(plugin)
        // 物流：传送带 / 置物台 / 机械臂 / 漏斗 / 溜槽
        com.linmumua.mucreate.machine.logistics.LogisticsModule.install(plugin, registry)
        // 风车：结构（帆数）收集的触发层 + 事件入口。必须在 registry 就绪之后
        // （周期复核从锚点表取轴承清单），且要早于首轮重算 —— 帆数进缓存后
        // 传动网才会把风车轴承当成"出力源"。
        com.linmumua.mucreate.windmill.WindmillFeature.install(plugin, registry)
        // 帆渲染：每 tick 的推进任务。装配/拆卸由 WindmillFeature 在每次成功收集后触发，
        // 这里只负责"让它自己跑起来"—— 之前渲染层写好了却没有这个调用点，代码不会执行。
        com.linmumua.mucreate.windmill.WindmillSailRender.install(plugin)
        Bukkit.getPluginManager().registerEvents(com.linmumua.mucreate.windmill.WindmillListener(), plugin)
        console().sendMessage(
            "[behavior] 已注册 ${behaviorRegistry.size()} 个行为，" +
                "覆盖 ${behaviorRegistry.ids().size} 个方块 id（另有规则型覆盖：" +
                "encased 变体 / *_seat / *_toolbox / *_crate，CE 家具清单共 ${catalog.ids.size} 项）"
        )

        TestCommand
        // 等锚点从 anchors.yml 载入、CE 资源释放完成后再首轮重算 / 启动展示层
        submit(delay = 40L) {
            // 停用后可能仍有排队中的延迟任务（例如启用后 40 tick 内被停用 / 重启）：
            // 若插件已停用就直接跳过，避免停用后再启动 ticker / 展示层，留下关不掉的残留任务。
            if (!plugin.isEnabled) return@submit
            val ok = registry.respawnAll()
            // 外壳不持久化：按锚点重建已加载世界里的外壳（未加载区块在 ChunkLoad 时补）
            Bukkit.getWorlds().forEach { w ->
                com.linmumua.mucreate.placement.BlockPlacement.respawnCasings(
                    w, registry.snapshot().filter { a -> w.isChunkLoaded(a.x shr 4, a.z shr 4) },
                )
            }
            // 五台机械件的基座视觉：启动兜底只覆盖**已加载区块**里的已登记身份
            // （启用时在线的区块不会补发 ChunkLoadEvent）。这不是世界扫描：
            // 枚举的是各模块自己的身份账本（PDC 键 / logistics.yml）+ 原生 CE 方块 id。
            runCatching { com.linmumua.mucreate.machine.MachineBaseDisplay.restoreLoaded(plugin) }
                .onFailure { warning("启动兜底复建机械件基座视觉失败：${it.message}") }
            // 旋转层：等锚点首轮重算、CE 资源也已释放后再启动。
            // 默认 `-Dmucreate.spinlayer=all`（全部判定通过的件）；`=cogwheel` 只开小齿轮，
            // `=off` 全关。
            SpinLayerTicker.start(plugin, registry)            // 运动层：8 个非纯自转件（gearbox/活塞/滑轮/仪表）的 ItemDisplay 驱动（独立 ticker）
            //
            // 齿轮箱上游来源面必须在 start 之前接上：拿不到来源面时渲染层会退回固定基准面，
            // 表现为「动力从 WEST/SOUTH 进入时整组半轴取反」。这里只读注册表已发布的求解快照，
            // 非法向量由 GearDirection.faceOf 返回 null（渲染层据此退回基准面，不会取反错方向）。
            MotionLayerTicker.gearboxSourceFaceProvider = { anchor ->
                registry.gearboxSourceFaceAt(anchor.world, anchor.x, anchor.y, anchor.z)
            }
            MotionLayerTicker.start(plugin, registry)
            if (ok == 0) {
                console().sendMessage("[MuCreate] anchors.yml 里还没有锚点；手持 create 物品放下传动件后会自动登记")
            } else {
                console().sendMessage("[MuCreate] 已重建 $ok 个锚点驱动")
            }
            if (ceResult.released > 0 || ceResult.replaced > 0) {
                warning(
                    "CE 资源有 ${ceResult.released} 个新文件、${ceResult.replaced} 个已确认未改的替换，" +
                        "请执行一次 /ce reload all 使其生效",
                )
            }
        }
        console().sendMessage("[MuCreate] 已启用（第 1 阶段：动画验证）")
    }

    override fun onDisable() {
        // 旋转层：先停自己的 2 tick 任务并移除全部 ItemDisplay（它们不属于 registry）
        SpinLayerTicker.stop()
        // 运动层：同样先停自己的任务并移除全部 ItemDisplay
        MotionLayerTicker.stop()
        // 先停预览：它持有展示实体，必须在其它清理之前收回
        PlacementPreview.shutdown()
        // 斜位箭头：停任务 + 给在线玩家发一次空 ActionBar（不留一个不会消失的图标）
        screenPointer?.shutdown()
        screenPointer = null
        // 机器驱动：须在 registry.clear() 之前停
        com.linmumua.mucreate.machine.world.WorldMachines.shutdown()
        com.linmumua.mucreate.machine.processing.ProcessingMachines.shutdown()
        com.linmumua.mucreate.machine.logistics.LogisticsModule.shutdown()
        // 风车触发层：停周期复核并清帆数缓存（缓存是派生数据，重启后由区块加载 / 周期复核重建）
        com.linmumua.mucreate.windmill.WindmillFeature.shutdown()
        // 风车帆渲染：取消 ticker + 移除全部展示实体 + 把隐藏的静态帆还回去。
        // 必须在 WindmillFeature.shutdown() 之后（先停触发，再拆已经建好的那套）。
        com.linmumua.mucreate.windmill.WindmillSailRender.shutdown()
        // 工作盆 / 烈焰人燃烧室：复位 installed 标志，否则下次 enable 时 install 直接 return、监听器不再注册
        com.linmumua.mucreate.machine.basin.BasinMachines.shutdown()
        // 外壳 CasingDisplay 全部清理
        com.linmumua.mucreate.placement.BlockPlacement.clearCasings()
        // 家具托管记录：**必须先落盘，再清任何模块缓存**。
        // 帆/传送带的视觉成员就登记在托管层里，若先 SailDisplay.clear() 再导出，
        // 那些成员在导出时已不存在 → 重启后帆的托管记录丢失（视觉与归属都没了）。
        runCatching { com.linmumua.mucreate.resource.FurnitureHostStore.save(plugin, plugin.logger) }
            .onFailure { plugin.logger.warning("[host] 停用时保存家具托管记录失败：${it.message}") }
        // 帆：先摘视觉成员（否则方块还在、帆布挂在空气里），再清内存登记表。
        runCatching { com.linmumua.mucreate.sail.SailDisplay.clear() }
            .onFailure { plugin.logger.warning("[sail] 停用时清理帆视觉失败：${it.message}") }
        com.linmumua.mucreate.sail.SailRegistry.clear()
        // 五台机械件的基座视觉：只清句柄，托管记录由下面的 PacketFurnitureHost.clear() 统一清。
        // 必须在 PacketFurnitureHost.clear() 之前（先摘句柄再删记录，避免留下无记录引用的包实体）。
        runCatching { com.linmumua.mucreate.machine.MachineBaseDisplay.clear() }
            .onFailure { plugin.logger.warning("[machine] 停用时清理机械件基座视觉失败：${it.message}") }
        // 保留家具：先清纯包视觉，再解绑目录（顺序反了会让清理用到已解绑的目录）
        runCatching { com.linmumua.mucreate.preserve.PreserveDisplay.clear() }
            .onFailure { plugin.logger.warning("[preserve] 停用时清理保留家具视觉失败：${it.message}") }
        runCatching { com.linmumua.mucreate.preserve.PreserveCatalog.uninstall() }
            .onFailure { plugin.logger.warning("[preserve] 停用时解绑目录失败：${it.message}") }
        // 注销权限：避免 reload 后插件管理器里残留重复/悬空条目
        runCatching { preservePermission?.let { Bukkit.getPluginManager().removePermission(it) } }
            .onFailure { plugin.logger.warning("[preserve] 注销权限失败：${it.message}") }
        preservePermission = null
        runCatching { com.linmumua.mucreate.virtual.PacketFurnitureHost.clear() }
            .onFailure { plugin.logger.warning("[host] 停用时清理家具托管记录失败：${it.message}") }
        // 再停悬停面板 / 数值框：它们同样持虚拟实体，必须在 hub 释放之前收掉
        hoverTicker?.stop()
        com.linmumua.mucreate.valuebox.ValueBoxFeature.shutdown()
        hoverTicker = null
        // 最后释放发包后端：必须在所有持虚拟实体的模块之后，否则它们会对已释放的实体再操作一次
        runCatching { com.linmumua.mucreate.virtual.VirtualEntityHub.shutdown() }
            .onFailure { plugin.logger.warning("[virtual] 停用时释放发包后端失败：${it.message}") }
        // 动作栏仲裁状态：各 ticker 已在上面的 shutdown 里清过屏，这里只丢状态（不再发包）
        runCatching { com.linmumua.mucreate.message.ActionBarOut.shutdown() }
        if (::registry.isInitialized) {
            // 关服强制保存一次：定时保存可能刚好还没到 100 tick 的间隔。
            // 必须在 clear() 之前 —— clear() 只清内存，按口径不动文件。
            registry.stopAutoSave()
            registry.saveAnchors(force = true)
            registry.clear()
        }
        console().sendMessage("[MuCreate] 已停用，tracker 与悬停面板已全部清理")
    }

    // ---------------------------------------------------------------- 延伸放置

    /**
     * 按坐标还原锚点的**真实** CE id（不带命名空间，如 `cogwheel`、`andesite_encased_shaft`）。
     *
     * 为什么需要：[TrackerRegistry.gearAt] 只公开 (类型, 轴向)，而 encased 变体的 CE 家具 id
     * 与基础类型不同（[GearType.byId] 里那张别名表就是证据），拿 `type.id` 拼会放错家具。
     *
     * 还原口径：锚点的模型 id 就是 `create_<ceId>` 加 `_x`/`_z` 朝向后缀
     * （[GearType.orientedModelId] 生成，[TrackerRegistry.axisOfModelId] 反推），
     * 前缀与后缀都可逆。反推后做一次**正推校验**：不相等说明这条模型名不是本插件的生成规则产出的
     * （例如 ceId 本身以 `_x` 结尾），此时返回 null，由调用方退回基础类型 id —— 宁可退化也不放错。
     *
     * @return 还原成功返回 CE id（不含命名空间）；锚点不存在或校验不过返回 null
     */
    private fun ceIdAt(world: String, x: Int, y: Int, z: Int, axis: GearAxis): String? {
        // 逐 tick 调用，只做一次线性扫描；轴向由调用方传入（就是 gearAt 给出的那个），避免再扫一遍。
        // 必须取**宿主槽位**：吸附曲柄与宿主同坐标，取到挂载锚点会把延伸放置的 id 变成 hand_crank。
        val anchor = registry.hostAnchorAt(world, x, y, z) ?: return null
        val base = anchor.modelId.removeSuffix("_x").removeSuffix("_z")
        val ceId = base.removePrefix(MODEL_ID_PREFIX)
        if (ceId.isEmpty()) return null
        return ceId.takeIf { GearType.orientedModelId(it, axis) == anchor.modelId }
    }

    /**
     * 把刚热重载的新配置**重新应用**到正在运行的状态上（`/mucreate config reload`）。
     *
     * ## 为什么要单独一步
     *
     * [MuCreateSettings.reload] 只把新值写进内存。`max-rotation-speed` 等参数只有在
     * 重算传动网时才会写进运行时状态（超速判定挂在 `recomputeGearNetwork` 里），
     * 不重新应用就一直用着旧值 —— 只改内存变量而不重应用，表现就是"命令说改了、齿轮没反应"。
     *
     * - **`max-rotation-speed` 变化**：走 [TrackerRegistry.reapplyRotationSettings] 重算每个世界的传动网即可；
     * - 曲柄两项不在此列，它们在下一次摇曲柄时快照。
     *
     * @return 给执行者看的一句话（中文），说明这次到底做了什么
     */
    fun reapplyRotationSettings(before: MuCreateSettings.Snapshot, after: MuCreateSettings.Snapshot): String {
        if (!MuCreateSettings.requiresRecompute(before, after)) {
            return "其余参数按「下一次触发」生效：曲柄两项下次摇曲柄、max-rotation-speed 下次重算"
        }
        val worlds = registry.reapplyRotationSettings()
        return if (worlds == 0) {
            "还没有登记任何传动件，新参数会在第一个传动件放下时生效"
        } else {
            "已按新参数重算 $worlds 个世界的传动网（角度接着走，不跳变）"
        }
    }

    /**
     * 该格是否有已登记的 CE 家具（传动件锚点或任意 `create:*` 家具）。
     *
     * CE 家具在服务端是空气：准星射线、放置预览、箭头落点都靠这张登记表判断"这一格被家具占着"。
     */
    fun isFurnitureCell(world: String, x: Int, y: Int, z: Int): Boolean =
        loreProvider.idAt(world, x, y, z) != null || registry.gearAt(world, x, y, z) != null

    /**
     * 沿轴延伸放置：真正落地 CE 家具 + 接入传动网。
     *
     * 与按面放置共用 [FurniturePlacer]：延伸方向当作点击面，水平延伸时玩家朝向取延伸方向，
     * 所以变体（地面 / 贴墙 / 挂顶）与传动件轴向都和"对着该面放一个"完全一致。
     *
     * 线程：调用方（[PlacementGuide]）已保证在目标方块所属区域线程上。
     *
     * @param ceId 锚点的 CE id（不含命名空间）；[PlacementGuide] 的 placer 契约口径
     * @param face 延伸方向（从锚点指向目标格）
     * @return true 表示家具已落地
     */
    private fun extendPlace(player: Player, target: Location, ceId: String, face: BlockFace): Boolean {
        val id = ceId.removePrefix(CE_NAMESPACE)
        if (GearType.byId(id) == null) {
            // 聊天消息（不是动作栏）：放置失败要能让玩家回看具体原因，动作栏几秒就淡出了。
            // 文案走统一消息层（消息层 placement 章节的 extend_failed 键），
            // 改文案/重载不需要动代码；颜色来自主题语义色，不在这里写死新色值。
            val text = com.linmumua.mucreate.message.MuText.lineOr(
                "placement.extend_failed",
                "无法延伸：{id} 不是已登记的传动件",
                "id" to id,
            )
            player.sendMessage(com.linmumua.mucreate.message.MuText.componentOf(text))
            return false
        }
        return FurniturePlacer.place(
            player, target.world, target.blockX, target.blockY, target.blockZ, id,
            face, FurniturePlacementPlan.extendFacing(face, player.facing), extend = true,
        )
    }

    /** CE 命名空间前缀；[Key.of] 与家具 id 都按 `create:<id>` 口径。 */
    private const val CE_NAMESPACE = "create:"

    /** 锚点模型 id 的前缀：模型 id = `create_<ceId>` + 朝向后缀。 */
    private const val MODEL_ID_PREFIX = "create_"
}
