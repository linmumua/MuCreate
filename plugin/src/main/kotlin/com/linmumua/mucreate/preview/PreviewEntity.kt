package com.linmumua.mucreate.preview

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.sail.SailPose
import com.linmumua.mucreate.virtual.VirtualDisplay
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.UUID

/**
 * 放置预览的目标状态。
 *
 * 用 data class 而非可变对象：`tick` 靠**值相等**判断"目标没变"，
 * 值相等就只更新呼吸动画，不碰实体位置、不重设物品 —— 与 [com.linmumua.mucreate.placement.PlacementGuide]
 * 的 ArrowState 同一思路，避免每 tick 重建实体或重复写 transformation。
 *
 * 参与相等性的字段就是"会改变预览外观"的全部因素：
 * - 坐标：落点方块；
 * - [ceId]：换了同格但不同模型（例如 cogwheel → andesite_encased_cogwheel）要换物品模型；
 * - [axis]：朝向（自转轴）决定模型旋转。
 *
 * @author linmumua
 */
data class PreviewState(
    val world: String,
    val x: Int,
    val y: Int,
    val z: Int,
    /** 该方块的 CE id（不含 `create:` 命名空间），用于取物品模型。 */
    val ceId: String,
    /**
     * 自转轴；非传动件恒为 [GearAxis.Y]（不做朝向旋转）。
     *
     * 传动件的值**只能来自** [com.linmumua.mucreate.placement.PlacementHelper.resolve]，
     * 见 [toPreviewState]。
     */
    val axis: GearAxis,
    /**
     * CE 实际会生成的展示元素姿态；null 时退回旧口径（格子中心 + 按轴旋转）。
     * 取自 [com.linmumua.mucreate.placement.FurniturePlacementPlan.pose] 与 CE 家具配置，
     * 与 CE 放出来的外壳同一套计算。
     */
    val pose: ElementPose? = null,
    /**
     * 啮合相位（度，绕 [axis] 的静止齿角），由 [com.linmumua.mucreate.model.RotationDrive.meshPhase]
     * 按**目标格坐标**算出，与真实放置后齿轮的静止姿态一致。
     *
     * 为什么预览也要它：旁边已经立着一颗齿轮时，预览的那颗若停在"齿对齿"的相位上，
     * 看上去就是插不进、没啮合。加上这半齿错位，预览的齿与邻齿正好交错，观感与放置结果一致。
     * 非齿轮（传动杆 / 机器 / 家具）恒为 0。
     */
    val phase: Float = 0f,
    /**
     * 帆的展示姿态；非帆恒为 null。
     *
     * 帆不能走 [axis] / [phase] 那条通用路径：帆模型的原点不在帆布上，只靠"绕轴转 90°"
     * 必然差半格。取值来自 **A4 的唯一姿态权威** [SailPose.of]（静态展示、预览、风车装配共用），
     * 本包不另存一份解算 —— 两套推导正是"预览看着对、放下差半格"的来源。
     */
    val sail: SailPose.Pose? = null,
) {

    /**
     * 预览实体的世界坐标。
     *
     * - 有 [pose]：CE 元素的实体位置（原点 + 按 yaw 旋转后的元素 position）；
     * - 其余（含帆）：方块几何中心 `(x+0.5, y+0.5, z+0.5)`。帆的偏移不在这里，
     *   而是由 [translation] 承担 —— 因为 Display 的平移是**世界空间**的，
     *   把它放这里会让"缩放中心"跟着格子中心以外的东西走。
     *
     * 呼吸缩放不漂移：Display 的变换是 `T·R·S`，模型以自身原点为中心缩放，平移 T 不随缩放变。
     *
     * @return 世界不存在时返回 null
     */
    fun location(): Location? {
        val world = Bukkit.getWorld(world) ?: return null
        val p = pose ?: return Location(world, x + 0.5, y + 0.5, z + 0.5)
        return Location(world, p.x, p.y, p.z, p.yaw, 0f)
    }

    /** 实体变换里的平移。帆取几何解算值（见 [SailPose]）。 */
    fun translation(): Vector3f =
        sail?.translation?.let { Vector3f(it) }
            ?: pose?.let { Vector3f(it.tx, it.ty, it.tz) }
            ?: Vector3f()

    /**
     * 实体变换里的左旋转。
     *
     * - 帆：直接用 [SailPose] 解出的旋转（把帆布摆到薄板面上）；
     * - 其余：基础部分是"把模型摆到自转轴为 [axis] 的姿态"（[GearAxis.previewRotation]），
     *   再绕世界轴转 [phase] 度，就得到与真实齿轮一致的静止齿角。
     *   左乘（`spin * base`）表示先摆姿态、再在世界空间里绕轴自转。
     */
    fun rotation(): Quaternionf {
        sail?.let { return Quaternionf(it.rotation) }
        val base = pose?.let {
            Quaternionf().rotationXYZ(
                Math.toRadians(it.rx.toDouble()).toFloat(),
                Math.toRadians(it.ry.toDouble()).toFloat(),
                Math.toRadians(it.rz.toDouble()).toFloat(),
            )
        } ?: axis.previewRotation()
        if (phase == 0f) return base
        val rad = Math.toRadians(phase.toDouble()).toFloat()
        val spin = when (axis) {
            GearAxis.X -> Quaternionf().rotateX(rad)
            GearAxis.Y -> Quaternionf().rotateY(rad)
            GearAxis.Z -> Quaternionf().rotateZ(rad)
        }
        return spin.mul(base)
    }
}

