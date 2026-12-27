package com.linmumua.mucreate.placement

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 右键传动件时手持物的意图判定。
 *
 * 需求口径：手持普通方块点传动件 = 放置（不能被传动件行为吞掉）；
 * 手持传动件走预览放置；空手 / 工具 / 非方块物品仍是交互（摇曲柄等）。
 */
class HeldBlockIntentTest {

    @Test
    fun `手持原版方块是放置，不派发传动件行为`() {
        // 石头 / 木板：可放置、非 create
        assertTrue(HeldBlockIntent.placesPlainBlock(heldIsPlaceableBlock = true, heldCeId = null))
    }

    @Test
    fun `手持 CE 普通方块（非传动件 block_item）是放置`() {
        assertTrue(HeldBlockIntent.placesPlainBlock(heldIsPlaceableBlock = true, heldCeId = "andesite_casing"))
    }

    @Test
    fun `手持传动件不走这里，保持预览放置路径`() {
        // 若此处返回 true，齿轮会绕过预览快照落到原版相邻格，助手吸附失效
        assertFalse(HeldBlockIntent.placesPlainBlock(heldIsPlaceableBlock = true, heldCeId = "cogwheel"))
        assertFalse(HeldBlockIntent.placesPlainBlock(heldIsPlaceableBlock = true, heldCeId = "large_cogwheel"))
        assertFalse(HeldBlockIntent.placesPlainBlock(heldIsPlaceableBlock = true, heldCeId = "shaft"))
    }

    @Test
    fun `空手或工具等非方块物品仍是交互，曲柄可摇`() {
        assertFalse(HeldBlockIntent.placesPlainBlock(heldIsPlaceableBlock = false, heldCeId = null))
        assertFalse(HeldBlockIntent.placesPlainBlock(heldIsPlaceableBlock = false, heldCeId = "wrench"))
    }
}
