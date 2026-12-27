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
 * 旋转层展示实体：一个**只负责转动**的 [ItemDisplay]。
 *
 * 背景与目标：
 * - 本类现在是 `TrackerRegistry.TAKEOVER_CE_IDS` 内所有传动件的**唯一渲染来源**：这些件
 *   不再创建 旧版模型 tracker / 不播放 模型 动画（见 `TrackerRegistry.spawnNow` 的跳过分支）。
 *   因此不存在「受光照的 模型 + 全亮旋转层」两个模型叠影，也不需要 `viewRange=0` 这类事后压制；
 * - 旧版模型方案把「静止外壳 + 旋转齿盘」作为一个整体模型播放 `spin` clip，
 *   模型不是刚体时静止部分也会一起转；而且 模型 的 `interpolationDuration` 与更新间隔严格相等
 *   （`duration = frame/2` MC tick = `delay×25ms` = `interval`），JMeter 定时器任何抖动
 *   都会让客户端「插值完 → 静止 → 再跳」，也就是用户看到的「卡一下转一下」。
 *
 * 本类把**旋转层**单独抽成 ItemDisplay：插件自己按全局时钟算角度，客户端只管插值。
 * 更新间隔按该件实际转速动态取（见 [updateIntervalTicksFor]）；
 * 插值时长由 [interpolationTicksFor] 按该件实际转速动态取 2~60 tick，详见下面「为什么插值时长要随转速变化」。
 *
 * ## 为什么插值时长要随转速变化
 *
 * Minecraft 的 Display 插值不是「收到新包从当前姿态继续补固定时长」，而是每次收到
 * 新 transformation 后，从**当前渲染姿态**向新目标补 `interpolationDuration` 个 tick。
 * 时长必须同时满足两个相反方向的要求：
 *
 * 1. **慢速要长**：客户端在插值窗口内连续补间，窗口越长，同样的视觉平滑所需的服务端
 *    更新就越少（更新间隔 = 本值 / 2）。旧实现把上限锁死在 16 tick，4 RPM 水车本可 ~125 tick
 *    却被卡在 16，白发约 8 倍包。抬高上限后慢速件可显著降频；
 * 2. **高速要短**：四元数插值走最短路径，两次更新之间的角差一旦达到 180°，客户端无法
 *    判断转向（正转与反转得到同一个四元数），画面会抽一下。固定长插值在 256 RPM 下
 *    单段角位移会远超 180°，必然抽搐。
 *
 * 所以每帧按该件转速算 `duration = floor(150 / (0.3 × rpm))` 并钳到 `[2, 60]`：
 * 慢速用大插值降包、高速压到 2 tick，让单段角位移 `duration × 0.3 × rpm` 始终落在
 * 150° 目标以内（也就恒 < 180° 安全线）。公式、验算表与各转速每秒包数见 [interpolationTicksFor]。
 *
 * 注意：抬高的上限同样被 `TrackerRegistry.freezeDriveForConflict` 复用为「冲突冻结的前视量」
 * （见 [INTERPOLATION_DURATION_TICKS] 的说明），两者必须同源，否则慢速件卡死时会因前视量
 * 不匹配而回跳。
 *
 * ## 坐标与旋转约定（与 模型 骨骼结构一致）
 *
 * 模型几何的原生自转轴是局部 +Y：
 * - `spin`      → root 固定旋转 0°，局部 +Y = 世界 +Y；
 * - `spin_up`   → root 固定旋转 X 180°，局部 +Y = 世界 -Y（曲柄挂顶）；
 * - `spin_x`    → root 固定旋转 Z+90°，局部 +Y = 世界 -X（模型 的 clip 符号会补 -1）；
 * - `spin_neg_x`→ root 固定旋转 Z-90°，局部 +Y = 世界 +X（曲柄贴西墙）；
 * - `spin_z`    → root 固定旋转 X+90°，局部 +Y = 世界 +Z；
 * - `spin_neg_z`→ root 固定旋转 X-90°，局部 +Y = 世界 -Z（曲柄贴南墙）。
 *
 * 因此这里对模型施加 `baseRotation × rotationY(angle)`：先摆正骨骼朝向，再沿**局部 Y**
 * 自转。角度来自 [com.linmumua.mucreate.model.RotationDrive] 的全局时钟与网络倍率，
 * 由 [com.linmumua.mucreate.rotation.display.SpinLayerTicker] 直接读 `TrackerRegistry.driveRawAngleOf`，
 * 与现有 modifier 同源；整条链路不经过 旧版模型 tracker。
 *
 * ## 实体设置（照抄 CasingDisplay 的模式）
 *
 * - `ItemDisplayTransform.NONE`：CE 模型是方块模型，不能套 firstperson/ground 的显示变换；
 * - `billboard = FIXED`：不随视角转；
 * - `isVisibleByDefault = false`：由 [showTo] 显式展示给附近玩家（任务要求的口径）；
 * - `isPersistent = false`：区块重载后由 ticker 按锚点重建，不写世界存档；
 * - `brightness = null`：跟随世界光照（不再固定全亮）；
 * - `teleportDuration = 0`：不做位置插值，只让 `transformation.leftRotation` 插值；
 * - `interpolationDuration`：生成时先按上限 60 tick，之后 [updateAngle] 按实际转速动态调整，见上。
 *
 * ## 虚拟实体（发包）唯一路径
 *
 * 旋转层**只走** [RotationDisplayHandle] 的**虚拟实体**实现：服务端不生成实体，只给玩家发
 * `SPAWN_ENTITY` + `ENTITY_METADATA`，因此不占实体表、不进区块存档、`/kill @e[type=item_display]`
 * 对它无效。
 *
 * **不再回退真实 [ItemDisplay]**：按「本插件展示范围零真实 Display」的要求，
 * 发包后端不可用时该层不显示（连续失败后记 warning 并置 `dead`），
 * 那套 `world.spawn` / `showEntity` / 区域线程派发的代码已删除。
 *
 * 可见性交给 hub 按「同世界 + `viewRange`(=0.5 → 32 格)」收敛 —— 与原先
 * 「32 格内逐个 showEntity」的实际可见集合相同，但不需要跨区读玩家坐标，
 * 也不会因层数 × 玩家数产生调度风暴。区块卸载由 [VirtualEntityHub] 统一摘除
 * （创建时经 [RotationVirtualSupport.createChunkBoundItem] 绑定区块）。
 *
 * 发包量：每帧只发改动的分量。旋转层的 translation / scale / rightRotation 在帧间恒定，
 * 所以每帧只有 `leftRotation`（外加一次插值起点重同步）会被下发，见
 * `RotationDisplayPacketShapeTest`。
 * 注意"内插起点重同步"是一个**独立字段**（`INTERP_START`，约 6 字节），它每帧都要重发一次
 * ——客户端只在收到该字段时才重开插值窗口（见 [RotationDisplayHandle.restartInterpolation]）。
 * 因此"角度没变"时仍会有一个只含该字段的小包，这与真实实体每帧写一次
 * `setInterpolationDelay(0)` 的行为逐字等价。
 *
 * ## 几何口径（必须和 模型 / CE 的 `display_transform: none` 完全一致）
 *
 * Minecraft 的方块模型元素坐标是 **0..16 像素 = 1 格**。`ItemDisplayTransform.NONE`
 * 走 `ItemTransform.NO_TRANSFORM.apply(...)`：渲染前 `PoseStack.translate(-0.5, -0.5, -0.5)`，
 * 因此 0..16 像素会映射到**实体位置 ± 0.5 格**（模型像素 8 = 实体位置）。
 * 注意：`Transformation.scale` 只负责额外的实体缩放，不会替方块模型做 /16；
 * `/16` 是客户端烘焙方块模型（`ItemQuads`）时已经完成的。
 *
 * 所以：
 * - `cogwheel_spin.json` 的坐标必须是 `bbmodel + 8`（0..16 体系），由
 *   `tools/extract_spin_model.py` 保证；
 * - `renderTranslation` 必须为 `(0,0,0)`、`renderScale` 必须为 `(1,1,1)`；
 * - 实体必须放在**方块中心** `(x+0.5, y+0.5+yOffset, z+0.5)`，
 *   这样模型像素 0..16 恰好覆盖方块格 `[x,x+1] × [y,y+1] × [z,z+1]`。
 *
 * 若改成放在方块最小角 `(x,y,z)` 而不动模型，模型会整体向 -0.5 格偏移；若把模型坐标
 * 减 8 又不改实体位置，模型会缩小/落到方块下方半格。两者都不是正确做法。
 * 对应测试见 `SpinLayerGeometryTest`。
 *
 * 线程：生成、改变换、移除都经 [RegionDispatcher] 派发到该方块所属区域线程，
 * 公开方法可在任意线程调用。
 *
 * @author linmumua
 */
