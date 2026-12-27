package com.linmumua.mucreate.valuebox

import io.papermc.paper.dialog.Dialog
import io.papermc.paper.dialog.DialogResponseView
import io.papermc.paper.registry.data.dialog.ActionButton
import io.papermc.paper.registry.data.dialog.DialogBase
import io.papermc.paper.registry.data.dialog.action.DialogAction
import io.papermc.paper.registry.data.dialog.action.DialogActionCallback
import io.papermc.paper.registry.data.dialog.body.DialogBody
import io.papermc.paper.registry.data.dialog.input.DialogInput
import io.papermc.paper.registry.data.dialog.input.SingleOptionDialogInput
import io.papermc.paper.registry.data.dialog.type.DialogType
import net.kyori.adventure.audience.Audience
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickCallback
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.minimessage.MiniMessage
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack

/**
 * 数值框调值面板的 **Paper Dialog** 主路径：用原生 `NumberRangeDialogInput`（游戏内滑杆）调转速。
 *
 * ## 为什么换成 Dialog
 *
 * ArcMenu 3.4.2 在**注册期**用 `/[a-z0-9_./-]+\.(png|gif)` 校验 `image.source`，不接受任何占位符。
 * 上一轮为了消除拖动闪烁把滑块做成 128 个 image 节点 + `source = /valuebox/{meta:...}.png`，
 * `{` `}` `:` 不在允许字符集 → 注册抛 `ArcMenuMenuException` → 面板打不开。绕过去的办法
 * （text 节点 + 位图字形）能跑但很绕：旋钮要运行时索引字形、跨档位只刷两个 text 节点。
 *
 * Paper 原生 Dialog 自带 `NumberRangeDialogInput`（真滑杆），正是拖动条的正解，
 * 且无需注册期路径校验，也不再需要「按档位切图片节点」。
 *
 * ## 线程口径
 *
 * Dialog 的**构建**是纯内存操作，任何线程都能做；`showDialog` 只往玩家连接发一个数据包，
 * 由 Paper 自己排队到该连接所属线程。回调 [DialogActionCallback] 在玩家所在区域线程触发，
 * 因此回调里做世界/玩家操作是安全的（与 `PlayerInteractEvent` 同线程）。
 *
 * ## 材质来源：**全部走原版**
 *
 * 这个面板刻意不自绘任何贴图，视觉全部由客户端原版资源提供：
 * - **滑杆**：`NumberRangeDialogInput` 渲染的是 Minecraft 原生滑杆控件，贴图取客户端自带的
 *   `minecraft:textures/gui/sprites/widget/slider*.png`。本项目的 CE 资源包**没有**覆盖
 *   `assets/minecraft/textures/gui/sprites/widget/`（`hoverpanel.json` / `pointer.json` 那一层
 *   只有自定义字体与 `hud/crosshair.png`），所以原生滑杆在原版贴图下正常显示，无需也无法由
 *   Dialog API 指定贴图。**不要**为了「换个条」去覆盖原版 slider sprite：那会连原版选项菜单的
 *   所有滑杆一起改掉。
 * - **图标**：`ItemDialogBody` 引用 CE 自定义物品（真实物品模型，有贴图）。
 * - **标题 / 文案**：纯原版文字，不带自定义位图字形 —— 原因见 [title]。
 *
 * @author linmumua
 */
internal object ValueBoxDialogPanel {

    private val MM: MiniMessage = MiniMessage.miniMessage()

    /** 滑杆宽度（Paper 允许 1..1024，原版对话框滑杆常用 200）。 */
    private const val SLIDER_WIDTH = 200

    /** 按钮宽度（Paper 允许 1..1024）。 */
    private const val BUTTON_WIDTH = 100

    /** 自定义点击动作的 id 命名空间（`uses` 限定次数，避免旧按钮被重复点击）。 */
    private val APPLY_KEY = Key.key("mucreate", "valuebox_apply")
    private val CANCEL_KEY = Key.key("mucreate", "valuebox_cancel")

