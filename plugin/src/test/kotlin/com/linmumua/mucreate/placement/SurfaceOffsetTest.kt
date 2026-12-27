package com.linmumua.mucreate.placement

import org.bukkit.block.BlockFace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 雪层放置吸附判定测试。
 *
 * 口径（已按 CE 字节码核对）：
 * - 点 1~7 层雪**顶面** → 吸附到雪所在格，CE 家具与动画锚点都落在雪格底面；
 * - 8 层雪是完整方块 → 不吸附，家具放在雪格上方；
 * - 点侧面 → 不吸附（否则会错误地占掉雪格）；
 * - 非雪方块 → 永远不吸附。
 *
 * 纯函数不依赖 Bukkit 服务器，只用到 [BlockFace] 枚举。
 *
 * @author linmumua
 */
class SurfaceOffsetTest {

    @Test
    fun `一层雪顶面吸附`() {
        assertTrue(SurfaceOffset.shouldSnapToSnow(BlockFace.UP, isSnow = true, layers = 1))
    }

    @Test
    fun `三层雪顶面吸附`() {
        assertTrue(SurfaceOffset.shouldSnapToSnow(BlockFace.UP, isSnow = true, layers = 3))
    }

    @Test
    fun `七层雪顶面吸附`() {
        assertTrue(SurfaceOffset.shouldSnapToSnow(BlockFace.UP, isSnow = true, layers = 7))
    }

    @Test
    fun `八层雪是完整方块不吸附`() {
        assertFalse(SurfaceOffset.shouldSnapToSnow(BlockFace.UP, isSnow = true, layers = 8))
    }

    @Test
    fun `点雪层侧面不吸附`() {
        assertFalse(SurfaceOffset.shouldSnapToSnow(BlockFace.NORTH, isSnow = true, layers = 3))
        assertFalse(SurfaceOffset.shouldSnapToSnow(BlockFace.EAST, isSnow = true, layers = 7))
    }

    @Test
    fun `非雪方块不吸附`() {
        assertFalse(SurfaceOffset.shouldSnapToSnow(BlockFace.UP, isSnow = false, layers = 3))
    }

    @Test
    fun `层数越界不吸附`() {
        assertFalse(SurfaceOffset.shouldSnapToSnow(BlockFace.UP, isSnow = true, layers = 0))
        assertFalse(SurfaceOffset.shouldSnapToSnow(BlockFace.UP, isSnow = true, layers = 99))
    }

    @Test
    fun `CE 家具位置从雪面改到雪格底面`() {
        // 1 层：snowY + 0.125 → snowY
        assertEquals(64.0, SurfaceOffset.snowSnapY(locationY = 64.125, blockY = 64, layers = 1))
        // 3 层：snowY + 0.375 → snowY
        assertEquals(64.0, SurfaceOffset.snowSnapY(locationY = 64.375, blockY = 64, layers = 3))
        // 7 层：snowY + 0.875 → snowY
        assertEquals(64.0, SurfaceOffset.snowSnapY(locationY = 64.875, blockY = 64, layers = 7))
    }

    @Test
    fun `CE 家具在八层雪或侧面时不改位置`() {
        // 8 层雪顶面 = snowY + 1.0，不修正
        assertEquals(null, SurfaceOffset.snowSnapY(locationY = 65.0, blockY = 64, layers = 8))
        // 点侧面：Y 不在雪面高度上，不修正
        assertEquals(null, SurfaceOffset.snowSnapY(locationY = 64.5, blockY = 64, layers = 3))
    }
}
