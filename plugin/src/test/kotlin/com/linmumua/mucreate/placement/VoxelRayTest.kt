package com.linmumua.mucreate.placement

import org.bukkit.block.BlockFace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 逐格射线：家具只存在于客户端，服务端靠它在"登记过的家具格"上停下并给出点击面。
 * 停错格或给错面，按面放置就会落到错误的位置。
 *
 * @author linmumua
 */
class VoxelRayTest {

    private fun cell(x: Int, y: Int, z: Int) = { cx: Int, cy: Int, cz: Int -> cx == x && cy == y && cz == z }

    @Test
    fun `朝 +X 看 从西面进入`() {
        val hit = assertNotNull(VoxelRay.trace(0.5, 0.5, 0.5, 1.0, 0.0, 0.0, 8.0, cell(3, 0, 0)))
        assertEquals(Triple(3, 0, 0), Triple(hit.x, hit.y, hit.z))
        assertEquals(BlockFace.WEST, hit.face)
        assertEquals(2.5, hit.distance, 1e-9)
    }

    @Test
    fun `往下看 命中顶面`() {
        val hit = assertNotNull(VoxelRay.trace(0.5, 3.6, 0.5, 0.0, -1.0, 0.0, 8.0, cell(0, 0, 0)))
        assertEquals(BlockFace.UP, hit.face)
    }

    @Test
    fun `朝 -Z 看 从南面进入 负坐标也正确`() {
        val hit = assertNotNull(VoxelRay.trace(-0.5, 0.5, -0.5, 0.0, 0.0, -1.0, 8.0, cell(-1, 0, -3)))
        assertEquals(BlockFace.SOUTH, hit.face)
    }

    @Test
    fun `起点所在格不算命中 超出距离返回空`() {
        assertNull(VoxelRay.trace(0.5, 0.5, 0.5, 1.0, 0.0, 0.0, 8.0, cell(0, 0, 0)))
        assertNull(VoxelRay.trace(0.5, 0.5, 0.5, 1.0, 0.0, 0.0, 2.0, cell(3, 0, 0)))
    }

    @Test
    fun `斜着看 命中第一个挡路的格`() {
        // 前面 (1,0,0) 与 (2,0,0) 都是家具：必须停在近的那个
        val stop = { x: Int, y: Int, z: Int -> y == 0 && z == 0 && (x == 1 || x == 2) }
        val hit = assertNotNull(VoxelRay.trace(0.5, 0.5, 0.5, 1.0, 0.01, 0.0, 8.0, stop))
        assertEquals(1, hit.x)
    }
}
