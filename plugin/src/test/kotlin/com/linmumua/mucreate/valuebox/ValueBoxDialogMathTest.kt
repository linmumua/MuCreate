package com.linmumua.mucreate.valuebox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [ValueBoxDialogMath]：Paper Dialog 调值面板的纯计算。
 *
 * 钉住这些「改坏就会出问题」的点：
 * - 滑杆幅值恒为 1..256，**不会出现 0**（0 不是合法转速，且会让玩家看不出自己选了啥）；
 * - 正负号靠方向选项表达，`+256` / `-256` / `±1` 四个端点都能取到；
 * - 滑杆回传的 `Float` 有浮点误差，必须四舍五入再钳位，不能直接截断；
 * - 输入键名必须是 `[A-Za-z0-9_]`（服务端 `StringTemplate.isValidVariableName` 校验，
 *   带 `:` 会抛 `key must be a valid input name`）；
 * - 值没变时不应写回、不应重算传动网。
 */
class ValueBoxDialogMathTest {

    // ---------------------------------------------------------------- 幅值

    @Test
    fun `幅值恒在 1 到 256 且不会出现 0`() {
        assertEquals(1, ValueBoxDialogMath.magnitudeOf(0))
        assertEquals(1, ValueBoxDialogMath.magnitudeOf(1))
        assertEquals(256, ValueBoxDialogMath.magnitudeOf(256))
        assertEquals(256, ValueBoxDialogMath.magnitudeOf(-256))
        // clamp 先把 |v| 钳到 256 再带符号，所以超界值的幅值就是 256（不是 1）
        assertEquals(256, ValueBoxDialogMath.magnitudeOf(9999))
        assertEquals(256, ValueBoxDialogMath.magnitudeOf(-9999))
    }

    @Test
    fun `滑杆下界上界与 clamp 口径一致`() {
        assertEquals(1, ValueBoxDialogMath.MAGNITUDE_MIN)
        assertEquals(ValueBoxMath.MAX_VALUE, ValueBoxDialogMath.MAGNITUDE_MAX)
        assertEquals(256, ValueBoxDialogMath.MAGNITUDE_MAX)
        // 步长 1 → 1..256 每一档都能选到
        assertEquals(1.0f, ValueBoxDialogMath.MAGNITUDE_STEP)
    }

    // ---------------------------------------------------------------- 方向

    @Test
    fun `方向按符号判定 0 视为正转`() {
        assertEquals(ValueBoxDialogMath.DIRECTION_FORWARD, ValueBoxDialogMath.directionOf(16))
        assertEquals(ValueBoxDialogMath.DIRECTION_FORWARD, ValueBoxDialogMath.directionOf(0))
        assertEquals(ValueBoxDialogMath.DIRECTION_REVERSE, ValueBoxDialogMath.directionOf(-16))
    }

    // ---------------------------------------------------------------- 组合

    @Test
    fun `幅值加方向还原带符号值`() {
        assertEquals(16, ValueBoxDialogMath.signedValue(16f, ValueBoxDialogMath.DIRECTION_FORWARD))
        assertEquals(-16, ValueBoxDialogMath.signedValue(16f, ValueBoxDialogMath.DIRECTION_REVERSE))
        // 端点：+256 / -256 都取得到
        assertEquals(256, ValueBoxDialogMath.signedValue(256f, ValueBoxDialogMath.DIRECTION_FORWARD))
        assertEquals(-256, ValueBoxDialogMath.signedValue(256f, ValueBoxDialogMath.DIRECTION_REVERSE))
        assertEquals(1, ValueBoxDialogMath.signedValue(1f, ValueBoxDialogMath.DIRECTION_FORWARD))
        assertEquals(-1, ValueBoxDialogMath.signedValue(1f, ValueBoxDialogMath.DIRECTION_REVERSE))
    }

    @Test
    fun `浮点误差四舍五入 不截断`() {
        // 滑杆回传可能是 31.999998 这类值；截断会变成 31，差一档
        assertEquals(32, ValueBoxDialogMath.signedValue(31.999998f, ValueBoxDialogMath.DIRECTION_FORWARD))
        assertEquals(32, ValueBoxDialogMath.signedValue(32.000004f, ValueBoxDialogMath.DIRECTION_FORWARD))
        assertEquals(-128, ValueBoxDialogMath.signedValue(127.6f, ValueBoxDialogMath.DIRECTION_REVERSE))
    }

