package com.linmumua.mucreate.placement

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.PlacementRules
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.model.TrackerRegistry
import com.linmumua.mucreate.rotation.display.CasingDisplay
import com.linmumua.mucreate.rotation.display.CasingPose
import com.linmumua.mucreate.rotation.display.SpinLayerTicker
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.core.util.Key
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.entity.Player
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 传动件（CE 透明方块）的放置落地、登记、移除，以及外壳 [CasingDisplay] 的生命周期。
 *
 * 纯函数部分（[partId] / [sameCell] / [anchorFor] / [ceIdOf] / [casingOrientation]）放在这里便于单测；
 * 其余部分要碰世界，调用方保证在目标格所属 region 线程上。
 *
 * 外壳不持久化：放置时生成，破坏 / 区块卸载时移除，区块加载 / 重启 / reload 时按锚点重建
 * （锚点是唯一事实来源，外壳只是它的视图）。
 *
 * @author linmumua
 */
object BlockPlacement {

    private const val NS = "create:"

    /** Minecraft 颜色/格式码（`§` + 一个字符）；只用于把日志里的拒绝原因洗干净。 */
    private val COLOR_CODE = Regex("§[0-9a-fk-orA-FK-OR]")

    // ---------------------------------------------------------------- 纯函数

    /** CE 方块全 id → 传动件 ceId（不含命名空间）；不是 create 命名空间或不是传动件返回 null。 */
    fun partId(ceFullId: String): String? {
        if (!ceFullId.startsWith(NS)) return null
        val ceId = ceFullId.removePrefix(NS)
        return ceId.takeIf { GearType.byId(it) != null }
    }

    /** resolve 的落点是否就是 CE 打算放的那一格。 */
    fun sameCell(t: PlacementHelper.PlacementTarget, x: Int, y: Int, z: Int): Boolean =
        t.x == x && t.y == y && t.z == z

    /**
     * 落点 → 锚点。
     *
     * yOffset 恒为 0：CE 方块就是整格，模型高度由 TrackerRegistry.locationOf 的 +0.5 统一处理
     * （再在这里加就会高半格）。轴固定的件（mixer / millstone）轴恒为 Y，与旧家具路径一致。
     */
    fun anchorFor(world: String, ceId: String, t: PlacementHelper.PlacementTarget): AnimationAnchor? {
        val type = GearType.byId(ceId) ?: return null
        val axis = if (type.fixedShaftDir != null) GearAxis.Y else t.axis
        return AnimationAnchor(
            world = world,
            x = t.x, y = t.y, z = t.z,
            modelId = GearType.orientedModelId(ceId, axis),
            clip = t.clip,
            rate = GearKinematics.rpmToSpeedMultiplier(type.baseRpm).toDouble(),
            axis = axis,
            yOffset = 0.0,
        )
    }

    /** 外壳变体与 yaw 已并入 [casingOrientation]（由锚点 clip / 轴 / 玩家朝向统一推导），不再单独保留。 */

    /** 没拿到 AttemptPlace 结果时的兜底（CE 已经落在 (x,y,z)）：按"点了下方方块的顶面"处理。 */
    fun fallbackTarget(ceId: String, x: Int, y: Int, z: Int, playerFacing: BlockFace): PlacementHelper.PlacementTarget {
        val type = GearType.byId(ceId)
        val o = type?.let { FurniturePlacementPlan.orientation(it, BlockFace.UP, playerFacing) }
        return PlacementHelper.PlacementTarget(
            x, y, z,
            axis = o?.axis ?: GearAxis.Y,
            clip = o?.clip ?: GearType.clipFor(GearAxis.Y),
            face = BlockFace.UP,
            rule = PlacementHelper.Rule.FACE,
        )
    }

    // ---------------------------------------------------------------- 世界侧

    /** resolve 的格子查询（与预览 PlacementPreview.cellAt 同口径）。 */
    fun cellAt(world: World): (x: Int, y: Int, z: Int) -> PlacementHelper.Cell = { x, y, z ->
        val lore = MuCreatePlugin.loreProvider.idAt(world.name, x, y, z)
        val gear = MuCreatePlugin.registry.gearAt(world.name, x, y, z)
        PlacementHelper.Cell(
            ceId = lore?.removePrefix(NS),
            gear = gear,
            replaceable = lore == null && gear == null &&
                runCatching { world.getBlockAt(x, y, z).isReplaceable }.getOrDefault(false),
        )
    }

