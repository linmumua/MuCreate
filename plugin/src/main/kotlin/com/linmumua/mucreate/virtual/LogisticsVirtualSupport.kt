package com.linmumua.mucreate.virtual

import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.UUID

/**
 * 物流模块（机械臂 / 取放点 / 传送带物品 / 置物台）迁移到虚拟展示实体时的**唯一适配层**。
 *
 * ## 为什么要有这一层
 *
 * 四个展示点原本都是「`world.spawn(...)` + 一堆属性赋值」，迁移后要在同一处代码里
 * 同时支持「虚拟（发包）」与「真实（降级）」两条路径，而且两条路径的视觉参数必须**逐项相同**。
 * 若把两份 `consumer` 各写一遍（一份 `d.billboard = ...`、一份 `billboard = ...`），
 * 常量迟早会漂移成两套。所以这里把视觉参数收成一份 [DisplayLook]，
 * 由它分别应用到虚拟实体与真实实体。
 *
 * ## 降级路径
 *
 * [spawn] 先试虚拟：[VirtualDisplay.item] 在 ProtocolLib/NMS 不可用时返回 `null`，
 * 此时**原样**走 `world.spawn(...)` 那条真实实体路径 —— 现有行为一点没变。
 *
 * ## 线程模型
 *
 * 与 [VirtualDisplay] 一致：所有 setter 都只是内存写，发包由 [VirtualEntityHub]
 * 派发到**玩家所属区域线程**。因此本层的调用方不需要再为「发给玩家」写
 * `RegionDispatcher.runAtSmart`；真实实体那条路径仍然需要调用方在区域线程上。
 *
 * @author linmumua
 */
internal object LogisticsVirtualSupport {

    /** 单位变换。每次现造一份，避免调用方共用同一个可变对象。 */
    fun identityTransformation(): Transformation =
        Transformation(Vector3f(), Quaternionf(), Vector3f(1f, 1f, 1f), Quaternionf())

    /**
     * 建一个物品展示实体：**只走发包虚拟实体**。
     *
     * ## 失败语义（与旧版不同，必须看）
     *
     * 旧实现在 `VirtualDisplay.item` 返回 `null` 时会 `world.spawn(...)` 一个真实
     * [ItemDisplay]。按「本插件展示范围零真实 Display」的要求，该降级已移除：
     * 返回 `null` 就是**明确失败** —— 调用方必须按原有口径跳过/重试，
     * 并且**不得**因此认为「视觉已经出现」而去扣物品或移除原结构。
     *
     * 失败原因记录在 [VirtualEntityHub.unavailableReason]，并按调用点只播报一次。
     *
     * @param onRealFailure 历史上是「真实实体生成失败」的回调。**签名保留**（调用方不改），
     *        现在接收的是「发包后端不可用」的失败通知，语义是「这次视觉没出来，原因如下」。
     * @return `null` = 视觉创建失败
     */
    fun spawn(
        world: World,
        location: Location,
        item: ItemStack,
        look: DisplayLook,
        onRealFailure: ((Throwable) -> Unit)? = null,
    ): DisplayHandle? {
        if (!VirtualEntityHub.requireAvailable("logistics-display")) {
            onRealFailure?.invoke(
                IllegalStateException("发包后端不可用：${VirtualEntityHub.unavailableReason ?: "未知"}"),
            )
            return null
        }
        val display = runCatching {
            VirtualDisplay.item(world, location, item) { look.applyToVirtual(this) }
        }.getOrNull()
        if (display == null) {
            onRealFailure?.invoke(
                IllegalStateException("VirtualDisplay.item 返回 null：${VirtualEntityHub.unavailableReason ?: "未知"}"),
            )
            return null
        }
        return DisplayHandle.virtual(display)
    }
}

/**
 * 一份展示实体的视觉参数（虚拟 / 真实两条路径共用）。
 *
 * 字段与 `Display` / `ItemDisplay` 的 Bukkit 属性一一对应，取值口径照抄各调用点原有代码。
 *
 * @author linmumua
 */
