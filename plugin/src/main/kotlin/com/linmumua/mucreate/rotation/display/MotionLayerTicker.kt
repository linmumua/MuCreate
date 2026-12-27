package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GaugeDial
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearDirection
import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.model.RotationDrive
import com.linmumua.mucreate.model.SpinBones
import com.linmumua.mucreate.model.TrackerRegistry
import com.linmumua.mucreate.state.ActuatorKind
import com.linmumua.mucreate.state.ActuatorState
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.plugin.Plugin
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * 运动层驱动器：与 [SpinLayerTicker] 平行的**第二个独立 ItemDisplay 驱动**，
 * 承载 8 个「非纯自转」传部件的运动部分（不创建任何 旧版模型 tracker）。
 *
 * | ceId | 运动 | 层类型 |
 * |---|---|---|
 * | gearbox | 4 根半轴各自绕自身长轴转 | [MotionKind.MULTI_AXIS]（4 个实体） |
 * | mechanical_piston / sticky_mechanical_piston | 活塞杆+头沿轴平移 | [MotionKind.TRANSLATION] |
 * | rope_pulley / hose_pulley / elevator_pulley | 绳/软管/带沿轴平移 | [MotionKind.TRANSLATION] |
 * | speedometer / stressometer | 指针绕面法线数值旋转 | [MotionKind.NUMERIC_ROTATION] |
 *
 * ## 为什么独立于 SpinLayerTicker
 * `SpinLayerTicker` 只处理"单根 `_spin`、纯自转"的件；这 8 件有多半轴 / 平移 / 数值旋转，
 * 塞进 spin 的 `SUPPORTED_CE_IDS` 会破坏它与 `extract_spin_model.py` 的严格对拍单测。
 * 所以这里用**独立集合** [SUPPORTED_MOTION_CE_IDS] 与**独立周期任务**，互不干扰。
 *
 * ## 发包策略
 * - 平移 / 数值旋转：只在档位**变化**时下发（长度/读数没变就不发包）；
 * - 多轴旋转：gearbox 半轴按采样策略的间隔提交（高速端仍是每 2 tick，慢速端退到每 4 tick），
 *   插值窗口恒为间隔的 2 倍且受 180° 角度闸门约束（见 [gearboxSampleIntervalTicksFor] 与
 *   [gearboxForesightTicks]）；转速 / 窗口变化时立刻补一帧收尾（停转最后一帧必交付）；
 * - **静止时零持续包**：真正"这一帧有没有变"由 [MotionDisplay.apply] 的姿态闸门判定，
 *   四根半轴姿态不变就一条 metadata 都不发 —— 而不是每 2 tick 重发同一个值；
 * - 无观众时不产生发包（[com.linmumua.mucreate.virtual.VirtualEntityHub] 会丢弃无观众的脏标记，
 *   这里不重复做一次可见性判断，避免 O(层数 × 玩家数) 的遍历）；
 * - 静态几何在生成时下发一次，之后不再发包。
 *
 * ## 线程
 * 周期任务跑在全局调度器（只读注册表快照 + 纯算术），真正写实体变换经 [RegionDispatcher.runAtSmart]
 * 派到该方块所属区域线程。
 *
 * @author linmumua
 */
object MotionLayerTicker {

    /** 由运动层接管的 8 个 CE id（独立集合，与 [TrackerRegistry.TAKEOVER_CE_IDS] 不重叠）。 */
    val SUPPORTED_MOTION_CE_IDS: Set<String> = linkedSetOf(
        "gearbox",
        "mechanical_piston",
        "sticky_mechanical_piston",
        "rope_pulley",
        "hose_pulley",
        "elevator_pulley",
        "speedometer",
        "stressometer",
    )

    /** 运动层类型。 */
    enum class MotionKind { MULTI_AXIS, TRANSLATION, NUMERIC_ROTATION }

    /** ceId → 运动类型；非运动件返回 null。 */
    fun kindOf(ceId: String): MotionKind? = when (ceId) {
        "gearbox" -> MotionKind.MULTI_AXIS
        "mechanical_piston", "sticky_mechanical_piston",
        "rope_pulley", "hose_pulley", "elevator_pulley" -> MotionKind.TRANSLATION
        "speedometer", "stressometer" -> MotionKind.NUMERIC_ROTATION
        else -> null
    }

    // ---------------------------------------------------------------- gearbox 四半轴