    /**
     * 在 resolve 给出的格子上由插件自己放 CE 方块（CE 原本想放的格与 resolve 不同时）。
     * 校验 → `CraftEngineBlocks.place` → 扣物品 → [register]。
     *
     * ## 失败分支：玩家静默，控制台留痕
     * 四个拒绝分支（跨区域 / `GearType` 查不到 / 摆放规则不过 / CE 放置失败）一律**返回 false
     * 且不向玩家输出任何文字**：返回值是本方法的唯一结论，调用方据此决定要不要取消 CE 的事件
     * （见 [com.linmumua.mucreate.listener.CustomBlockListener.onAttemptPlace] 与
     * [com.linmumua.mucreate.listener.BlockBehaviorListener]）。
     * 但它们**不再是全静默**：每条各打一行 `[place]` 警告，带玩家名、目标坐标与失败原因。
     * 历史上这四条一行日志都没有，现场只能看到「右键没反应」，无从判断是跨区域、
     * 规则拒绝还是 CE 那边没放出来 —— 排查成本极高。
     *
     * 为什么走控制台而不是聊天栏：右键链路的反馈只有「方块有没有出现」，
     * 重放这些内部原因只会打扰玩家。
     */
    fun placeAt(player: Player, world: World, ceId: String, t: PlacementHelper.PlacementTarget): Boolean {
        val logger = MuCreatePlugin.plugin.logger
        val where = "${world.name}(${t.x},${t.y},${t.z})"
        val loc = Location(world, t.x + 0.5, t.y + 0.5, t.z + 0.5)
        if (!RegionDispatcher.ownsCurrentThread(loc) || !RegionDispatcher.ownsCurrentThread(player.location)) {
            // 跨区域：世界一个字节都没改，返回 false（原因上控制台，玩家侧静默）
            logger.warning("[place] ${player.name} 放置 $ceId 于 $where 失败：目标格或玩家不在当前区域线程（跨区域，Folia 下不能跨区写世界）")
            return false
        }
        val type = GearType.byId(ceId) ?: run {
            logger.warning("[place] ${player.name} 放置 $ceId 于 $where 失败：GearType.byId 查不到该 id，不是已登记的传动件（检查物品/方块 id 是否与 GearType 对齐）")
            return false
        }
        val verdict = PlacementRules.validate(type, t.axis) { dx, dy, dz ->
            MuCreatePlugin.registry.gearAt(world.name, t.x + dx, t.y + dy, t.z + dz)
        }
        if (!verdict.allowed) {
            // 摆放规则不过：原因只在这里用于判定与留痕，不再发给玩家
            logger.warning("[place] ${player.name} 放置 $ceId 于 $where 失败：摆放规则拒绝（${plainReason(verdict.reason)}）")
            return false
        }
        // 抛异常与返回 false 是两种不同的失败，各自只留一行，不重复刷同一条原因
        val ok = try {
            CraftEngineBlocks.place(Location(world, t.x.toDouble(), t.y.toDouble(), t.z.toDouble()), Key.of("create", ceId), true)
        } catch (throwable: Throwable) {
            logger.warning("[place] ${player.name} 放置 $ceId 于 $where 失败：CraftEngineBlocks.place 抛异常: ${throwable.javaClass.simpleName}: ${throwable.message}")
            return false
        }
        if (!ok) {
            logger.warning("[place] ${player.name} 放置 $ceId 于 $where 失败：CraftEngineBlocks.place 返回 false，CE 没有把方块写进世界（常见原因：该 id 在 CE 侧不存在或目标格不可写）")
            return false
        }
        consumeHeldItem(player)
        register(player, world, ceId, t, "放置助手(${t.rule})")
        return true
    }

    /**
     * 把摆放规则的拒绝原因转成适合写进控制台的纯文本。
     *
     * `PlacementRules.Verdict.reason` 是给聊天栏准备的，带 `§c` 之类的颜色码；
     * 原样写进日志文件只会变成一串乱码式前缀，去掉后才是可读的一句话。
     * 判据为 `allowed` 时 reason 本就为 null，这里一并兜住。
     */
    private fun plainReason(reason: String?): String =
        if (reason == null) "未给出原因" else COLOR_CODE.replace(reason, "")

