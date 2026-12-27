package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.model.RotationDrive
import com.linmumua.mucreate.rotation.display.AnimationSampleBudget
import com.linmumua.mucreate.virtual.PacketFrameCommitter
import com.linmumua.mucreate.virtual.RotationVirtualSupport
import com.linmumua.mucreate.virtual.VirtualDisplay
import com.linmumua.mucreate.virtual.VirtualEntityHub
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.ItemDisplay
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.concurrent.ConcurrentHashMap

/**
 * 风车帆的**分片公转渲染**驱动层（纯包视觉）。
 *
 * 一片帆一个虚拟展示实体，共享同一个角度 θ(t)；每片帆的实体位置固定为 `C + Bᵢ`，
 * 由 [WindmillRenderPlan.poses] 算出共享的 `leftRotation = R(θ)` 与各自的
 * `translation = R(θ)Bᵢ − Bᵢ`，再与每片帆的**基姿态**复合
 * （六态载体见 [WindmillSailPose]，旧 CE 家具见 [WindmillRenderPlan.composeWithVariant]）。
 *
 * ## 本轮修掉的三处真实故障
 *
 * ### 1. 「先登记成功、再动手」是反的
 *
 * 旧实现先写 `bearing.renderedCells = cells`，再调 [track]。于是：
 * 发包后端不可用 / 一片物品都取不到 / 实体一个都没建出来时，
 * `renderedCells` 已经是"这套帆正在渲染"，下一轮 [WindmillAssembly.step] 判 IDLE ——
 * **永远不再重试**，玩家看到一台既不转也没有帆的空风车，日志里只有一行 FINE。
 *
 * 现在 [track] 返回 [TrackResult]：只有**真的建出至少一片实体、且第一帧整组提交成功**
 * 才算成功；调用方拿到 [TrackResult.Mounted] 之后才允许写 `renderedCells`。
 * 空 rig（一片都没建出来）明确失败，**不登记成功**，下一轮可以重试。
 *
 * ### 2. 逐片写变换会被 flush 截在半帧
 *
 * 旧实现逐片 `display.apply(...)`。每个 setter 只是"标脏"，hub 每 tick 合并一次；
 * 若 hub 在两次写之间 flush，客户端会看到"这一片转了、那一片还在上一格"。
 * 现在每 tick 用 [PacketFrameCommitter] 把**整组**当作一帧提交：守卫、序号、
 * 值写入、脏槽位标记都在 hub 的同一把锁内完成，全有或全无。
 *
 * ### 3. 装配被当成"一次性动作"，重建会丢相位
 *
 * [TrackResult.Mounted] 带上 `generation`；重建时 generation +1，旧代帧被提交层拒绝，
 * 所以重建后残留的旧 ticker 不会把新结构改回旧姿态。重建入口还接收
 * `startDegrees`：新一套从**旧相位**继续转，不回到 0°，否则玩家每加一片帆
 * 整圈帆都会瞬移回原点。
 *
 * ## 本轮（P4）修掉的四处：**部分**丢成员、跨区块回载、相位继承、稳定结构抖动
 *
 * ### 1. 只检测"全部丢"是不够的
 *
 * 帆的展示实体是 [RotationVirtualSupport.createChunkBoundItem] 建的，**随区块存在**：
 * 某片帆所在区块卸载 → Hub 回收那一个成员（`VirtualDisplay.isValid` 变假），
 * 而轴承在另一个区块、它的区块还加载着。旧实现只在**一个活成员都没有**时才判死，
 * 于是：
 *
 * - `commitFrame` 拿剩下的成员照常提交、`lastDegrees` 照常推进、失败计数照常清零，
 *   日志里一切正常，玩家看到的是一台**缺了几片还在转**的风车；
 * - 那片帆的区块回载后也没有任何东西把它补回来（轴承不在那个区块，区块加载事件
 *   匹配不到它），于是永久残缺。
 *
 * 现在每个 tick 都做**成员体检**（[WindmillMemberRecovery]），把成员分成三类：
 * 活着 / **挂起**（所在区块未加载，预期缺席）/ **真的丢了**（区块已加载但实体没了）。
 * 真的丢了才补，而且是**就地补**：只重建缺的那一个成员，其余成员与相位一概不动
 * （不做"整结构 destroy + 重建"，那才会闪）。
 *
 * ### 2. 补建由结构所属区域调度，且有节制
 *
 * 补建在**轴承所在区域线程**上执行（[RegionDispatcher.runAt]），不在 tick 线程上直接
 * spawn，也不从"刚加载的那个区块"的线程跨区去建别人的实体。失败按
 * [WindmillMemberRecovery.REPAIR_BACKOFF_TICKS] 退避，连续失败
 * [WindmillMemberRecovery.MAX_REPAIR_ATTEMPTS] 次才判死、交给装配层整体重建
 * （装配层有自己的预算，见 `WindmillFeature.MAX_REBUILD_ATTEMPTS`）。
 *
 * ### 3. 相位唯一来源是**实时**那套
 *
 * [preferredPhase]：重建时若世界上还有一套正在转的 rig，就用它的**当前角**，
 * 传进来的 `snapshot.phase` 只是兜底 —— 快照的相位是上次装配时写下的，运行期不刷新，
 * 拿它续相位会让转了很久的风车可见地跳回原处。
 *
 * ### 4. 稳定结构不重建、也不每 tick 发包（但**采样窗口受弦高约束**）
 *
 * - 成员全在 → 体检直接返回 [WindmillMemberRecovery.Action.NONE]，一次 map 写都不做；
 * - 提交节拍走 [AnimationSampleBudget]（与旋转层共用的全局分桶），但窗口**不是**只受
 *   "<180°"约束：客户端对 `translation` 与 `leftRotation` **各自线性插值**，而
 *   `translation = R(θ)B − B` 是非线性的，两段之间的真实偏差是**弦高**
 *   `r·(1 − cos(Δθ/2))`，与半径成正比。所以窗口由
 *   [AnimationSampleBudget.intervalTicksWithinChordError] 按**本结构外接球半径**再收一次：
 *   弦高超过 [AnimationSampleBudget.DEFAULT_CHORD_TOLERANCE_BLOCKS]（1 个模型像素）
 *   就缩短窗口，最短回退到每 tick（大风车 / 高速时宁可多发包，也不压视觉）；
 * - 间隔变化（起停 / 变速）当帧必发，否则最后一帧会丢、风车停在倒数第二个姿态上。
 *   客户端**插值时长恒等于采样间隔**（[interpolationFor]）：客户端 `Display` 是"从当前渲染值
 *   重新定目标"的模型，窗口一长于间隔，渲染点就变成多个圆周点的凸组合、向心塌陷远大于
 *   单段弦高（实测 3.9 px vs 0.45 px，见 [interpolationFor] 的表）。所以窗口**不留余量**，
 *   几何精度交给弦高闸门保证；
 *   低速小结构能真正降到 [MAX_SAIL_SAMPLE_INTERVAL_TICKS] tick 一帧，这才是"减半"的来源；
 *   它**不**以牺牲几何精度换取。
 *
 * ## 实体数
 *
 * 虚拟路径下 **N 片帆 = N 个虚拟实体，0 个真实实体**。
 * 后端不可用时**明确失败**，不回退真实 `ItemDisplay`（本插件的展示范围零真实 Display）。
 *
 * ## Folia
 *
 * - 生成：在轴承所在区域线程（调用方已派发好）；
 * - 写变换：虚拟实体无区域约束，直接在 tick 线程上组帧提交；
 * - 解析静态帆视觉实体 / hideEntity：各自派到所属区域线程。
 *
 * ## 明确不做的事
 *
 * **旋转的帆不提供运动碰撞**。展示实体没有碰撞箱，本层也不伪造；
 * 所以"能站人的旋转结构"不在本轮范围（见 [WindmillFeature] 的范围声明）。
 *
 * @author linmumua
 */
object WindmillSailRender {

    /** 每 tick 检查一次（采样节拍由 [AnimationSampleBudget] 决定，见 [sampleInterval]）。 */
    private const val PERIOD_TICKS = 1L

