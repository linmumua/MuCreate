package com.linmumua.mucreate.model

import com.linmumua.mucreate.gear.GearAxis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [AnimationAnchor.yOffset] 的兼容性测试。
 *
 * 关键约束：旧锚点文件没有 yOffset 字段，反序列化后必须落到 0.0，
 * 否则升级插件后已经摆好的齿轮会整体跳动。
 *
 * @author linmumua
 */
class AnimationAnchorOffsetTest {

    private fun anchor(yOffset: Double = 0.0) = AnimationAnchor(
        world = "world",
        x = 10,
        y = 64,
        z = -3,
        modelId = "create_cogwheel",
        clip = "spin",
        rate = 1.0,
        axis = GearAxis.Y,
        yOffset = yOffset,
    )

    @Test
    fun `不传 yOffset 时默认 0`() {
        val anchor = AnimationAnchor(
            world = "world", x = 0, y = 64, z = 0,
            modelId = "create_cogwheel", clip = "spin",
        )
        assertEquals(0.0, anchor.yOffset)
    }

    @Test
    fun `非零偏移进入 label 便于诊断`() {
        val label = anchor(-0.375).label
        assertTrue(label.contains("yOffset=-0.375"), "label 应带偏移：$label")
        assertFalse(anchor(0.0).label.contains("yOffset"), "0 偏移不应污染 label")
    }

    @Test
    fun `方块坐标不因 yOffset 改变`() {
        val shifted = anchor(-0.375)
        // 传动求解、放置校验、区块清理都只认整数坐标，yOffset 是纯表现字段
        assertEquals(10, shifted.x)
        assertEquals(64, shifted.y)
        assertEquals(-3, shifted.z)
        assertEquals((10 shr 4) to (-3 shr 4), shifted.chunkKey)
    }
}
