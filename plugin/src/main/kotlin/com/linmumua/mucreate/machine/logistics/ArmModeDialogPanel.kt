package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.MuCreateTheme
import io.papermc.paper.dialog.Dialog
import io.papermc.paper.registry.data.dialog.ActionButton
import io.papermc.paper.registry.data.dialog.DialogBase
import io.papermc.paper.registry.data.dialog.action.DialogAction
import io.papermc.paper.registry.data.dialog.action.DialogActionCallback
import io.papermc.paper.registry.data.dialog.body.DialogBody
import io.papermc.paper.registry.data.dialog.type.DialogType
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickCallback
import net.kyori.adventure.text.minimessage.MiniMessage
import org.bukkit.entity.Player

/**
 * 机械臂「分配方法」面板的 **Paper Dialog** 主路径。
 *
 * ## 结构
 *
 * ```
 * ┌ [模式图标] 分配方法 ─────────────────────────┐   ← title（图标 = 当前模式的 CE 字形）
 * │ [亮盘RR] [暗盘FORCED] [暗盘PREFER]            │   ← 三个盘，当前模式亮、其余暗（沿用 arcmenu 贴图）
 * │ 当前模式：轮询调度                             │   ← 原面板的 value 节点
 * │ ▁▁▁▁▁▁▁▁▁▁（下沿柔光）                        │   ← 原面板的 glow 节点
 * │ [轮询调度 ✓] [强制轮询调度]                    │
 * │ [第一目标优先] [关闭]                          │
 * └──────────────────────────────────────────────┘
 * ```
 *
 * 三个模式各一个按钮，点一下**立刻写回并关闭**（模式只有 3 个，直接选比「切预览 + 确认」少一半点击）。
 *
 * ## 字体口径（方框缺字的根因，别再踩）
 *
 * 位图字体（`create:armmode`）只覆盖 `0xE400..0xE409` 十个字形，**没有汉字**。
 * Adventure 组件的 `font` 会向下继承，所以一旦把字形组件当作**根**再 `append` 中文，
 * 中文就会继承到位图字体里，客户端画成缺失字形（方框）。
 *
 * 现在所有「图标 + 文案」一律走 [ArmModeDialogMath.iconWithText]：根是空组件、
 * 图标自带位图字体、文案钉回 `minecraft:default`。同屏对照就能验证 ——
 * 「关闭」按钮（纯文本）本来就正常，出问题的正是根为字形的标题与三个模式按钮。
 *
 * ## 线程口径
 *
 * Dialog 的**构建**是纯内存操作，任何线程都能做；[show] 只往玩家连接发一个数据包。
 * 回调 [DialogActionCallback] 由 Paper 在玩家所在区域线程触发，因此回调里调
 * `LogisticsModule.setArmMode` 是安全的（与 `PlayerInteractEvent` 同线程）。
 *
 * ## 降级
 *
 * 服务端没有 adventure dialog（老 Paper / 纯 Spigot）时 [show] 返回 false，
 * 调用方 [ArmModeFeature] 会退回 ArcMenu 面板 —— **ArcMenu 那套完整保留**。
 *
 * @author linmumua
 */
internal object ArmModeDialogPanel {

    private val MM: MiniMessage = MiniMessage.miniMessage()

    /**
     * 构建一个「分配方法」Dialog。
     *
     * @param current 打开时机械臂的分配方法（决定亮盘 / 对勾 / 高亮文字）
     * @param onPick  玩家点了某个模式按钮时的回调（在玩家区域线程；点当前模式也会回调，由调用方判重）
     * @param onClose 玩家点「关闭」/ 按 Esc 时的回调
     */
    fun build(
        current: ArmMode,
        onPick: (Player, ArmMode) -> Unit,
        onClose: (Player) -> Unit,
    ): Dialog = Dialog.create { factory ->
        factory.empty()
            .base(base(current))
            .type(
                DialogType.multiAction(
                    buttons(current, onPick) + closeButton(onClose),
                    closeButton(onClose),
                    ArmModeDialogMath.COLUMNS,
                )
            )
    }

    // ---------------------------------------------------------------- base

    private fun base(current: ArmMode): DialogBase =
        DialogBase.builder(title(current))
            .externalTitle(Component.text(ArmModeDialogMath.WINDOW_TITLE))
            .canCloseWithEscape(true)
            .pause(false)
            .afterAction(DialogBase.DialogAfterAction.CLOSE)
            .body(body(current))
            .build()

    /** 标题：当前模式的图标字形 + 「分配方法」（原面板 title 节点 + icon-current）。 */
    private fun title(current: ArmMode): Component =
        ArmModeDialogMath.iconWithText(
            ArmModeDialogMath.iconChar(current),
            MM.deserialize(MuCreateTheme.title(ArmModeDialogMath.TITLE_TEXT)),
        )