    /**
     * 帆结构的**采样间隔硬上限**（tick）：1 = 每 tick，4 = 5 帧/秒。
     *
     * 这是"跟手性"上限（起停、拆装要立刻看见），**不是**几何上限：
     * 几何上限由 [AnimationSampleBudget.intervalTicksWithinChordError] 按本结构半径的弦高
     * 再收一次。两者取小，所以大风车 / 高速时会自动回退到更频繁的提交。
     */
    internal const val MAX_SAIL_SAMPLE_INTERVAL_TICKS: Long = 4L

    /** 连续多少帧整组提交失败就认定这套渲染坏了，交给装配层拆除重试。 */
    private const val MAX_FRAME_FAILURES = 5

    /** 轴承键：世界 + 坐标。 */
    data class BKey(val world: String, val x: Int, val y: Int, val z: Int)

    /**
     * 一格帆的装配输入。
     *
     * @property identity 身份（颜色/模型、法线、来源）；同时决定"要不要藏静态实体"
     * @property pose 基姿态（六态载体 / 旧家具变体）；`null` = 退回格心 + 单位姿态
     * @property item 展示物品（必须非空；取不到则该格不参与）
     */
    data class CellPlan(
        val identity: WindmillSailIdentity,
        val pose: WindmillRenderPlan.VariantPose?,
        val item: ItemStack,
    ) {
        val cell: WindmillStructure.Pos get() = identity.pos
    }

    /** [track] 的结果。**只有 [Mounted] 代表真的在渲染。** */
    sealed interface TrackResult {

        /** 装配成功：至少一片实体存在，且第一帧整组提交落地。 */
        data class Mounted(val generation: Int, val displays: Int) : TrackResult

        /** 没有真正渲染起来。原因必须可读（会进日志，也会驱动重试）。 */
        data class Failed(val reason: String) : TrackResult
    }

    /**
     * 一台风车的渲染状态。
     *
     * @property center 轴心 `C`
     * @property axis 轴方向
     * @property placements 每片帆的固定摆位（**实体位置在此定死，之后不再改**）
     * @property variants 每片帆的基姿态（与 [placements] 同序；null = 该片用格心/单位姿态）
     * @property plans 每片帆的装配输入（与 [placements] 同序）：**补建失效成员时要靠它**
     * @property radius 结构外接球半径（格，含余量）：采样窗口的**弦高**约束按它算
     * @property viewRange 按结构外接球统一给的 viewRange
     * @property spin 这台风车的角度推进器（时钟 + 转速喂入，见 [WindmillRenderPlan.Spin]）
     * @property signature 重建签名（轴向 / 颜色模型 / 法线 / 代数）
     */
    private class Rig(
        val key: BKey,
        val world: World,
        val center: WindmillRigidBody.Vec3,
        val axis: GearAxis,
        val placements: List<WindmillRenderPlan.Placement>,
        val variants: List<WindmillRenderPlan.VariantPose?>,
        val plans: List<CellPlan>,
        val radius: Double,
        val viewRange: Float,
        val spin: WindmillRenderPlan.Spin,
        val signature: WindmillRenderSignature,
    ) {
        /** 每片帆的展示实体，下标与 [placements] 对齐。null = 这一片建不出来。 */
        val displays = MemberSlots<VirtualDisplay>(placements.size)

        /** 每片帆的静态 CE 家具视觉实体（隐藏用）。只对旧家具来源解析。 */
        val statics = MemberSlots<Entity>(placements.size)

        /**
         * 补建是否正在进行（单飞闸门）。
         *
         * 为什么必须有：补建跑在**轴承区域线程**，而体检跑在 **tick 线程**。
         * `lastRepairTick` 只能节流"多久试一次"，挡不住"两次派发同时在跑"，
         * 那样同一片帆会被 spawn 两次，后一个句柄覆盖前一个 → **前一个成为孤儿实体**
         * （虚拟实体不随对象回收消失，玩家会看到重叠的一片帆，而且没人能再摘掉它）。
         */
        val repairInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

        /** 上次写进去的角度（度）。用来跳过重复写入 —— 静止时零发包。 */
        @Volatile
        var lastDegrees: Double = Double.NaN

        /** 上次做隐藏复查的 tick。 */
        var lastSweep: Long = Long.MIN_VALUE

        /** 上次重新解析**旧家具视觉实体**的 tick（句柄失效后必须重解析，否则静态帆永久重现）。 */
        var lastStaticResolve: Double = Double.NEGATIVE_INFINITY

        /** 连续整组提交失败次数；到 [MAX_FRAME_FAILURES] 判这套渲染不可用。tick 与补建线程都会读写。 */
        @Volatile
        var frameFailures: Int = 0

        /** 上一个采样窗口的分桶（[AnimationSampleBudget.NO_BUCKET] = 还没提交过）。 */
        var lastSampleBucket: Long = AnimationSampleBudget.NO_BUCKET

        /**
         * 上一帧用的采样间隔（tick）。间隔一变（起停 / 变速）必须当帧提交收尾帧。
         *
         * **tick 线程写、补建线程读**（`repairNow` 补完帧要用同一间隔算插值时长），
         * 所以必须是 `@Volatile`：读到旧值只会让那一帧的插值时长差一个档，
         * 但读到"从未发布"的值不行（那是跨线程无 happens-before）。
         */
        @Volatile
        var sampleInterval: Long = PERIOD_TICKS

        /** 上次尝试就地补建缺失成员的 tick。 */
        @Volatile
        var lastRepairTick: Double = Double.NEGATIVE_INFINITY

        /** 连续补建失败次数；成功一次即清零，到上限判死交给装配层整体重建。 */
        @Volatile
        var repairFailures: Int = 0

        /** 已经判死（包提交连续失败 / 成员补不回来）：装配层下一轮会拆掉它并重试。 */
        @Volatile
        var broken: Boolean = false

        val structureId: String get() = "windmill@${key.world}:${key.x},${key.y},${key.z}"

        val generation: Int get() = signature.generation
    }

    private val rigs = ConcurrentHashMap<BKey, Rig>()

    @Volatile
    private var owner: Plugin? = null

    /** 每 tick 的推进任务，[shutdown] 取消它。 */
    private var task: Any? = null

    private fun bkey(world: World, x: Int, y: Int, z: Int): BKey = BKey(world.name, x, y, z)

    // ------------------------------------------------------------------ 装配