/**
 * CE 家具展示元素的最终姿态（世界坐标 + yaw + 元素自带的 translation / rotation，角度为度）。
 */
data class ElementPose(
    val x: Double, val y: Double, val z: Double, val yaw: Float,
    val tx: Float, val ty: Float, val tz: Float,
    val rx: Float, val ry: Float, val rz: Float,
)

/**
 * [com.linmumua.mucreate.placement.PlacementHelper.PlacementTarget] → [PreviewState]。
 *
 * 传动件的预览**不自己算落点**：落点、轴向都来自放置助手的纯函数，
 * 预览只是把结果翻译成"要显示什么"。这样预览与实际放置（batch1-kotlin 在 CE 方块放置时
 * 调用同一个 `resolve`）不可能指向不同的格子。
 *
 * [PreviewState.pose] 恒为 null：传动件已经改成 CE 托管的透明方块，外壳由 CasingDisplay 渲染，
 * 预览只需要"格子中心 + 轴向旋转"这一种姿态。
 *
 * 静止齿角（[PreviewState.phase]）取自 crank-decel 的 `RotationDrive.meshPhase`：
 * 它按目标格的奇偶算出啮合半齿错位，预览因此与放置后的真实齿轮停在同一个相位上。
 */
fun com.linmumua.mucreate.placement.PlacementHelper.PlacementTarget.toPreviewState(
    world: String,
    ceId: String,
): PreviewState = PreviewState(
    world = world,
    x = x,
    y = y,
    z = z,
    ceId = ceId,
    axis = axis,
    pose = null,
    phase = com.linmumua.mucreate.model.RotationDrive
        .meshPhase(com.linmumua.mucreate.gear.GearType.byId(ceId), axis, x, y, z)
        .toFloat(),
)

/**
 * 帆落点 → [PreviewState]。
 *
 * 与传动件那条 [toPreviewState] 并列而不是合并：帆的展示姿态必须按"帆布元素在模型里的真实位置"
 * 解算（见 [SailPose]），塞回"按轴转 90°"的通用公式就会差半格 —— 这正是本轮报告里
 * "模型在中心、碰撞差半格"的形状。
 *
 * [PreviewState.axis] 仍取法线所在轴：它是"帆面朝向哪一族"的等价描述，
 * 诊断日志与实体复用比较（[PreviewState] 的值相等）都靠它。
 * [PreviewState.phase] 恒 0：帆不参与齿轮的啮合半齿错位。
 */
fun com.linmumua.mucreate.placement.PlacementHelper.SailTarget.toPreviewState(
    world: String,
): PreviewState = PreviewState(
    world = world,
    x = x,
    y = y,
    z = z,
    ceId = identity.ceId,
    axis = normal.axis,
    pose = null,
    phase = 0f,
    sail = SailPose.of(normal),
)

