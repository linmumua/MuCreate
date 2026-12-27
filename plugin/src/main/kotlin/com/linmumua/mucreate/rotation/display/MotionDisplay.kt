package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.virtual.RotationVirtualSupport
import com.linmumua.mucreate.virtual.VirtualDisplay
import com.linmumua.mucreate.virtual.VirtualEntityHub
import com.linmumua.mucreate.virtual.VirtualProducer
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.logging.Logger

/**
 * 运动层展示实体：一个既能**旋转**又能**平移**的 [ItemDisplay]。
 *
 * 与 [SpinLayerDisplay] 的区别：SpinLayerDisplay 只会绕模型局部 +Y 自转（纯自转件）；
 * 运动层要承载三类非纯自转：平移（活塞杆/绳）、绕任意局部轴旋转（仪表指针/半轴）。
 * 因此本类把 leftRotation 与 translation 都开放给调用方（[apply]），自己不做任何运动学判断，
 * 一切角度/位移都由 [MotionLayerTicker] 计算好后传入 —— 便于把"算什么"做成纯函数单测。
 *
 * 实体设置照抄 SpinLayerDisplay/CasingDisplay：NONE 变换、FIXED、非持久化、非默认可见、跟随光照。
 * 线程：生成/改变换/移除都经 [RegionDispatcher] 派发到该方块所属区域线程。
 *
 * 与 [SpinLayerDisplay] 一样**只走虚拟发包实体**（见 [RotationDisplayHandle]）：
 * 发包后端不可用时明确失败（记 warning、置 `dead`），**不再回退真实 [ItemDisplay]**。
 * 创建时通过 [RotationVirtualSupport.createChunkBoundItem] 绑定区块，区块卸载由
 * [VirtualEntityHub] 统一摘除。
 *
 * @author linmumua
 */