    /**
     * 装配一台风车的渲染。
     *
     * 幂等：同一代签名已在渲染、**且成员全在**时直接返回 [TrackResult.Mounted]；
     * 签名不同，或那套 rig 已经丢了成员（区块回载 / 实体被外部销毁）都是**重建**。
     *
     * @param signature 重建签名（轴向 / 颜色模型 / 法线 / 代数）
     * @param startDegrees 起始相位（度）。重建时传**当前角度**以保持相位连续；
     *        若此时世界上还有一套在转的 rig，以它的实时角为准（见 [preferredPhase]）
     * @param plans 每片帆的装配输入（已按格坐标排序）
     */
    fun track(
        plugin: Plugin,
        world: World,
        bearing: WindmillStructure.Pos,
        center: WindmillRigidBody.Vec3,
        axis: GearAxis,
        signature: WindmillRenderSignature,
        startDegrees: Double,
        plans: List<CellPlan>,
    ): TrackResult {
        owner = plugin
        if (plans.isEmpty()) return TrackResult.Failed("没有可摆位的帆格（空结构）")
        if (!VirtualEntityHub.isAvailable()) {
            return TrackResult.Failed("发包后端不可用：" + (VirtualEntityHub.unavailableReason ?: "未知"))
        }
        val key = bkey(world, bearing.x, bearing.y, bearing.z)
        var start = startDegrees
        rigs[key]?.let { existing ->
            // 相位只认**实时**那套：传进来的快照相位是上次装配时写的，运行期不刷新
            start = preferredPhase(startDegrees, existing.spin.currentDegrees())
            val sameSignature = existing.signature.fingerprint() == signature.fingerprint()
            val scan = scanMembers(existing)
            when (sameSignatureAction(sameSignature, scan)) {
                SameSignatureAction.KEEP ->
                    return TrackResult.Mounted(existing.generation, scan.alive)
                // **结构没变、只是成员丢了：绝不拆整台**。
                // 小风车的帆常常全在同一个区块里，区块回载后那一刻"全体失效"，
                // 按 alive==0 判死就会变成"整台 destroy + 重建"——那正是 P4 要消灭的闪烁。
                // 这里返回 Mounted（结构确实是这一套），并把补建提前到下一个 tick。
                SameSignatureAction.KEEP_AND_REPAIR -> {
                    existing.lastRepairTick = Double.NEGATIVE_INFINITY // 免退避，下一 tick 立即补
                    plugin.logger.info(
                        "[windmill] ${keyLabel(key)} 结构未变但缺 ${scan.missing} 片成员" +
                            "（挂起 ${scan.suspended}）：保留同一套渲染（gen=${existing.generation}，" +
                            "相位 ${"%.1f".format(start)}°），交由 tick 就地补建，不整台重建",
                    )
                    return TrackResult.Mounted(existing.generation, scan.alive)
                }
                // 只有签名真变了（换轴 / 换色 / 换法线 / 换代）才拆旧的，避免两套实体叠加
                SameSignatureAction.REBUILD -> untrack(world, bearing)
            }
        }

        val cells = plans.map { it.cell }
        val variants = plans.map { it.pose }
        // 摆位把基姿态的元素偏移算进 Eᵢ；θ=0 时旋转副本与静态那份逐像素重合
        val poseByCell = HashMap<WindmillStructure.Pos, WindmillRenderPlan.VariantPose?>(cells.size)
        for (i in cells.indices) poseByCell[cells[i]] = variants[i]
        val placements = WindmillRenderPlan.placements(center, cells) { poseByCell[it] }
        val radius = WindmillRenderPlan.boundingRadius(WindmillRenderPlan.basesOf(placements))
        val rig = Rig(
            key = key,
            world = world,
            center = center,
            axis = axis,
            placements = placements,
            variants = variants,
            plans = plans,
            radius = radius,
            viewRange = WindmillRenderPlan.viewRangeMultiplier(radius),
            spin = WindmillRenderPlan.Spin(currentTick(), start),
            signature = signature,
        )

        // 展示实体：每片帆一个，位置 = C + Bᵢ（定死）
        var built = 0
        var missing = ""
        for (i in plans.indices) {
            val p = placements[i]
            val plan = plans[i]
            val display = spawnSail(rig, p, plan)
            if (display == null) {
                if (missing.isEmpty()) missing = "${p.cell.x},${p.cell.y},${p.cell.z}"
                continue
            }
            rig.displays[i] = display
            built++
        }
        // **任一成员缺失就整帧拒绝**：不能"跳过丢件、其余照转然后报告成功"。
        // 少一片的旋转副本不是"轻一点的故障"，它是玩家看得见的残结构，
        // 而且装配层会以为一切正常，再也不会重试（预检已经保证物品齐全，
        // 走到这里说明后端在装配途中出了问题，必须整体回滚）。
        if (built != plans.size) {
            rig.displays.forEach { d -> runCatching { d?.remove() } }
            PacketFrameCommitter.release(rig.structureId)
            return TrackResult.Failed(
                "只建出 $built/${plans.size} 片展示实体（首个失败格 $missing）：按整帧拒绝处理，不装配",
            )
        }

        // 第一帧：整组提交。提交失败也要拆干净，不能留下半套实体。
        // 采样间隔按当前转速预取一次，免得首帧用 1 tick 插值、下一帧突然变成 4 tick
        rig.sampleInterval = sampleInterval(
            rig,
            WindmillRenderPlan.sailRatePerTick(WindmillSails.sailCount(key.world, key.x, key.y, key.z)),
        )
        val initial = commitFrame(rig, rig.spin.degreesAt(currentTick(), 0.0), rig.sampleInterval)
        if (initial == null || !initial.ok) {
            rig.displays.forEach { d -> runCatching { d?.remove() } }
            PacketFrameCommitter.release(rig.structureId)
            return TrackResult.Failed(
                if (initial == null) "首帧没有任何可用成员（实体创建后立即失效）"
                else "首帧整组提交失败：" + initial.failure,
            )
        }
        rig.lastDegrees = initialDegrees(rig)
        rig.lastSampleBucket = AnimationSampleBudget.bucketOf(currentTick(), rig.sampleInterval)

        rigs[key] = rig
        resolveStatics(plugin, rig, plans)
        plugin.logger.fine(
            "[windmill] ${keyLabel(key)} 已装配渲染：帆=${plans.size} 实体=$built 轴向=$axis " +
                "gen=${rig.generation} 起始相位=${"%.2f".format(start)}° 采样间隔=${rig.sampleInterval}tick",
        )
        return TrackResult.Mounted(rig.generation, built)
    }

    /** 第一帧的角度（转速此时还没喂进时钟，因此恒为起始相位）。 */
    private fun initialDegrees(rig: Rig): Double = rig.spin.currentDegrees()

    /**
     * 建一片帆的展示实体。
     *
     * 外观口径照抄运动层（[com.linmumua.mucreate.rotation.display.MotionDisplay]）：
     * `NONE` 变换、`FIXED` 面向、按结构统一 viewRange、插值时长 = 当前采样间隔（同源）。
     * 唯一入口是 [RotationVirtualSupport.createChunkBoundItem] —— 它负责
     * "后端不可用就明确失败"与"绑定区块以便卸载回收"，本层不自造第二套创建流程。
     *
     * 插值时长取 [interpolationFor]（而不是常量 1）：降频之后客户端必须**一直在补间**，
     * 否则每段插值走完就停住，画面变成一格一格的台阶。首帧后的每次提交都会重发该字段，
     * 所以这里用预取值的偏差最多只影响生成后的第一小段。
     */
    private fun spawnSail(rig: Rig, placement: WindmillRenderPlan.Placement, plan: CellPlan): VirtualDisplay? {
        val variant = plan.pose
        val location = Location(rig.world, placement.position.x, placement.position.y, placement.position.z)
        val tag = "windmill:${rig.key.world}:${rig.key.x},${rig.key.y},${rig.key.z}"
        return RotationVirtualSupport.createChunkBoundItem(rig.world, location, plan.item, tag) {
            itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
            billboard = Display.Billboard.FIXED
            viewRange = rig.viewRange
            interpolationDuration = interpolationFor(rig.sampleInterval)
            interpolationDelay = 0
            teleportDuration = 0
            // 生成后到第一帧之间也必须是静态姿态，否则会闪一帧原模型
            transformation = Transformation(
                variant?.translation ?: Vector3f(),
                variant?.rotation ?: Quaternionf(),
                Vector3f(1f, 1f, 1f),
                Quaternionf(),
            )
        }
    }

    /** 停止渲染一台（轴承被拆 / 结构变化 / 停用）：移除实体并把静态帆还回去。 */
    fun untrack(world: World, bearing: WindmillStructure.Pos) {
        val key = bkey(world, bearing.x, bearing.y, bearing.z)
        val rig = rigs.remove(key) ?: return
        rig.displays.forEach { d -> runCatching { d?.remove() } }
        PacketFrameCommitter.release(rig.structureId)
        restoreStatics(rig)
    }

    /** 全部清空（插件停用 / reload）。 */
    fun clear() {
        for (key in rigs.keys.toList()) {
            rigs.remove(key)?.let { rig ->
                rig.displays.forEach { d -> runCatching { d?.remove() } }
                PacketFrameCommitter.release(rig.structureId)
                restoreStatics(rig)
            }
        }
        WindmillFurniture.clearVisuals()
    }

    /** 当前在渲染几台（诊断用）。 */
    fun size(): Int = rigs.size

    /** 该台是否已判死（包提交连续失败）。装配层据此拆掉并重试。 */
    fun isBroken(world: String, x: Int, y: Int, z: Int): Boolean = rigs[BKey(world, x, y, z)]?.broken == true

    /** 该台当前相位（度）；没在渲染返回 `null`。 */
    fun phaseOf(world: String, x: Int, y: Int, z: Int): Double? = rigs[BKey(world, x, y, z)]?.spin?.currentDegrees()

