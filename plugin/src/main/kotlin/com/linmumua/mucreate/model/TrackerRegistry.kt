package com.linmumua.mucreate.model

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.CrankWindow
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearNetwork
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.KineticEnvironment
import com.linmumua.mucreate.gear.OverSpeedDemolition
import com.linmumua.mucreate.gear.PlacementRules
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.rotation.display.MotionLayerTicker
import com.linmumua.mucreate.rotation.display.SpinLayerDisplay
import com.linmumua.mucreate.rotation.display.SpinLayerTicker
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.plugin.Plugin
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger
import kotlin.math.abs

/**
 * 传动注册表：锚点持久化 + 传动网求解 + 每锚点角度驱动（[RotationDrive.Drive]）。
 *
 * ## 渲染口径
 *
 * 所有传动件的可见几何都由**展示实体层**渲染：
 * - 纯自转件（[TAKEOVER_CE_IDS]）由 `rotation/display/SpinLayerTicker` 的 ItemDisplay 驱动；
 * - 多轴 / 平移 / 数值旋转件（齿轮箱 / 活塞 / 滑轮 / 仪表）由 `MotionLayerTicker` 驱动。
 *
 * 本类不再创建任何模型 tracker，也不再播放任何模型动画：它只负责把求解出的
 * 「带符号世界倍率」写进 [appliedMultiplier]，并按连通网络为每个锚点算一个
 * `ratio + phase + offset` 的 [RotationDrive.Drive]，供两个展示层 ticker 直接读取。
 *
 * ## 业务逻辑（必须保留）
 *
 * 传动网求解（[recomputeGearNetwork] / [GearNetwork] / [GearKinematics]）、应力、
 * 锚点持久化、放置校验、悬停面板查询、手摇曲柄、超速拆解、环境采样都在这里，与渲染方式无关。
 *
 * @author linmumua
 */