    /** 登记一个**已经落地**的传动件方块：锚点 + 外壳 + 整网重算。 */
    fun register(player: Player?, world: World, ceId: String, t: PlacementHelper.PlacementTarget, source: String) {
        val registry = MuCreatePlugin.registry
        val logger = MuCreatePlugin.plugin.logger
        val base = anchorFor(world.name, ceId, t) ?: return
        MuCreatePlugin.loreProvider.register(world.name, t.x, t.y, t.z, NS + ceId)
        // 外壳朝向只从锚点 clip 推（与旋转层同一来源），玩家朝向只决定 clip 推不出的绕竖轴 yaw；
        // 该 yaw 写进锚点（casingYaw）持久化，重启后 metaFromAnchor 能完整还原。
        val (variant, yaw) = casingOrientation(ceId, base.clip, base.axis, player?.facing)
        val anchor = base.copy(casingYaw = yaw)
        casingMeta[key(world.name, t.x, t.y, t.z)] = CasingMeta(ceId, variant, yaw)
        spawnCasing(world, t.x, t.y, t.z)
        if (registry.add(anchor)) {
            val nodes = registry.recomputeGearNetwork(world.name)
            // 旋转层：支持集合、接管集合与系统属性开关统一由 SpinLayerTicker 判断（off / cogwheel / all）。
            // 被接管的件（本轮只有 cogwheel）已由 TrackerRegistry 在源头跳过 模型 tracker 创建，
            // 旋转层就是它唯一的渲染来源；不再有"模型 + 旋转层"两个齿盘的问题。
            SpinLayerTicker.spawn(anchor)
            // 放置成功不再回显转速：唯一反馈是方块本身已经出现（转速由悬停面板 / 传动网查看）
            logger.info(
                "[place] ${player?.name ?: "-"} $source 放置 $ceId(clip=${anchor.clip}, axis=${anchor.axis}, rule=${t.rule}) " +
                    "于 ${world.name}(${t.x},${t.y},${t.z})；传动网节点=$nodes",
            )
        } else {
            logger.warning("[place] 方块 $ceId 已放置但未能接入传动网（模型 ${anchor.modelId} 不可用）：${world.name}(${t.x},${t.y},${t.z})")
        }
    }

    /** 方块被破坏：外壳、旋转层、登记、锚点（removeAt 内部会重算）。 */
    fun unregister(world: String, x: Int, y: Int, z: Int) {
        removeCasing(world, x, y, z)
        SpinLayerTicker.remove(world, x, y, z)
        casingMeta.remove(key(world, x, y, z))
        MuCreatePlugin.loreProvider.unregister(world, x, y, z)
        val n = MuCreatePlugin.registry.removeAt(world, x, y, z)
        MuCreatePlugin.plugin.logger.info("[break] 破坏传动件方块于 $world($x,$y,$z)，移除锚点 $n 条")
    }

    // ---------------------------------------------------------------- 外壳

    /** 外壳的放置信息（变体 + yaw）；锚点不存这两项，重建外壳时从这里取，取不到按锚点推。 */
    private data class CasingMeta(val ceId: String, val variant: String, val yaw: Float)

    private val casingMeta = ConcurrentHashMap<String, CasingMeta>()
    private val casings = ConcurrentHashMap<String, CasingDisplay>()

    /**
     * 已经报过"外壳没生成"的「部件|变体」。
     *
     * 外壳在每次区块加载 / reload 后都会重建，同一个缺陷会重复触发；不去重就会把日志刷满，
     * 真正的原因反而被埋掉。所以同一部件同变体只在第一次告警。
     */
    private val casingWarned: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun key(world: String, x: Int, y: Int, z: Int) = "$world|$x|$y|$z"

    /**
     * 旋转层接管件中，`<id>_spin.json` **不包含**静态外壳、必须继续生成 [CasingDisplay] 的 ceId。
     *
     * 判据：这些件的 bbmodel 只有转动部分（所有元素都在 `_spin` 下），机器机身 / 机壳 /
     * 齿轮箱外壳等静态几何由 `<id>_casing` 物品单独渲染。若因为「已接管」就跳过 casing，
     * 旋转层会只剩一根悬空的轴 —— 正是任务第 6 条要防的问题。
     *
     * 不在此集合的接管件（cogwheel / large_cogwheel / shaft / hand_crank / gantry_shaft /
     * turntable）的 bbmodel 本身就是完整模型（没有 `_casing` 物品），无需外壳。
     */
    internal val SPIN_TAKEOVER_NEEDS_CASING: Set<String> = linkedSetOf(
        // encased 变体：bbmodel 是齿轮 / 轴本身，金属机壳由 casing 提供
        "andesite_encased_cogwheel",
        "brass_encased_cogwheel",
        "andesite_encased_large_cogwheel",
        "brass_encased_large_cogwheel",
        "andesite_encased_shaft",
        "brass_encased_shaft",
        // 其余机器：bbmodel 只含转动件，机身 / 外壳由 casing 提供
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
        "metal_girder_encased_shaft",
        "mechanical_pump",
        "deployer",
        "mechanical_crafter",
        "weighted_ejector",
        "mechanical_roller",
        // 轴承三件：`_spin.json` 只含旋转轴（Axis）、`_static.json` 只含顶板（Top），
        // 机身 / 机壳静态几何仍由 casing 提供，否则旋转层会只剩悬空的轴 + 顶板。
        "mechanical_bearing", "clockwork_bearing", "windmill_bearing",
    )