    /** 诊断一行（命令输出用）。 */
    fun describe(): List<String> = rigs.values.sortedBy { it.structureId }.map { rig ->
        val scan = scanMembers(rig)
        "${rig.structureId} gen=${rig.generation} 实体=${scan.alive}/${scan.total} " +
            "挂起=${scan.suspended} 缺=${scan.missing} " +
            "轴心=(${"%.1f".format(rig.center.x)},${"%.1f".format(rig.center.y)},${"%.1f".format(rig.center.z)}) " +
            "半径=${"%.1f".format(rig.radius)} 相位=${"%.1f".format(rig.spin.currentDegrees())}° " +
            "采样=${rig.sampleInterval}tick 失败=${rig.frameFailures} 补建失败=${rig.repairFailures}" +
            (if (rig.broken) " [已判死]" else "")
    }

    // ------------------------------------------------------------------ 每 tick

    /**
     * 每 tick 推进一次：体检成员、按采样窗口算角度并整组提交、复查静态帆隐藏。
     *
     * 角度一律走 [WindmillRenderPlan.Spin]：**转速必须先喂进时钟**，否则
     * `clock.angleAt` 恒为 0、帆一片也不动。
     *
     * ## 顺序：先补缺、再提交
     *
     * 体检排在最前，这样刚补回来的成员能在**同一帧**拿到当前姿态；
     * 反过来（先提交再补）新成员会以"θ = 0 的基姿态"多挂一个采样窗口。
     *
     * ## 提交节拍
     *
     * 由 [AnimationSampleBudget] 的**全局分桶**决定（与旋转层同一套）：低速风车每
     * [MAX_SAIL_SAMPLE_INTERVAL_TICKS] tick 一帧，间隔变化（起停 / 变速）当帧必发。
     * 体检、隐藏复查**不**受采样窗口约束 —— 丢成员必须当 tick 被发现，否则残缺结构
     * 会多转好几帧。
     */
    fun tick(nowTick: Double) {
        val plugin = owner ?: return
        for (rig in rigs.values) {
            if (rig.broken) continue
            if (!rig.world.isChunkLoaded(rig.key.x shr 4, rig.key.z shr 4)) continue
            // 读不到帆数 = 按 0 处理 = 不转；转速为 0 也喂给时钟（冻结当前角，恢复时接着转）
            val rate = WindmillRenderPlan.sailRatePerTick(
                WindmillSails.sailCount(rig.key.world, rig.key.x, rig.key.y, rig.key.z),
            )

            // ① 成员体检（每 tick）：部分丢失同样要处理，不能只等"全丢"
            val scan = scanMembers(rig)
            handleMembers(plugin, rig, scan, nowTick)
            // 体检可能刚判死：这一 tick 不再提交（避免对已释放的帧水位重复写）
            if (rig.broken) continue

            // ② 采样窗口：到点才算角度、才提交
            val interval = sampleInterval(rig, rate)
            val intervalChanged = interval != rig.sampleInterval
            rig.sampleInterval = interval
            if (AnimationSampleBudget.dueNow(nowTick, interval, rig.lastSampleBucket, intervalChanged)) {
                rig.lastSampleBucket = AnimationSampleBudget.bucketOf(nowTick, interval)
                val degrees = rig.spin.degreesAt(nowTick, rate)
                if (degrees != rig.lastDegrees) {
                    // **一个活成员都没有时不提交、也不判死**：此时要么有成员待补（区块回载），
                    // 要么全是挂起（区块未加载）。两者都会在下一 tick 自愈，而"提交空帧"
                    // 会把这件事记成后端故障、把整台 rig 判死 —— 那正是"回载后整台重建"的来源。
                    if (scan.alive == 0) continue
                    val result = commitFrame(rig, degrees, interval)
                    if (result == null) {
                        // 与上一层竞态（提交瞬间最后一名成员失效）：不判死，下一 tick 体检会补
                        continue
                    }
                    if (result.ok) {
                        rig.lastDegrees = degrees
                        rig.frameFailures = 0
                    } else {
                        onFrameFailure(plugin, rig, result)
                    }
                }
            }

            val sweepDue = nowTick - rig.lastSweep >= WindmillSailsHider.SWEEP_INTERVAL_TICKS
            if (sweepDue) {
                rig.lastSweep = nowTick.toLong()
                sweepHiding(plugin, rig, nowTick)
            }
        }
    }

    /**
     * 该转速下的采样间隔（tick）：共享节拍上界 + **弦高闸门**（同一处策略，不自写一份）。
     *
     * 停转时退回每 tick 判定（角度不变，不会真的提交），这样"停下来"的那一帧能立刻发出。
     *
     * 闸门语义（[AnimationSampleBudget.intervalTicksWithinChordError]）：
     * 先按共享节拍取上界，再收到 `r·(1 − cos(Δθ/2)) ≤ 1/16 格`（1 个模型像素）以内；
     * **连 1 tick 都不合格就返回 1** —— 大风车 / 高速时保持每 tick 提交，
     * 宁可多发包也不让帆切进圆里。这是"减半"目标的适用边界，不是它的例外。
     *
     * ## 为什么把 [interpolationTicks] 一起传进闸门（同源，自证无害）
     *
     * 客户端的有效跨度是**插值窗口**，不是采样间隔。同源形态下两者相等（见
     * [interpolationFor]），所以闸门的 `spanOf` 取候选间隔本身，这正是"这一帧承诺的跨度"。
     * 反过来说：**任何让窗口长于间隔的改动都必须重新过一遍弦高闸门**
     * （`interpolationFor` 的注释里有 2 倍窗口的实测偏差表），否则会把可见误差放回屏幕。
     */
    internal fun sampleIntervalFor(ratePerTick: Double, radiusBlocks: Double): Long {
        if (!ratePerTick.isFinite() || ratePerTick <= 0.0) return PERIOD_TICKS
        return AnimationSampleBudget.intervalTicksWithinChordError(
            rpm = AnimationSampleBudget.rpmOf(ratePerTick),
            radiusBlocks = radiusBlocks,
            lodFactor = 1,
            maxIntervalTicks = MAX_SAIL_SAMPLE_INTERVAL_TICKS,
        )
    }

    private fun sampleInterval(rig: Rig, ratePerTick: Double): Long =
        sampleIntervalFor(ratePerTick, rig.radius)

    /**
     * 成员体检：活着的、**挂起**的（所在区块未加载）、**真的丢了**的分开数。
     *
     * "挂起"必须与"丢了"分开：区块卸载会让 Hub 回收随区块存在的展示实体（见
     * [VirtualDisplay.boundToChunk]），这是**预期**的缺席 —— 既不该补（不能往未加载的
     * 区块里 spawn），也不该判死（否则每次走远再回来都会整台重建、闪一下）。
     */
    private fun scanMembers(rig: Rig): WindmillMemberScan {
        var alive = 0
        var suspended = 0
        for (i in rig.displays.indices) {
            val display = rig.displays[i]
            if (display != null && display.isValid) {
                alive++
                continue
            }
            if (!chunkLoaded(rig.world, rig.placements[i].cell)) suspended++
        }
        return WindmillMemberScan(total = rig.displays.size, alive = alive, suspended = suspended)
    }

    private fun chunkLoaded(world: World, cell: WindmillStructure.Pos): Boolean =
        runCatching { world.isChunkLoaded(cell.x shr 4, cell.z shr 4) }.getOrDefault(false)

    /** 按体检结论决定：不管 / 就地补建 / 判死重建。 */
    private fun handleMembers(plugin: Plugin, rig: Rig, scan: WindmillMemberScan, nowTick: Double) {
        if (scan.healthy) {
            if (rig.repairFailures != 0) rig.repairFailures = 0
            return
        }
        val since = if (rig.lastRepairTick == Double.NEGATIVE_INFINITY) {
            Double.MAX_VALUE
        } else {
            nowTick - rig.lastRepairTick
        }
        when (WindmillMemberRecovery.decide(scan, rig.repairFailures, since)) {
            WindmillMemberRecovery.Action.NONE -> Unit
            WindmillMemberRecovery.Action.REPAIR -> requestRepair(plugin, rig, nowTick)
            WindmillMemberRecovery.Action.REBUILD -> onMembersLost(
                plugin,
                rig,
                "连续 ${rig.repairFailures} 次补建后仍缺 ${scan.missing} 片" +
                    "（活着 ${scan.alive}/${scan.total}，挂起 ${scan.suspended}）",
            )
        }
    }