    /**
     * 齿轮箱 [rotationAxis] 形态下的 4 个半轴面。
     *
     * 半轴只出现在**垂直于自转轴**的四个面上（Create `GearboxBlock.hasShaftTowards =
     * face.getAxis() != AXIS`，已核字节码）：
     * AXIS = Y → E/W/S/N（普通齿轮箱）；AXIS = X → U/D/S/N；AXIS = Z → U/D/E/W（竖十字形态）。
     * 竖十字形态是**同一个方块**的 X/Z 轴摆放，不是另一种方块（见 `GearType.GEARBOX`）。
     */
    fun gearboxPortFaces(rotationAxis: GearAxis): List<BlockFace> = GearDirection.gearboxPorts(rotationAxis)

    /**
     * 该面的基座旋转：把沿 +Z 伸出的半轴模型摆到 [face] 的**朝外**方向。
     *
     * 半轴模型（`gearbox_motion_layer`，取自上游 `shaft_half`）沿 +Z 伸出：
     * SOUTH 0°、NORTH 180°、EAST 90°、WEST −90°（绕世界 Y）；
     * UP / DOWN 则绕世界 X 转 ∓90°（`R_x(θ)·(0,0,1) = (0, −sinθ, cosθ)`）。
     */
    fun gearboxBaseRotation(face: BlockFace): Quaternionf = when (face) {
        BlockFace.EAST -> Quaternionf().rotationY(Math.toRadians(90.0).toFloat())
        BlockFace.WEST -> Quaternionf().rotationY(Math.toRadians(-90.0).toFloat())
        BlockFace.NORTH -> Quaternionf().rotationY(Math.toRadians(180.0).toFloat())
        BlockFace.UP -> Quaternionf().rotationX(Math.toRadians(-90.0).toFloat())
        BlockFace.DOWN -> Quaternionf().rotationX(Math.toRadians(90.0).toFloat())
        else -> Quaternionf().rotationY(Math.toRadians(0.0).toFloat())
    }

    /**
     * 该面在给定机体角下的半轴自转角（度，含方向符号），**绕模型局部 +Z（= 朝外方向）**计。
     *
     * 符号来自 [GearDirection.gearboxPortRenderSign]：它是"端口朝向口径 × 该轴自转手性"，
     * 前者与网络端口符号同源（Create `RotationPropagator.getAxisModifier` 与
     * `GearboxVisual.getSpeed` 本就是同一条公式，已核字节码），后者是旋转层基座的固有偏差
     * （`baseRotationFor(X) = rotationZ(+90°)` 把局部 +Y 送到 −X）。
     *
     * 少了手性这一项时四根半轴的**相对**关系仍然对，但东/西两根半轴（自转轴 = X）
     * 会与同轴相邻贯通件转成相反方向 —— 接缝处一眼可见，见 `GearboxShaftSeamTest`。
     *
     * @param rawAngleDeg 机体自身的原始角度（`TrackerRegistry.driveRawAngleOf`）
     * @param rotationAxis 该齿轮箱的自转轴（方块 AXIS 属性）
     * @param sourceFace 上游来源面；`null` 时按 [GearDirection.baseSourceFace] 渲染
     */
    fun gearboxShaftAngle(
        face: BlockFace,
        rawAngleDeg: Double,
        rotationAxis: GearAxis,
        sourceFace: BlockFace?,
    ): Double {
        val effective = sourceFace ?: GearDirection.baseSourceFace(rotationAxis)
        val sign = GearDirection.gearboxPortRenderSign(rotationAxis, effective, face)
        return rawAngleDeg * sign
    }

    // ---------------------------------------------------------------- 平移层

    /** 平移件的竖直像素位移（模型像素，正=向上）：绳/软管/带向下（负），活塞向上（正）。 */
    fun translationLocalY(ceId: String, level: Int): Double = when (ceId) {
        // 绳：每档 1 px 下垂，0..14
        "rope_pulley", "hose_pulley", "elevator_pulley" -> -level.toDouble()
        // 活塞：每档 1.5 px 伸出，0..8
        "mechanical_piston", "sticky_mechanical_piston" -> level * 1.5
        else -> 0.0
    }

    /** 指针角度（度）：直接复用 [GaugeDial.angleOf]。 */
    fun needleAngleDeg(level: Int): Double = GaugeDial.angleOf(level)

    // ---------------------------------------------------------------- 运行期

