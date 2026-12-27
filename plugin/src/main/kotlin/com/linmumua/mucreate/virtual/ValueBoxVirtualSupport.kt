package com.linmumua.mucreate.virtual

import net.kyori.adventure.text.Component
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.entity.TextDisplay
import org.bukkit.util.Transformation
import java.util.UUID

/**
 * 数值框（`valuebox/ValueBoxRenderer`）迁移到虚拟展示实体时的**唯一适配层**。
 *
 * ## 为什么要有这一层
 *
 * 数值框每个玩家要画两个 `text_display`（四角括号 + 数值），而且两者只是位置/字号不同、
 * 外观参数完全一致。若把两份赋值各写一遍，常量迟早会漂移成两套
 * （这正是 [LogisticsVirtualSupport] 存在的原因）。
 * 所以这里把外观参数收成一份 [ValueBoxTextLook]，只应用到虚拟实体。
 *
 * ## 零真实兜底
 *
 * [spawnText] 只走发包虚拟实体。`VirtualDisplay.text` 返回 `null` 时**就是失败**
 * （记一次 warning 并返回 `null`），不再 `world.spawn(...)` 真实 `TextDisplay`。
 * 调用方（数值框每 tick 重试）据此放弃本次显示即可。
 *
 * ## 线程模型（Folia）
 *
 * 与 [VirtualDisplay] 一致：虚拟路径下所有 setter 都只是内存写，发包由 [VirtualEntityHub]
 * 派发到**玩家所属区域线程**。真实路径仍然要求调用方在区域线程上（数值框的调用方
 * `HoverTicker` 本来就在 `RegionDispatcher.runAtSmart(player.location)` 里跑）。
 *
 * @author linmumua
 */
internal object ValueBoxVirtualSupport {

    /**
     * 建一个文本展示实体：**只走发包虚拟实体**。
     *
     * ## 失败语义（与旧版不同，必须看）
     *
     * 旧实现在不可用时会 `world.spawn(loc, TextDisplay::class.java)` 生成真实实体。
     * 按「本插件展示范围零真实 Display」的要求，该降级已移除：返回 `null` 就是明确失败，
     * 调用方按原有口径放弃本次显示即可（数值框每 tick 都会重试，不会永久缺字）。
     *
     * @param text 展示文本（**必须是已带好字体样式的完整组件**：四角括号用 CE 位图字体
     *        `create:valuebox` 的固定码位，字体信息在组件里，不额外传参）
     * @param look 外观参数
     * @param viewer 唯一可见者：包里只发给这个人（其他玩家客户端根本不知道该实体存在）
     * @param onRealFailure 历史签名保留（调用方不改）；现在接收「发包后端不可用」的失败通知
     * @return `null` = 视觉创建失败
     */
    fun spawnText(
        world: World,
        location: Location,
        text: Component,
        look: ValueBoxTextLook,
        viewer: Player,
        onRealFailure: ((Throwable) -> Unit)? = null,
    ): ValueBoxTextHandle? {
        if (!VirtualEntityHub.requireAvailable("valuebox-display")) {
            onRealFailure?.invoke(
                IllegalStateException("发包后端不可用：${VirtualEntityHub.unavailableReason ?: "未知"}"),
            )
            return null
        }
        // look 在首次下发**之前**应用（VirtualDisplay.text 的 configure 与 world.spawn 的
        // consumer 同语义），客户端不会先看到一帧初始态
        val display = runCatching {
            VirtualDisplay.text(world, location, text) { look.applyToVirtual(this, viewer.uniqueId) }
        }.getOrNull()
        if (display == null) {
            onRealFailure?.invoke(
                IllegalStateException("VirtualDisplay.text 返回 null：${VirtualEntityHub.unavailableReason ?: "未知"}"),
            )
            return null
        }
        return ValueBoxTextHandle.virtual(display)
    }
}

/**
 * 数值框文本展示实体的一份外观参数（虚拟 / 真实两条路径共用）。
 *
 * 字段与 `Display` / `TextDisplay` 的 Bukkit 属性一一对应，取值口径照抄
 * `ValueBoxRenderer` 迁移前的 `world.spawn` consumer；原本没显式赋值的项按 Bukkit 默认值
 * **写出来**，这样两条路径的 diff 能一眼对上，也不会被别处的默认值变动悄悄带偏。
 *
 * @author linmumua
 */
