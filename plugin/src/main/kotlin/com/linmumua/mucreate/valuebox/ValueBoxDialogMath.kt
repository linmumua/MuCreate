package com.linmumua.mucreate.valuebox

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 数值框「Paper Dialog 调值面板」的纯计算：滑杆量值 ↔ 带符号转速、按钮文案、降级判定。
 *
 * 不依赖 Bukkit / Paper Dialog 类型，可直接单测（测试不加载 paper-api 的 dialog 包）。
 *
 * ## 为什么拆成「幅值滑杆 + 方向按钮」
 *
 * Paper 的 `NumberRangeDialogInput` 是**单区间**滑杆（`start..end`）。项目的合法值域是
 * `|v| ∈ [1,256]` 且**没有 0**（[ValueBoxMath.clamp]），并且符号本身有语义（负值 = 反转）。
 * 用一个 `-256..256` 的滑杆表达会有两个问题：
 * 1. 滑杆中点必然能停到 0，而 0 不是合法值，落点要么被静默钳成 ±1（玩家看不到自己选了什么），
 *    要么需要额外的「0 吸附」逻辑，手感与 Create 原版（两行正/负、无 0）不一致；
 * 2. 1..256 只占滑杆的 1/512 长度，粗拖一格就跨 1~2 档，细调几乎不可能。
 *
 * 因此拆成：
 * - 滑杆 `valuebox:mag`：`1..256`，步长 1（幅值，**恒为正**）；
 * - 单选 `valuebox:dir`：`forward` / `reverse`（正转 / 反转）。
 *
 * 组合出的带符号值与 [ValueBoxMath.clamp] 同域，`-256` 与 `+256` 都能取到。
 *
 * @author linmumua
 */
object ValueBoxDialogMath {

    /**
     * 滑杆输入键（幅值）。
     *
     * **不能带冒号**：服务端 `NumberRangeDialogInputImpl.BuilderImpl` 用
     * `StringTemplate.isValidVariableName` 校验 key，只允许 `[A-Za-z0-9_]`，
     * 带 `:` 会抛 `IllegalArgumentException: key must be a valid input name`（已反编译确认）。
     */
    const val KEY_MAGNITUDE = "valuebox_mag"

    /** 方向单选输入键（同上，只允许 `[A-Za-z0-9_]`）。 */
    const val KEY_DIRECTION = "valuebox_dir"

    /** 方向选项 id：正转。 */
    const val DIRECTION_FORWARD = "forward"

    /** 方向选项 id：反转。 */
    const val DIRECTION_REVERSE = "reverse"

    /** 滑杆下界（与 [ValueBoxMath.clamp] 的 |v| 下界一致）。 */
    const val MAGNITUDE_MIN = 1

    /** 滑杆上界（与 [ValueBoxMath.MAX_VALUE] 一致）。 */
    const val MAGNITUDE_MAX = ValueBoxMath.MAX_VALUE

    /** 滑杆步长：1 → 1..256 的每一档都能选到。 */
    const val MAGNITUDE_STEP = 1.0f

    /** 带符号转速 → 幅值（合法域 ±[1,256]，0 视为 1）。 */
    fun magnitudeOf(value: Int): Int =
        abs(ValueBoxMath.clamp(value)).coerceIn(MAGNITUDE_MIN, MAGNITUDE_MAX)

    /** 带符号转速 → 方向选项 id。 */
    fun directionOf(value: Int): String =
        if (ValueBoxMath.clamp(value) < 0) DIRECTION_REVERSE else DIRECTION_FORWARD

    /**
     * 幅值 + 方向 → 带符号转速。
     *
     * [magnitude] 先按浮点四舍五入成整数（滑杆回传是 `Float`，可能带浮点误差），
     * 再钳进 `1..256`；[direction] 只要等于 [DIRECTION_REVERSE] 就取负，其余（含 null）按正转。
     */
    fun signedValue(magnitude: Float?, direction: String?): Int {
        val m = (magnitude?.roundToInt() ?: ValueBoxMath.DEFAULT_VALUE)
            .coerceIn(MAGNITUDE_MIN, MAGNITUDE_MAX)
        return if (direction == DIRECTION_REVERSE) -m else m
    }

    /** 带符号转速 → 滑杆初始值（`Float`，供 `NumberRangeDialogInput.Builder.initial`）。 */
    fun initialMagnitude(value: Int): Float = magnitudeOf(value).toFloat()

    /** 滑杆数值的显示文本（`labelFormat` 里的 `%s` 会被替换）。 */
    fun magnitudeLabel(magnitude: Int): String = magnitudeOf(magnitude).toString()

    /**
     * 滑杆 `labelFormat`。
     *
     * Paper 的 `labelFormat` 是**翻译键**，服务端 `NumberRangeInput.computeLabel` 实际执行
     * `Component.translatable(labelFormat, label, currentValue)` —— 也就是该键必须带**两个**占位符：
     * 第 1 个是 `label`，第 2 个是当前数值。默认值 `options.generic_value`（原版 `%s: %s`）正好满足，
     * 直接沿用，不臆造自定义翻译键（自定义键需要在资源包里加 lang，而 Dialog 的原生滑杆文字
     * 客户端按 key 查表，缺键会显示成原始 key）。
     */
    const val MAGNITUDE_LABEL_FORMAT = "options.generic_value"

    /** 确认按钮是否应被视为「有改动」：值没变则不必写回、不必重算传动网。 */
    fun isChanged(oldValue: Int, newValue: Int): Boolean =
        ValueBoxMath.clamp(oldValue) != ValueBoxMath.clamp(newValue)

    /**
     * Dialog 路径是否可用。
     *
     * 只做**类存在性**判定（不触发类初始化），供 [ValueBoxFeature] 在开屏前决定走 Dialog 还是
     * 回退到 ArcMenu。判据是 Paper 的 dialog 入口类与服务端实现同时存在：
     * - `io.papermc.paper.dialog.Dialog`（paper-api 提供）；
     * - `net.kyori.adventure.dialog.DialogLike`（adventure 4.25+ 才有，4.21 及更早没有）。
     *
     * 任一缺失即视为不支持：老版本 Paper / 纯 Spigot 端不会加载 dialog 包，
     * `Audience#showDialog` 也只会走 adventure 的空默认实现（点了没反应），必须提前降级。
     */
    fun isDialogSupported(probe: (String) -> Boolean): Boolean =
        probe("io.papermc.paper.dialog.Dialog") && probe("net.kyori.adventure.dialog.DialogLike")

    /** 默认的类存在性探测（不初始化类）。 */
    fun classPresent(name: String): Boolean = runCatching {
        Class.forName(name, false, ValueBoxDialogMath::class.java.classLoader)
    }.isSuccess

    /**
     * `Audience#showDialog` 在**运行期**是否真的可用。
     *
     * 为什么不能只看类存在：[ValueBoxDialogPanel.show] 用反射调这个方法，
     * 而 adventure 的 `Audience` 把它定义成**空默认方法**（`public default void showDialog(...) { return; }`）。
     * 也就是说：方法存在 ≠ 服务端实现了它。真正的判据是玩家实现类（`CraftPlayer`）**覆写**了它 ——
     * 服务端覆写后会出现在 `player.javaClass.methods` 里，且 `declaringClass` 不是 `Audience` 接口本身。
     */
    fun hasRealShowDialog(declaringClass: Class<*>?): Boolean =
        declaringClass != null && declaringClass.name != "net.kyori.adventure.audience.Audience"
}