    private const val PERIOD_TICKS = TickClock.MOTION_GLOBAL_PERIOD_TICKS
    private const val RESCAN_EVERY_RUNS = 5

    /**
     * 平移/指针这类**电平量**（离散档位）的插值时长。
     *
     * 它们不随时间连续旋转，不存在"单段角位移 ≥ 180° 被反向"的问题，因此固定用基准窗口，
     * 不需要像齿轮箱半轴那样按转速与采样间隔配对（见 [gearboxForesightTicks]）。
     */
    private const val MOTION_INTERPOLATION_TICKS = TickClock.MOTION_BASE_FORESIGHT_TICKS

    /** 仪表指针在模型内绕 pivot 旋转，pivot（bbmodel 坐标，块中心 0）来自 needle_pos 骨骼 origin。 */
    private val GAUGE_PIVOT = Vector3f(-2.25f, -2.25f, 8.0f)

    private var plugin: Plugin? = null
    private var registry: TrackerRegistry? = null
    private var task: Any? = null
    private var runs = 0

    /** 每个方块的运动层状态。key = `world|x|y|z`。 */
    private val blocks = ConcurrentHashMap<String, BlockState>()

    /** 运动锚点缓存（每 [RESCAN_EVERY_RUNS] 次 tick 重筛一次）。只在任务线程读写。 */
    private var motionAnchors: List<AnimationAnchor> = emptyList()

    val isRunning: Boolean get() = task != null
    val size: Int get() = blocks.size

    private class BlockState(val ceId: String) {
        @Volatile
        var anchor: AnimationAnchor? = null

        /** 该方块的运动部件（生成后固定）。只在任务线程读写。 */
        val parts = ArrayList<Part>()

        @Volatile
        var spawnAttempted = false

        /** 平移 / 数值旋转最后下发的档位（-1 = 尚未下发）。只在任务线程读写。 */
        var lastLevel: Int = -1

        /**
         * 齿轮箱上次采样所在的时间桶（[AnimationSampleBudget.bucketOf] 的值）。
         *
         * 用**全局 tick 分桶**而不是自己的计数器：四根半轴共享一个桶，
         * 一个方块每桶只算一次角度、只写一帧，绝不每轴各自取模。
         */
        var gearboxBucket: Long = AnimationSampleBudget.NO_BUCKET

        /** 上次采样的视觉转速（RPM，已含降速系数）；`NaN` = 还没采过。 */
        var gearboxRpm: Double = Double.NaN

        /** 上次采样的间隔（tick，同时是插值窗口）。 */
        var gearboxInterval: Long = 0L

        var actuator: ActuatorState? = null
    }

    private class Part(
        val partKey: String,
        val display: MotionDisplay,
        val baseRotation: Quaternionf,
        val face: BlockFace?,
    )

    // ---------------------------------------------------------------- 生命周期

