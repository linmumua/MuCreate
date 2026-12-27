package com.linmumua.mucreate.valuebox

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [ValueBoxStore.rpm] 必须**原样返回带符号**的存储值（负值 = 反转）。
 *
 * 调值 UI 左键确认写的是带符号的整数（例如 `-254`），[ValueBoxStore.set] 也按符号存储；
 * 若 [ValueBoxStore.rpm] 再取 `abs`，创造马达就永远同向转（“调负值方向不变”的根因）。
 */
class ValueBoxStoreSignedRpmTest {

    private val w = "signed_rpm_world"

    @AfterTest
    fun cleanup() {
        ValueBoxStore.remove(w, 1, 2, 3)
    }

    @Test
    fun `rpm 保留负号`() {
        ValueBoxStore.set(w, 1, 2, 3, -254)
        assertEquals(-254.0, ValueBoxStore.rpm(w, 1, 2, 3), 1e-9, "负值必须原样返回（不再 abs）")
    }

    @Test
    fun `rpm 保留正号且与存储一致`() {
        ValueBoxStore.set(w, 1, 2, 3, 256)
        assertEquals(256.0, ValueBoxStore.rpm(w, 1, 2, 3), 1e-9)
    }

    @Test
    fun `未设置时按默认 16 正转`() {
        ValueBoxStore.remove(w, 1, 2, 3)
        assertEquals(ValueBoxMath.DEFAULT_VALUE.toDouble(), ValueBoxStore.rpm(w, 1, 2, 3), 1e-9)
    }
}