internal class ValueBoxTextLook(
    /** 公告板约束。 */
    val billboard: Display.Billboard,
    /** 穿透可见。 */
    val seeThrough: Boolean,
    /** 文字阴影。 */
    val shadowed: Boolean,
    /** 背景色。 */
    val backgroundColor: Color,
    /** 对齐方式。 */
    val alignment: TextDisplay.TextAlignment,
    /** 自动换行宽度（字体像素）。 */
    val lineWidth: Int,
    /** 可见距离倍率（1.0 = 原版 64 格）。虚拟实体同时用它决定把实体发给谁。 */
    val viewRange: Float,
    /** 亮度覆盖。 */
    val brightness: Display.Brightness,
    /** 变换插值时长（tick）。 */
    val interpolationDuration: Int,
    /** 变换插值起始延迟（tick）。 */
    val interpolationDelay: Int,
    /** 位置/朝向插值时长（tick）。 */
    val teleportDuration: Int,
    /** 变换：把字形墨迹中心平移回实体原点。 */
    val transformation: Transformation,
) {

    /** 应用到虚拟实体（在首次下发之前调用）。 */
    fun applyToVirtual(display: VirtualDisplay, viewer: UUID) {
        display.billboard = billboard
        display.seeThrough = seeThrough
        display.shadowed = shadowed
        display.backgroundColor = backgroundColor
        // 必须显式关掉：真实实体的 `backgroundColor = <非 null>` 是「显式背景」语义
        // （Bukkit 里只有传 null 才表示"用默认背景"），即样式标志位 FLAG_USE_DEFAULT_BACKGROUND 是关的；
        // 而 VirtualDisplay 的默认值是**开**。不写这一行，客户端会拿 0x40000000 的默认背景
        // 盖掉我们要的全透明背景 —— 数值框四角括号后面会多出一块深色方块。
        display.defaultBackground = false
        display.alignment = alignment
        display.lineWidth = lineWidth
        display.viewRange = viewRange
        display.brightness = brightness
        display.interpolationDuration = interpolationDuration
        display.interpolationDelay = interpolationDelay
        display.teleportDuration = teleportDuration
        display.transformation = transformation
        // 顺序不能反：默认可见性是 All，而 visibleTo() 对 All 是幂等空操作，
        // 先收窄成 None 再点名，才真正得到"只发给本人"
        display.visibleToNone()
        display.visibleTo(viewer)
    }

    /**
     * ~~应用到真实实体~~
     *
     * 真实实体降级路径已移除（本插件展示范围零真实 Display），该方法不再存在。
     * 保留这段说明是为了让「外观参数只有一份」这件事在 diff 里可查：
     * 现在只有 [applyToVirtual] 一处定义，不存在两套常量漂移的可能。
     */
}

/**
 * 数值框文本展示实体的句柄：只包装虚拟实体。
 *
 * 真实实体分支已移除；[ValueBoxTextHandle] 不再持有 [TextDisplay]。
 * 只暴露数值框用得到的那几项（改文本、销毁、有效性），名字与 Bukkit 保持同形，
 * 这样迁移后的调用代码与迁移前逐行对得上。
 *
 * @author linmumua
 */
internal class ValueBoxTextHandle private constructor(
    private val virtualDisplay: VirtualDisplay,
) {

    /** 是否仍然有效（虚拟实体已摘除会变 false）。 */
    val isValid: Boolean get() = virtualDisplay.isValid

    /**
     * 换文本。
     *
     * 虚拟实体的 `text` setter **没有**做等值判断（每次写都会标脏），所以调用方必须自己
     * 只在数值真的变了时才调 —— 数值框那边由 `Shown.value` 做这道比较。
     */
    fun setText(text: Component) {
        virtualDisplay.text = text
    }

    /** 销毁；幂等，可在任意线程调用。 */
    fun remove() {
        virtualDisplay.remove()
    }

    override fun toString(): String = virtualDisplay.toString()

    companion object {

        internal fun virtual(display: VirtualDisplay): ValueBoxTextHandle = ValueBoxTextHandle(display)
    }
}