class MotionDisplay private constructor(
    val key: String,
    private val plugin: Plugin,
    private val logger: Logger,
    private val world: World,
    val location: Location,
    private val itemStack: ItemStack,
    private val viewRange: Float,
    private val brightness: Display.Brightness?,
    initialLeftRotation: Quaternionf,
    initialTranslation: Vector3f,
) {

    /**
     * 背后的展示实体：**优先虚拟发包实体**，ProtocolLib 不可用时降级为真实 [ItemDisplay]
     * （见 [RotationDisplayHandle]）。null 表示还没生成或已失效。
     */
    @Volatile
    private var handle: RotationDisplayHandle? = null

    /** 是否已生成。 */
    val isSpawned: Boolean get() = handle != null

    /**
     * 写变换 / 展示是否必须在该坐标所属区域线程上做。
     * 虚拟实体为 `false`；真实实体与「尚未生成」为 `true`。
     */
    val needsRegionThread: Boolean get() = handle?.needsRegionThread ?: true

    @Volatile
    private var removed = false

    @Volatile
    private var dead = false

    @Volatile
    private var spawnFailures = 0

    private val renderScale = Vector3f(1f, 1f, 1f)
    private val rightRotation = Quaternionf()
    private val initialLeftRotation: Quaternionf = Quaternionf(initialLeftRotation)
    private val initialTranslation: Vector3f = Vector3f(initialTranslation)

    /**
     * "这一帧到底有没有变"的唯一判定处（[apply] 是唯一调用方，测试直接构造它）。
     *
     * 初始值取生成时写进实体的姿态，所以"生成后第一帧就与初始姿态相同"不会白发一包，
     * 也不会因为漏发而让插值时长与实体里的值不一致。
     */
    private val poseGate = MotionPoseGate(initialLeftRotation, initialTranslation, DEFAULT_INTERPOLATION_TICKS)

    val isDead: Boolean get() = removed || dead

    fun remove() {
        if (removed) return
        removed = true
        val h = handle ?: return
        handle = null
        runCatching { h.remove() }
    }

    /**
     * 把一次姿态写进实体。**只允许在 [location] 所属区域线程上调用**（ticker 负责派发）；
     * 虚拟实体那侧线程无约束，ticker 会按 [needsRegionThread] 省掉调度。
     *
     * ## 静止时零写入（发包预算靠这一层兜住）
     *
     * 运动层的 ticker 每次采样都会对每个部件算一次角度并调本方法 —— 齿轮箱一个方块就是 4 个部件，
     * 一台静止的齿轮箱原本会变成「4 × 每 2 tick」= 每观众 40 条 metadata/秒，且全是同一个值。
     * 所以这里先问 [poseGate]：**姿态与插值时长都没变就直接返回**，不写 transformation、
     * 不 restartInterpolation、不标脏 —— 静止时持续包恒为 0，而不是"发了同样的值"。
     *
     * 一旦真的变了（转速、相位、目标角推进，或插值窗口随转速变化），行为与以前完全一致：
     * 先按需写插值时长，再重开插值窗口（客户端只在 `interpolation_delay` 字段同步时才重开窗口，
     * 见 [RotationDisplayHandle.restartInterpolation]）。
     *
     * @return 是否真的写到了实体（尚未生成 / 已失效 / 本帧无变化时 false）
     */
    fun apply(leftRotation: Quaternionf, translation: Vector3f, interpolationTicks: Int): Boolean {
        if (removed) return false
        val h = handle ?: return false
        if (!h.isValid) {
            handle = null
            dead = true
            return false
        }
        val durationChanged = poseGate.interpolationChanged(interpolationTicks)
        val poseChanged = poseGate.poseChanged(leftRotation, translation)
        if (!durationChanged && !poseChanged) return false
        poseGate.record(leftRotation, translation, interpolationTicks)
        if (durationChanged) {
            h.setInterpolationDuration(interpolationTicks)
        }
        h.restartInterpolation()
        // Bukkit Transformation 无法安全复用（见 SpinLayerDisplay 的注释），每帧新建。
        h.setTransformation(
            Transformation(
                Vector3f(translation),
                Quaternionf(leftRotation),
                Vector3f(renderScale),
                Quaternionf(rightRotation),
            ),
        )
        return true
    }

    fun showTo(player: Player) {
        val h = handle ?: return
        h.showTo(player)
    }

    fun showNearby() {
        val h = handle ?: return
        h.showNearby()
    }

    /**
     * 虚拟实体的外观设置。
     *
     * 原先还有一份 `configure(d: ItemDisplay)` 用于真实实体降级路径；该路径已按
     * 「本插件展示范围零真实 Display」的要求移除。
     */
    private fun configureVirtual(d: VirtualDisplay) {
        d.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
        d.billboard = Display.Billboard.FIXED
        d.viewRange = viewRange
        d.brightness = brightness
        // 纯诊断标注（不进包、不标脏、不参与任何发送判定）：让 VirtualDiagnostics 的
        // ENTITY_UPDATE / METADATA_DELIVERY 能按生产者归类，齿轮箱四根半轴与活塞/滑轮/指针
        // 都归 MOTION_LAYER，便于验证"静止 0 持续包"是否真的生效。
        d.producer = VirtualProducer.MOTION_LAYER
        // 生成时写进实体的姿态与插值时长必须与 poseGate 的初始值一致，否则"第一帧是否需要写"
        // 会与实际实体状态脱节（见 MotionPoseGate 的类注释）。
        d.interpolationDuration = DEFAULT_INTERPOLATION_TICKS
        d.interpolationDelay = 0
        d.teleportDuration = 0
        d.transformation = Transformation(
            Vector3f(initialTranslation),
            Quaternionf(initialLeftRotation),
            Vector3f(renderScale),
            Quaternionf(rightRotation),
        )
    }

    private fun spawnNow() {
        if (removed || dead || handle != null) return
        if (spawnFailures >= MAX_SPAWN_ATTEMPTS) {
            dead = true
            return
        }
        // 唯一路径：纯发包虚拟实体。后端不可用就是失败，没有降级分支。
        val display = RotationVirtualSupport.createChunkBoundItem(world, location, itemStack, "motion") {
            configureVirtual(this)
        }
        if (display != null) {
            handle = VirtualRotationHandle(display)
            return
        }
        spawnFailures++
        if (spawnFailures >= MAX_SPAWN_ATTEMPTS) {
            dead = true
            logger.warning(
                "[motion] 运动层 $key 连续 $MAX_SPAWN_ATTEMPTS 次无法创建发包实体，已放弃" +
                    "（原因：${VirtualEntityHub.unavailableReason ?: "未知"}）",
            )
        } else {
            logger.fine("[motion] $key 发包实体创建失败($spawnFailures)：${VirtualEntityHub.unavailableReason ?: "未知"}")
        }
    }

    companion object {
        /** 生成时的默认插值时长（tick）。运动层变化频率低，固定小插值即可。 */
        const val DEFAULT_INTERPOLATION_TICKS: Int = 3

        /** 可见半径（格），与旋转层一致口径。 */
        const val VIEW_RADIUS_BLOCKS: Double = 32.0

        /** 实体 viewRange 倍率（原版 1.0 = 64 格）。 */
        const val VIEW_RANGE_MULTIPLIER: Float = (VIEW_RADIUS_BLOCKS / 64.0).toFloat()

        private const val MAX_SPAWN_ATTEMPTS = 5

        /**
         * 在指定世界坐标生成一个运动层。位置用**实体中心世界坐标**给出，
         * 便于仪表指针按 pivot 偏移放置（其余件直接传方块中心）。
         */
        fun spawn(
            world: World,
            cx: Double,
            cy: Double,
            cz: Double,
            item: ItemStack,
            key: String,
            viewRange: Float = VIEW_RANGE_MULTIPLIER,
            brightness: Display.Brightness? = null,
            initialLeftRotation: Quaternionf = Quaternionf(),
            initialTranslation: Vector3f = Vector3f(),
        ): MotionDisplay? {
            if (item.type.isAir) return null
            val plugin = runCatching { MuCreatePlugin.plugin }.getOrNull() ?: return null
            val display = MotionDisplay(
                key = key,
                plugin = plugin,
                logger = plugin.logger,
                world = world,
                location = Location(world, cx, cy, cz, 0f, 0f),
                itemStack = item.clone().also { it.amount = 1 },
                viewRange = viewRange,
                brightness = brightness,
                initialLeftRotation = initialLeftRotation,
                initialTranslation = initialTranslation,
            )
            display.spawnNow()
            return display
        }
    }
}