    @Test
    fun `幅值缺失时按默认值 方向缺失时按正转`() {
        assertEquals(ValueBoxMath.DEFAULT_VALUE, ValueBoxDialogMath.signedValue(null, null))
        assertEquals(ValueBoxMath.DEFAULT_VALUE, ValueBoxDialogMath.signedValue(null, ValueBoxDialogMath.DIRECTION_FORWARD))
        assertEquals(-ValueBoxMath.DEFAULT_VALUE, ValueBoxDialogMath.signedValue(null, ValueBoxDialogMath.DIRECTION_REVERSE))
    }

    @Test
    fun `越界幅值被钳进合法域`() {
        assertEquals(256, ValueBoxDialogMath.signedValue(500f, ValueBoxDialogMath.DIRECTION_FORWARD))
        assertEquals(-256, ValueBoxDialogMath.signedValue(500f, ValueBoxDialogMath.DIRECTION_REVERSE))
        assertEquals(1, ValueBoxDialogMath.signedValue(0f, ValueBoxDialogMath.DIRECTION_FORWARD))
        assertEquals(-1, ValueBoxDialogMath.signedValue(-8f, ValueBoxDialogMath.DIRECTION_REVERSE))
    }

    @Test
    fun `初始幅值取绝对值`() {
        assertEquals(16f, ValueBoxDialogMath.initialMagnitude(16))
        assertEquals(16f, ValueBoxDialogMath.initialMagnitude(-16))
        assertEquals(256f, ValueBoxDialogMath.initialMagnitude(-256))
    }

    // ---------------------------------------------------------------- 键名

    @Test
    fun `输入键名只含字母数字下划线`() {
        // 服务端 StringTemplate.isValidVariableName 只放行 [A-Za-z0-9_]
        val allowed = Regex("^[A-Za-z0-9_]+$")
        assertTrue(allowed.matches(ValueBoxDialogMath.KEY_MAGNITUDE), ValueBoxDialogMath.KEY_MAGNITUDE)
        assertTrue(allowed.matches(ValueBoxDialogMath.KEY_DIRECTION), ValueBoxDialogMath.KEY_DIRECTION)
        assertFalse(ValueBoxDialogMath.KEY_MAGNITUDE.contains(':'))
        assertFalse(ValueBoxDialogMath.KEY_DIRECTION.contains(':'))
    }

    @Test
    fun `labelFormat 是原版翻译键 不是裸格式串`() {
        // 服务端 NumberRangeInput.computeLabel 执行 translatable(labelFormat, label, value)，
        // 需要两个占位符；options.generic_value 就是原版 %s: %s。
        assertEquals("options.generic_value", ValueBoxDialogMath.MAGNITUDE_LABEL_FORMAT)
    }

    // ---------------------------------------------------------------- 变更判定

    @Test
    fun `值没变不写回也不重算`() {
        assertFalse(ValueBoxDialogMath.isChanged(16, 16))
        // clamp 后相同即视为没变（0 与 +1 同域）
        assertFalse(ValueBoxDialogMath.isChanged(0, 1))
        assertTrue(ValueBoxDialogMath.isChanged(16, 17))
        assertTrue(ValueBoxDialogMath.isChanged(16, -16))
    }

    // ---------------------------------------------------------------- 支持性判定

    @Test
    fun `两个类都在才算支持 Dialog`() {
        assertTrue(ValueBoxDialogMath.isDialogSupported { true })
        assertFalse(ValueBoxDialogMath.isDialogSupported { it != "io.papermc.paper.dialog.Dialog" })
        assertFalse(ValueBoxDialogMath.isDialogSupported { it != "net.kyori.adventure.dialog.DialogLike" })
        assertFalse(ValueBoxDialogMath.isDialogSupported { false })
    }

    @Test
    fun `只有服务端真正覆写 showDialog 才算可用`() {
        // adventure 的 Audience#showDialog 是空默认方法：方法存在 ≠ 服务端实现了它
        assertFalse(ValueBoxDialogMath.hasRealShowDialog(null))
        assertFalse(
            ValueBoxDialogMath.hasRealShowDialog(
                Class.forName("net.kyori.adventure.audience.Audience")
            )
        )
        // 本测试类不是 Audience，作为「某个覆写了它的实现类」的替身
        assertTrue(ValueBoxDialogMath.hasRealShowDialog(this.javaClass))
    }
}