    /**
     * 构建一个调值 Dialog。
     *
     * @param value   打开时的带符号转速（决定滑杆初始幅值与方向初始选项）
     * @param icon    CE 物品（可为 null：取不到时只省略图标 body，不影响滑杆与按钮）
     * @param onApply 玩家点「确认」时的回调，参数是回传的带符号新值；回调在玩家区域线程
     * @param onCancel 玩家点「取消」/按 Esc 时的回调
     */
    fun build(
        value: Int,
        icon: ItemStack?,
        onApply: (Player, Int) -> Unit,
        onCancel: (Player) -> Unit,
    ): Dialog = Dialog.create { factory ->
        factory.empty()
            .base(base(value, icon))
            .type(
                DialogType.multiAction(
                    listOf(applyButton(value, onApply), cancelButton(onCancel)),
                    cancelButton(onCancel),
                    2,
                )
            )
    }

    // ---------------------------------------------------------------- base

    private fun base(value: Int, icon: ItemStack?): DialogBase =
        DialogBase.builder(title())
            .externalTitle(externalTitle(value))
            .canCloseWithEscape(true)
            .pause(false)
            .afterAction(DialogBase.DialogAfterAction.CLOSE)
            .body(body(icon))
            .inputs(inputs(value))
            .build()

    /**
     * 标题：**纯原版文字**，不带任何自定义位图字形。
     *
     * 上一版在这里放过一个 CE 位图字形（`create:valuebox` 的 `\uE201` 旋钮图标），实测在服里
     * 显示成一个**没有贴图的空框**。原因不是配置写错，而是部署链路：
     * `CraftEngineResources.release` 对 `configuration/` 下的普通资源**永不覆盖**（只补缺失），
     * 所以服务端上那份 `configuration/images/valuebox.yml` 一直停在没有 knob 条目的旧版本，
     * CE 生成的 `assets/create/font/valuebox.json` 里只有 `\uE200` 一个 provider，
     * `\uE201` 查不到字形 → 客户端画缺失字形。详见 [ValueBoxDialogPanel] 类注释。
     */
    private fun title(): Component = Component.text("Speed", NamedTextColor.GOLD)

    private fun externalTitle(value: Int): Component =
        Component.text("转速 ").append(Component.text(ValueBoxDialogMath.magnitudeOf(value)))

    private fun body(icon: ItemStack?): List<DialogBody> {
        val lines = mutableListOf<DialogBody>()
        if (icon != null) {
            lines += DialogBody.item(icon)
                .description(DialogBody.plainMessage(hint(), 200))
                .showDecorations(true)
                .showTooltip(false)
                .width(16)
                .height(16)
                .build()
        } else {
            lines += DialogBody.plainMessage(hint(), 200)
        }
        return lines
    }

    private fun hint(): Component = MM.deserialize(
        "<dark_gray>拖动滑杆选择转速幅值，用方向按钮切换正转 / 反转。" +
            "点「确认」写回并重算传动网。</dark_gray>"
    )

    // ---------------------------------------------------------------- inputs

    private fun inputs(value: Int): List<DialogInput> = listOf(
        DialogInput.numberRange(
            ValueBoxDialogMath.KEY_MAGNITUDE,
            SLIDER_WIDTH,
            MM.deserialize("<gold>转速</gold>"),
            ValueBoxDialogMath.MAGNITUDE_LABEL_FORMAT,
            ValueBoxDialogMath.MAGNITUDE_MIN.toFloat(),
            ValueBoxDialogMath.MAGNITUDE_MAX.toFloat(),
            ValueBoxDialogMath.initialMagnitude(value),
            ValueBoxDialogMath.MAGNITUDE_STEP,
        ),
        DialogInput.singleOption(
            ValueBoxDialogMath.KEY_DIRECTION,
            SLIDER_WIDTH,
            listOf(
                SingleOptionDialogInput.OptionEntry.create(
                    ValueBoxDialogMath.DIRECTION_FORWARD,
                    MM.deserialize("<green>正转</green>"),
                    ValueBoxDialogMath.directionOf(value) == ValueBoxDialogMath.DIRECTION_FORWARD,
                ),
                SingleOptionDialogInput.OptionEntry.create(
                    ValueBoxDialogMath.DIRECTION_REVERSE,
                    MM.deserialize("<red>反转</red>"),
                    ValueBoxDialogMath.directionOf(value) == ValueBoxDialogMath.DIRECTION_REVERSE,
                ),
            ),
            MM.deserialize("<gold>方向</gold>"),
            true,
        ),
    )