/**
 * 「这一帧的姿态是否真的需要写进实体」的判定器 —— [MotionDisplay.apply] 是唯一调用方。
 *
 * ## 为什么单独成一个类
 *
 * 运动层的发包量几乎全部取决于这一个判断：
 * - **判断错松**（默认行为）：静止的齿轮箱每 2 tick 给 4 个部件各发一条相同的 metadata，
 *   每观众 40 条/秒；
 * - **判断错紧**（比如用大容差，或按角度取模比较）：慢速件会被判成"没变化"而停帧，
 *   画面直接卡住，转速越低卡得越明显。
 *
 * 所以判定要能被独立测到：测试直接构造本类，喂真实的角度序列，数"会写几帧"，
 * 不必启动服务端、也不依赖 [MotionDisplay] 的私有状态。
 *
 * ## 容差
 *
 * [POSE_EPSILON] 只用来吸收浮点重复计算的噪声（同一个输入值重复算两遍，四元数分量完全相同，
 * 理论上不需要容差；但机体角来自 `now + 前视量` 这类浮点时基，末位可能抖动）。
 * 取 1e-6 ≈ 0.006°：最慢的可视档位（0.1 RPM ≈ 0.03°/tick）在一个 2 tick 采样周期内也推进
 * 0.06°，是容差的 10 倍，不会被误判成静止。
 *
 * 四元数的双覆盖（`q` 与 `−q` 表示同一转动）在这里**不需要**处理：本类的输入恒由
 * `基座 · R_z(角)` 连续构造，符号不会突然翻转；为它加"取点积绝对值"反而会掩盖真正的问题
 * （例如调用方换了构造顺序导致姿态跳变）。
 */
internal class MotionPoseGate(
    initialLeftRotation: Quaternionf = Quaternionf(),
    initialTranslation: Vector3f = Vector3f(),
    initialInterpolationTicks: Int = MotionDisplay.DEFAULT_INTERPOLATION_TICKS,
) {

    /** 上一次真正写进实体的姿态。 */
    private val leftRotation = Quaternionf(initialLeftRotation)
    private val translation = Vector3f(initialTranslation)

    /** 上一次真正写进实体的插值时长（tick）。 */
    var interpolationTicks: Int = initialInterpolationTicks
        private set

    /** 姿态是否变化（旋转或平移）。 */
    fun poseChanged(leftRotation: Quaternionf, translation: Vector3f): Boolean =
        !sameRotation(leftRotation, this.leftRotation) || !sameVector(translation, this.translation)

    /** 插值时长是否变化。 */
    fun interpolationChanged(ticks: Int): Boolean = ticks != interpolationTicks

    /** 记下"已经写进实体"的这一帧。 */
    fun record(leftRotation: Quaternionf, translation: Vector3f, interpolationTicks: Int) {
        this.leftRotation.set(leftRotation)
        this.translation.set(translation)
        this.interpolationTicks = interpolationTicks
    }

    companion object {

        /**
         * 姿态比较容差（四元数分量 / 平移格数）。
         *
         * 1e-6 对应约 0.006°：远小于最慢可视转速在一个采样周期里推进的角度（见类注释），
         * 又足以吸收浮点末位噪声。
         */
        const val POSE_EPSILON: Float = 1e-6f

        private fun sameRotation(a: Quaternionf, b: Quaternionf): Boolean =
            kotlin.math.abs(a.x - b.x) <= POSE_EPSILON &&
                kotlin.math.abs(a.y - b.y) <= POSE_EPSILON &&
                kotlin.math.abs(a.z - b.z) <= POSE_EPSILON &&
                kotlin.math.abs(a.w - b.w) <= POSE_EPSILON

        private fun sameVector(a: Vector3f, b: Vector3f): Boolean =
            kotlin.math.abs(a.x - b.x) <= POSE_EPSILON &&
                kotlin.math.abs(a.y - b.y) <= POSE_EPSILON &&
                kotlin.math.abs(a.z - b.z) <= POSE_EPSILON
    }
}