    private fun body(current: ArmMode): List<DialogBody> = listOf(
        // 三个盘：当前亮、其余暗（原面板 plate-current / plate-next 的语义，合成到一张 PNG 里）
        DialogBody.plainMessage(badges(current), ArmModeDialogMath.BODY_WIDTH),
        // 模式名（原面板 value 节点）
        DialogBody.plainMessage(MM.deserialize(ArmModeDialogMath.currentLine(current)), ArmModeDialogMath.BODY_WIDTH),
        // 下沿柔光（原面板 glow 节点）
        DialogBody.plainMessage(ArmModeDialogMath.glyph(ArmModeDialogMath.GLOW_CHAR), ArmModeDialogMath.BODY_WIDTH),
    )

    private fun badges(current: ArmMode): Component {
        // 根必须是空组件（不带字体）：这一行是纯字形，没有文字需要钉回默认字体，
        // 但根一旦带上字体就会让后面任何 append 的内容继承过去（见 ArmModeDialogMath.iconWithText）。
        var line = Component.empty()
        ArmModeDialogMath.badgeOrder(current).forEachIndexed { index, mode ->
            if (index > 0) line = line.append(Component.text("  "))
            line = line.append(ArmModeDialogMath.glyph(ArmModeDialogMath.badgeChar(mode, current = mode == current)))
        }
        return line
    }

    // ---------------------------------------------------------------- buttons

    private fun buttons(current: ArmMode, onPick: (Player, ArmMode) -> Unit): List<ActionButton> =
        ArmMode.entries.map { mode -> modeButton(mode, current, onPick) }

    private fun modeButton(mode: ArmMode, current: ArmMode, onPick: (Player, ArmMode) -> Unit): ActionButton =
        ActionButton.create(
            // 图标带位图字体、文案钉回默认字体 —— 根不能是字形，否则中文会继承到位图字体里变方框
            ArmModeDialogMath.iconWithText(
                ArmModeDialogMath.iconChar(mode),
                MM.deserialize(ArmModeDialogMath.buttonLabel(mode, current)),
            ),
            MM.deserialize(ArmModeDialogMath.tooltip(mode, current)),
            ArmModeDialogMath.BUTTON_WIDTH,
            DialogAction.customClick(
                DialogActionCallback { _, audience ->
                    val player = audience as? Player ?: return@DialogActionCallback
                    onPick(player, mode)
                },
                options(),
            ),
        )

    private fun closeButton(onClose: (Player) -> Unit): ActionButton =
        ActionButton.create(
            MM.deserialize(ArmModeDialogMath.closeText()),
            MM.deserialize(MuCreateTheme.muted("保持当前分配方法不变")),
            ArmModeDialogMath.BUTTON_WIDTH,
            DialogAction.customClick(
                DialogActionCallback { _, audience ->
                    val player = audience as? Player ?: return@DialogActionCallback
                    onClose(player)
                },
                options(),
            ),
        )

    /**
     * 回调次数：每个 Dialog 都重新构建、按钮不跨会话复用，1 次足够。
     * 生命周期取 adventure 默认（[ClickCallback.DEFAULT_LIFETIME]），与 Dialog 存活期同量级。
     */
    private fun options(): ClickCallback.Options =
        ClickCallback.Options.builder()
            .uses(1)
            .lifetime(ClickCallback.DEFAULT_LIFETIME)
            .build()

    // ---------------------------------------------------------------- 字形

    // 字形与「图标 + 文案」的拼装放在 ArmModeDialogMath（纯函数，可单测）：
    // 位图字体绝不能落到中文上，这条规则由 ArmModeDialogMath.iconWithText 保证并测试。

    // ---------------------------------------------------------------- 下发

    /**
     * 把 Dialog 发给玩家。
     *
     * 走 `Audience#showDialog(DialogLike)`（adventure 4.25+，`CraftPlayer.showDialog` 实现），
     * 但**用反射调用**：编译期 classpath 上有 ArcMenu 胖 jar 内嵌的旧版 adventure，它没有这个方法，
     * 直接写 `player.showDialog(dialog)` 会 Unresolved reference；运行期服务端自带的新版有。
     * 与 [com.linmumua.mucreate.valuebox.ValueBoxDialogPanel.show] 同一口径。
     *
     * 反射只按「参数能被本 Dialog 接收」挑方法，不写死参数类型：不同服务端版本里
     * 参数可能是 `DialogLike` 或 `Dialog`，`param.isInstance` 两种情况都能命中。
     *
     * @return 是否成功下发；false 时调用方回退 ArcMenu
     */
    fun show(player: Player, dialog: Dialog): Boolean = runCatching {
        val method = player.javaClass.methods.firstOrNull {
            it.name == "showDialog" && it.parameterCount == 1 && it.parameterTypes[0].isInstance(dialog)
        } ?: return false
        method.invoke(player, dialog)
        true
    }.getOrDefault(false)
}