    /**
     * 把补建请求派到**轴承所在区域**（= 结构所属区域），不在 tick 线程直接建实体，
     * 也不从"刚加载的那个区块"的线程跨区去建别人的实体。
     *
     * 派发前先抢 [Rig.repairInFlight]：抢不到说明上一次补建**还在跑**，
     * 这次直接放弃（否则两次并发补建会给同一片帆各建一个实体，后一个覆盖前一个 → 孤儿）。
     *
     * ## 闸门必须在**调度也可能失败**的地方也能释放
     *
     * [RegionDispatcher.runAt] 本身会抛：插件已停用（`IllegalPluginAccessException`）、
     * 区域无效、非 Folia 分支的 `runTask` 被拒。它**在任务被排进去之前**就抛，
     * 也就是说 lambda 里的 `finally` 根本不会执行 —— 那种情况下若不在外层清闸，
     * `repairInFlight` 会**永久为 true**，这台 rig 从此再也不会补建（且没有任何报错）。
     *
     * 所以这里用外层 `try/catch` 兜住调度本身，失败时：清闸 + 计一次补建失败
     * （`repairFailures` 会让 [WindmillMemberRecovery.REPAIR_BACKOFF_TICKS] 退避生效，
     * 连续失败到上限则交给装配层，而不是每 tick 无脑重试）。
     *
     * **不做**"每 tick 重写 `lastRepairTick` + 超时抢闸"：那条路会在真出问题时让
     * 退避永不生效（watchdog 永不到期），而且需要 generation/token 才能防"迟到的旧任务
     * 与新任务同时 spawn"。调度失败是**同步可观测**的，此处直接处理即可。
     */
    private fun requestRepair(plugin: Plugin, rig: Rig, nowTick: Double) {
        // 抢不到说明上一次补建**还在跑**：直接放弃。
        // 不做"闸门占用超时就抢"的兜底 —— "区域任务被丢弃"目前没有任何证据，
        // 而按 tick 计数猜测会在正常的繁忙 Folia 上误判，把好结构拆了重建（制造闪烁）。
        if (!rig.repairInFlight.compareAndSet(false, true)) return
        rig.lastRepairTick = nowTick
        val at = Location(rig.world, rig.key.x + 0.5, rig.key.y + 0.5, rig.key.z + 0.5)
        try {
            RegionDispatcher.runAt(plugin, at) {
                try {
                    runCatching { repairNow(plugin, rig) }.onFailure {
                        plugin.logger.fine("[windmill] ${rig.structureId} 补建成员异常：${it.message}")
                    }
                } finally {
                    rig.repairInFlight.set(false)
                }
            }
        } catch (t: Throwable) {
            // 调度本身失败 = 这次补建根本没发生。清闸，别让 rig 被永久锁死。
            rig.repairInFlight.set(false)
            rig.repairFailures = WindmillMemberRecovery.afterScheduleFailure(rig.repairFailures)
            plugin.logger.warning(
                "[windmill] ${rig.structureId} 补建调度失败（${t::class.simpleName}: ${t.message}）：" +
                    "本次未补建，已按失败计数（${rig.repairFailures}/${WindmillMemberRecovery.MAX_REPAIR_ATTEMPTS}）",
            )
        }
    }

    /**
     * **就地**补建缺失成员：只重建缺的那几片，其余成员与相位一概不动。
     *
     * 为什么不"整台 destroy + 重建"：那会让所有帆同时消失再出现（可见闪烁），
     * 而这台风车除了缺一片之外一切正常。整台重建只留给真正判死的情况（装配层有预算）。
     *
     * 绝不往未加载的区块里 spawn：跨区建实体在 Folia 下是跨区写，而且玩家根本看不到。
     *
     * ## 孤儿防护（与本方法并发的是 [untrack] / [clear] / 换代）
     *
     * 补建跑在区域线程，而 `untrack` 可能同时被另一条线程调用。若"我们建完、那边已经把这套 rig
     * 摘掉了"，新建出来的实体就没有任何句柄持有它 —— 虚拟实体不会自己消失，玩家会看到
     * 一片永远不动的残帆。所以：**spawn 之后必须再确认一次"这套 rig 还是当前的"**，
     * 不是就把刚建的那个立刻摘掉，绝不写进槽位。
     */
    private fun repairNow(plugin: Plugin, rig: Rig) {
        if (rigs[rig.key] !== rig) return // 期间被 untrack / 换代
        if (rig.broken) return
        var repaired = 0
        var orphans = 0
        for (i in rig.displays.indices) {
            val display = rig.displays[i]
            if (display != null && display.isValid) continue
            if (!chunkLoaded(rig.world, rig.placements[i].cell)) continue
            val spawned = spawnSail(rig, rig.placements[i], rig.plans[i]) ?: continue
            // 建完再确认：这套 rig 在 spawn 期间没有被 untrack / 替换
            if (rigs[rig.key] !== rig || rig.broken) {
                runCatching { spawned.remove() }
                orphans++
                break
            }
            rig.displays[i] = spawned
            repaired++
        }
        val scan = scanMembers(rig)
        if (repaired > 0) {
            // 立刻用**当前相位**补一帧，否则新成员会停在"θ=0 的基姿态"直到下一个采样窗口
            val degrees = rig.spin.currentDegrees()
            if (degrees.isFinite() && scan.alive > 0) {
                val result = commitFrame(rig, degrees, rig.sampleInterval)
                if (result != null && result.ok) {
                    rig.lastDegrees = degrees
                    rig.frameFailures = 0
                }
            }
            plugin.logger.info(
                "[windmill] ${rig.structureId} 就地补建 $repaired 片失效成员（区块回载 / 实体被外部销毁），" +
                    "相位保持 ${"%.1f".format(degrees)}°（缺 ${scan.missing} 挂起 ${scan.suspended}）",
            )
        }
        if (orphans > 0) {
            plugin.logger.fine(
                "[windmill] ${rig.structureId} 补建期间该结构已被替换，本次新建的成员已摘除（不留孤儿）",
            )
        }
        // 还有"区块已加载但补不回来"的成员才算失败；只剩挂起不算（等区块回载）
        if (!scan.healthy && scan.missing > 0) rig.repairFailures++ else rig.repairFailures = 0
    }

    private fun onFrameFailure(plugin: Plugin, rig: Rig, result: PacketFrameCommitter.Result) {
        rig.frameFailures++
        if (rig.frameFailures == 1 || rig.frameFailures >= MAX_FRAME_FAILURES) {
            plugin.logger.warning(
                "[windmill] ${rig.structureId} 整组帧提交失败(${rig.frameFailures}/$MAX_FRAME_FAILURES)：" +
                    (result.failure ?: "未知"),
            )
        }
        if (rig.frameFailures >= MAX_FRAME_FAILURES) {
            // 判死：下一轮装配会把它拆掉重建（不清 renderedCells 就无法重试，所以交给装配层）
            rig.broken = true
        }
    }