class SpinLayerDisplay private constructor(
    /** 标识（`<ceId>@x,y,z`），只用于日志与诊断。 */
    val key: String,
    private val plugin: Plugin,
    private val logger: Logger,
    private val world: World,
    /** 实体位置：方块中心（含 yOffset）。Folia 下不能读 `entity.location`，这里保存副本。 */
    val location: Location,
    /** 锚点自转轴（仅用于日志；真正的固定朝向由 [clip] 决定）。 */
    private val axis: SpinAxis,
    /** 锚点 clip 名（`spin` / `spin_x` / `spin_neg_x` …），决定模型的固定朝向。 */
    private val clip: String,
    private val itemStack: ItemStack,
    private val viewRange: Float,
    private val brightness: Display.Brightness?,
    /**
     * 轴向放大倍数（第 3 步 A 合并段用）：合并模型 `_spin_xN` 在轴向压缩了 1/N，实体把它放大 N 倍还原。
     * 缩放作用在模型局部坐标、先于 baseRotation，绕局部 Y 自转与沿局部 Y 缩放可交换，故不变形。
     * 单件 = 1（逐字等于旧行为）。
     */
    private val axialScale: Int = 1,
    /**
     * 生成时的初始自转角（度）。合并 / 拆段重建实体时传入成员当前已显示的角，新实体首帧就落在
     * 该角上，不会从 0° 甩回来（条件 6「重新分组后角度连续」）。默认 0 = 旧行为。
     */
    private val initialAngleDegrees: Double = 0.0,
    /**
     * 固定朝向覆盖：非 null 时替代 [baseRotationForClip]。用于按 Create 原生方块坐标制作、
     * 不随 clip 旋转的静态层（压机压头、转速控制器支架）。默认 null = 旧行为。
     */
    private val baseRotationOverride: Quaternionf? = null,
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
     *
     * 虚拟实体为 `false`（setter 是纯内存写，发包由 hub 派发到玩家线程），
     * 真实实体与「尚未生成」为 `true`。ticker 据此省掉不必要的区域调度。
     */
    val needsRegionThread: Boolean get() = handle?.needsRegionThread ?: true

    @Volatile
    private var removed = false

    @Volatile
    private var dead = false

    @Volatile
    private var spawnFailures = 0

    /** ticker 每 2 tick 写入后投递 [tickTask]，任务里读它（省掉每 2 tick 新建 Runnable）。 */
    @Volatile
    internal var pendingAngle: Double = 0.0

    /**
     * 与 [pendingAngle] 同一帧的有效转速（RPM，恒取绝对值）。
     *
     * [updateAngle] 用它算本次下发的插值时长；ticker 也用它算前视量，
     * 两个值必须来自同一个 `multiplier` 快照，否则目标角与插值终点会错位。
     */
    @Volatile
    internal var pendingRpm: Double = 0.0

    /**
     * 与 [pendingAngle] 同一帧的插值时长（tick）。
     *
     * 由 ticker 按「转速 + 距离 LOD」算好（见 [lodInterpolationTicksFor]），且必须等于该帧的前视量；
     * ≤ 0 表示未设置，[updateAngle] 退回按 [pendingRpm] 算 [interpolationTicksFor]。
     */
    @Volatile
    internal var pendingInterpolationTicks: Int = 0

    /**
     * 已经写进实体的插值时长（tick）。
     *
     * 只在数值变化时才 `setInterpolationDuration`：避免每 2 tick 重复写一条数值相同的 metadata，
     * 也避免在速度稳定时反复打断客户端正在进行的插值。
     */
    @Volatile
    private var appliedInterpolationTicks: Int = INTERPOLATION_DURATION_TICKS

    /** 复用的每 2 tick 任务：只在 display 所属区域线程上跑。 */
    internal val tickTask: Runnable = Runnable {
        val ticks = pendingInterpolationTicks
        updateAngle(pendingAngle, pendingRpm, if (ticks > 0) ticks else interpolationTicksFor(pendingRpm))
    }

    /** 是否已失效（被移除、生成失败放弃、或实体被外力清掉）。 */
    val isDead: Boolean get() = removed || dead

    /** 基座旋转：把模型局部 +Y 摆到目标轴向（与 模型的 root 骨骼一致）。 */
    private val baseRotation: Quaternionf = baseRotationOverride?.let { Quaternionf(it) } ?: baseRotationForClip(clip, axis)

    /** 复用对象，避免每 2 tick 分配（10Hz × 每个旋转层）。 */
    private val spinRotation = Quaternionf()
    private val renderRotation = Quaternionf()
    private val renderTranslation = Vector3f(RENDER_TRANSLATION, RENDER_TRANSLATION, RENDER_TRANSLATION)
    /**
     * 渲染缩放：默认 1:1；个别件的模型为装进可信坐标范围做过局部压缩，这里按 ceId 还原
     * （见 [modelScaleFor]）。Transformation 的 scale 作用在 leftRotation 之前，即模型局部坐标系，
     * 对绕局部 Y 对称的 XZ 缩放与自转可交换，所以不随 clip 朝向变化。
     */
    private val renderScale = modelScaleFor(ceIdOfKey(key)).also { it.y *= axialScale.toFloat() }
    private val renderRightRotation = Quaternionf()

    /** 永久移除该展示实体；可重复调用。虚拟实体直接发销毁包，真实实体派发到区域线程。 */
    fun remove() {
        if (removed) return
        removed = true
        val h = handle ?: return
        handle = null
        runCatching { h.remove() }
    }

    /**
     * 把角度写进实体变换。**只允许在 [location] 所属区域线程上调用**（ticker 负责）。
     *
     * 插值时长按本次帧的 [rpm] 动态算（见 [interpolationTicksFor]），并且只在数值变化时
     * 才写 metadata：稳定转速下不会每 2 tick 重复下发同一个 duration；变速时只改时长，
     * 不重置目标角，画面从当前姿态继续插值，不会跳变。
     *
     * @param angleDegrees 要显示的绕轴角度（度，已含 mesh 相位）
     * @param rpm 该件当前实际转速（RPM，取绝对值）；0 / 非有限值按最慢档处理
     * @param interpolationTicks 本帧插值时长；默认按 [rpm] 算，ticker 传入含距离 LOD 的值
     */
    fun updateAngle(angleDegrees: Double, rpm: Double = 0.0, interpolationTicks: Int = interpolationTicksFor(rpm)) {
        if (removed) return
        val h = handle ?: return
        if (!h.isValid) {
            // 区块卸载 / 被别的插件清掉（真实实体）；虚拟实体只有被 remove 才失效。
            handle = null
            dead = true
            return
        }
        // 动态插值时长（参数默认 interpolationTicksFor(rpm)；ticker 传入含 LOD 的值，已保证单段 < 180°）。
        if (interpolationTicks != appliedInterpolationTicks) {
            h.setInterpolationDuration(interpolationTicks)
            appliedInterpolationTicks = interpolationTicks
        }
        // 只转模型本身，位移与缩放保持不变；先摆正 root（局部 Y → 目标轴），再绕局部 Y 转。
        spinRotation.rotationY(Math.toRadians(SpinMath.normalize(angleDegrees)).toFloat())
        renderRotation.set(baseRotation).mul(spinRotation)
        // 与 SpinDisplay 同一坑：客户端插值时钟只在 delay 字段同步时刷新。
        // 只写 transformation 不重设 delay，进度会一直钳在 1.0，画面变成一跳一跳的台阶。
        // 虚拟实体那侧由 handle 额外把该槽位标脏（setter 会去重，光赋值不够）。
        h.restartInterpolation()
        // B7 结论：Bukkit 的 Transformation **无法安全复用**。它只有 getter、没有 setter，
        // 构造时把四个 JOML 分量深拷贝进 final 字段；若缓存同一个实例并改 getLeftRotation()，
        // Paper 的脏检查会把"同一个对象"当成未变化，可能跳过 metadata 发包（视觉上齿轮卡住）。
        // 所以这里每帧新建是 API 约束下的唯一稳妥做法（每层每 2 tick 一个小对象，可接受）。
        h.setTransformation(
            Transformation(
                renderTranslation,
                renderRotation,
                renderScale,
                renderRightRotation,
            ),
        )
    }

    /**
     * 只改平移、保留生成时的旋转与缩放（机械手静态层"手 + 杆"沿世界方向位移用）。
     *
     * @return 是否真的写到了实体（尚未生成 / 已失效时 false，调用方下次重试）
     */
    fun applyHandOffset(dx: Float, dy: Float, dz: Float, interpolationTicks: Int): Boolean {
        if (removed) return false
        val h = handle ?: return false
        val t = h.transformation ?: return false
        h.setInterpolationDuration(interpolationTicks)
        h.restartInterpolation()
        h.setTransformation(Transformation(Vector3f(dx, dy, dz), t.leftRotation, t.scale, t.rightRotation))
        return true
    }

    /** 对单个玩家展示（`isVisibleByDefault = false` 时必需）。任意线程可调用，失败静默降级。 */
    fun showTo(player: Player) {
        val h = handle ?: return
        h.showTo(player)
    }

    /** 对附近玩家展示一次（生成后调用；之后由 ticker 的周期性 show 兜住新进视野玩家）。 */
    fun showNearby() {
        val h = handle ?: return
        h.showNearby()
    }

    override fun toString(): String = "SpinLayerDisplay($key $axis/$clip)"

    /**
     * 虚拟实体的外观设置。
     *
     * 原先还有一份 `configure(d: ItemDisplay)` 用于真实实体降级路径；该路径已按
     * 「本插件展示范围零真实 Display」的要求移除。
     */
    private fun configureVirtual(d: VirtualDisplay) {
        // 纯诊断标注：本实体是"齿轮/旋转显示"生产者，供有界的「生产者 × 指标」矩阵归因。
        // 不进包内容、不标脏、不影响任何发送判定（见 VirtualDisplay.producer）。
        // 旋转层走逐帧直写变换、没有 PacketFrameCommitter 的结构 id 可回填，所以必须在这里显式标。
        d.producer = VirtualProducer.GEAR
        d.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
        d.billboard = Display.Billboard.FIXED
        d.viewRange = viewRange
        d.brightness = brightness
        d.interpolationDuration = INTERPOLATION_DURATION_TICKS
        appliedInterpolationTicks = INTERPOLATION_DURATION_TICKS
        d.interpolationDelay = 0
        d.teleportDuration = 0
        val initialRotation = Quaternionf(baseRotation)
            .mul(Quaternionf().rotationY(Math.toRadians(SpinMath.normalize(initialAngleDegrees)).toFloat()))
        d.transformation = Transformation(
            renderTranslation,
            initialRotation,
            renderScale,
            renderRightRotation,
        )
    }

    private fun spawnNow() {
        if (removed || dead || handle != null) return
        if (spawnFailures >= MAX_SPAWN_ATTEMPTS) {
            dead = true
            return
        }
        // 唯一路径：纯发包虚拟实体（服务端不存在实体，省开销 + 不被 /kill 清掉）。
        // 创建与配置都是纯内存写，任意线程可调用，因此不需要区域派发。
        val display = RotationVirtualSupport.createChunkBoundItem(world, location, itemStack, "spinlayer") {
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
                "[spinlayer] 旋转层 $key 连续 $MAX_SPAWN_ATTEMPTS 次无法创建发包实体，已放弃" +
                    "（原因：${VirtualEntityHub.unavailableReason ?: "未知"}）",
            )
        } else {
            logger.fine("[spinlayer] $key 发包实体创建失败($spawnFailures)：${VirtualEntityHub.unavailableReason ?: "未知"}")
        }
    }

    companion object {

        /**
         * 插值时长上限（tick，也是生成时的初始值）。**可调常量**：改这一个值即可整体调节
         * "服务端发包频率 / 变速滞后"的取舍。
         *
         * 历史：6 → 16 → 60。为什么继续抬高到 60：
         * - 客户端在插值窗口内连续补间，窗口越长，维持同样平滑所需的服务端更新越少
         *   （更新间隔 = 本值 / 2）。旧上限 16 把 4 RPM 水车（公式本会给 ~125 tick）卡死在 16，
         *   等于白发约 8 倍包；抬到 60 后 4 RPM 的插值/间隔变成 60/30，每秒包数从 2.5 降到 0.67；
         * - 抬上限**不会**破坏"单段角位移 < 180°"：公式本身以 150° 为目标
         *   （`duration = floor(150 / (0.3·rpm))`），只要 rpm 落在"被上限截断"的区间
         *   （`rpm < 500/60 ≈ 8.33`），其单段角位移恒 `< 60 × 0.3 × 8.33 = 150°`；
         * - 代价：变速时画面最多滞后约 `60 tick = 3 秒` 才完全跟上新转速（匀速时无影响）。
         *   慢速件（水车等）滞后可接受，快速件的插值时长仍由公式压到 2~3 tick，不受此上限影响。
         *
         * 该常量同时被 [com.linmumua.mucreate.model.TrackerRegistry.freezeDriveForConflict]
         * 复用为"冲突冻结前视量"（`retime(0, now + 本值)`）。两者必须同源：旋转层把目标角前视到
         * `now + interpolationTicksFor(rpm)`（≤ 本值），冲突冻结必须冻结在同一个前视时刻，
         * 否则慢速件卡死瞬间会回跳。改动本值会同步影响冻结时机，属预期耦合。
         */
        const val INTERPOLATION_DURATION_TICKS: Int = 60

        /**
         * 旋转层可见半径（格）：32。
         *
         * 为什么从 64 降到 32：接管件最大的大水车外径约 3 格，32 格外在默认 FOV 下只占十几个像素，
         * 齿面转动已看不清；64 格时可见面积是 32 格的 4 倍，被追踪/更新的层数也约是 4 倍。
         * [showNearby] 的 show 半径、[VIEW_RANGE_MULTIPLIER] 与 `SpinLayerTicker` 的"有人观看"判定
         * 必须用同一个值，否则会出现"看得见却停更"或"停更了还被追踪"的错位。
         */
        const val VIEW_RADIUS_BLOCKS: Double = 32.0

        /**
         * 实体 `viewRange` 倍率：原版 1.0 对应 64 格，所以 32 格 = 0.5。
         * （服务器 `entity-tracking-range` / 客户端实体距离缩放仍会再乘一次，这里只负责不超过 32 格。）
         */
        const val VIEW_RANGE_MULTIPLIER: Float = (VIEW_RADIUS_BLOCKS / 64.0).toFloat()

        /** ticker 更新间隔：2 tick = 100ms。 */
        const val UPDATE_INTERVAL_TICKS: Long = 2L

        /**
         * 视觉转速「直通上限」（RPM）：实际转速 ≤ 它时，视觉转速 = 实际转速（`rateScale = 1`），
         * 即「画面上看到的就是设定/求解转速」。
         *
         * ## 根因修复记录（creative_motor 轴恒慢）
         *
         * 旧实现把 ≥128 RPM（高速解耦档）、且 > 64 RPM 的件**硬钳到 64 RPM**（旧 `VISUAL_RPM_CAP = 64`）。
         * 后果（均为纯数值推演）：
         * - 128 / 160 / 200 / 256 RPM 在画面上**全部显示成 64 RPM（19.2°/tick）**，彼此无法区分；
         * - 127 RPM（38.1°/tick）跨到 128 RPM 时反而**骤降到 19.2°/tick**（越调越慢）；
         * - 创造马达允许的 1..256 RPM，一旦越过 ~64 RPM（更明显的是越过 128）就再也不会更快
         *   —— 这就是"不管调到多少 RPM 看起来都很慢"。
         *
         * 它与"RPM→度/tick 换算错误""马达没读 ValueBoxStore"都无关：30 RPM = 9°/tick 正确，
         * 求解时 `ValueBoxStore.rpm` 也确实进了 `appliedMultiplier`（= rpm/30）。
         * 真正原因是这条硬钳造成的**平台 + 断崖**。
         *
         * 现在改为**直通**：只要实际转速不超过 [SAFE_VISUAL_RPM] 就按真实转速显示。
         * 取 256 = 默认 `max-rotation-speed`：此时每 tick 76.8°（256×0.3），
         * `interpolationTicksFor(256) = 2`，单段 `2 × 76.8 = 153.6° < 180°`，四元数最短路径安全，
         * 因此 64~256 RPM 的每一档都**无需降速**即可被区分。
         */
        const val SAFE_VISUAL_RPM: Double = 256.0

        /**
         * 视觉转速「软上限」（RPM）：仅当服主把 `max-rotation-speed` 调到 [SAFE_VISUAL_RPM] 以上、
         * 实际转速超界时才启用**单调压缩**——视觉转速随实际转速严格递增、但渐近于本值，
         * 既保证「不同转速仍能明显区分」，又保证 `interpolationTicksFor` 的单段角位移恒 < 180°。
         *
         * 取 288：`interpolationTicksFor(288) = 2`，单段 `2 × 0.3 × 288 = 172.8° < 180°`。
         * 该曲线在 [SAFE_VISUAL_RPM] 处与恒等映射 C1 连续（导数同为 1），不产生可见跳变。
         */
        const val MAX_VISUAL_RPM: Double = 288.0

        /**
         * 纯函数：把**实际转速**映射成**视觉转速**（RPM，幅值域）。
         *
         * - `rpm ≤ [SAFE_VISUAL_RPM]`：恒等——视觉转速 = 实际转速（比例显示，修复"恒慢"）；
         * - `rpm > [SAFE_VISUAL_RPM]`：`SAFE + span·(1 − e^{−(rpm−SAFE)/span})`，`span = MAX − SAFE`。
         *   严格单调递增、渐近 [MAX_VISUAL_RPM]、在 SAFE 处 C1 连续（导数同为 1）。
         *
         * 非有限 / 非正输入原样返回（0 表示停转，由调用方走停转冻结分支）。
         */
        internal fun visualRpmFor(rpm: Double): Double {
            if (!rpm.isFinite() || rpm <= 0.0) return rpm
            if (rpm <= SAFE_VISUAL_RPM) return rpm
            val span = MAX_VISUAL_RPM - SAFE_VISUAL_RPM
            return SAFE_VISUAL_RPM + span * (1.0 - kotlin.math.exp(-(rpm - SAFE_VISUAL_RPM) / span))
        }

        /**
         * 纯函数：视觉降速的**角速度缩放系数**（`0..1`，1 = 按真实转速显示）。
         *
         * 返回 `visualRpmFor(rpm) / rpm`：对默认上限（≤256 RPM）恒为 1.0（**完全不降速**）；
         * 仅当服主把上限调到 [SAFE_VISUAL_RPM] 以上时才略小于 1，且随转速**严格单调**
         * 趋近一个既仍可区分、又不混叠的视觉转速。它只缩放驱动里随时间增长的分量
         * （见 `Drive.scaledRawAngleAt`），`phase` / `offset` / 真实 `clock` 全部不动，
         * 因此同网相位、变速续走、不跳 0° 均保持不变。
         *
         * @param rpm 该层实际转速幅值（RPM，取绝对值）
         * @param highSpeed 该层所在网络本次是否处于高速解耦档（仅诊断用；映射本身只依赖 [rpm]）
         */
        @Suppress("UNUSED_PARAMETER")
        internal fun visualRateScaleFor(rpm: Double, highSpeed: Boolean): Double {
            if (!rpm.isFinite() || rpm <= 0.0) return 1.0
            return visualRpmFor(rpm) / rpm
        }

        /**
         * 插值时长下限：2 tick。
         *
         * 与 [UPDATE_INTERVAL_TICKS] 相等——更新间隔本身已是 2 tick，再短没有意义；
         * 同时它也是默认 256 RPM 上限下保证单段角位移 < 180° 的最后一道闸门。
         */
        const val MIN_INTERPOLATION_TICKS: Int = 2

        /** 单段插值的角度安全目标：150°（180° 四元数歧义线再留 30° 余量）。 */
        private const val MAX_INTERPOLATION_SEGMENT_DEGREES: Double = 150.0

        /**
         * 每 RPM 每 tick 转过的角度：30 RPM = 9°/tick，所以 1 RPM = 0.3°/tick。
         *
         * 与 [com.linmumua.mucreate.model.RotationDrive.DEGREES_PER_TICK_AT_1X]（9°）
         * 和 [com.linmumua.mucreate.gear.GearKinematics.SPIN_CLIP_RPM]（30）同源。
         */
        private const val DEGREES_PER_TICK_PER_RPM: Double = 0.3

        /**
         * 纯函数：按该件实际转速算客户端插值时长（MC tick）。
         *
         * 四元数插值走最短路径：两次目标姿态的角差一旦达到 180°，客户端无法判断方向，
         * 画面会抽一下。因此单段角位移必须显著小于 180°，这里按 **150°** 反推：
         *
         * ```
         * 1 tick 转角 = rpm × 9 / 30 = 0.3 × rpm（度）
         * duration    = floor(150 / (0.3 × rpm))
         * 再钳到 [2, INTERPOLATION_DURATION_TICKS = 60]
         * ```
         *
         * 为什么下限是 2：插值时长必须 ≥ 2 × 更新间隔（更新间隔最短 1 tick），
         * 否则两包之间会出现「早就插值完、等下一包」的静止空档。
         * 为什么上限是 60：见 [INTERPOLATION_DURATION_TICKS]；只有 `rpm < 500/16 ≈ 31.25` 的件
         * 会因上限从 16 抬到 60 而变化，更快的件结果与旧实现逐位相同。
         *
         * 验算（间隔 = [updateIntervalTicksFor] = 插值/2；每秒包数 = 20 / 间隔；单段 = 插值 × 0.3 × rpm）：
         *
         * | RPM | 改前 插值/间隔/包每秒 | 改后 插值/间隔/包每秒 | 改后单段角 |
         * |-----|----------------------|----------------------|-----------|
         * |   4 | 16 / 8 / 2.50        | 60 / 30 / 0.67       |  72.0°    |
         * |   8 | 16 / 8 / 2.50        | 60 / 30 / 0.67       | 144.0°    |
         * |  32 | 15 / 7 / 2.86        | 15 / 7 / 2.86        | 144.0°    |
         * |  64 |  7 / 3 / 6.67        |  7 / 3 / 6.67        | 134.4°    |
         * | 128 |  3 / 1 / 20          |  3 / 1 / 20          | 115.2°    |
         * | 256 |  2 / 1 / 20          |  2 / 1 / 20          | 153.6°    |
         *
         * 256 RPM 时公式值 1 被下限抬到 2，单段 153.6° 略超 150° 目标，但仍 < 180°。
         * 注意：默认 `max-rotation-speed = 256` 时可保证安全；若服主把上限调到
         * 300 RPM 以上，2 tick 的单段角位移会超过 180°。
         *
         * @param rpm 该件当前实际转速（RPM）；0、负数、NaN、Infinity 均按上限 60 tick 处理
         */
        internal fun interpolationTicksFor(rpm: Double): Int {
            if (!rpm.isFinite() || rpm <= 0.0) return INTERPOLATION_DURATION_TICKS
            // 单段角位移必须 ≤ MAX_INTERPOLATION_SEGMENT_DEGREES（150°），否则四元数走最短路径反向。
            val raw = Math.floor(MAX_INTERPOLATION_SEGMENT_DEGREES / (DEGREES_PER_TICK_PER_RPM * rpm)).toInt()
            // 下限必须是 MIN_INTERPOLATION_TICKS：它同时是"相对更新间隔的余量"，
            // 若插值时长被压到等于更新间隔，就回到了 模型 那种零余量状态
            // （定时器任何抖动都会变成可见顿挫）。
            return raw.coerceIn(MIN_INTERPOLATION_TICKS, INTERPOLATION_DURATION_TICKS)
        }

        /**
         * 该转速下需要的**更新间隔**（tick，1..30，= 插值时长 / 2）。
         *
         * 为什么更新间隔也要动态：插值时长同时受两个约束——
         * 1. 必须是更新间隔的 2 倍以上（留余量吸收定时器抖动）；
         * 2. 单段角位移 `duration × 0.3 × rpm` 必须 < 180°。
         * 高转速下 (2) 把 duration 压到 2 tick，于是 (1) 要求更新间隔 ≤ 1 tick。
         * 固定 2 tick 更新会让 256 RPM 变成"2 tick 插值 + 2 tick 更新"的零余量状态。
         */
        internal fun updateIntervalTicksFor(rpm: Double): Long {
            if (!rpm.isFinite() || rpm <= 0.0) return UPDATE_INTERVAL_TICKS
            val duration = interpolationTicksFor(rpm)
            // 至少留 2 倍余量：更新间隔 ≤ duration / 2。
            return (duration / 2).coerceAtLeast(1).toLong()
        }

        /** 固定全亮亮度：防止透明方块下的旋转层发黑。 */
        @JvmField
        val FULL_BRIGHT: Display.Brightness = Display.Brightness(15, 15)

        /** 连续生成失败多少次后放弃（区块长期未加载时常走这条）。 */
        private const val MAX_SPAWN_ATTEMPTS = 5

        /** 方块模型 1 格 = 16 像素（Minecraft 模型坐标的固定口径）。 */
        const val MODEL_PIXELS_PER_BLOCK: Double = 16.0

        /** 方块模型包围盒中心在模型像素坐标中的位置（0..16 的中心）。 */
        const val MODEL_CENTER_PIXEL: Double = 8.0

        /** 旋转层实体平移：模型自身已按 0..16 对齐，实体放在方块中心，不需要额外偏移。 */
        const val RENDER_TRANSLATION: Float = 0f

        /** 旋转层实体缩放：1 格 = 16 像素，绝不能在这里再除以 16。 */
        const val RENDER_SCALE: Float = 1f

        /**
         * 大水车模型在 XZ 方向的建模压缩比，必须与 `tools/wheel_spin_geometry.py` 的
         * `LARGE_WHEEL_XZ_SCALE` 一致：真实外径约 75 像素，超出方块模型可信范围 [-16,32]，
         * 所以模型按 0.64 压进 48 像素，再由展示缩放 1/0.64 = 1.5625 还原成约 3 格外径。
         */
        const val LARGE_WATER_WHEEL_XZ_SCALE: Float = 0.64f

        /** key 形如 `<ceId>@x,y,z`，取 `@` 前的 ceId；不含 `@` 时整串视为 ceId。 */
        internal fun ceIdOfKey(key: String): String = key.substringBefore('@')

        /** 按 ceId 取模型局部缩放；只有大水车放大 XZ，其余保持 [RENDER_SCALE]。 */
        internal fun modelScaleFor(ceId: String): Vector3f = when (ceId) {
            "large_water_wheel" -> Vector3f(1f / LARGE_WATER_WHEEL_XZ_SCALE, RENDER_SCALE, 1f / LARGE_WATER_WHEEL_XZ_SCALE)
            else -> Vector3f(RENDER_SCALE, RENDER_SCALE, RENDER_SCALE)
        }

        /**
         * 方块格 → 旋转层实体中心（纯函数，单测钉住）。
         *
         * `ItemDisplayTransform.NONE` 的 `ItemTransform.NO_TRANSFORM` 会先平移 -0.5：
         * 模型 0..16 像素相对于实体是 -0.5..+0.5 格，所以实体放在方块中心时，
         * 模型正好覆盖 `[x,x+1] × [y,y+1] × [z,z+1]`。
         */
        internal fun entityCenter(x: Int, y: Int, z: Int, yOffset: Double = 0.0): Triple<Double, Double, Double> =
            Triple(x + 0.5, y + 0.5 + yOffset, z + 0.5)

        /**
         * 方块模型像素坐标 → 相对方块最小角的世界偏移（纯函数，单测钉住）。
         *
         * 例：像素 `(8,8,8)` → `(0.5,0.5,0.5)`（方块中心）；`(0,0,0)` → `(0,0,0)`；
         * `(16,16,16)` → `(1,1,1)`。这与 `ItemDisplay` 的 `NO_TRANSFORM` -0.5 平移等价。
         */
        internal fun modelPixelToBlockOffset(px: Double, py: Double, pz: Double): Triple<Double, Double, Double> =
            Triple(px / MODEL_PIXELS_PER_BLOCK, py / MODEL_PIXELS_PER_BLOCK, pz / MODEL_PIXELS_PER_BLOCK)

        /**
         * 生成一个旋转层展示实体。
         *
         * @param world 目标世界
         * @param x/y/z 方块整数坐标（实体落在方块中心）
         * @param item 展示物品（调用方负责补 `minecraft:item_model`）
         * @param axis 自转轴（由 [com.linmumua.mucreate.gear.GearAxis] 转换而来）
         * @param clip 锚点 clip 名；决定模型局部 +Y 到世界方向的固定旋转
         * @param key 标识（`<ceId>@x,y,z`），只用于日志与诊断
         * @param yOffset 竖直修正（格，与 AnimationAnchor.yOffset 同口径）
         * @param viewRange 可见距离倍率（1.0 = 原版 64 格）；默认 [VIEW_RANGE_MULTIPLIER] = 32 格
         * @param brightness 亮度；默认 null = 跟随世界光照
         * @return 句柄；世界无效或物品为空时返回 null
         */
        fun spawn(
            world: World,
            x: Int,
            y: Int,
            z: Int,
            item: ItemStack,
            axis: SpinAxis,
            clip: String = "spin",
            key: String = "spin@$x,$y,$z",
            yOffset: Double = 0.0,
            viewRange: Float = VIEW_RANGE_MULTIPLIER,
            brightness: Display.Brightness? = null,
            axialScale: Int = 1,
            initialAngleDegrees: Double = 0.0,
            baseRotationOverride: Quaternionf? = null,
        ): SpinLayerDisplay? {
            if (item.type.isAir) return null
            val (cx, cy, cz) = entityCenter(x, y, z, yOffset)
            return spawnAtCenter(
                world = world, cx = cx, cy = cy, cz = cz, item = item, axis = axis,
                clip = clip, key = key, viewRange = viewRange, brightness = brightness, axialScale = axialScale,
                initialAngleDegrees = initialAngleDegrees,
                baseRotationOverride = baseRotationOverride,
            )
        }

        /**
         * 在**任意世界中心**生成一个旋转层（第 3 步 A 合并段用：实体放在整段中心，而非单个方块中心）。
         * 其余语义与 [spawn] 相同；[axialScale] > 1 时对局部 Y（轴向）放大，配合 `_spin_xN` 压缩模型还原整段。
         */
        fun spawnAtCenter(
            world: World,
            cx: Double,
            cy: Double,
            cz: Double,
            item: ItemStack,
            axis: SpinAxis,
            clip: String,
            key: String,
            viewRange: Float = VIEW_RANGE_MULTIPLIER,
            brightness: Display.Brightness? = null,
            axialScale: Int = 1,
            initialAngleDegrees: Double = 0.0,
            baseRotationOverride: Quaternionf? = null,
        ): SpinLayerDisplay? {
            if (item.type.isAir) return null
            val plugin = runCatching { MuCreatePlugin.plugin }.getOrNull() ?: return null
            val display = SpinLayerDisplay(
                key = key,
                plugin = plugin,
                logger = plugin.logger,
                world = world,
                location = Location(world, cx, cy, cz, 0f, 0f),
                axis = axis,
                clip = clip,
                itemStack = item.clone().also { it.amount = 1 },
                viewRange = viewRange,
                brightness = brightness,
                axialScale = axialScale,
                initialAngleDegrees = initialAngleDegrees,
                baseRotationOverride = baseRotationOverride,
            )
            display.spawnNow()
            return display
        }

        /**
         * 按 clip 名取模型局部 +Y 到世界方向的固定旋转，与 `tools/merge_gear_axes.py` /
         * `tools/gen_hand_crank.py` 的 root 旋转一致：
         * - Y：单位；
         * - X：绕 Z +90°（+Y → -X，clip 里的方向符号会补 -1）；
         * - Z：绕 X +90°（+Y → +Z）。
         *
         * 单向件（曲柄）还有三个反向 clip：`spin_up`（X 180°）、`spin_neg_x`（Z -90°）、
         * `spin_neg_z`（X -90°），必须按 clip 而不是只看轴向，否则挂顶/贴西墙/贴南墙的
         * 模型会翻反。
         *
         * 单测可直接验证各基向量映射（见 `SpinLayerMathTest`）。
         */
        internal fun baseRotationForClip(clip: String, axis: SpinAxis): Quaternionf = when (clip.lowercase()) {
            // `spin` 是默认 clip；旧锚点可能用 `_x` / `_z` 模型名承载轴向（clip 仍是 spin），
            // 所以这里回落到 axis，不能无脑当 Y。
            "spin" -> baseRotationFor(axis)
            "spin_up" -> Quaternionf().rotationX(Math.toRadians(180.0).toFloat())
            "spin_x" -> Quaternionf().rotationZ(Math.toRadians(90.0).toFloat())
            "spin_neg_x" -> Quaternionf().rotationZ(Math.toRadians(-90.0).toFloat())
            "spin_z" -> Quaternionf().rotationX(Math.toRadians(90.0).toFloat())
            "spin_neg_z" -> Quaternionf().rotationX(Math.toRadians(-90.0).toFloat())
            else -> baseRotationFor(axis)
        }

        /** 轴向 → 固定旋转（普通三轴件；单向件请用 [baseRotationForClip]）。 */
        internal fun baseRotationFor(axis: SpinAxis): Quaternionf = when (axis) {
            SpinAxis.Y -> Quaternionf()
            SpinAxis.X -> Quaternionf().rotationZ(Math.toRadians(90.0).toFloat())
            SpinAxis.Z -> Quaternionf().rotationX(Math.toRadians(90.0).toFloat())
        }
    }
}