    fun start(plugin: Plugin, registry: TrackerRegistry) {
        if (task != null) return
        this.plugin = plugin
        this.registry = registry
        runs = 0
        val runnable = Runnable { tick() }
        task = if (RegionDispatcher.isFolia) {
            Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { _ -> runnable.run() }, 1L, PERIOD_TICKS)
        } else {
            Bukkit.getScheduler().runTaskTimer(plugin, runnable, 1L, PERIOD_TICKS)
        }
    }

    fun stop() {
        val handle = task
        task = null
        if (handle != null) {
            runCatching {
                when (handle) {
                    is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> handle.cancel()
                    is org.bukkit.scheduler.BukkitTask -> handle.cancel()
                }
            }
        }
        blocks.values.forEach { st -> st.parts.forEach { runCatching { it.display.remove() } } }
        blocks.clear()
        motionAnchors = emptyList()
        registry = null
        plugin = null
    }

    /** 立刻移除某坐标的运动层（方块破坏）。 */
    fun remove(world: String, x: Int, y: Int, z: Int) {
        blocks.remove(key(world, x, y, z))?.let { st -> st.parts.forEach { runCatching { it.display.remove() } } }
    }

    fun remove(anchor: AnimationAnchor) = remove(anchor.world, anchor.x, anchor.y, anchor.z)

    /** 移除某区块内的运动层（区块卸载；加载时由 [respawnChunk] 重建）。 */
    fun removeChunk(world: String, chunkX: Int, chunkZ: Int) {
        val victims = blocks.keys.filter {
            it.startsWith("$world|") && run {
                val p = it.split('|')
                val x = p[1].toIntOrNull() ?: return@run false
                val z = p[3].toIntOrNull() ?: return@run false
                (x shr 4) == chunkX && (z shr 4) == chunkZ
            }
        }
        victims.forEach { k ->
            blocks.remove(k)?.let { st -> st.parts.forEach { runCatching { it.display.remove() } } }
        }
    }

    /** 区块加载后重建（下一轮 tick 会自动补；这里只清掉死引用）。 */
    fun respawnChunk(world: String, chunkX: Int, chunkZ: Int) { /* 由 tick 的 ensure 自动重建 */ }

    /** 移除全部运动层（关服 / reload）。 */
    fun removeAll() {
        blocks.values.forEach { st -> st.parts.forEach { runCatching { it.display.remove() } } }
        blocks.clear()
    }

    // ---------------------------------------------------------------- 周期推进

    private fun tick() {
        val p = plugin ?: return
        val reg = registry ?: return
        if (runs % RESCAN_EVERY_RUNS == 0) {
            motionAnchors = reg.snapshot().filter { motionCeIdOf(it) != null }
        }
        runs++

        val alive = HashSet<String>()
        for (anchor in motionAnchors) {
            val ceId = motionCeIdOf(anchor) ?: continue
            val world = Bukkit.getWorld(anchor.world) ?: continue
            if (!world.isChunkLoaded(anchor.x shr 4, anchor.z shr 4)) continue
            val k = key(anchor.world, anchor.x, anchor.y, anchor.z)
            alive += k
            val st = blocks.computeIfAbsent(k) { BlockState(ceId) }
            st.anchor = anchor
            updateBlock(p, reg, world, st, anchor, ceId)
        }

        // 对账：清掉已消失的方块
        val dead = blocks.keys.filter { it !in alive }
        dead.forEach { k -> blocks.remove(k)?.let { st -> st.parts.forEach { runCatching { it.display.remove() } } } }
    }

    private fun updateBlock(p: Plugin, reg: TrackerRegistry, world: World, st: BlockState, anchor: AnimationAnchor, ceId: String) {
        ensureSpawned(world, st, anchor, ceId)
        if (st.parts.isEmpty()) return
        when (kindOf(ceId)) {
            MotionKind.MULTI_AXIS -> updateGearbox(p, world, reg, st, anchor)
            MotionKind.TRANSLATION -> updateTranslation(p, world, reg, st, anchor, ceId)
            MotionKind.NUMERIC_ROTATION -> updateGauge(p, world, reg, st, anchor, ceId)
            null -> {}
        }
    }

    private fun updateGearbox(p: Plugin, world: World, reg: TrackerRegistry, st: BlockState, anchor: AnimationAnchor) {
        // 一次取**整份已发布状态**（驱动 + 倍率 + 高速档），避免三次独立查找之间重算发布
        // 导致"新驱动配旧倍率"的混轮次读数（旋转层早就是这么做的，这里对齐）。
        val applied = reg.appliedOf(anchor)
        val rpm = kotlin.math.abs(applied?.multiplier ?: 0f) * 30.0
        // 视觉降速：默认上限（256 RPM）内恒为 1，即完全按真实转速；只有服主调高上限时才 < 1。
        val rateScale = TickClock.visualRateScale(rpm, applied?.highSpeed == true)
        val visualRpm = rpm * rateScale
        val now = RotationDrive.nowTicks()

        // 采样间隔来自共用的采样策略（[AnimationSampleBudget] → [TickClock]），**不另建时钟**。
        val interval = gearboxSampleIntervalTicksFor(visualRpm)
        // 插值窗口 = 2 × 间隔（留一倍余量吸收定时器抖动，与旋转层同一口径），
        // 但绝不超过策略给出的角度闸门：高速时策略只给 2 tick，此时窗口被压回 2，
        // 保证单段角位移仍在 180° 之内（否则四元数走最短弧会反向抽一下）。
        val foresight = gearboxForesightTicks(visualRpm, interval)
        // 转速变化 / 停止的那一帧必须立刻采（intervalChanged 为 true 时 dueNow 恒真）：
        // 这是"停转最后一帧必须交付"，否则画面会停在上一帧按旧转速外推出去的角度上。
        val cadenceChanged = visualRpm != st.gearboxRpm || interval != st.gearboxInterval
        if (!AnimationSampleBudget.dueNow(now, interval, st.gearboxBucket, cadenceChanged)) return
        st.gearboxBucket = AnimationSampleBudget.bucketOf(now, interval)
        st.gearboxInterval = interval
        st.gearboxRpm = visualRpm

        val target = TickClock.targetTick(now, foresight)
        val raw = applied?.drive?.scaledRawAngleAt(target, rateScale)
            ?: reg.driveRawAngleOf(anchor)
            ?: 0.0
        // 上游来源面决定四根半轴各自的符号（Create `GearboxVisual.getSpeed` 口径）。
        // 取不到时 gearboxShaftAngle 会退回基准面，不会把四根画成同一方向。
        val sourceFace = sourceFaceOf(anchor)
        val loc = Location(world, anchor.x + 0.5, anchor.y + 0.5, anchor.z + 0.5)
        RegionDispatcher.runAtSmart(p, loc) {
            for (part in st.parts) {
                val face = part.face ?: continue
                val angle = Math.toRadians(gearboxShaftAngle(face, raw, anchor.axis, sourceFace)).toFloat()
                val left = Quaternionf(part.baseRotation).mul(Quaternionf().rotationZ(angle))
                // 返回值这里不用：真正"有没有发出去"由 MotionDisplay 的姿态闸门决定，
                // 静止时四根半轴全部返回 false（0 条 metadata），无需再在外面记状态。
                part.display.apply(left, Vector3f(), foresight)
            }
        }
    }

    /**
     * 齿轮箱采样间隔的上限（tick）：运动层**显式**的"降频换发包"取舍点。
     *
     * 为什么封顶 4（= 插值窗口 8 tick = 0.4 秒）：采样间隔翻倍就把窗口翻倍，窗口多长，
     * 变速后画面就滞后多久。0.4 秒是"还看得出跟手"的量级；旋转层的 60 tick（3 秒）窗口
     * 对半轴明显太久。上限只作用在**慢速**端（策略本会给更大的间隔，例如 4 RPM 给 30 tick）。
     *
     * 各档实际取值（窗口由 [gearboxForesightTicks] 再乘 2 后受角度闸门约束）：
     * | 视觉 RPM | 间隔 | 窗口 | 每轴每观众包/秒 |
     * |---|---|---|---|
     * | 256 | 2 | 2 | 10（与降频前完全一致） |
     * | 128 | 2 | 3 | 10（与降频前完全一致） |
     * | 64 | 2 | 4 | 10（窗口 +1） |
     * | 32 | 4 | 8 | 5（降频前 10） |
     * | 4 | 4 | 8 | 5（降频前 10） |
     * | 0（静止） | — | — | **0**（姿态闸门直接不发） |
     */
    private const val MOTION_MAX_INTERVAL_TICKS: Long = 4L

    /**
     * 齿轮箱半轴的采样间隔（tick）：把采样策略给出的间隔**对齐到全局扫描周期**并封顶。
     *
     * 两条量化规则：
     * 1. 不短于 [PERIOD_TICKS]：tick 任务本身每 [PERIOD_TICKS] 跑一次，间隔再小也提不高采样率；
     * 2. 向下取整到 [PERIOD_TICKS] 的整数倍：宁可多采一帧，也**不**让间隔超过策略给出的值
     *    （超过就意味着单段角位移变大、更逼近四元数最短弧的 180° 硬边界）。
     *
     * 当前一个桶内的四根半轴共用同一次角度计算与同一次写入，所以"对齐"不会造成轴间错相。
     */
    fun gearboxSampleIntervalTicks(budgetIntervalTicks: Long): Long {
        val clamped = budgetIntervalTicks.coerceIn(PERIOD_TICKS, MOTION_MAX_INTERVAL_TICKS)
        return (clamped / PERIOD_TICKS).coerceAtLeast(1L) * PERIOD_TICKS
    }

    /**
     * 齿轮箱半轴的采样间隔（tick）—— 生产入口，测试也走它，避免复制一遍常量。
     *
     * 取值链：视觉 RPM → [AnimationSampleBudget.intervalTicks]（内部是 [TickClock] 的窗口/间隔）
     * → 封顶 [MOTION_MAX_INTERVAL_TICKS] → 对齐到扫描周期。
     */
    fun gearboxSampleIntervalTicksFor(visualRpm: Double): Long = gearboxSampleIntervalTicks(
        AnimationSampleBudget.intervalTicks(visualRpm, lodFactor = 1, maxIntervalTicks = MOTION_MAX_INTERVAL_TICKS),
    )

    /**
     * 与 [interval] 配对的插值窗口（tick）：**2 × 间隔**，但不超过策略给的角度闸门。
     *
     * 两个约束同时成立才算配对正确：
     * 1. 窗口 ≥ 间隔（这里取 2 倍留余量）：否则客户端补间走完了下一包还没到，画面一顿一顿；
     * 2. 窗口 ≤ [TickClock.foresightTicksFor]：否则单段角位移可能 ≥ 180°，
     *    四元数最短弧会把这一帧画成反向。
     *
     * 高速端（≥ 128 RPM）策略只给 2~3 tick，于是窗口被压回与降频前相同的值 ——
     * 高转速的画面完全不变，降频只发生在慢速档（那里一个窗口转过的角度本来就很小）。
     */
    fun gearboxForesightTicks(visualRpm: Double, interval: Long): Int =
        minOf(interval.toInt() * 2, TickClock.foresightTicksFor(visualRpm, 1))

    /**
     * 齿轮箱上游来源面提供者。
     *
     * 接线契约（由 A12 在注册表里实现，本文件不自己猜上游）：
     * `TrackerRegistry` 在 `recomputeGearNetwork` 里已有 `solved.gearboxSourceFaces`
     * （`GearNetwork.SolveResult` 的字段，值为"从该齿轮箱指向上游邻居的单位向量"），
     * 按 `Triple(x,y,z)` 存进一张与 `lastStressByWorld` 同构的 per-world 表，
     * 再把这里设成 `{ anchor -> 那张表里该坐标的面 }`（用 [GearDirection.faceOf] 转换）。
     *
     * 未接线（`null`）时 [gearboxShaftAngle] 退回 [GearDirection.baseSourceFace]，
     * 四根半轴的**相对**关系仍然正确，只是"动力从 WEST / SOUTH 进入时整表应取反"
     * 这一半不会生效 —— 这正是本工作包要把来源面交给渲染层的原因。
     */
    var gearboxSourceFaceProvider: ((AnimationAnchor) -> BlockFace?)? = null

    /** 某锚点作为齿轮箱时的上游来源面；未接线或未求解时返回 null。 */
    fun sourceFaceOf(anchor: AnimationAnchor): BlockFace? =
        runCatching { gearboxSourceFaceProvider?.invoke(anchor) }.getOrNull()

    private fun updateTranslation(p: Plugin, world: World, reg: TrackerRegistry, st: BlockState, anchor: AnimationAnchor, ceId: String) {
        val rpm = (reg.appliedMultiplierOf(anchor) ?: 0f) * GearKinematics.SPIN_CLIP_RPM
        val kind = actuatorKindOf(ceId) ?: return
        val state = st.actuator ?: ActuatorState().also { st.actuator = it }
        val level = state.advance(kind, rpm.toDouble(), PERIOD_TICKS.toInt())
        if (level == st.lastLevel) return
        st.lastLevel = level
        val dyPx = translationLocalY(ceId, level)
        val loc = Location(world, anchor.x + 0.5, anchor.y + 0.5, anchor.z + 0.5)
        RegionDispatcher.runAtSmart(p, loc) {
            for (part in st.parts) {
                val local = Vector3f(0f, (dyPx / 16.0).toFloat(), 0f)
                val worldTranslation = Quaternionf(part.baseRotation).transform(local)
                part.display.apply(Quaternionf(part.baseRotation), worldTranslation, MOTION_INTERPOLATION_TICKS)
            }
        }
    }

    private fun updateGauge(p: Plugin, world: World, reg: TrackerRegistry, st: BlockState, anchor: AnimationAnchor, ceId: String) {
        val type = GearType.byId(ceId) ?: return
        val rpm = (reg.appliedMultiplierOf(anchor) ?: 0f) * GearKinematics.SPIN_CLIP_RPM
        val stress = runCatching { reg.networkStressAt(anchor.world, anchor.x, anchor.y, anchor.z) }.getOrNull()
        val demand = stress?.demandSU ?: 0.0
        val capacity = stress?.capacitySU ?: 0.0
        val overloaded = capacity > 0.0 && demand > capacity
        val reading = GaugeDial.read(type, rpm.toDouble(), demand, capacity, overloaded) ?: return
        val level = reading.level
        if (level == st.lastLevel) return
        st.lastLevel = level
        val loc = Location(world, anchor.x + 0.5, anchor.y + 0.5, anchor.z + 0.5)
        RegionDispatcher.runAtSmart(p, loc) {
            val angle = Math.toRadians(needleAngleDeg(level)).toFloat()
            for (part in st.parts) {
                val left = Quaternionf(part.baseRotation).mul(Quaternionf().rotationZ(angle))
                part.display.apply(left, Vector3f(), MOTION_INTERPOLATION_TICKS)
            }
        }
    }

    // ---------------------------------------------------------------- 生成

    private fun ensureSpawned(world: World, st: BlockState, anchor: AnimationAnchor, ceId: String) {
        if (st.spawnAttempted) return
        st.spawnAttempted = true
        val itemId = "${ceId}_motion_layer"
        val base = runCatching { CraftEngineItems.byId(Key.of("create", itemId))?.buildBukkitItem() }.getOrNull()
        if (base == null) {
            st.spawnAttempted = false // 物品还没加载好，下一轮重试
            return
        }
        val item = CasingDisplay.displayItem(base, itemId)
        val baseRotation = SpinLayerDisplay.baseRotationForClip(anchor.clip, anchor.axis.toSpinAxis())

        when (kindOf(ceId)) {
            MotionKind.MULTI_AXIS -> {
                // 半轴面由**该方块的自转轴**决定：竖十字形态（AXIS = X/Z）的两根半轴在 UP/DOWN，
                // 所以这里不能再写死四个水平面。
                for (face in gearboxPortFaces(anchor.axis)) {
                    val display = MotionDisplay.spawn(
                        world = world,
                        cx = anchor.x + 0.5, cy = anchor.y + 0.5 + anchor.yOffset, cz = anchor.z + 0.5,
                        item = item, key = "$ceId@${SpinBones.suffixOf(face)}:${anchor.x},${anchor.y},${anchor.z}",
                    ) ?: continue
                    st.parts.add(Part(SpinBones.suffixOf(face), display, gearboxBaseRotation(face), face))
                }
            }
            MotionKind.TRANSLATION -> {
                val display = MotionDisplay.spawn(
                    world = world,
                    cx = anchor.x + 0.5, cy = anchor.y + 0.5 + anchor.yOffset, cz = anchor.z + 0.5,
                    item = item, key = "$ceId@motion:${anchor.x},${anchor.y},${anchor.z}",
                    initialLeftRotation = Quaternionf(baseRotation),
                ) ?: return
                st.parts.add(Part("motion", display, baseRotation, null))
            }
            MotionKind.NUMERIC_ROTATION -> {
                val pivotWorld = Quaternionf(baseRotation).transform(Vector3f(GAUGE_PIVOT).mul(1f / 16f))
                val display = MotionDisplay.spawn(
                    world = world,
                    cx = anchor.x + 0.5 + pivotWorld.x,
                    cy = anchor.y + 0.5 + anchor.yOffset + pivotWorld.y,
                    cz = anchor.z + 0.5 + pivotWorld.z,
                    item = item, key = "$ceId@needle:${anchor.x},${anchor.y},${anchor.z}",
                    initialLeftRotation = Quaternionf(baseRotation),
                ) ?: return
                st.parts.add(Part("needle", display, baseRotation, null))
            }
            null -> {}
        }
    }

    // ---------------------------------------------------------------- 映射

    /** 锚点 → 运动件 ceId（仅 [SUPPORTED_MOTION_CE_IDS] 里的件）。 */
    private fun motionCeIdOf(anchor: AnimationAnchor): String? {
        val base = anchor.modelId.removeSuffix("_x").removeSuffix("_z")
        if (!base.startsWith("create_")) return null
        val ceId = base.removePrefix("create_")
        return ceId.takeIf { it in SUPPORTED_MOTION_CE_IDS }
    }

    private fun actuatorKindOf(ceId: String): ActuatorKind? = when (ceId) {
        "rope_pulley", "hose_pulley", "elevator_pulley" -> ActuatorKind.ROPE
        "mechanical_piston", "sticky_mechanical_piston" -> ActuatorKind.ROD
        else -> null
    }

    private fun key(world: String, x: Int, y: Int, z: Int): String = "$world|$x|$y|$z"
}