    /**
     * 把整台结构作为**一帧**提交。
     *
     * 一次提交里所有成员：守卫 → 序号 → 值写入 → 脏槽位标记 → 水位推进，
     * 全部在 hub 的同一把锁内完成，因此不会出现"四片转了、五片没转"。
     *
     * ## 为什么"一个活成员都没有"返回 `null` 而不是提交空帧
     *
     * [PacketFrameCommitter] 对空帧是**明确失败**（"空帧（没有成员）"）。如果这里照旧
     * 提交一个空帧，就会把"成员全丢"这件事记成**后端故障**，连续几次之后把整台 rig 判死，
     * 装配层再重建 —— 而真正的故障点（实体被别的途径销毁）反而没被诊断出来。
     * 而且正常静止时（角度没变）调用方根本不会进来，所以空提交没有任何正当用途。
     *
     * @return `null` = 没有任何可用成员（调用方必须据此释放 rig 并做有界重试）
     * @param sampleIntervalTicks 本帧的**采样间隔**（tick）；插值时长由 [interpolationFor] 从它推出，
     *        两者**同源相等**。客户端 `Display` 的插值是"从当前渲染值重新定目标"，窗口只要长于
     *        间隔，渲染点就变成多个圆周点的凸组合、向心塌陷远大于单段弦高（见 [interpolationFor]
     *        的实测表：3.9 px vs 0.45 px）。所以这里**不给余量**：几何精度由弦高闸门保证，
     *        平滑度由"窗口恰好覆盖整个间隙"保证。
     */
    private fun commitFrame(
        rig: Rig,
        degrees: Double,
        sampleIntervalTicks: Long = PERIOD_TICKS,
    ): PacketFrameCommitter.Result? {
        val live = ArrayList<Int>(rig.displays.size)
        for (i in rig.displays.indices) {
            val d = rig.displays[i] ?: continue
            if (!d.isValid) continue
            live += i
        }
        if (live.isEmpty()) return null

        val poses = WindmillRenderPlan.poses(rig.placements, rig.variants, rig.axis, degrees)
        val frame = PacketFrameCommitter.frame(rig.structureId, rig.generation)
        for (i in live) {
            val display = rig.displays[i] ?: continue
            val pose = poses[i]
            frame.pose(
                display = display,
                transformation = Transformation(
                    Vector3f(pose.translation),
                    Quaternionf(pose.leftRotation),
                    Vector3f(1f, 1f, 1f),
                    Quaternionf(),
                ),
                interpolationTicks = interpolationFor(sampleIntervalTicks),
                forceInterpolationRestart = true,
            )
        }
        return frame.commit()
    }

    /**
     * 采样间隔 → 客户端插值时长（tick）：**恒等于间隔**（同源，不留余量）。
     *
     * ## 为什么不能取 2 倍（本轮被父审查推翻的写法，附客户端证据）
     *
     * 客户端 `Display` 的插值不是"从上一帧目标直补到本帧目标"，而是
     * **从当前渲染值重新定目标**（server-26.3 反编译，`.tmp_r19_display/Display.java`）：
     *
     * ```java
     * // Display#createInterpolatedRenderState
     * Transformation currentTransform = previousState.transformation.get(progress);
     * return new RenderState(new TransformationInterpolator(currentTransform,
     *                        Display.createTransformation(this.entityData)), ...);
     * // Display#calculateInterpolationProgress（progress 用 duration 归一化）
     * progress = clamp(inverseLerp(ticksSinceUpdate + partialTick, 0, duration));
     * // Display$TransformationInterpolator#get
     * return progress >= 1.0 ? current : previous.slerp(current, progress);
     * ```
     *
     * 于是窗口 = `duration`，而帧每 `interval` 到达。若 `duration = 2 × interval`，
     * 每次只补到一半就重新定目标，渲染点变成**多个圆周点的凸组合**，向心塌陷远大于单段弦高。
     * 离线模拟（同样是 lerp-重定向模型，逐 tick 推进并量测到圆周的径向偏差）：
     *
     * | 配置 | 窗口 | 实测径向偏差 | 闸门公式 `r(1−cos(Δθ/2))` |
     * |---|---|---|---|
     * | r=8 / 2 RPM / I=4 | 4（同源） | 0.00175 格（0.03 px） | 0.00175 ✓ 相等 |
     * | r=8 / 2 RPM / I=4 | 8（2 倍） | 0.01575 格（0.25 px） | 按 4 算 ⇒ **低估 9×** |
     * | r=8 / 16 RPM / I=2 | 2（同源） | 0.02806 格（0.45 px） | 0.02806 ✓ 相等 |
     * | r=8 / 16 RPM / I=2 | 4（2 倍） | 0.24237 格（**3.9 px**） | 按 2 算 ⇒ **低估 8.6×** |
     * | r=24 / 16 RPM / I=1 | 1（同源） | 0 | — |
     *
     * 结论：**只有窗口 = 间隔时，闸门公式才与被渲染的几何严格一致**。
     * 2 倍窗口看似"给抖动留余量"，实际是把可见误差（3.9 px）放进了屏幕。
     * 代价是窗口没有余量：某帧迟到时客户端会停顿 ≤ 1 个间隔（2~4 tick，不可见），
     * 这比"帆切进圆里"划算得多。
     *
     * 也就是说：**几何精度靠闸门保，平滑度靠"窗口覆盖整个间隙"保**，
     * 两者在 `duration = interval` 这一点上同时成立 —— 这就是同源形态。
     */
    internal fun interpolationFor(sampleIntervalTicks: Long): Int =
        sampleIntervalTicks.coerceAtLeast(PERIOD_TICKS.toLong()).toInt()

    /**
     * 放弃这套 rig：全部成员都补不回来，或**连续补建失败到上限**。
     *
     * 立刻释放并留明确诊断，由装配层按预算重建（`WindmillFeature.MAX_REBUILD_ATTEMPTS`）。
     *
     * 不继续"跳过丢件照常提交"：那会把一个已经残缺的结构报成一切正常，
     * 玩家看到的是少了几片帆还在转的风车。
     */
    private fun onMembersLost(plugin: Plugin, rig: Rig, reason: String) {
        rig.broken = true
        rig.displays.forEach { d -> runCatching { d?.remove() } }
        PacketFrameCommitter.release(rig.structureId)
        plugin.logger.warning(
            "[windmill] ${rig.structureId} 渲染不可用（$reason）：释放这套渲染并交给装配层按预算重建；" +
                "当前相位 ${"%.1f".format(rig.spin.currentDegrees())}°",
        )
    }

    // ------------------------------------------------------------------ 静态帆

    /**
     * 解析每片**旧 CE 家具**帆的静态视觉实体（各自区块线程上做 `getNearbyEntities`）。
     *
     * ## 这不是"清零真实 Display"
     *
     * [WindmillSailsHider] 走的是 `player.hideEntity` —— **逐玩家的客户端隐藏**，
     * 服务端那件 CE 家具（含它的真实 `ItemDisplay` 根）**仍然存在**。
     * 所以这里解决的是"看得见两份帆"的视觉重叠，**不是**"本插件零真实 Display"。
     * 真正的清零要靠 A4/A12 的迁移链路把旧家具换成六态方块载体
     * （`SailMigration.apply(world,x,y,z,entity,ClaimStore)`，归属只能由持久 ClaimStore 给出）。
     *
     * 未迁移的旧帆因此是**保留 + 明确诊断**：装配日志会报出它们的片数，
     * 不得把这些格子当作"已经零根"来宣称完成。本类不按现场 id/uuid 认领任何家具。
     */
    private fun resolveStatics(plugin: Plugin, rig: Rig, plans: List<CellPlan>) {
        var legacy = 0
        for ((i, plan) in plans.withIndex()) {
            if (plan.identity.origin != WindmillSailOrigin.LEGACY_FURNITURE) continue
            legacy++
            val p = rig.placements[i]
            val loc = Location(rig.world, p.cell.x + 0.5, p.cell.y + 0.5, p.cell.z + 0.5)
            RegionDispatcher.runAt(plugin, loc) {
                rig.statics[i] = WindmillSailsHider.findVisualEntity(rig.world, p.cell)
            }
        }
        if (legacy > 0) {
            plugin.logger.warning(
                "[windmill] ${rig.structureId} 含 $legacy 片**未迁移的旧 CE 家具帆**：" +
                    "本次只做了逐玩家视觉隐藏，服务端真实家具根仍在（并非零真实 Display）。" +
                    "待 A12 的 ClaimStore 迁移入口把这些格换成六态载体后才会真正清零",
            )
        }
    }

