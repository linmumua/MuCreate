package com.linmumua.mucreate.machine.world

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 世界交互机器纯逻辑的回归测试。
 *
 * 每条用例锁定的是玩家可见的业务结果：钻头钻错方向会挖穿自己的传动轴，
 * 能钻基岩会破坏地图，风扇不随转速变化就没有"加速有意义"的玩法。
 *
 * @author linmumua
 */
class WorldMachineMathTest {

    // ---------------------------------------------------------------- 朝向 / 目标格

    @Test
    fun `工作面是接轴端的反方向，否则钻头会钻向自己的传动轴`() {
        // 背面接在 -X（spin_neg_x），工作面必须朝 +X
        assertEquals(Triple(1, 0, 0), WorldMachineMath.frontOf(Triple(-1, 0, 0)))
        // 背面朝下（默认 spin），工作面朝上
        assertEquals(Triple(0, 1, 0), WorldMachineMath.frontOf(Triple(0, -1, 0)))
    }

    @Test
    fun `背面未知时不给朝向，机器宁可不工作也不乱挖`() {
        assertNull(WorldMachineMath.frontOf(null))
    }

    @Test
    fun `目标格沿工作面逐格推进，风扇按距离取格`() {
        assertEquals(Triple(11, 64, -5), WorldMachineMath.targetCell(10, 64, -5, Triple(1, 0, 0)))
        assertEquals(Triple(10, 64, -8), WorldMachineMath.targetCell(10, 64, -5, Triple(0, 0, -1), 3))
    }

    // ---------------------------------------------------------------- 破坏时长

    @Test
    fun `停转的钻头永远不破坏方块`() {
        assertEquals(Int.MAX_VALUE, WorldMachineMath.breakTicks(1.5f, 0.0))
        assertEquals(Int.MAX_VALUE, WorldMachineMath.breakTicks(1.5f, 0.001))
    }

    @Test
    fun `硬度为 0 的草花一次推进即碎`() {
        assertEquals(1, WorldMachineMath.breakTicks(0f, 16.0))
    }

    @Test
    fun `转速越高钻得越快，这是加速传动网的意义`() {
        val slow = WorldMachineMath.breakTicks(1.5f, 32.0)
        val fast = WorldMachineMath.breakTicks(1.5f, 256.0)
        assertEquals(46, slow) // 10 档 × 1 + 9 次等待 × 4 tick
        assertEquals(10, fast) // 256 RPM 下不再等待，每 tick 一档
        assertTrue(fast < slow)
    }

    @Test
    fun `反转与正转钻得一样快，方向不影响破坏速度`() {
        assertEquals(WorldMachineMath.breakTicks(3f, 64.0), WorldMachineMath.breakTicks(3f, -64.0))
    }

    @Test
    fun `越硬越慢，黑曜石明显慢于石头`() {
        assertTrue(WorldMachineMath.breakTicks(50f, 32.0) > WorldMachineMath.breakTicks(1.5f, 32.0) * 10)
    }

    // ---------------------------------------------------------------- 可破坏判定

    @Test
    fun `钻头不碰空气液体与基岩，以免破坏地图或吞掉流体`() {
        assertFalse(WorldMachineMath.canDrill("AIR", isAir = true, isLiquid = false, hardness = 0f))
        assertFalse(WorldMachineMath.canDrill("WATER", isAir = false, isLiquid = true, hardness = 100f))
        assertFalse(WorldMachineMath.canDrill("BEDROCK", isAir = false, isLiquid = false, hardness = -1f))
        // 硬度非负但仍不可破坏的技术方块
        assertFalse(WorldMachineMath.canDrill("END_PORTAL_FRAME", isAir = false, isLiquid = false, hardness = 0f))
        assertTrue(WorldMachineMath.canDrill("STONE", isAir = false, isLiquid = false, hardness = 1.5f))
    }

    @Test
    fun `锯只砍树木与植物，不会把前方的石头锯掉`() {
        assertTrue(WorldMachineMath.canSaw("OAK_LOG"))
        assertTrue(WorldMachineMath.canSaw("STRIPPED_BIRCH_WOOD"))
        assertTrue(WorldMachineMath.canSaw("CRIMSON_STEM"))
        assertTrue(WorldMachineMath.canSaw("JUNGLE_LEAVES"))
        assertTrue(WorldMachineMath.canSaw("BAMBOO"))
        assertFalse(WorldMachineMath.canSaw("STONE"))
        assertFalse(WorldMachineMath.canSaw("OAK_PLANKS"))
    }

    // ---------------------------------------------------------------- 风扇

    @Test
    fun `风程随转速增长且封顶 20 格`() {
        assertEquals(0, WorldMachineMath.fanMaxDistance(0.0))
        assertEquals(4, WorldMachineMath.fanMaxDistance(1.0))
        assertEquals(12, WorldMachineMath.fanMaxDistance(128.0))
        assertEquals(20, WorldMachineMath.fanMaxDistance(256.0))
        assertEquals(20, WorldMachineMath.fanMaxDistance(10_000.0))
        // 反转（吸）同样的风程
        assertEquals(12, WorldMachineMath.fanMaxDistance(-128.0))
    }

    @Test
    fun `实心方块截断风道，墙后的实体不受风`() {
        // 第 4 格是墙：只吹到第 3 格
        assertEquals(3, WorldMachineMath.fanReach(10) { it != 4 })
        // 紧贴实心方块：完全不吹
        assertEquals(0, WorldMachineMath.fanReach(10) { false })
        assertEquals(10, WorldMachineMath.fanReach(10) { true })
    }

    @Test
    fun `风力近强远弱，停转无风`() {
        val near = WorldMachineMath.fanAcceleration(128.0, 1.0, 10)
        val far = WorldMachineMath.fanAcceleration(128.0, 9.0, 10)
        assertTrue(near > far)
        assertTrue(far > 0.0)
        assertEquals(0.0, WorldMachineMath.fanAcceleration(0.0, 1.0, 10))
    }

    @Test
    fun `熔炼风把矿石变锭，非可熔物品不受影响`() {
        assertEquals("IRON_INGOT", WorldMachineMath.smeltResult("RAW_IRON"))
        assertEquals("GLASS", WorldMachineMath.smeltResult("SAND"))
        assertNull(WorldMachineMath.smeltResult("DIAMOND"))
        assertTrue(WorldMachineMath.isHeatSource("LAVA"))
        assertFalse(WorldMachineMath.isHeatSource("WATER"))
    }

    // ---------------------------------------------------------------- 机械手

    @Test
    fun `机械手转得越快动作越频繁，但有下限防止刷屏放置`() {
        assertEquals(Int.MAX_VALUE, WorldMachineMath.deployerCycleTicks(0.0))
        assertEquals(63, WorldMachineMath.deployerCycleTicks(32.0))
        assertEquals(4, WorldMachineMath.deployerCycleTicks(10_000.0))
    }
}