    // ---------------------------------------------------------------- buttons

    private fun applyButton(value: Int, onApply: (Player, Int) -> Unit): ActionButton =
        ActionButton.create(
            MM.deserialize("<green>确认</green>"),
            MM.deserialize("<dark_gray>写回转速并重算传动网</dark_gray>"),
            BUTTON_WIDTH,
            DialogAction.customClick(
                DialogActionCallback { view, audience ->
                    val player = audience as? Player ?: return@DialogActionCallback
                    onApply(player, readValue(view, value))
                },
                options(),
            ),
        )

    private fun cancelButton(onCancel: (Player) -> Unit): ActionButton =
        ActionButton.create(
            MM.deserialize("<gray>取消</gray>"),
            MM.deserialize("<dark_gray>放弃本次修改</dark_gray>"),
            BUTTON_WIDTH,
            DialogAction.customClick(
                DialogActionCallback { _, audience ->
                    val player = audience as? Player ?: return@DialogActionCallback
                    onCancel(player)
                },
                options(),
            ),
        )

    /**
     * 回调次数：每个 Dialog 都重新构建、按钮不跨会话复用，所以 1 次足够。
     * 生命周期取 adventure 默认（[ClickCallback.DEFAULT_LIFETIME]），与 Dialog 存活期同量级。
     */
    private fun options(): ClickCallback.Options =
        ClickCallback.Options.builder()
            .uses(1)
            .lifetime(ClickCallback.DEFAULT_LIFETIME)
            .build()

    /**
     * 从回传视图读出带符号转速。
     *
     * `getFloat` 在玩家没动过滑杆时可能返回 null（部分实现只回传改动过的键），
     * 此时按打开时的 [fallback] 处理，避免把「没动」误判成默认值。
     */
    fun readValue(view: DialogResponseView, fallback: Int): Int {
        val mag = view.getFloat(ValueBoxDialogMath.KEY_MAGNITUDE)
        val dir = view.getText(ValueBoxDialogMath.KEY_DIRECTION)
        return ValueBoxDialogMath.signedValue(mag, dir ?: ValueBoxDialogMath.directionOf(fallback))
    }

    /**
     * 把 Dialog 发给玩家。
     *
     * 走 `Audience#showDialog(DialogLike)`（adventure 4.25+；服务端由 `CraftPlayer.showDialog` 实现），
     * 但**用反射调用**，原因见 [ValueBoxDialogMath.SHOW_DIALOG_METHOD]：
     * 编译期 classpath 上有 ArcMenu 胖 jar 内嵌的旧版 adventure，它没有这个方法，
     * 直接写 `player.showDialog(dialog)` 会 Unresolved reference。运行期用的是服务端自带的
     * adventure（本服 5.2.0），方法存在，反射调用即等价。
     *
     * @return 是否成功下发；false 时调用方回退 ArcMenu
     */
    fun show(player: Player, dialog: Dialog): Boolean = runCatching {
        val method = player.javaClass.methods.firstOrNull {
            it.name == "showDialog" && it.parameterCount == 1
        } ?: return false
        method.invoke(player, dialog)
        true
    }.getOrDefault(false)

    /** 主动关闭玩家当前 Dialog（同样走反射，见 [show]）。 */
    fun close(player: Player) {
        runCatching {
            player.javaClass.methods.firstOrNull {
                it.name == "closeDialog" && it.parameterCount == 0
            }?.invoke(player)
        }
    }
}