    /**
     * 少数件的静态外壳物品不叫 `<id>_casing`，而是直接复用本体物品模型（该模型只含静态机身）。
     *
     * - `mechanical_saw`：家具 `item_display` 引用的就是 `create:mechanical_saw` 本体，
     *   其模型 `block/mechanical_saw/item` 是完整锯台（含锯片），没有 `_casing` 物品；
     * - `metal_girder_encased_shaft`：家具引用本体，模型 `block/metal_girder_encased_shaft/block`
     *   是 4 根钢梁组成的静态外壳，没有 `_casing` 物品。
     *
     * 其余需要 casing 的件仍按 `<id>_casing` 取物品。
     */
    private val BASE_MODEL_CASING_IDS: Set<String> = setOf(
        "mechanical_saw",
        "metal_girder_encased_shaft",
    )

    /** 某 ceId 的静态外壳物品 id（不含 `create:` 命名空间）。 */
    internal fun casingItemIdFor(ceId: String): String =
        if (ceId in BASE_MODEL_CASING_IDS) ceId else "${ceId}_casing"

    /**
     * 插件数据目录 → CE 资源根，即 `plugins/`。
     *
     * **不是**服务器根目录：[FurnitureVisuals] 内部会自己再拼
     * `CraftEngine/resources/create/configuration/furniture`，所以它要的是 `plugins/`。
     * 这里多剥一层曾导致读取路径变成 `<服务器根>/CraftEngine/resources/...`（真实目录是
     * `<服务器根>/plugins/CraftEngine/resources/...`），`listFiles()` 返回 null、一个家具配置都
     * 读不到、所有带 `_casing` 的物品静默不生成外壳 —— 外壳"全都不显示"且没有任何提示。
     * 与 [com.linmumua.mucreate.resource.CraftEngineResources] 释放资源的目标目录同口径。
     *
     * @return `plugins/`；数据目录没有父级（理论上不会）时返回 null
     */
    fun casingDataRoot(dataFolder: File): File? = dataFolder.parentFile