    /**
     * 逐玩家复查"静态的那份帆是否又出现了"，并**重新解析已失效的视觉句柄**。
     *
     * ## 为什么句柄会失效、为什么必须重解析
     *
     * 旧家具的视觉基实体是真实实体，会随区块卸载被回收、被 CE `refresh()`
     * 重建成**另一个**实体。缓存里那一个变成 `isValid == false`，
     * 而 [WindmillSailsHider.sweep] 对失效实体是直接跳过的 —— 于是玩家那边
     * 静态帆**永久重现**，和新 packet 帆叠成两片。
     * 所以按 [WindmillSailsHider.STATIC_RESOLVE_INTERVAL_TICKS] 重解析一次，
     * 而不是靠"每 tick 都 hide"去掩盖（那既治不了根、又会产生大量无用包）。
     *
     * ## 距离判断
     *
     * 这里**不**自己算距离：`hideEntity` 只对"真的看得见这件实体"的玩家才有意义，
     * 而 `player.canSee` 已经是那个判定（没被跟踪的玩家一律 false）。
     * 展示实体的可见范围迟滞由 Hub 统一负责（`VirtualRange`），本层不重复一套。
     */
    private fun sweepHiding(plugin: Plugin, rig: Rig, nowTick: Double) {
        if (rig.plans.none { it.identity.origin == WindmillSailOrigin.LEGACY_FURNITURE }) return

        if (nowTick - rig.lastStaticResolve >= WindmillSailsHider.STATIC_RESOLVE_INTERVAL_TICKS) {
            rig.lastStaticResolve = nowTick
            for (i in rig.plans.indices) {
                if (rig.plans[i].identity.origin != WindmillSailOrigin.LEGACY_FURNITURE) continue
                val handle = rig.statics[i]
                if (!WindmillSailsHider.needsResolve(handle != null, handle?.isValid == true)) continue
                val cell = rig.placements[i].cell
                val loc = Location(rig.world, cell.x + 0.5, cell.y + 0.5, cell.z + 0.5)
                RegionDispatcher.runAt(plugin, loc) {
                    rig.statics[i] = WindmillSailsHider.findVisualEntity(rig.world, cell)
                }
            }
        }

        val visuals = rig.statics.toList().filter { it.isValid }
        if (visuals.isEmpty()) return
        for (player in rig.world.players) {
            // hideEntity 要给玩家发包 → 必须在玩家所属区域线程
            RegionDispatcher.runAt(plugin, player.location) {
                WindmillSailsHider.sweep(plugin, player, visuals)
            }
        }
    }

    /** 拆卸时把静态帆还回去。 */
    private fun restoreStatics(rig: Rig) {
        val plugin = owner ?: return
        val visuals = rig.statics.toList()
        if (visuals.isEmpty()) return
        for (player in rig.world.players) {
            RegionDispatcher.runAt(plugin, player.location) {
                WindmillSailsHider.restore(plugin, player, visuals)
            }
        }
    }

    // ------------------------------------------------------------------ 时钟与生命周期

    /**
     * 角度时间轴：**与齿轮 / 传动杆 / 旋转层同一个** [RotationDrive.nowTicks]。
     *
     * 不用 `Bukkit.getCurrentTick()`：那需要服务端在跑（单测/诊断手动调 [tick] 会抛），
     * 而旧写法用 `runCatching{...}.getOrDefault(0.0)` 兜底 —— 一旦它真的抛，
     * `nowTick` 恒为 0，时钟角永远停在同一处，风车一动不动且**没有任何报错**。
     */
    private fun currentTick(): Double = RotationDrive.nowTicks()

    /**
     * 注册每 tick 的推进任务（**插件启用时调用一次**，重复调用忽略）。
     *
     * 用**全局**调度器而不是按区域：tick 只做三件事 —— 读缓存、算角度、组帧提交；
     * 真正碰实体的动作各自经 [RegionDispatcher] 回到对应区域线程。
     */
    fun install(plugin: Plugin) {
        if (task != null) return
        owner = plugin
        val runnable = Runnable {
            // 单台风车的异常不能拖死整个 ticker：否则一次 NPE 会让**所有**风车永久静止
            runCatching { tick(currentTick()) }
                .onFailure { plugin.logger.fine("[windmill] 帆渲染 tick 异常：${it.message}") }
        }
        task = runCatching {
            if (RegionDispatcher.isFolia) {
                Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { _ -> runnable.run() }, 1L, PERIOD_TICKS)
            } else {
                Bukkit.getScheduler().runTaskTimer(plugin, runnable, 1L, PERIOD_TICKS)
            }
        }.onFailure {
            plugin.logger.warning("[windmill] 帆渲染 ticker 注册失败：${it.message}")
        }.getOrNull()
    }

    /**
     * 停用 / reload：取消 ticker 并**清掉全部渲染**（移除实体、把静态帆还回去）。
     *
     * 不清理的后果是可见的：虚拟实体不随插件停用消失，它们会以最后一次姿态冻在半空，
     * 直到玩家重登。
     */
    fun shutdown() {
        runCatching {
            when (val t = task) {
                is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> t.cancel()
                is org.bukkit.scheduler.BukkitTask -> t.cancel()
            }
        }
        task = null
        // clear() 里要用 owner 派发"把静态帆还回去"，所以必须在清 owner 之前
        runCatching { clear() }.onFailure { owner?.logger?.warning("[windmill] 停用清理帆渲染失败：${it.message}") }
        owner = null
    }

    private fun keyLabel(key: BKey): String = "${key.world}(${key.x},${key.y},${key.z})"
}

/**
 * 一格帆的**成员句柄槽**：跨线程发布必须可见。
 *
 * ## 为什么不能用 `arrayOfNulls`（本轮 P1 修复）
 *
 * 这些槽位是**多线程**的：
 *
 * | 写入方 | 线程 | 读方 | 线程 |
 * |---|---|---|---|
 * | [WindmillSailRender.track] / `repairNow` | 轴承所在区域线程 | `scanMembers` / `commitFrame` | **global tick 线程** |
 * | 静态帆重解析（`sweepHiding`） | 帆所在区域线程 | `sweepHiding` / `restoreStatics` | **global tick 线程** |
 *
 * 普通数组的元素赋值在 JMM 里**没有 happens-before**：引用赋值不会撕裂，但那只是
 * "读到一个完整的旧值"，不代表"读得到新值"。后果不是崩溃，而是更隐蔽的两类故障：
 *
 * - tick 线程持续读到 `null` → 每 tick 都判"缺成员" → 反复派发补建；
 * - 补建线程建好并发布，tick 线程仍看到旧的 `null`，于是**再建一个**：
 *   前一个句柄再也没人持有 → 成为**孤儿虚拟实体**（玩家看到重叠帆，且没有任何代码能摘掉它）。
 *
 * 用 [java.util.concurrent.atomic.AtomicReferenceArray] 让每个槽位的读写都具备
 * volatile 语义：写入即发布，读取必可见。这样既不需要跨线程加锁
 * （不会出现"持锁调 Hub 递归"的死锁风险），也把"孤儿"从"概率问题"变成"结构上不可能"。
 *
 * 注意：可见性只解决"看得到"，**不解决"同时建两次"** —— 那是 `repairInFlight` 单飞闸门的职责。
 *
 * @author linmumua
 */
internal class MemberSlots<T : Any>(size: Int) {

    private val slots = java.util.concurrent.atomic.AtomicReferenceArray<T?>(size)

    val size: Int get() = slots.length()

    val indices: IntRange get() = 0 until slots.length()

    operator fun get(index: Int): T? = slots.get(index)

    /** 写入即发布（volatile 语义）。`null` 表示该槽位当前没有有效句柄。 */
    operator fun set(index: Int, value: T?) {
        slots.set(index, value)
    }

    /** 只对**当前快照**做一次遍历（每个槽位读一次，不重复读）。 */
    fun forEach(action: (T?) -> Unit) {
        for (i in 0 until slots.length()) action(slots.get(i))
    }

    /** 当前所有非空句柄（快照）。 */
    fun toList(): List<T> {
        val out = ArrayList<T>(slots.length())
        for (i in 0 until slots.length()) slots.get(i)?.let { out += it }
        return out
    }
}