class TrackerRegistry(
    private val plugin: Plugin,
    private val logger: Logger,
) {
    /**
     * 锚点表：**读多写少**（每次重算都要全量遍历，写入只在放置/移除/区块事件）。
     *
     * 用写时复制列表：遍历与 [snapshot] 天然安全，不会抛 `ConcurrentModificationException`。
     *
     * 不变量：**锚点不会因区块卸载而消失**。只有 [add] 追加、[remove] 精确移除、
     * [clear] 全清（插件停用）三处会裁剪它。区块卸载只回收展示层（[removeChunk]）。
     */
    private val anchors = CopyOnWriteArrayList<AnimationAnchor>()

    /*
     * 求解快照**按世界分桶**（世界名 → 该世界最近一次求解结果）。
     *
     * 为什么不能只存"最近一次重算的那个世界"：启动时 respawnAll 逐个世界重算，
     * 主世界、下界、末地依次覆盖同一份快照，最后只剩一个世界有数据——
     * 其余世界的悬停面板应力 / 转速、机器 currentRpm 全部读回 null（重启后"看不到应力"）。
     * 任何一次跨世界的重算（另一个世界放了齿轮、红石变化）也会把本世界的快照冲掉。
     */

    /** 每世界最近一次求解的「坐标 → 转速/方向」（诊断 / [currentRpm]）。 */
    private val lastSpeedsByWorld = ConcurrentHashMap<String, Map<Triple<Int, Int, Int>, GearNetwork.Speed>>()

    /** 每世界最近一次求解的「坐标 → 所在连通网络应力汇总」，供悬停面板读取。 */
    private val lastStressByWorld = ConcurrentHashMap<String, Map<Triple<Int, Int, Int>, GearNetwork.NetworkStress>>()

    /**
     * 每世界最近一次求解的「齿轮箱坐标 → 指向上游邻居的单位向量」。
     *
     * 只给渲染层用（[com.linmumua.mucreate.rotation.display.MotionLayerTicker.gearboxSourceFaceProvider]）：
     * 齿轮箱四根半轴的符号取决于动力从哪一面进来，拿不到来源面就只能退成固定基准面，
     * 表现为「动力从 WEST/SOUTH 进入时整组半轴取反」。
     *
     * 与 [lastStressByWorld] 同构、同生命周期：空网络 / 停用时必须一起清，否则该格还会读到
     * 上一轮求解的来源面，出现「拆掉之后半轴仍按旧方向转」的幽灵状态。
     */
    private val lastGearboxSourceByWorld =
        ConcurrentHashMap<String, Map<Triple<Int, Int, Int>, Triple<Int, Int, Int>>>()

    /** 每世界最近一次被判为卡死而暂停的锚点集合，供诊断展示。 */
    private val lastPausedByWorld = ConcurrentHashMap<String, Set<AnimationAnchor>>()

    /** 每世界最近一次求解中过载停转的坐标，供诊断展示。 */
    private val lastOverloadedByWorld = ConcurrentHashMap<String, Set<Triple<Int, Int, Int>>>()

    /**
     * 手摇曲柄的供能窗口（[CrankWindow] 一处定义规则，这里只持有一个实例）。
     * 键是坐标三元组（世界名 + x/y/z 打包成字符串前缀），因为曲柄可能在不同世界。
     */
    private val crankWindow = CrankWindow({ MuCreateSettings.crankHoldMillis }, { MuCreateSettings.crankDecelMillis })

    /** 上一次摇动重算的时刻（[System.nanoTime] 口径）。 */
    @Volatile
    private var lastCrankRecomputeNanos: Long = System.nanoTime()

    /** 已排队、尚未执行的合并重算（按世界去抖）。 */
    private val crankRecomputeQueued = ConcurrentHashMap.newKeySet<String>()

    // ---------------------------------------------------------------- 角度驱动

    /**
     * 每个锚点**一次原子发布**的驱动状态（[RotationDrive.Applied]：驱动 + 倍率 + 高速档）。
     *
     * 三项必须同源：展示层一帧只做**一次**查找拿到整份快照，角度/方向/前视量才不会来自
     * 不同的求解轮次（旧实现拆成三张表，见 [RotationDrive.Applied] 的说明）。
     * 真实角度由 [RotationDrive.Drive] 按全局时间 `angleAt(now)` 现算。
     */
    private val applied = ConcurrentHashMap<AnimationAnchor, RotationDrive.Applied>()

    /**
     * 每条连通网络的参考时钟；按分量首锚点 label 记忆，重算时沿用同一个 Clock 保证角度连续。
     */
    private val clocks = ConcurrentHashMap<String, RotationDrive.Clock>()

    /**
     * 本轮重算时所在网络处于**高速档**（`maxAbs ≥` [HIGH_SPEED_DECOUPLE_MULTIPLIER]）的锚点。
     * 只读暴露见 [isHighSpeedAnchor]。
     *
     * 只作为**跨轮次状态**保留（未求解前的查询、诊断与清理）；渲染侧的"本帧是否高速"
     * 以 [RotationDrive.Applied.highSpeed] 为准，不读这个集合。
     */
    private val highSpeedAnchors = ConcurrentHashMap.newKeySet<AnimationAnchor>()

    /**
     * 被"钉死转速"的锚点（探针用）：绕过传动网求解，直接按给定 RPM 转。
     * 登记后 [recomputeGearNetwork] 直接跳过它们。
     */
    private val forcedRpm = ConcurrentHashMap<AnimationAnchor, Double>()

    /** 摇动一次算动力源的时长（毫秒），来自 config.yml 的 crank-active-seconds。 */
    private val crankBoostMillis: Long get() = MuCreateSettings.crankActiveMillis

    /** 摇动时曲柄源的转速倍数（相对 [GearType.CRANK] 的 `baseRpm`，即 32 RPM）。 */
    private val crankBoostFactor: Double = 1.0

    /** 传动网络求解器（保存实例以保留上次的冲突集合）。 */
    private val network = GearNetwork()

    /** 锚点的落盘文件：`plugins/MuCreate/anchors.yml`。 */
    private val anchorsFile: File get() = File(plugin.dataFolder, FILE_NAME)

    /** 脏标记：锚点集合是否被改过而尚未写盘。 */
    private val dirty = AtomicBoolean(false)

    /** 串行化写盘：定时保存与关服强制保存可能来自不同线程。 */
    private val saveLock = Any()

    /** 定时保存任务（Folia 与 Paper 返回不同类型，统一用 Any? 持有）。 */
    private var saveTask: Any? = null

    /** 已排队、等待"排一次整网重算"的世界（避免同一批放置重复排队）。 */
    private val resolveQueued = ConcurrentHashMap.newKeySet<String>()

    /** 注册锚点并排一次重算，使其尽快拿到 Drive。 */
    fun add(anchor: AnimationAnchor): Boolean {
        // 同槽位去重：一个位置的一个「槽位」只允许一条锚点（mounted 区分宿主 / 吸附曲柄）。
        val existing = anchors.filter {
            it.world == anchor.world && it.x == anchor.x && it.y == anchor.y && it.z == anchor.z &&
                it.mounted == anchor.mounted
        }
        if (existing.isNotEmpty()) {
            existing.forEach { old ->
                if (old != anchor) {
                    anchors.remove(old)
                    logger.info("同坐标同槽位已有锚点，替换旧记录：${old.label}")
                }
            }
        }
        anchors.add(anchor)
        dirty.set(true)
        rebuildWatchIndex()
        // 红石件 / 水车：放下后立刻采样一次环境（不等第一次方块更新）
        if (GearType.byModelId(anchor.modelId)?.let(KineticEnvironment::isEnvironmentSensitive) == true) {
            requestResample(anchor)
        }
        val accepted = spawn(anchor)
        logger.info(
            "注册锚点 ${anchor.label} -> ${if (accepted) "已受理" else "失败"}；" +
                "锚点总数=${anchors.size}，folia=${RegionDispatcher.isFolia}"
        )
        return accepted
    }

    /**
     * 传动网的额外同向 1:1 连边（世界 → 坐标对），由物流模块注入传送带两端。
     * 默认无连边；物流模块未安装时行为与旧版一致。
     */
    @Volatile
    var extraLinks: (String) -> Collection<Pair<Triple<Int, Int, Int>, Triple<Int, Int, Int>>> = { emptyList() }

    /** 该锚点是否已注册。 */
    fun contains(anchor: AnimationAnchor): Boolean = anchors.contains(anchor)

    /**
     * 导出某世界全部齿轮节点，供 [GearNetwork] 求解。
     *
     * **吸附曲柄也在这里导出**，而且必须导出：它就是那一段传动的动力源。
     */
    fun gearNodes(world: String): List<GearNetwork.Node> =
        anchors.asSequence()
            .filter { it.world == world }
            .mapNotNull { a ->
                val type = GearType.byModelId(a.modelId) ?: return@mapNotNull null
                val key = crankKey(a.world, a.x, a.y, a.z)
                GearNetwork.Node(
                    a.x, a.y, a.z, type, a.axis,
                    shaftDir = if (type.shaftEnds == GearType.ShaftEnds.BACK) GearType.shaftDirOf(type, a.clip) else null,
                    powered = type.isRedstoneControlled && poweredState[key] == true,
                    active = when {
                        type.needsWater -> wateredState[key] == true
                        type == GearType.CRANK -> isCranking(a.world, a.x, a.y, a.z)
                        // 风车轴承：帆数未知（还没收集过）或不足 8 片时不出力。
                        // 未收集 ⇒ false 是**安全默认值**：它退化成不出力的普通件，
                        // 与加入风车轴承之前的行为逐位一致（demandSU = 0，见 GearType 该条目）。
                        type == GearType.WINDMILL_BEARING ->
                            com.linmumua.mucreate.windmill.WindmillSails.isDriving(a.world, a.x, a.y, a.z)
                        else -> true
                    },
                    waterFlowSign = if (type.needsWater) waterFlowSignState[key] ?: 0 else 0,
                )
            }
            .toList()

    // ---------------------------------------------------------------- 环境（红石 / 水流）

    /** 红石件充能状态缓存：世界|x|y|z → 是否充能。 */
    private val poweredState = ConcurrentHashMap<String, Boolean>()

    /** 水车轮缘是否挨着水：世界|x|y|z → 是否出力。 */
    private val wateredState = ConcurrentHashMap<String, Boolean>()

    /** 水车出力方向（flowScore 的符号）：世界|x|y|z → `+1` 正转 / `-1` 反转 / `0` 无净流。 */
    private val waterFlowSignState = ConcurrentHashMap<String, Int>()

    /** 关注格索引：世界 → (打包坐标 → 关注该格的锚点)。 */
    @Volatile
    private var watchIndex: Map<String, Map<Long, List<AnimationAnchor>>> = emptyMap()

    /** 已排队等待重采样的锚点。 */
    private val pendingSample: MutableSet<AnimationAnchor> = ConcurrentHashMap.newKeySet()

    private fun rebuildWatchIndex() {
        val index = HashMap<String, HashMap<Long, MutableList<AnimationAnchor>>>()
        for (a in anchors) {
            if (a.mounted) continue
            val type = GearType.byModelId(a.modelId) ?: continue
            if (!KineticEnvironment.isEnvironmentSensitive(type)) continue
            val perWorld = index.getOrPut(a.world) { HashMap() }
            for ((dx, dy, dz) in KineticEnvironment.watchOffsets(type, a.axis)) {
                perWorld.getOrPut(packPos(a.x + dx, a.y + dy, a.z + dz)) { mutableListOf() }.add(a)
            }
        }
        watchIndex = index
    }

    /** 关注 (x,y,z) 这一格的环境敏感锚点（没有返回空列表）。可在任意线程调用。 */
    fun anchorsWatching(world: String, x: Int, y: Int, z: Int): List<AnimationAnchor> =
        watchIndex[world]?.get(packPos(x, y, z)).orEmpty()

    /** 排队重采样（延后 1 tick：BlockPhysicsEvent / BlockFromToEvent 触发时方块状态还没落地）。 */
    fun requestResample(anchor: AnimationAnchor) {
        if (!pendingSample.add(anchor)) return
        val loc = locationOf(anchor) ?: run { pendingSample.remove(anchor); return }
        RegionDispatcher.runLaterAt(plugin, loc, 1L) {
            pendingSample.remove(anchor)
            sampleEnvironment(anchor)
        }
    }

    /** 读该锚点的环境（红石充能 / 轮缘水），变化了就重算整网。必须在 region 线程上调用。 */
    private fun sampleEnvironment(anchor: AnimationAnchor) {
        if (!anchors.contains(anchor)) return
        val type = GearType.byModelId(anchor.modelId) ?: return
        val world = Bukkit.getWorld(anchor.world) ?: return
        val key = crankKey(anchor.world, anchor.x, anchor.y, anchor.z)
        var changed = false
        if (type.isRedstoneControlled) {
            // 读取失败（区块刚加载、相邻区块未加载 / 跨 region）必须保留旧值，不能当成"未充能"：
            // 否则充能断开的离合器会被误判为接合，无源下游拿到别处动力"自己转起来"。
            val now = runCatching { world.getBlockAt(anchor.x, anchor.y, anchor.z).isBlockIndirectlyPowered }
                .onFailure { logger.warning("读取红石充能失败 ${anchor.label}（保留旧值）: ${it.message}") }
                .getOrNull()
            if (applyPoweredSample(key, now)) changed = true
        }
        if (type.needsWater) {
            val nowWater = KineticEnvironment.hasWater(type, anchor.axis) { (dx, dy, dz) ->
                runCatching { isWater(world.getBlockAt(anchor.x + dx, anchor.y + dy, anchor.z + dz)) }
                    .onFailure { logger.fine("读取轮缘格失败（可能跨 region）${anchor.label}: ${it.message}") }
                    .getOrDefault(false)
            }
            if (wateredState.put(key, nowWater) != nowWater) changed = true
            val sign = KineticEnvironment.flowScore(type, anchor.axis) { (dx, dy, dz) ->
                runCatching { readFlow(world, anchor.x + dx, anchor.y + dy, anchor.z + dz) }
                    .onFailure { logger.fine("读取轮缘水流失败（可能跨 region）${anchor.label}: ${it.message}") }
                    .getOrNull()
            }
            if (waterFlowSignState.put(key, sign) != sign) changed = true
        }
        if (changed) {
            logger.info(
                "环境变化 ${anchor.label}：充能=${poweredState[key]} 有水=${wateredState[key]} " +
                    "流向=${waterFlowSignState[key]}，重算传动网",
            )
            recomputeGearNetwork(anchor.world)
        }
    }

    /**
     * 写入一次红石采样；[sample] 为 null（读取失败）时保留旧值不动。
     * @return 充能状态是否变化（需要重算）
     */
    internal fun applyPoweredSample(key: String, sample: Boolean?): Boolean {
        if (sample == null) return false
        return poweredState.put(key, sample) != sample
    }

    /** 读一个世界格的流体流动矢量（近似 Create 的 `FluidState.getFlow`）。必须在 region 线程调用。 */
    private fun readFlow(
        world: org.bukkit.World,
        x: Int,
        y: Int,
        z: Int,
    ): Triple<Double, Double, Double>? {
        val block = world.getBlockAt(x, y, z)
        val data = block.blockData
        val waterBlock = block.type == org.bukkit.Material.WATER
        val waterlogged = data is org.bukkit.block.data.Waterlogged && data.isWaterlogged
        if (!waterBlock && !waterlogged) return null
        if (data is org.bukkit.block.data.type.BubbleColumn) {
            return Triple(0.0, if (data.isDrag) -1.0 else 1.0, 0.0)
        }
        val level = if (data is org.bukkit.block.data.Levelled) data.level else 8
        if (waterBlock && level >= 8) return Triple(0.0, -1.0, 0.0)
        val selfFull = fullness(level)
        var fx = 0.0
        var fz = 0.0
        for ((dx, dz) in HORIZONTAL4) {
            val nb = world.getBlockAt(x + dx, y, z + dz)
            val nData = nb.blockData
            val nbWater = nb.type == org.bukkit.Material.WATER ||
                (nData is org.bukkit.block.data.Waterlogged && nData.isWaterlogged)
            if (!nbWater) continue
            val nLevel = if (nData is org.bukkit.block.data.Levelled) nData.level else 8
            if (nb.type == org.bukkit.Material.WATER && nLevel >= 8) continue
            val delta = (selfFull - fullness(nLevel)).toDouble()
            fx += dx * delta
            fz += dz * delta
        }
        return Triple(fx, 0.0, fz)
    }

    /** 水的"满度"：`Levelled.getLevel()` 0 为水源（最满 = 8），1..7 依次变浅；8+ 视为满。 */
    private fun fullness(level: Int): Int = if (level in 0..7) 8 - level else 8

    /** 水平四邻（东、西、南、北）。 */
    private val HORIZONTAL4: List<Pair<Int, Int>> = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)

    /** 水（含流动水）或含水方块。 */
    private fun isWater(block: org.bukkit.block.Block): Boolean {
        if (block.type == org.bukkit.Material.WATER) return true
        val data = block.blockData
        return data is org.bukkit.block.data.Waterlogged && data.isWaterlogged
    }

    /** 方块坐标打包成 long（与原版 BlockPos.asLong 同布局）。 */
    private fun packPos(x: Int, y: Int, z: Int): Long =
        ((x.toLong() and 0x3FFFFFF) shl 38) or ((z.toLong() and 0x3FFFFFF) shl 12) or (y.toLong() and 0xFFF)

    // ---------------------------------------------------------------- 重算

    /** 重算某世界的整条传动链，并把结果应用到每一个锚点的驱动上。 */
    fun recomputeGearNetwork(world: String): Int =
        recomputeGearNetwork(world, RotationDrive.nowTicks())

    /**
     * [recomputeGearNetwork] 的**显式时刻**重载（内部可见，供回归测试精确控制 `now`）。
     *
     * @return 参与重算的节点数
     */
    internal fun recomputeGearNetwork(world: String, nowTicks: Double): Int {
        val nodes = gearNodes(world)
        if (nodes.isEmpty()) {
            // 本世界最后一个传动件被拆掉：旧快照必须一起清，否则该格还能读到"幽灵应力"
            lastSpeedsByWorld.remove(world)
            lastStressByWorld.remove(world)
            lastGearboxSourceByWorld.remove(world)
            lastPausedByWorld.remove(world)
            lastOverloadedByWorld.remove(world)
            logger.fine("重算传动网（$world）：没有传动件，跳过")
            return 0
        }
        val solved = network.solveDetailed(nodes, links = runCatching { extraLinks(world) }.getOrDefault(emptyList())) { node ->
            if (node.type == GearType.CREATIVE_MOTOR) return@solveDetailed com.linmumua.mucreate.valuebox.ValueBoxStore.rpm(world, node.x, node.y, node.z)
            // 风车轴承：转速完全由结构里的帆数决定（clamp(sails/8, 1, 16)）。
            // null（未收集 / 不足 8 片）交给求解器按 baseRpm 处理，而它是 0.0，
            // 加上节点本身 active = false，所以这台轴承不会凭空出力。
            if (node.type == GearType.WINDMILL_BEARING) {
                return@solveDetailed com.linmumua.mucreate.windmill.WindmillSails
                    .rpmOf(world, node.x, node.y, node.z)
            }
            if (node.type != GearType.CRANK) return@solveDetailed null
            if (!crankWindow.isActive(crankKey(world, node.x, node.y, node.z))) return@solveDetailed null
            node.type.baseRpm * crankBoostFactor
        }
        val speeds = solved.speeds
        val conflicts = solved.conflicts

        val overloadedPos = solved.overloadedNodes.mapTo(HashSet()) { Triple(it.x, it.y, it.z) }
        val overloaded = overloadedPos.isNotEmpty()

        val demandText = String.format(java.util.Locale.ROOT, "%.1f", solved.totalDemandSU)
        val capacityText = String.format(java.util.Locale.ROOT, "%.1f", solved.totalCapacitySU)

        val speedByPos = speeds.entries.associate { (node, speed) ->
            Triple(node.x, node.y, node.z) to speed
        }
        val effectiveByPos = solved.effectiveSpeeds.entries.associate { (node, speed) ->
            Triple(node.x, node.y, node.z) to speed
        }
        val conflictPos = conflicts.mapTo(HashSet()) { Triple(it.x, it.y, it.z) }

        // 留存本次求解结果供 /mucreate diag 事后查询（不参与任何运算）。
        lastSpeedsByWorld[world] = effectiveByPos
        lastStressByWorld[world] = solved.networkStress.entries.associate { (node, stress) -> Triple(node.x, node.y, node.z) to stress }
        // 齿轮箱上游来源面与转速/应力在**同一个发布点**落表：三者分开写会让渲染层读到
        // 「新转速 + 旧来源面」的半更新状态（半轴符号取反一次）。
        lastGearboxSourceByWorld[world] = solved.gearboxSourceFaces.entries.associate { (node, vec) ->
            Triple(node.x, node.y, node.z) to vec
        }
        val pausedAnchors = HashSet<AnimationAnchor>()

        // 连通网络标识取求解器给每个分量的 NetworkStress **实例**（同分量共享同一实例，按引用区分）。
        val componentOfNode = java.util.IdentityHashMap<GearNetwork.NetworkStress, Int>()
        val componentByPos = HashMap<Triple<Int, Int, Int>, Any>()
        for ((node, stress) in solved.networkStress) {
            val id = componentOfNode.getOrPut(stress) { componentOfNode.size }
            componentByPos[Triple(node.x, node.y, node.z)] = id
        }
        val nextMultiplier = HashMap<AnimationAnchor, Float>()

        var conflictCount = 0
        for (anchor in anchors) {
            if (anchor.world != world) continue
            if (forcedRpm.containsKey(anchor)) continue
            val pos = Triple(anchor.x, anchor.y, anchor.z)

            if (pos in conflictPos) {
                conflictCount++
                pausedAnchors += anchor
                // 冲突 = 真的卡死：写一个角度冻结的 Drive（rate=0），否则展示层会继续按旧驱动转。
                freezeDriveForConflict(anchor, nowTicks)
                continue
            }

            if (pos in overloadedPos) {
                nextMultiplier[anchor] = multiplierOf(anchor, 0.0, false)
                continue
            }

            val speed = speedByPos[pos]
            if (speed != null) {
                nextMultiplier[anchor] = multiplierOf(anchor, speed.rpm, speed.reversed)
            } else {
                nextMultiplier[anchor] = 0.0f
            }
        }

        val componentByAnchor = nextMultiplier.keys.associateWith { a ->
            componentByPos[Triple(a.x, a.y, a.z)] ?: a
        }

        // 相位对齐：给每条网络一个参考时钟（角度连续、只换斜率），每个锚点算 ratio / phase / offset。
        // 不需要整网重启：同网读同一个时钟，天然同相位。
        val now = nowTicks
        val nowMillis = crankWindow.now()
        val crankKeysByComponent = HashMap<Any, MutableList<String>>()
        val steadyComponents = HashSet<Any>()
        for (node in nodes) {
            if (!node.isActiveSource) continue
            val comp = componentByPos[Triple(node.x, node.y, node.z)] ?: continue
            if (node.type == GearType.CRANK) {
                crankKeysByComponent.getOrPut(comp) { ArrayList() } += crankKey(world, node.x, node.y, node.z)
            } else {
                steadyComponents += comp
            }
        }
        val byComponent = LinkedHashMap<Any, MutableList<AnimationAnchor>>()
        for (anchor in nextMultiplier.keys) {
            byComponent.getOrPut(componentByAnchor.getValue(anchor)) { ArrayList() } += anchor
        }
        val claimed = HashSet<RotationDrive.Clock>()
        for ((key, members) in byComponent.entries.sortedBy { it.key.toString() }) {
            val maxAbs = members.maxOf { abs(nextMultiplier.getValue(it).toDouble()) }
            val clock = claimClock(members, claimed, now)
            val rate = RotationDrive.rateOf(maxAbs)
            val crankEnvelope = if (key in steadyComponents) null
            else crankKeysByComponent[key]?.let { crankWindow.envelope(it) }
            if (crankEnvelope != null) {
                val (holdEnd, stopAt) = RotationDrive.crankProfileTicks(crankEnvelope, nowMillis, now)
                clock.retime(rate, now, holdEnd, stopAt)
            } else {
                clock.retime(rate, now)
            }
            claimed += clock
            val highSpeed = isHighSpeedMultiplier(maxAbs)
            val plans = members.map { anchor ->
                val m = nextMultiplier.getValue(anchor).toDouble()
                val type = GearType.byModelId(anchor.modelId)
                val phase = RotationDrive.meshPhase(type, anchor.axis, anchor.x, anchor.y, anchor.z)
                val previousDrive = applied[anchor]?.drive
                val ratio = if (maxAbs > 1.0e-6) m / maxAbs else previousDrive?.ratio ?: 0.0
                // 档位切换必须保持角度连续：previousDrive 一律沿用，绝不因为"上一轮是高速档"就把它
                // 当成新件重新传播 offset。重新传播会让 offset 在回落瞬间跳一个常量（可接近半圈），
                // 用户看到的就是"高速件突然反向回转"。高速档不做全网传播的取舍只影响**新件**当轮的
                // offset，不影响已有件的连续性。
                MemberPlan(anchor, m, ratio, phase, previousDrive)
            }
            val offsets = if (highSpeed) {
                resolveHighSpeedOffsets(plans, clock, now)
            } else {
                resolveComponentOffsets(plans, clock, now)
            }
            for (plan in plans) {
                if (highSpeed) {
                    highSpeedAnchors.add(plan.anchor)
                } else {
                    highSpeedAnchors.remove(plan.anchor)
                }
            }
            for (plan in plans) {
                val anchor = plan.anchor
                // 一次 put 发布「驱动 + 倍率 + 高速档」：展示层一帧只查一次，绝不可能读到
                // 新驱动配旧倍率（旧实现分两个循环写两张表，就是这个竞态）。
                applied[anchor] = RotationDrive.Applied(
                    RotationDrive.Drive(clock, plan.ratio, plan.phase, offsets.getValue(anchor)),
                    plan.m.toFloat(),
                    highSpeed,
                )
            }
        }

        lastPausedByWorld[world] = pausedAnchors
        lastOverloadedByWorld[world] = overloadedPos

        // 超速拆解（每次重算只判一次，传整份 SolveResult）。
        val overSpeed = OverSpeedDemolition.enforce(world, solved)

        if (conflictCount > 0) {
            logger.warning(
                "传动链存在方向冲突，相关齿轮已暂停（卡死）：" +
                    conflicts.joinToString { "(${it.x},${it.y},${it.z}) ${it.type.id}" } +
                    "；请拆掉环上任意一个齿轮"
            )
        }
        if (overloaded) {
            val stoppedNets = solved.overloadedNodes.mapNotNull { solved.networkStress[it] }.distinct()
            logger.warning(
                "有 ${stoppedNets.size} 条传动网过载，已停转（其余网络照常）：" +
                    stoppedNets.joinToString { n ->
                        String.format(java.util.Locale.ROOT, "需求 %.1f > 容量 %.1f SU", n.demandSU, n.capacitySU)
                    } + "；请增加动力源或拆掉部分负载"
            )
        }
        logger.fine(
            "重算传动网（$world）：节点=${nodes.size}，冲突=$conflictCount，" +
                "过载=$overloaded（需求 $demandText / 容量 $capacityText SU），超速待拆=$overSpeed"
        )
        return nodes.size
    }

    /**
     * 按**当前** config.yml 重新应用转动参数（`/mucreate config reload` 的重应用入口）。
     *
     * @return 已排队的重算数（= 有锚点的世界数）
     */
    fun reapplyRotationSettings(): Int {
        val representative = LinkedHashMap<String, AnimationAnchor>()
        for (anchor in anchors) representative.getOrPut(anchor.world) { anchor }
        var queued = 0
        for ((world, anchor) in representative) {
            val loc = locationOf(anchor) ?: continue
            RegionDispatcher.runAtSmart(plugin, loc) { recomputeGearNetwork(world) }
            queued++
        }
        if (queued > 0) {
            logger.info("[config] 已排队重算 $queued 个世界的传动网（按新的转动参数，角度接着走）")
        }
        return queued
    }

    /**
     * 把转速与方向折算成**带符号的世界倍率**，是"这一格现在实际怎么转"的唯一权威值。
     */
    private fun multiplierOf(anchor: AnimationAnchor, rpm: Double, reversed: Boolean): Float =
        if (rpm <= 0.0) {
            0.0f
        } else {
            GearKinematics.rpmToSignedMultiplier(rpm, reversed) *
                GearKinematics.clipDirectionSign(anchor.clip, GearType.byModelId(anchor.modelId))
        }

    // ---------------------------------------------------------------- 驱动模式内部

    /**
     * 求某一个连通网内每个锚点的 drive 方案（尚未写回 [applied]）。
     *
     * @property m 该锚点本次求解出的带符号世界倍率
     * @property ratio 相对本网参考时钟的倍率（`m / maxAbs`；maxAbs 为 0 时沿用上一次）
     * @property phase 啮合半齿相位
     * @property previousDrive 重算前该锚点已有的 Drive；null 表示这是**新件**
     */
    private class MemberPlan(
        val anchor: AnimationAnchor,
        val m: Double,
        val ratio: Double,
        val phase: Double,
        val previousDrive: RotationDrive.Drive?,
    )

    /**
     * 解出一条连通网里每个锚点的**角度补偿 offset**，使重算不改变已有件的视觉角度。
     * （新件沿啮合边从已定相邻居传播补偿；详见历史实现说明。）
     */
    private fun resolveComponentOffsets(
        plans: List<MemberPlan>,
        clock: RotationDrive.Clock,
        now: Double,
    ): Map<AnimationAnchor, Double> {
        val offsets = HashMap<AnimationAnchor, Double>(plans.size)
        for (plan in plans) {
            val old = plan.previousDrive ?: continue
            val base = plan.ratio * clock.angleAt(now) + plan.phase
            offsets[plan.anchor] = old.rawAngleAt(now) - base
        }
        val pending = plans.filter { it.previousDrive == null }.toMutableList()
        if (pending.isEmpty()) return offsets
        if (offsets.isEmpty()) {
            pending.forEach { offsets[it.anchor] = 0.0 }
            return offsets
        }
        while (pending.isNotEmpty()) {
            var progressed = false
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val plan = iterator.next()
                val neighbor = plans.firstOrNull { it.anchor in offsets && meshesWith(plan.anchor, it.anchor) }
                if (neighbor != null) {
                    offsets[plan.anchor] = if (abs(neighbor.m) > 1.0e-9) {
                        (plan.m / neighbor.m) * offsets.getValue(neighbor.anchor)
                    } else {
                        0.0
                    }
                    iterator.remove()
                    progressed = true
                }
            }
            if (!progressed) {
                pending.forEach { offsets[it.anchor] = 0.0 }
                break
            }
        }
        return offsets
    }

    /**
     * 高速档的 offset：不做全网啮合传播，只保证不跳角 + 正交相邻件对齐。
     */
    private fun resolveHighSpeedOffsets(
        plans: List<MemberPlan>,
        clock: RotationDrive.Clock,
        now: Double,
    ): Map<AnimationAnchor, Double> {
        val offsets = HashMap<AnimationAnchor, Double>(plans.size)
        val pending = ArrayList<MemberPlan>()
        for (plan in plans) {
            val old = plan.previousDrive
            if (old == null) {
                pending += plan
            } else {
                offsets[plan.anchor] = old.rawAngleAt(now) - (plan.ratio * clock.angleAt(now) + plan.phase)
            }
        }
        if (pending.isEmpty()) return offsets
        if (offsets.isEmpty()) {
            pending.forEach { offsets[it.anchor] = 0.0 }
            return offsets
        }
        val byPos = HashMap<Triple<Int, Int, Int>, MutableList<MemberPlan>>(plans.size)
        for (plan in plans) byPos.getOrPut(Triple(plan.anchor.x, plan.anchor.y, plan.anchor.z)) { ArrayList(1) } += plan
        while (pending.isNotEmpty()) {
            var progressed = false
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val plan = iterator.next()
                val a = plan.anchor
                var neighbor: MemberPlan? = null
                for ((dx, dy, dz) in UNIT_STEPS) {
                    val candidates = byPos[Triple(a.x + dx, a.y + dy, a.z + dz)] ?: continue
                    neighbor = candidates.firstOrNull { it.anchor in offsets && meshesWith(a, it.anchor) }
                    if (neighbor != null) break
                }
                if (neighbor != null) {
                    offsets[a] = if (abs(neighbor.m) > 1.0e-9) (plan.m / neighbor.m) * offsets.getValue(neighbor.anchor) else 0.0
                    iterator.remove()
                    progressed = true
                }
            }
            if (!progressed) {
                pending.forEach { offsets[it.anchor] = 0.0 }
                break
            }
        }
        return offsets
    }

    /** 把锚点还原成求解器用的部件描述（与 [GearNetwork.Node.part] 同口径）。 */
    private fun partOfAnchor(anchor: AnimationAnchor): GearKinematics.Part {
        val type = GearType.byModelId(anchor.modelId) ?: GearType.SHAFT
        val shaftDir = if (type.shaftEnds == GearType.ShaftEnds.BACK) GearType.shaftDirOf(type, anchor.clip) else null
        val powered = type.isRedstoneControlled && poweredState[crankKey(anchor.world, anchor.x, anchor.y, anchor.z)] == true
        return GearKinematics.Part(type, anchor.axis, shaftDir, powered)
    }

    /** 两个锚点之间是否存在传动边（与求解器建边同一权威：[GearKinematics.ratio]）。 */
    private fun meshesWith(a: AnimationAnchor, b: AnimationAnchor): Boolean {
        if (a.world != b.world) return false
        val offset = Triple(b.x - a.x, b.y - a.y, b.z - a.z)
        return GearKinematics.ratio(partOfAnchor(a), partOfAnchor(b), offset) != 0.0
    }

    /**
     * 给一条网络挑参考时钟：优先沿用成员锚点上一次用的那个（角度连续），
     * 已被别的网络占用（网络拆开了）就新建一个，并从旧角度接着走，避免跳 0°。
     */
    private fun claimClock(
        members: List<AnimationAnchor>,
        claimed: Set<RotationDrive.Clock>,
        now: Double,
    ): RotationDrive.Clock {
        val key = members.first().label
        val remembered = clocks[key]
        val previous = if (remembered != null && remembered !in claimed) {
            remembered
        } else {
            members.firstNotNullOfOrNull { applied[it]?.drive?.clock }
        }
        if (previous != null && previous !in claimed) {
            clocks[key] = previous
            return previous
        }
        val start = previous?.angleAt(now)
            ?: members.firstNotNullOfOrNull { applied[it]?.drive?.clock?.angleAt(now) }
            ?: 0.0
        return RotationDrive.Clock(start % RotationDrive.Clock.WRAP, now).also { clocks[key] = it }
    }

    /**
     * 为冲突卡死的锚点写一个**角度冻结**的 Drive（rate=0），否则展示层会继续按旧驱动转。
     *
     * 冻结同样走**原子发布**：驱动换成 rate=0，倍率保留上一轮的值（方向不变 → 展示层不会把
     * 冻结误判成"停转重置"），两者一起生效。
     */
    private fun freezeDriveForConflict(anchor: AnimationAnchor, now: Double) {
        val previous = applied[anchor]
        val previousDrive = previous?.drive
        if (previousDrive != null) {
            previousDrive.clock.retime(0.0, now + SpinLayerDisplay.INTERPOLATION_DURATION_TICKS)
            applied[anchor] = RotationDrive.Applied(
                RotationDrive.Drive(previousDrive.clock, previousDrive.ratio, previousDrive.phase, previousDrive.offset),
                previous.multiplier,
                previous.highSpeed,
            )
            return
        }
        // 从未求解过的件没有真实转速：按 0 冻结在啮合相位上，绝不按 anchor.rate（初值 1.0 = 30 RPM）外推。
        val multiplier = previous?.multiplier ?: 0f
        val phase = RotationDrive.meshPhase(
            GearType.byModelId(anchor.modelId), anchor.axis, anchor.x, anchor.y, anchor.z,
        )
        val holdAngle = now * multiplier.toDouble() * RotationDrive.DEGREES_PER_TICK_AT_1X + phase
        val clock = RotationDrive.Clock(holdAngle, now)
        applied[anchor] = RotationDrive.Applied(
            RotationDrive.Drive(clock, ratio = 1.0, phase = 0.0),
            multiplier,
            false,
        )
    }

    /** 只读 getter：某锚点当前 Drive 在 [tick] 时刻的本地角度（度，已取模）。 */
    fun driveAngleOf(anchor: AnimationAnchor, tick: Double = RotationDrive.nowTicks()): Double? =
        applied[anchor]?.drive?.angleAt(tick)

    /** 只读 getter：某锚点当前的 Drive 快照；尚未求解时返回 null。 */
    fun driveOf(anchor: AnimationAnchor): RotationDrive.Drive? = applied[anchor]?.drive

    /** 只读 getter：某锚点当前 Drive 在 [tick] 时刻的**连续角**（度，不取模）。 */
    fun driveRawAngleOf(anchor: AnimationAnchor, tick: Double = RotationDrive.nowTicks()): Double? =
        applied[anchor]?.drive?.rawAngleAt(tick)

    /**
     * 只读 getter：某锚点**整份已发布状态**（驱动 + 倍率 + 高速档）。
     *
     * 展示层必须用这一个 getter 取全部三项：分别调 [driveOf] / [appliedMultiplierOf] /
     * [isHighSpeedAnchor] 是三次独立查找，重算在两次查找之间发布时就会读到不同轮次的组合。
     */
    fun appliedOf(anchor: AnimationAnchor): RotationDrive.Applied? = applied[anchor]

    /** 探针用：把某个锚点**钉死**在固定转速，绕过传动网求解。 */
    fun forceRotation(anchor: AnimationAnchor, rpm: Double) {
        forcedRpm[anchor] = rpm
        val now = RotationDrive.nowTicks()
        val clock = RotationDrive.Clock(0.0, now)
        clock.retime(RotationDrive.rateOf(rpm / GearKinematics.SPIN_CLIP_RPM), now)
        val magnitude = GearKinematics.rpmToSpeedMultiplier(abs(rpm))
        applied[anchor] = RotationDrive.Applied(
            RotationDrive.Drive(clock, if (rpm < 0.0) -1.0 else 1.0, 0.0),
            if (rpm < 0.0) -magnitude else magnitude,
            applied[anchor]?.highSpeed ?: false,
        )
    }

    /**
     * 该锚点**最近一次下发**的播放倍率（含方向符号，`0` 表示已判定为停转）；从未求解过返回 null。
     */
    fun appliedMultiplierOf(anchor: AnimationAnchor): Float? = applied[anchor]?.multiplier

    /** 该锚点所在网络上次重算是否处于高速档（纯自转、不做啮合传播）。 */
    fun isHighSpeedAnchor(anchor: AnimationAnchor): Boolean =
        applied[anchor]?.highSpeed ?: (anchor in highSpeedAnchors)

    // ---------------------------------------------------------------- 生成 / 移除 / 生命周期

    /**
     * 受理一个锚点：渲染完全交给展示实体层，这里只需排一次整网重算让它拿到 Drive。
     * @return 是否已受理（世界可用）
     */
    fun spawn(anchor: AnimationAnchor): Boolean {
        val world = Bukkit.getWorld(anchor.world)
        if (world == null) {
            logger.warning("世界不存在，跳过锚点 ${anchor.label}")
            return false
        }
        scheduleResolve(anchor)
        return true
    }

    /**
     * 排一次整网重算（同世界去抖）：启动 / 区块重建后的第一轮求解必须发生，
     * 否则 [applied] 为空、展示层只能退回纯倍率近似。
     */
    private fun scheduleResolve(anchor: AnimationAnchor) {
        if (!resolveQueued.add(anchor.world)) return
        val loc = locationOf(anchor) ?: run { resolveQueued.remove(anchor.world); return }
        RegionDispatcher.runLaterAt(plugin, loc, RESYNC_DELAY_TICKS) {
            resolveQueued.remove(anchor.world)
            recomputeGearNetwork(anchor.world)
        }
    }

    /**
     * 锚点的实际渲染位置（XZ 方块中心；Y 方块中心 + yOffset）。
     * 仍被 [sampleEnvironment] / [scheduleResolve] / 指令用于定位所属区域。
     */
    private fun locationOf(anchor: AnimationAnchor): Location? {
        val world = Bukkit.getWorld(anchor.world) ?: return null
        return Location(world, anchor.x + 0.5, anchor.y + 0.5 + anchor.yOffset, anchor.z + 0.5)
    }

    /** 移除单个锚点（同时回收其展示层实体）。 */
    fun remove(anchor: AnimationAnchor): Boolean {
        val existed = anchors.remove(anchor)
        if (existed) {
            dirty.set(true)
            rebuildWatchIndex()
            applied.remove(anchor)
            forcedRpm.remove(anchor)
            highSpeedAnchors.remove(anchor)
            if (!anchor.mounted) {
                val key = crankKey(anchor.world, anchor.x, anchor.y, anchor.z)
                poweredState.remove(key)
                wateredState.remove(key)
                waterFlowSignState.remove(key)
                crankWindow.forget(key)
            }
        }
        return existed
    }

    /** 区块卸载时回收该区块内的展示层实体（**绝不动 [anchors]**）。 */
    fun removeChunk(world: String, chunkX: Int, chunkZ: Int) {
        SpinLayerTicker.removeChunk(world, chunkX, chunkZ)
        MotionLayerTicker.removeChunk(world, chunkX, chunkZ)
    }

    /** 区块加载后重建该区块内的展示层（锚点表在区块卸载时不被裁剪，所以能稳定找回目标）。 */
    fun respawnChunk(world: String, chunkX: Int, chunkZ: Int): Int {
        val targets = anchors.filter { it.world == world && it.chunkKey == (chunkX to chunkZ) }
        resampleSensitive(targets)
        // 本区块有从未求解过的锚点（启动时世界未就绪、重算被跳过等）：补排一次整网重算，
        // 让它拿到真实倍率与 Drive；在此之前展示层按 0（停转）显示，不会自转。
        targets.firstOrNull { needsResolve(it) }?.let { scheduleResolve(it) }
        SpinLayerTicker.respawnChunk(world, chunkX, chunkZ)
        MotionLayerTicker.respawnChunk(world, chunkX, chunkZ)
        return targets.size
    }

    /** 该锚点是否从未被传动网求解过（没有倍率也没有 Drive）。探针钉死的件不算。 */
    internal fun needsResolve(anchor: AnimationAnchor): Boolean =
        !forcedRpm.containsKey(anchor) && applied[anchor]?.drive == null

    /** 对其中的红石件 / 水车排队重采样（区块重载、启动重建时环境可能已变）。 */
    private fun resampleSensitive(targets: Collection<AnimationAnchor>) {
        targets.forEach { a ->
            if (!a.mounted && GearType.byModelId(a.modelId)?.let(KineticEnvironment::isEnvironmentSensitive) == true) {
                requestResample(a)
            }
        }
    }

    /**
     * 启动 / 模型重载 / 配置重应用后重建全部锚点的驱动。
     *
     * @return **实际处理**的锚点数：只有所在世界仍存在、能参与重算的锚点才算处理；
     *         世界已不存在的锚点无法重建，不计入（旧实现恒返回 `anchors.size`，导致上层
     *         `ok < total` 恒为假、成了死分支）。
     */
    fun respawnAll(): Int {
        // 悬停面板的「坐标 → CE id」登记表只在内存里：重启后为空，lookup 直接返回 null，
        // 面板整块不弹（"重启后应力看不到、重放才正常"）。锚点已持久化，按锚点回填。
        runCatching { com.linmumua.mucreate.MuCreatePlugin.loreProvider }.getOrNull()?.let { lore ->
            val n = backfillLoreIds(lore::idAt, lore::register)
            if (n > 0) logger.info("已按锚点回填 $n 条方块登记（悬停面板 / 放置校验）")
        }
        resampleSensitive(anchors)
        var processed = 0
        anchors.map { it.world }.distinct().forEach { world ->
            if (Bukkit.getWorld(world) == null) return@forEach
            recomputeGearNetwork(world)
            processed += anchors.count { it.world == world }
        }
        return processed
    }

    /**
     * 按锚点回填「坐标 → CE id」登记（只补缺，不覆盖已有记录）。
     *
     * 吸附曲柄（mounted）与宿主同格，回填它会把宿主的 id 顶成 hand_crank，所以跳过。
     * modelId 就是 `create_<ceId>`（encased 变体也是各自的 id），反推结果与放置时写入的一致。
     *
     * @return 新补上的条数
     */
    internal fun backfillLoreIds(
        idAt: (String, Int, Int, Int) -> String?,
        register: (String, Int, Int, Int, String) -> Unit,
    ): Int {
        var n = 0
        for (a in anchors) {
            if (a.mounted) continue
            if (idAt(a.world, a.x, a.y, a.z) != null) continue
            val ceId = com.linmumua.mucreate.placement.BlockPlacement.ceIdOf(a) ?: continue
            register(a.world, a.x, a.y, a.z, "create:$ceId")
            n++
        }
        return n
    }

    fun clear() {
        anchors.clear()
        poweredState.clear()
        wateredState.clear()
        waterFlowSignState.clear()
        pendingSample.clear()
        applied.clear()
        clocks.clear()
        highSpeedAnchors.clear()
        forcedRpm.clear()
        resolveQueued.clear()
        lastSpeedsByWorld.clear()
        lastStressByWorld.clear()
        lastGearboxSourceByWorld.clear()
        lastPausedByWorld.clear()
        lastOverloadedByWorld.clear()
        watchIndex = emptyMap()
        // 刻意**不**动 [anchorsFile]：clear() 只用于插件停用，此时调用方已先强制保存过一次。
    }

    // ---------------------------------------------------------------- 持久化

    /** 从 [anchorsFile] 载入锚点，启动时调用。任何异常都只打警告、返回 0，绝不向上抛。 */
    fun loadAnchors(): Int {
        val file = anchorsFile
        if (!file.isFile) {
            logger.info("没有 $FILE_NAME（首次启动或从未放置过传动件），跳过锚点加载")
            return 0
        }
        val root = runCatching {
            file.reader(Charsets.UTF_8).use { reader ->
                val loaded: Any? = Yaml().load(reader)
                loaded as? Map<*, *>
            }
        }.onFailure {
            logger.warning("读取 $FILE_NAME 失败，本次不加载任何锚点（文件保留原样）: ${it.message}")
        }.getOrNull() ?: return 0

        var loaded = 0
        var skipped = 0
        for (raw in (root["anchors"] as? List<*>) ?: emptyList<Any?>()) {
            val anchor = parseAnchor(raw)
            if (anchor == null) {
                skipped++
                continue
            }
            anchors.add(anchor)
            loaded++
        }
        dirty.set(false)
        rebuildWatchIndex()
        logger.info(
            "已从 $FILE_NAME 载入 $loaded 个锚点" +
                (if (skipped > 0) "（丢弃 $skipped 条无法解析的记录）" else "")
        )
        return loaded
    }

    private fun parseAnchor(raw: Any?): AnimationAnchor? {
        val map = raw as? Map<*, *> ?: return null
        val world = (map["world"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val x = intOf(map["x"]) ?: return null
        val y = intOf(map["y"]) ?: return null
        val z = intOf(map["z"]) ?: return null
        val modelId = (map["modelId"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val rawClip = (map["clip"] as? String)?.takeIf { it.isNotBlank() } ?: DEFAULT_CLIP
        val rate = doubleOf(map["rate"]) ?: 1.0
        val clip = if (rawClip in VALID_CLIPS) rawClip else DEFAULT_CLIP
        val axis = (map["axis"] as? String)?.let { name ->
            runCatching { GearAxis.valueOf(name.trim().uppercase()) }.getOrNull()
        } ?: axisOfClip(clip, modelId)
        val yOffset = (doubleOf(map["yOffset"]) ?: 0.0).takeIf { it.isFinite() } ?: 0.0
        val mounted = map["mounted"] as? Boolean ?: false
        val casingYaw = doubleOf(map["casingYaw"])?.takeIf { it.isFinite() }?.toFloat()
        return AnimationAnchor(world, x, y, z, modelId, clip, rate, axis, yOffset, mounted, casingYaw)
    }

    private fun intOf(value: Any?): Int? = (value as? Number)?.toInt()

    private fun doubleOf(value: Any?): Double? = (value as? Number)?.toDouble()

    /** 把 [anchors] 写盘（脏标记 + force 兜底）。 */
    fun saveAnchors(force: Boolean = false): Boolean {
        if (!force && !dirty.get()) return false
        dirty.set(false)

        val snapshot = anchors.toList()
        val data = linkedMapOf<String, Any>(
            "anchors" to snapshot.map { a ->
                linkedMapOf<String, Any>(
                    "world" to a.world,
                    "x" to a.x,
                    "y" to a.y,
                    "z" to a.z,
                    "modelId" to a.modelId,
                    "clip" to a.clip,
                    "rate" to a.rate,
                    "axis" to a.axis.name,
                    "yOffset" to a.yOffset,
                    "mounted" to a.mounted,
                ).also { m -> a.casingYaw?.let { m["casingYaw"] = it.toDouble() } }
            },
        )

        val file = anchorsFile
        val ok = synchronized(saveLock) {
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(HEADER + dumper.dump(data), Charsets.UTF_8)
            }.onFailure {
                logger.warning("保存 $FILE_NAME 失败（锚点仍在内存中，下次定时保存会重试）: ${it.message}")
            }.isSuccess
        }
        if (!ok) dirty.set(true)
        else logger.fine("已保存 ${snapshot.size} 个锚点到 $FILE_NAME")
        return ok
    }

    /** 启动定时保存（每 [SAVE_PERIOD_TICKS] tick 检查一次脏标记）；重复调用无副作用。 */
    fun startAutoSave() {
        if (saveTask != null) return
        saveTask = if (RegionDispatcher.isFolia) {
            Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                plugin,
                { _ -> saveAnchors() },
                SAVE_PERIOD_TICKS,
                SAVE_PERIOD_TICKS,
            )
        } else {
            Bukkit.getScheduler().runTaskTimer(
                plugin,
                Runnable { saveAnchors() },
                SAVE_PERIOD_TICKS,
                SAVE_PERIOD_TICKS,
            )
        }
        logger.info("锚点自动保存已启用（每 $SAVE_PERIOD_TICKS tick 检查脏标记，文件 $FILE_NAME）")
    }

    /** 停掉定时保存（关服清理时先停任务，再手动强制保存）。 */
    fun stopAutoSave() {
        runCatching {
            when (val t = saveTask) {
                is org.bukkit.scheduler.BukkitTask -> t.cancel()
                is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> t.cancel()
                else -> Unit
            }
        }
        saveTask = null
    }

    /** 写盘用序列化器：块状风格 + 缩进 2 + 列表项带缩进，产物与手写 YAML 一致。 */
    private val dumper: Yaml by lazy {
        val options = DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            indent = 2
            indicatorIndent = 2
            indentWithIndicator = true
        }
        Yaml(options)
    }

    // ---------------------------------------------------------------- 查询

    /** 当前锚点快照（写时复制列表本身已安全，这里仍返回不可变副本）。 */
    fun snapshot(): List<AnimationAnchor> = anchors.toList()

    /** 取某坐标**宿主槽位**的原始锚点（跳过吸附曲柄等挂载锚点）。 */
    fun hostAnchorAt(world: String, x: Int, y: Int, z: Int): AnimationAnchor? =
        anchors.firstOrNull {
            it.world == world && it.x == x && it.y == y && it.z == z && !it.mounted
        }

    /** 该坐标是否有任意锚点（宿主或吸附件）；占格自愈用，不复制锚点表。 */
    fun hasAnchorAt(world: String, x: Int, y: Int, z: Int): Boolean =
        anchors.any { it.world == world && it.x == x && it.y == y && it.z == z }

    /** 查询某坐标已放置的传动件（类型 + 轴向），只看宿主槽位。 */
    fun gearAt(world: String, x: Int, y: Int, z: Int): PlacementRules.Placed? =
        placedAt(world, x, y, z, mounted = false)

    /** 查询某坐标是否吸附了手摇曲柄。 */
    fun crankAt(world: String, x: Int, y: Int, z: Int): PlacementRules.Placed? =
        placedAt(world, x, y, z, mounted = true)?.takeIf { it.type == GearType.CRANK }

    private fun placedAt(
        world: String,
        x: Int,
        y: Int,
        z: Int,
        mounted: Boolean,
    ): PlacementRules.Placed? =
        anchors.firstOrNull {
            it.world == world && it.x == x && it.y == y && it.z == z && it.mounted == mounted
        }?.let { anchor ->
            GearType.byModelId(anchor.modelId)
                ?.let { type -> PlacementRules.Placed(type, axisOfClip(anchor.clip, anchor.modelId)) }
        }

    /** 某坐标**宿主锚点**的竖直修正量（没有锚点或没有修正时为 0.0）。 */
    fun hostYOffset(world: String, x: Int, y: Int, z: Int): Double =
        anchors.firstOrNull {
            it.world == world && it.x == x && it.y == y && it.z == z && !it.mounted
        }?.yOffset ?: 0.0

    /** 从 clip 名反推自转轴（手工旧锚点仍带 `_x`/`_z` 模型名时按后缀兜底）。 */
    private fun axisOfClip(clip: String, modelId: String): GearAxis = when {
        clip.endsWith("_x") -> GearAxis.X
        clip.endsWith("_z") -> GearAxis.Z
        modelId.endsWith("_x") -> GearAxis.X
        modelId.endsWith("_z") -> GearAxis.Z
        else -> GearAxis.Y
    }

    /** 按坐标移除锚点（方块被拆掉时调用），随后重算传动网。 */
    fun removeAt(world: String, x: Int, y: Int, z: Int): Int {
        SpinLayerTicker.remove(world, x, y, z)
        MotionLayerTicker.remove(world, x, y, z)
        val victims = anchors.filter {
            it.world == world && it.x == x && it.y == y && it.z == z
        }
        victims.forEach { remove(it) }
        if (victims.isNotEmpty()) {
            logger.info("移除锚点 ${world}($x,$y,$z) 共 ${victims.size} 条，随后重算传动网")
            recomputeGearNetwork(world)
        }
        return victims.size
    }

    fun diagnose(): List<String> = anchors.map { anchor ->
        val type = GearType.byModelId(anchor.modelId)
        val solved = lastSpeedsByWorld[anchor.world]?.get(Triple(anchor.x, anchor.y, anchor.z))
        val rpmText = if (solved != null) {
            val dir = if (solved.reversed) "反转" else "正转"
            "%.2f RPM %s".format(solved.rpm, dir)
        } else {
            "未求解（初值倍率 %.3f）".format(anchor.rate)
        }
        val paused = lastPausedByWorld[anchor.world]?.contains(anchor) == true
        val stopReason = when {
            paused -> "（已暂停：卡死）"
            lastOverloadedByWorld[anchor.world]?.contains(Triple(anchor.x, anchor.y, anchor.z)) == true -> "（已停转：过载）"
            else -> ""
        }
        "${anchor.label} -> 展示层驱动，类型=${type?.id ?: "?"}，$rpmText$stopReason"
    }

    /** 某坐标最近一次求解出的转速（RPM，绝对值）。 */
    fun currentRpm(world: String, x: Int, y: Int, z: Int): Double? =
        lastSpeedsByWorld[world]?.get(Triple(x, y, z))?.rpm

    /** 某坐标所在连通网络最近一次求解的应力汇总。 */
    fun networkStressAt(world: String, x: Int, y: Int, z: Int): GearNetwork.NetworkStress? =
        lastStressByWorld[world]?.get(Triple(x, y, z))

    /**
     * 某坐标作为**齿轮箱**时的上游来源面（动力从哪一面进来）；不是齿轮箱或尚未求解返回 null。
     *
     * 供 [com.linmumua.mucreate.rotation.display.MotionLayerTicker.gearboxSourceFaceProvider] 使用。
     * 返回的向量在求解器里已是「单位向量」，这里再经 [com.linmumua.mucreate.gear.GearDirection.faceOf]
     * 转成 [org.bukkit.block.BlockFace]；非法向量（非单位 / 全零）由 faceOf 返回 null，
     * 于是渲染层退回固定基准面，而不是拿一个错的面去取反半轴。
     */
    fun gearboxSourceFaceAt(world: String, x: Int, y: Int, z: Int): org.bukkit.block.BlockFace? {
        val vec = lastGearboxSourceByWorld[world]?.get(Triple(x, y, z)) ?: return null
        return com.linmumua.mucreate.gear.GearDirection.faceOf(vec)
    }

    /**
     * 手摇一次曲柄：把该坐标的源转速提升到基准值的 [crankBoostFactor] 倍，
     * 并维持 [crankBoostMillis] 毫秒，随后自动回落。
     */
    fun crank(world: String, x: Int, y: Int, z: Int): Boolean {
        val mounted = crankAt(world, x, y, z) != null
        val placed = gearAt(world, x, y, z) ?: return false
        if (!mounted && placed.type != GearType.CRANK) return false
        val key = crankKey(world, x, y, z)
        val restarting = !crankWindow.isActive(key)
        crankWindow.crank(key)
        requestCrankRecompute(world, x, y, z, restarting)
        Bukkit.getWorld(world)?.let { w ->
            RegionDispatcher.runLaterAt(
                plugin, Location(w, x + 0.5, y.toDouble(), z + 0.5),
                crankBoostMillis / 50 + CRANK_EXPIRY_GRACE_TICKS,
            ) { requestCrankRecompute(world, x, y, z, false) }
        }
        return true
    }

    /**
     * 摇动触发的整网重算：合并同一 tick 内的多次右键，并限制最短间隔 [CRANK_RECOMPUTE_MIN_NANOS]。
     */
    private fun requestCrankRecompute(world: String, x: Int, y: Int, z: Int, immediate: Boolean) {
        val now = System.nanoTime()
        val sinceLast = now - lastCrankRecomputeNanos
        if (immediate || sinceLast >= CRANK_RECOMPUTE_MIN_NANOS) {
            lastCrankRecomputeNanos = now
            recomputeGearNetwork(world)
            return
        }
        if (!crankRecomputeQueued.add(world)) return
        val delayTicks = (CRANK_RECOMPUTE_MIN_NANOS - sinceLast + NANOS_PER_TICK - 1) / NANOS_PER_TICK
        val loc = Bukkit.getWorld(world)?.let { Location(it, x + 0.5, y.toDouble(), z + 0.5) }
        if (loc == null) {
            crankRecomputeQueued.remove(world)
            return
        }
        RegionDispatcher.runLaterAt(plugin, loc, delayTicks) {
            crankRecomputeQueued.remove(world)
            lastCrankRecomputeNanos = System.nanoTime()
            recomputeGearNetwork(world)
        }
    }

    /** 该坐标的曲柄当前是否处于供能窗口内。 */
    fun isCranking(world: String, x: Int, y: Int, z: Int): Boolean =
        crankWindow.isActive(crankKey(world, x, y, z))

    /** 曲柄状态表的键：世界名 + 坐标。 */
    private fun crankKey(world: String, x: Int, y: Int, z: Int): String = "$world|$x|$y|$z"

    /** 直接测试某个坐标的齿轮：按指定倍率驱动，绕过传动网。 */
    fun spinAt(world: String, x: Int, y: Int, z: Int, rpm: Double): Boolean {
        val anchor = anchors.firstOrNull {
            it.world == world && it.x == x && it.y == y && it.z == z
        } ?: return false
        val now = RotationDrive.nowTicks()
        val clock = RotationDrive.Clock(0.0, now)
        clock.retime(RotationDrive.rateOf(abs(rpm) / GearKinematics.SPIN_CLIP_RPM), now)
        applied[anchor] = RotationDrive.Applied(
            RotationDrive.Drive(clock, if (rpm < 0.0) -1.0 else 1.0, 0.0),
            (if (rpm < 0.0) -1.0 else 1.0).toFloat() * GearKinematics.rpmToSpeedMultiplier(abs(rpm)),
            applied[anchor]?.highSpeed ?: false,
        )
        logger.info("直接测试转动：${anchor.label} -> ${rpm} RPM")
        return true
    }

    /**
     * 活动 tracker 数：展示实体化后不再有模型 tracker，恒为 0。
     *
     * 仅保留供命令展示（`TestCommand` 仍读取），不要用于任何逻辑判断。
     * 真正的渲染实体数由 `SpinLayerTicker` / `MotionLayerTicker` 各自维护。
     */
    @Deprecated("展示实体化后没有模型 tracker，此值恒为 0；仅保留给命令展示，不要用于逻辑判断")
    fun size(): Int = 0

    companion object {
        /** 锚点文件名（位于 `plugins/MuCreate/` 下）。 */
        const val FILE_NAME = "anchors.yml"

        /**
         * 由**旋转层**全权接管、由 `SpinLayerTicker` 的 ItemDisplay 渲染的 CE id 集合（唯一事实来源）。
         *
         * 这个集合同时决定两件事：
         * 1. `SpinLayerTicker` 是否允许生成旋转层（rotation/display）；
         * 2. `BlockPlacement` 是否还生成静态外壳（placement）。
         *
         * `tools/extract_spin_model.py` 的 `DEFAULT_MODELS` 与本集合一一对应，
         * `SpinLayerTicker.SUPPORTED_CE_IDS` 必须与它完全一致。
         *
         * 多轴 / 平移 / 数值旋转件（gearbox / 活塞 / 滑轮 / 仪表）由 `MotionLayerTicker` 接管，见
         * [isMotionLayerTakeover]。
         */
        val TAKEOVER_CE_IDS: Set<String> = linkedSetOf(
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
            "mechanical_bearing", "clockwork_bearing", "windmill_bearing",
        )

        /** 该 CE id 是否由旋转层接管（大小写不敏感，CE id 不含命名空间）。 */
        internal fun isTakeoverCeId(ceId: String): Boolean = ceId.lowercase() in TAKEOVER_CE_IDS

        /**
         * 高速解耦阈值（网络最大倍率 `maxAbs`）：`128 / 30 ≈ 4.2667`，即 **128 RPM**。
         * 高于它时跳过啮合传播（齿形已不可辨），只做纯自转定相。
         */
        const val HIGH_SPEED_DECOUPLE_MULTIPLIER: Double = 128.0 / 30.0

        /** 倍率比较容差：仅吸收单精度存储/换算的浮点误差。 */
        private const val SPEED_EPSILON: Double = 1.0e-6

        /** 6 个正交单位步（[resolveHighSpeedOffsets] 只沿这些方向传播补偿）。 */
        private val UNIT_STEPS: List<Triple<Int, Int, Int>> = listOf(
            Triple(1, 0, 0), Triple(-1, 0, 0),
            Triple(0, 1, 0), Triple(0, -1, 0),
            Triple(0, 0, 1), Triple(0, 0, -1),
        )

        /** 纯函数：该网络最大倍率是否处于高速档（`>=` 128 RPM，含恰好 128 RPM）。 */
        internal fun isHighSpeedMultiplier(maxAbs: Double): Boolean =
            maxAbs >= HIGH_SPEED_DECOUPLE_MULTIPLIER - SPEED_EPSILON

        /** 旋转层开关的系统属性名，与 `SpinLayerTicker.PROPERTY` 保持同一份。 */
        private const val SPIN_LAYER_SWITCH_PROPERTY = "mucreate.spinlayer"

        /** 未设置系统属性时的默认值：开启（与 `SpinLayerTicker.DEFAULT_SWITCH` 同口径）。 */
        private const val SPIN_LAYER_DEFAULT_SWITCH = "all"

        /** 该锚点当前是否由旋转层接管（集合成员 + 运行开关同时成立）。 */
        internal fun isSpinLayerTakeover(anchor: AnimationAnchor): Boolean {
            val ceId = anchor.modelId.removeSuffix("_x").removeSuffix("_z").removePrefix("create_")
            if (!isTakeoverCeId(ceId)) return false
            val setting = System.getProperty(SPIN_LAYER_SWITCH_PROPERTY, SPIN_LAYER_DEFAULT_SWITCH)
                .trim()
                .lowercase()
            return when (setting) {
                "all" -> true
                "off", "" -> false
                else -> setting == ceId.lowercase()
            }
        }

        /** 该锚点是否由**运动层**（`MotionLayerTicker`）接管。 */
        internal fun isMotionLayerTakeover(anchor: AnimationAnchor): Boolean {
            val ceId = anchor.modelId.removeSuffix("_x").removeSuffix("_z").removePrefix("create_")
            return ceId in MotionLayerTicker.SUPPORTED_MOTION_CE_IDS
        }

        /** 文件头注释：明确「机器维护」的语义。 */
        private const val HEADER = "# 由 MuCreate 自动维护，勿手工编辑：锚点变更后每 5 秒随脏标记写盘，关服再强制保存一次\n"

        /** 记录的 clip 缺省值：齿轮统一用 `spin`。 */
        private const val DEFAULT_CLIP = "spin"

        /** 合法的 clip 名（三轴 spin + 单向件 6 方向）。 */
        private val VALID_CLIPS = setOf("spin", "spin_x", "spin_z", "spin_up", "spin_neg_x", "spin_neg_z")

        /** 判定"这条网是不是停着"的倍率阈值（只防浮点噪声）。 */
        private const val STOP_EPSILON = 1.0e-6f

        /** 新锚点排重算的去抖延迟（合并同一批区块加载）。 */
        private const val RESYNC_DELAY_TICKS = 2L

        /** 曲柄加速到期后多等几 tick 再重算，确保求解时已过期。 */
        private const val CRANK_EXPIRY_GRACE_TICKS = 2L

        /** 1 tick 的纳秒数（与 [RotationDrive] 同口径）。 */
        private const val NANOS_PER_TICK = 50_000_000L

        /** 摇动重算的最短间隔：2 tick = 100 ms。 */
        private const val CRANK_RECOMPUTE_MIN_TICKS = 2L

        /** [CRANK_RECOMPUTE_MIN_TICKS] 折算成纳秒。 */
        private const val CRANK_RECOMPUTE_MIN_NANOS = CRANK_RECOMPUTE_MIN_TICKS * NANOS_PER_TICK

        /** 定时保存间隔：100 tick = 5 秒。 */
        private const val SAVE_PERIOD_TICKS = 100L
    }
}