    /**
     * 按登记信息生成外壳；该件没有 item_display 元素（整体转动件）就不生成。
     *
     * 该格没有 [CasingMeta]、已有存活外壳这两种情况本来就不该生成，静默跳过；
     * 其余失败分支（配置里查不到姿态、外壳物品取不到、展示实体生成不出来）一律告警：
     * 它们都意味着"外壳本该出现却没出现"，全静默正是当初排查不到根因的原因。
     */
    private fun spawnCasing(world: World, x: Int, y: Int, z: Int) {
        val k = key(world.name, x, y, z)
        val meta = casingMeta[k] ?: return
        // 旋转层接管的件分两类：
        // 1. 本模型就是完整几何（cogwheel / large_cogwheel / shaft / hand_crank / gantry_shaft / turntable）：
        //    `<id>_spin.json` 已包含全部元素，再生成 casing 只会在同格多一层不转的静态外壳，直接跳过；
        // 2. 模型只含转动件、静态机身另由 casing 提供（[SPIN_TAKEOVER_NEEDS_CASING]）：
        //    必须继续生成外壳，否则旋转层会变成一根悬空的轴。
        if (TrackerRegistry.isTakeoverCeId(meta.ceId) && meta.ceId !in SPIN_TAKEOVER_NEEDS_CASING) return
        casings[k]?.takeIf { !it.isDead }?.let { return }
        val logger = MuCreatePlugin.plugin.logger
        val where = "${world.name}($x,$y,$z)"
        val variant = CasingPose.normalizeVariant(meta.variant)
        val done = "${meta.ceId}|$variant"
        val dataRoot = casingDataRoot(MuCreatePlugin.plugin.dataFolder) ?: return
        val pose = CasingPose.resolve(dataRoot, meta.ceId, variant, x, y, z, meta.yaw)
        if (pose == null) {
            // "已解析 N 项" 是关键线索：0 表示家具配置一个都没读到（目录口径错 / 未由本插件释放）
            if (casingWarned.add(done)) {
                logger.warning(
                    "[casing] 部件 ${meta.ceId}($variant) 于 $where 的外壳本该生成，但读不到该变体的 item_display 元素，" +
                        "外壳未生成（读取 ${dataRoot.path}/CraftEngine/resources/create/configuration/furniture，" +
                        "已解析 ${FurnitureVisuals.size()} 项；为 0 表示该目录读不到或 CE 资源未由本插件释放）",
                )
            }
            return
        }
        val casingId = casingItemIdFor(meta.ceId)
        val base = runCatching { CraftEngineItems.byId(Key.of("create", casingId))?.buildBukkitItem() }.getOrNull()
        if (base == null) {
            // 姿态来自 CE 家具配置 = 这件家具的静态皮由 <ceId>_casing 承载，取不到就要报出来。
            // 整体转动件（齿轮 / 传动杆 / 轮子…）的姿态是 FurnitureVisuals 的兜底值，它们本就没有
            // 独立外壳物品，属于"本来就该跳过"，只留 fine 免得每次放置都刷警告。
            if (FurnitureVisuals.rotorElement(meta.ceId, variant) == null) {
                if (casingWarned.add(done)) {
                    logger.warning(
                        "[casing] 部件 ${meta.ceId}($variant) 于 $where 的外壳物品 create:$casingId 取不到，" +
                            "外壳未生成（个别件的自身方块模型就是外壳、本来没有独立外壳物品，可忽略；" +
                            "其余情况是 CE 未注册该物品或资源包未释放）",
                    )
                }
            } else {
                logger.fine("[casing] 部件 ${meta.ceId}($variant) 于 $where 无独立外壳物品（整体转动件），跳过外壳")
            }
            return
        }
        val display = CasingDisplay.spawn(world, x, y, z, CasingDisplay.displayItem(base, casingId), pose)
        if (display == null) {
            if (casingWarned.add(done)) {
                logger.warning("[casing] 部件 ${meta.ceId}($variant) 于 $where 的外壳展示实体生成不出来，外壳未生成")
            }
            return
        }
        casings.put(k, display)?.remove()
    }

    private fun removeCasing(world: String, x: Int, y: Int, z: Int) {
        casings.remove(key(world, x, y, z))?.remove()
    }

    /**
     * 锚点 → 外壳信息（重启 / 旧数据没有 [casingMeta] 时用）：变体与 yaw 由 [casingOrientation] 按 clip 推，
     * 与放置时同一口径；只有地面 / 挂顶的绕竖轴 yaw 推不出（clip 不含玩家朝向），取 0 或按轴取。
     */
    fun metaFromAnchor(a: AnimationAnchor): Triple<String, String, Float>? {
        if (a.mounted) return null
        val ceId = ceIdOf(a) ?: return null
        val (variant, yaw) = casingOrientation(ceId, a.clip, a.axis, null, a.casingYaw)
        return Triple(ceId, variant, yaw)
    }