/**
 * 一次成员体检的结论（纯数据）。
 *
 * 三类分开数，是因为它们的**处置完全不同**：
 *
 * | 类别 | 含义 | 处置 |
 * |---|---|---|
 * | [alive] | 句柄有效 | 不动 |
 * | [suspended] | 句柄失效，但所在区块**未加载** | 等区块回载（不补、不判死） |
 * | [missing] | 句柄失效，区块已加载 | **就地补建**；补不回来才判死 |
 *
 * 旧实现只有"活着 / 全丢"两态：`live.isEmpty()` 才判死，部分丢失被当成正常，
 * 于是缺了几片帆的风车照常转、日志一切正常、永久残缺。
 *
 * @author linmumua
 */
internal data class WindmillMemberScan(
    val total: Int,
    val alive: Int,
    val suspended: Int,
) {
    /** 区块已加载、却真的没有实体的成员数（该补的）。 */
    val missing: Int get() = total - alive - suspended

    /** 全部成员都在：稳定结构的常态，此时不做任何写操作。 */
    val healthy: Boolean get() = alive == total
}

/**
 * 成员体检 → 动作的**纯判定**（不碰世界，单测直接覆盖）。
 *
 * ## 为什么"部分丢失"必须单独一条
 *
 * **只丢一片**的时候，旧实现会继续用剩下的成员提交帧、推进 `lastDegrees`、清零失败计数
 * —— 表面上完全健康。玩家看到的是一台缺了几片帆、还在匀速转的风车，
 * 而且那片帆所在区块回载后也没人补它。这里把它变成显式的一类，并且**只补缺的那一片**，
 * 不做"整结构 destroy + 重建"（那才看得见闪）。
 *
 * ## 为什么"全部丢失"**不**走重建
 *
 * 直觉上"一个都不剩就该重建"，但风车的帆常常全在**同一个区块**里：那个区块回载的瞬间，
 * 全体成员同时失效（`alive == 0`、`suspended == 0`）。若把这种情形判成 REBUILD，
 * 每次走远再回来都会"整台 destroy + 重建"一次 —— 正是 P4 要消灭的闪烁。
 * 而 rig 对象、相位、摆位其实都好着，只要把成员补回来即可。
 * 所以全丢与部分丢走**同一条**路：就地补；补不回来（连续
 * [MAX_REPAIR_ATTEMPTS] 次）才交给装配层整体重建。
 *
 * ## 节制从哪来
 *
 * - **挂起**（区块未加载）一律不补：不能往未加载的区块里 spawn，玩家也看不见；
 * - 失败按 [REPAIR_BACKOFF_TICKS] 退避，避免"每 tick 建一次、每次失败"的抖动；
 * - 连续失败 [MAX_REPAIR_ATTEMPTS] 次才判死，交给装配层按 `MAX_REBUILD_ATTEMPTS` 重建 ——
 *   判死是有代价的（整台拆+建），不能由一次瞬时失败触发。
 *
 * @author linmumua
 */
internal object WindmillMemberRecovery {

    /** 连续补建失败多少次判死（交给装配层整体重建）。 */
    const val MAX_REPAIR_ATTEMPTS: Int = 3

    /** 补建失败后的重试间隔（tick）。首次尝试不受此限：缺失成员当 tick 就补。 */
    const val REPAIR_BACKOFF_TICKS: Double = 20.0

    /** 这一刻该做什么。 */
    enum class Action {
        /** 健康 / 只有挂起 / 还在退避期：什么都不做。 */
        NONE,

        /** 有"区块已加载却真缺"的成员：就地补建。 */
        REPAIR,

        /** 补建连续失败到上限：判死，交给装配层重建。（**不是**"全丢"的同义词，见类注释） */
        REBUILD,
    }

    /**
     * @param failures 连续补建失败次数（[Rig.repairFailures]）
     * @param ticksSinceRepair 距上次补建尝试的 tick 数；从未尝试过传 `Double.MAX_VALUE`
     */
    fun decide(scan: WindmillMemberScan, failures: Int, ticksSinceRepair: Double): Action {
        if (scan.healthy) return Action.NONE
        // 缺的全在未加载区块里：预期缺席，等回载，不补也不判死
        if (scan.missing == 0) return Action.NONE
        // **补建预算用尽才判死**。注意这里**没有** "alive == 0 就 REBUILD" 这条捷径：
        // 小风车的帆常常全在一个区块里，回载那一刻会让**全体**成员同时失效
        // （alive == 0、suspended == 0、missing == total）。按"全丢"处置就是
        // 整台 destroy + 重建 —— 玩家看到所有帆同时消失再出现，正是 P4 要消灭的闪烁。
        // 全丢与部分丢在这里走同一条路：就地补，补不回来才交给装配层。
        if (failures >= MAX_REPAIR_ATTEMPTS) return Action.REBUILD
        if (failures > 0 && ticksSinceRepair < REPAIR_BACKOFF_TICKS) return Action.NONE
        return Action.REPAIR
    }

    /**
     * 补建**调度失败**（[com.linmumua.mucreate.listener.RegionDispatcher.runAt] 抛异常，
     * 任务根本没被排进去）之后的失败计数。
     *
     * 为什么必须计数：调度失败不是"这次没补成、下次再来"那么简单 —— 若不计数，
     * `failures` 永远是 0，[decide] 会每 tick 都返回 REPAIR，形成"每 tick 试一次调度、
     * 每次都抛"的刷屏风暴，而且永远不升级为重建。计数后 [REPAIR_BACKOFF_TICKS] 生效，
     * 到上限则由装配层统一重建。
     *
     * 纯函数：把"加一但不超过上限"写成可验证的形式，避免再出现"计数溢出到负值 / 超过上限"
     * 这种只能靠读代码相信的边界。
     */
    fun afterScheduleFailure(failures: Int): Int =
        (failures + 1).coerceIn(0, MAX_REPAIR_ATTEMPTS)
}

/**
 * 已经有一套 rig 时，[WindmillSailRender.track] 该做什么（纯判定）。
 *
 * ## 为什么不等于"签名相同就什么都不做"
 *
 * 签名只描述**结构**（轴向 / 颜色 / 法线 / 代数），不描述**成员实体还在不在**。
 * 区块卸载会让 Hub 回收随区块存在的展示实体，而 rig 对象、相位、摆位都还在 ——
 * 这时签名必然相同，但一片帆也画不出来。
 *
 * ## 也不等于"缺成员就拆整台"
 *
 * 反过来把"缺成员"当成结构变化去 `untrack` + 重建，会造成 P4 明确禁止的闪烁：
 * 小风车的帆全在一个区块里，区块回载后**全体**成员同时失效，一次判断就把整台风车
 * destroy 再 spawn 一遍。而实际上它只需要把缺的那几个成员补回来，相位一点不用动。
 *
 * 所以三种结论分开：
 * - [KEEP]：结构相同、成员齐全 —— 什么都不做（稳定结构的常态）；
 * - [KEEP_AND_REPAIR]：结构相同、成员缺 —— **保留** 同一套 rig，交给 tick 就地补；
 * - [REBUILD]：**只有结构真的变了**（换轴 / 换色 / 换法线 / 换代）才拆旧建新。
 */
internal enum class SameSignatureAction {
    KEEP,
    KEEP_AND_REPAIR,
    REBUILD,
}

internal fun sameSignatureAction(sameSignature: Boolean, scan: WindmillMemberScan): SameSignatureAction =
    when {
        !sameSignature -> SameSignatureAction.REBUILD
        scan.healthy -> SameSignatureAction.KEEP
        else -> SameSignatureAction.KEEP_AND_REPAIR
    }

/**
 * 重建时该从哪个角度续相位：**实时那套优先**，传进来的（快照）只作兜底。
 *
 * 快照里的 `phase` 是上次装配时写下的，运行期不刷新；拿它续相位会让转了半天的风车
 * 在重建瞬间**跳回上次装配的角度**。而正在转的那套 rig 的 `currentDegrees()` 就是
 * 玩家此刻屏幕上的角度。
 *
 * @param passed 调用方给的角度（快照相位 / 0）
 * @param live 当前渲染那套的实时角；没有在渲染时传 `NaN`
 */
internal fun preferredPhase(passed: Double, live: Double): Double =
    if (live.isFinite()) live else passed