/**
 * 一个玩家的放置预览实体封装。
 *
 * 职责只有三件：
 * 1. 持有发包展示实体（[VirtualDisplay]）与当前 [PreviewState]；
 * 2. 按呼吸曲线写 transformation（缩放中心固定在实体位置 = 方块中心）；
 * 3. 目标变化时就地移动/换物品，而不是销毁重建。
 *
 * ## 为什么只留发包一条路径
 *
 * 本插件不再创建真实 `ItemDisplay` 兜底（见 `VirtualEntityHub.requireAvailable` 的口径：
 * 后端不可用时**明确失败**，不生成假视觉）。因此这里没有"真实实体"字段可选，
 * "忘了处理降级"变成编译期不存在的问题，而不是运行期的一条 `?:`。
 *
 * 线程约定：所有方法都必须在**拥有该实体所在区域**的线程上调用
 * （由 [PlacementPreview] 保证）；本类内部不做任何调度。
 * 虚拟实体的写入本身线程无关（发包由 `VirtualEntityHub` 派发），沿用同一约定即可。
 *
 * @author linmumua
 */
class PreviewEntity(
    /** 预览所属玩家。 */
    val playerId: UUID,
    /** 发包虚拟实体；非空（工厂在 Hub 不可用时返回 null，那时不会构造本类）。 */
    val virtual: VirtualDisplay,
    initial: PreviewState,
    /** 生成时的坐标副本；之后每次 [moveTo] 更新。 */
    spawnLocation: Location,
) {

    /** 当前目标状态；只在区域线程上写。 */
    var state: PreviewState = initial
        private set

    /**
     * 生成/上次移动时的坐标副本。
     *
     * 为什么单独存：Folia 下清理实体时不能读实体位置（跨区读会抛异常），
     * 必须用 spawn 时记下的坐标去派发删除任务 —— 与 PlacementGuide.ArrowHandle 同一口径。
     */
    @Volatile
    var location: Location = spawnLocation.clone()
        private set

    /**
     * 最近一次被 tick 刷新的时刻（毫秒），用于识别"玩家已不再满足条件"的残留。
     */
    @Volatile
    var lastRefreshMillis: Long = System.currentTimeMillis()
        private set

    /**
     * 是否已把实体发给预览者。
     *
     * `VirtualDisplay#visibleTo` 没有返回值，发包由 `VirtualEntityHub` 在
     * 该玩家区域线程上完成、失败只记一次 warning。这里按"已登记且玩家在线"置位，
     * 语义是**下发意图已成立**。发包链路整体坏掉的情形已被
     * `VirtualEntityHub.requireAvailable` 挡在 [PlacementPreview.spawn] 之外（不会走到这里）。
     */
    @Volatile
    var shown: Boolean = false
        private set

    /** 只对预览者本人显示；成功后置 [shown]。调用方保证在实体所在区域线程上。 */
    fun show(player: Player, plugin: Plugin) {
        runCatching { virtual.visibleTo(player) }
        shown = virtual.isValid && player.isOnline
        if (!shown) {
            PreviewAnimationTask.warnOnce(plugin, "[preview] 预览实体已失效，下一 tick 重建")
        }
    }

    /** 目标是否与当前一致（坐标 + 模型 + 朝向 + 帆姿态全部一致）。 */
    fun matches(other: PreviewState): Boolean = state == other

    /** 实体是否仍可用；Folia 下必须在区域线程读。 */
    fun isAlive(): Boolean = virtual.isValid

    /** 打一次刷新时间戳（每次 tick 命中目标时调用）。 */
    fun touch(now: Long) {
        lastRefreshMillis = now
    }

    /**
     * 目标变化：就地换物品 / 转向 / 移动，不销毁实体。
     *
     * 复用实体的意义不只是省一次 spawn：Display 实体每次重建都会让客户端
     * 重新收一遍 metadata 与物品模型，快速扫视时会闪。就地 teleport 是瞬移
     * （`teleportDuration = 0`），观感是"预览跟着准星走"。
     *
     * @param next 新目标
     * @param item 当前手持物品（换模型时用）
     * @param now  当前毫秒时刻
     */
    fun moveTo(next: PreviewState, item: ItemStack, now: Long) {
        val target = next.location() ?: return
        if (next.ceId != state.ceId) {
            virtual.itemStack = asDisplayItem(item, next.ceId)
        }
        state = next
        location = target
        // 位置真的变了才 teleport：同一格内换朝向/换模型不必多写一次位置包
        val at = virtual.location
        if (at.distanceSquared(target) > POSITION_EPSILON || at.yaw != target.yaw) {
            virtual.teleport(target)
        }
        virtual.transformation = transformation(PreviewAnimation.scaleAt(now))
    }

    /** 写一帧呼吸动画（缩放中心即实体位置，因此平移只由帆的几何解算给出）。 */
    fun animate(now: Long) {
        if (!isAlive()) return
        virtual.transformation = transformation(PreviewAnimation.scaleAt(now))
    }

    /** 销毁实体；调用方保证在区域线程上（虚拟实体的 remove 本身线程无关）。 */
    fun remove() {
        runCatching { virtual.remove() }
    }

    /**
     * 构造 Display 变换。
     *
     * **平移只由 [PreviewState.translation] 给出**：传动件恒为 0（模型以格子中心为原点，
     * 缩放因此原地收缩、不朝任何方向偏移）；帆是一个固定的几何偏移
     * （见 [SailPose]），因为帆布不在模型原点。两种情形都不随呼吸缩放变化，
     * 所以"缩放只改 scale、不改位置"这条仍然成立。
     *
     * 朝向用 leftRotation 表达：传动件与 模型 clip 里 root 骨骼的固定旋转一一对应
     * （Y → 不转；X → 绕 Z 转 90°；Z → 绕 X 转 90°，见 `GearType.clipFor`），
     * 帆则由 [SailPose.rotation] 按模型元素坐标解出。
     */
    private fun transformation(scale: Float): Transformation = Transformation(
        state.translation(),
        state.rotation(),
        Vector3f(scale, scale, scale),
        Quaternionf(),
    )

    companion object {

        /** 位置比较容差（平方）：小于 1e-6 格视为没动。 */
        private const val POSITION_EPSILON = 1.0e-6

        /**
         * 预览用的物品：数量 1，并**显式写上客户端物品模型** `create:<id>`。
         *
         * 必须 clone：展示实体会持有这个 ItemStack，直接传手持引用的话，
         * 玩家后续修改物品栏可能把预览模型一起改掉；数量固定 1，预览不显示堆叠数。
         *
         * CE 开着 `client-bound-model: true`：服务端物品里只有 custom_data，模型组件是 CE
         * 在发给客户端的物品包里才补上的。我们自己发包的展示实体走的是实体
         * metadata，不经过 CE 的物品改写，客户端收到的就是一张没有模型的 paper ——
         * 预览因此看不见。CE 生成的资源包里 `assets/create/items/<id>.json` 正好以 `create:<id>`
         * 为键，所以这里直接写同一个键（帆同理：`create:white_sail` 等）。
         */
        fun asDisplayItem(item: ItemStack, ceId: String): ItemStack = item.clone().also {
            it.amount = 1
            val meta = it.itemMeta ?: return@also
            meta.itemModel = org.bukkit.NamespacedKey("create", ceId)
            it.itemMeta = meta
        }
    }
}

/** 与 模型 根骨骼一致的朝向旋转（见 PreviewEntity.transformation 的说明）。 */
internal fun GearAxis.previewRotation(): Quaternionf = when (this) {
    GearAxis.Y -> Quaternionf()
    GearAxis.X -> Quaternionf().rotateZ(HALF_PI)
    GearAxis.Z -> Quaternionf().rotateX(HALF_PI)
}

/** 90°（弧度）。JOML 的 rotateX/rotateZ 接受弧度。 */
private val HALF_PI: Float = (Math.PI / 2.0).toFloat()