internal class DisplayLook(
    /** 物品展示上下文（`ItemDisplayTransform`）。 */
    val itemDisplayTransform: ItemDisplay.ItemDisplayTransform,
    /** 公告板约束。 */
    val billboard: Display.Billboard,
    /** 可见距离倍率（1.0 = 原版 64 格）。虚拟实体同时用它决定把实体发给谁。 */
    val viewRange: Float,
    /** 变换插值时长（tick）。 */
    val interpolationDuration: Int,
    /** 变换插值起始延迟（tick）。 */
    val interpolationDelay: Int,
    /** 位置/朝向插值时长（tick）。 */
    val teleportDuration: Int,
    /** 初始变换。 */
    val transformation: Transformation,
    /**
     * 虚拟实体的可见性：`true` = 对所有人可见（仍受 [viewRange] 与世界的裁剪）。
     *
     * 这条与真实实体的 `isVisibleByDefault` **不是**一回事：现有代码里置物台/机械臂
     * 都是 `isVisibleByDefault = false` + 手动 `showEntity`（按距离），
     * 而虚拟实体的等价写法就是「全局可见 + viewRange 裁剪」。
     */
    val visibleToAll: Boolean = true,
    /**
     * 真实实体的 `isVisibleByDefault`。
     *
     * **已失效**：真实实体降级路径已移除，本字段仅为**保持既有调用方签名**而保留
     * （A8/A9/A12 的调用点仍会传它）。虚拟实体侧一律按 [visibleToAll] / [privateTo] 处理。
     */
    @Deprecated("真实展示实体兜底已移除；本参数不再产生任何效果，仅为兼容既有调用方保留")
    val realVisibleByDefault: Boolean = visibleToAll,
    /**
     * 只对这个玩家可见（[ArmPointFeature] 的「逐玩家私有」）。
     *
     * 虚拟实体的包里天然只有被点名的人收得到：先 `visibleToNone()` 再 `visibleTo(uuid)`，
     * 其他玩家的客户端**根本不知道这个实体存在**，与原本「`isVisibleByDefault = false`
     * + 只对本人 `showEntity`」完全等价。
     */
    val privateTo: UUID? = null,
) {

    /** 应用到虚拟实体（在首次下发之前调用）。 */
    fun applyToVirtual(display: VirtualDisplay) {
        display.itemDisplayTransform = itemDisplayTransform
        display.billboard = billboard
        display.viewRange = viewRange
        display.interpolationDuration = interpolationDuration
        display.interpolationDelay = interpolationDelay
        display.teleportDuration = teleportDuration
        display.transformation = transformation
        when {
            // 顺序不能反：默认可见性是 All，而 visibleTo() 对 All 是幂等空操作，
            // 先收窄成 None 再点名，才真正得到「只发给本人」。
            privateTo != null -> {
                display.visibleToNone()
                display.visibleTo(privateTo)
            }
            visibleToAll -> Unit
            else -> display.visibleToNone()
        }
    }
}

/**
 * 展示实体的句柄：包着「虚拟」或「真实」其中一个。
 *
 * ## 真实实体分支已移除
 *
 * 按「本插件展示范围零真实 Display」的要求，[LogisticsVirtualSupport.spawn] 不再创建
 * 真实 [ItemDisplay]，因此句柄**只**包装虚拟实体。
 *
 * [real] 属性保留且恒为 `null`：A2/A8/A9/A12 的调用点仍会写
 * `handle.real?.let { ... }` / `mapNotNull { it.real }`，保留该属性使这些代码
 * 无需改动即可编译，且语义自然退化成「没有真实实体要额外处理」。
 *
 * 只有物流展示会用到的那部分属性/操作在这里出现（变换、物品、位置、生命周期），
 * 名字与 Bukkit 保持同形（[setItemStack] / [teleport] / [remove] / [isValid]），
 * 这样迁移后的调用代码与迁移前逐行对得上，diff 里能一眼看出只换了接收者类型。
 *
 * @author linmumua
 */
internal class DisplayHandle private constructor(
    private val virtualDisplay: VirtualDisplay,
) {

    /**
     * 真实实体。**恒为 `null`**（降级路径已移除，见类注释）。
     *
     * 保留类型与名字，是为了让既有调用方的 `handle.real?.let { ... }` 保持编译且行为正确。
     */
    val real: ItemDisplay? get() = null

    /** 是否仍然有效（虚拟实体已摘除会变 false）。 */
    val isValid: Boolean get() = virtualDisplay.isValid

    /** 位置：虚拟实体给的是创建/传送时的副本。 */
    val location: Location get() = virtualDisplay.location

    /** 变换（虚拟实体的 setter 只对**变化的分量**发包）。 */
    var transformation: Transformation
        get() = virtualDisplay.transformation
        set(value) {
            virtualDisplay.transformation = value
        }

    /** 变换插值时长；虚拟实体的 setter 自带「值没变就不标脏」。 */
    var interpolationDuration: Int
        get() = virtualDisplay.interpolationDuration
        set(value) {
            virtualDisplay.interpolationDuration = value
        }

    /**
     * 变换插值起始延迟。
     *
     * ⚠️ 虚拟实体的 setter 会去重（值没变不发包），因此**想重开插值窗口必须**用
     * [forceInterpolationRestart]，而不是把 0 再写一次。
     */
    var interpolationDelay: Int
        get() = virtualDisplay.interpolationDelay
        set(value) {
            virtualDisplay.interpolationDelay = value
        }

    /** 强制重发插值起点（等价真实实体的 `setInterpolationDelay(0)`，每帧都要调）。 */
    fun forceInterpolationRestart() {
        virtualDisplay.forceInterpolationRestart()
    }

    /** 换展示物品。 */
    fun setItemStack(stack: ItemStack) {
        virtualDisplay.itemStack = stack
    }

    /**
     * 已存在多少 tick。
     *
     * 虚拟实体在服务端不存在，没有原版 tick 计数，由调用方用 [advanceAge]
     * 按自己的刷新节奏补 —— 取放点边框的淡入用它，补的节奏与真实实体的 tick 计数一致，
     * 动画曲线就不会因为迁移而变快/变慢。
     */
    val ticksLived: Int get() = syntheticAge

    private var syntheticAge: Int = 0

    /** 推进虚拟实体的「年龄」。 */
    fun advanceAge(ticks: Int) {
        if (ticks > 0) syntheticAge += ticks
    }

    /** 移动（虚拟实体走 `ENTITY_TELEPORT`，客户端按 teleportDuration 插值）。 */
    fun teleport(location: Location) {
        virtualDisplay.teleport(location)
    }

    /** 销毁；幂等。 */
    fun remove() {
        virtualDisplay.remove()
    }

    override fun toString(): String = virtualDisplay.toString()

    companion object {

        internal fun virtual(display: VirtualDisplay): DisplayHandle = DisplayHandle(display)
    }
}