    /**
     * 外壳 (变体, yaw)：**由锚点 clip / 轴推出**，与旋转层 `SpinLayerDisplay.baseRotationForClip` 同一来源。
     *
     * 旧实现放置时按点击面取变体、重建时（[metaFromAnchor]）一律取地面变体，导致贴墙 / 挂顶的
     * 钻头、置物机、锯、鼓风机、马达、轴承在重启或区块重载后外壳躺回地面姿态，与仍按 clip
     * 朝墙的旋转层错开；轴固定件（搅拌器 / 石磨 / 弹射台）贴墙放时取到不存在的 wall 变体，外壳直接消失。
     *
     * - 轴固定件 / [GearType.horizontalByFacing] / [GearType.backByFacing]：家具只有地面变体 → [CasingPose.GROUND]；
     *   backByFacing 的 yaw 由 clip 的接轴方向推（接轴端 = 玩家朝向，正面朝玩家）；
     * - 单向件（[GearType.ShaftEnds.BACK]）：接轴端朝下 → 地面，朝上 → 挂顶，水平 d → 贴墙且朝外 = -d；
     * - 贯通件：轴 Y → 地面，X → 贴墙朝东，Z → 贴墙朝南（两侧对称，取哪侧外观一致）。
     *
     * @param playerFacing 只用于地面 / 挂顶绕竖轴的 yaw（clip 表达不了）；null（重建）时取 [savedYaw]
     * @param savedYaw 锚点持久化的外壳 yaw（[AnimationAnchor.casingYaw]）；也为 null（旧数据）时按轴推
     */
    fun casingOrientation(
        ceId: String,
        clip: String,
        axis: GearAxis,
        playerFacing: BlockFace?,
        savedYaw: Float? = null,
    ): Pair<String, Float> {
        val type = GearType.byId(ceId)
        val freeYaw = playerFacing?.let { FurniturePlacementPlan.snapYaw(FurniturePlacementPlan.yawOfFacing(it) + 180f) }
            ?: savedYaw?.let { CasingPose.snapYaw(it) }
        val axisYaw = if (axis == GearAxis.X) 90f else 0f
        if (type == null) return CasingPose.GROUND to (freeYaw ?: axisYaw)
        if (type.fixedShaftDir != null || type.horizontalByFacing) return CasingPose.GROUND to (freeYaw ?: axisYaw)
        val shaft = GearType.shaftDirOfClip(clip)
        if (type.backByFacing) {
            val back = shaft?.let { GearType.faceOf(it) } ?: return CasingPose.GROUND to (freeYaw ?: axisYaw)
            return CasingPose.GROUND to FurniturePlacementPlan.snapYaw(FurniturePlacementPlan.yawOfFacing(back) + 180f)
        }
        if (type.shaftEnds == GearType.ShaftEnds.BACK && shaft != null) {
            return when (val back = GearType.faceOf(shaft)) {
                BlockFace.DOWN -> CasingPose.GROUND to (freeYaw ?: 0f)
                BlockFace.UP -> CasingPose.CEILING to (freeYaw ?: 0f)
                else -> CasingPose.WALL to FurniturePlacementPlan.wallYaw(back.oppositeFace)
            }
        }
        return when (axis) {
            GearAxis.Y -> CasingPose.GROUND to (freeYaw ?: 0f)
            GearAxis.X -> CasingPose.WALL to FurniturePlacementPlan.wallYaw(BlockFace.EAST)
            GearAxis.Z -> CasingPose.WALL to FurniturePlacementPlan.wallYaw(BlockFace.SOUTH)
        }
    }

    /** 锚点模型 id → ceId（`create_<ceId>` 去前缀；后缀 _x/_z 已不再使用但兼容）。 */
    fun ceIdOf(a: AnimationAnchor): String? {
        val base = a.modelId.removeSuffix("_x").removeSuffix("_z")
        if (!base.startsWith("create_")) return null
        return base.removePrefix("create_").takeIf { GearType.byId(it) != null }
    }

    /** 区块加载 / 重启后按锚点重建外壳。 */
    fun respawnCasings(world: World, anchors: Collection<AnimationAnchor>) {
        for (a in anchors) {
            if (a.world != world.name) continue
            val k = key(a.world, a.x, a.y, a.z)
            if (casingMeta[k] == null) {
                val (ceId, variant, yaw) = metaFromAnchor(a) ?: continue
                casingMeta[k] = CasingMeta(ceId, variant, yaw)
            }
            spawnCasing(world, a.x, a.y, a.z)
        }
    }

    /** 区块卸载：移除该区块内的外壳（登记信息保留，加载时重建）。 */
    fun removeCasingsInChunk(world: String, chunkX: Int, chunkZ: Int) {
        val prefix = "$world|"
        casings.keys.filter { it.startsWith(prefix) }.forEach { k ->
            val parts = k.split('|')
            val x = parts[1].toInt()
            val z = parts[3].toInt()
            if ((x shr 4) == chunkX && (z shr 4) == chunkZ) casings.remove(k)?.remove()
        }
    }

    /**
     * 插件停用：移除全部外壳。
     *
     * `casingMeta` / `casingWarned` 是伴随外壳生命周期的登记表：只清 `casings` 会让下次
     * reload 时复用旧变体 / 旧 yaw，且"已告警"集合跨生命周期残留，真正的新问题不再提示。
     * 这里一并清空，保证下次启动从干净状态开始。
     */
    fun clearCasings() {
        casings.values.forEach { it.remove() }
        casings.clear()
        casingMeta.clear()
        casingWarned.clear()
    }

    private fun consumeHeldItem(player: Player) {
        if (player.gameMode == GameMode.CREATIVE) return
        val hand = player.inventory.itemInMainHand
        if (hand.amount <= 1) player.inventory.setItemInMainHand(null) else hand.amount = hand.amount - 1
    }
}
