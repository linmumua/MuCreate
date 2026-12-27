package com.linmumua.mucreate.gear

import org.bukkit.block.BlockFace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 回归：创造马达两端都能出轴（**有意偏离 Create 原版单向出轴**，按用户实测要求）。
 *
 * - 出轴方向仍背离安装面（`placementClip → shaftDirOf`，地面放置轴朝上；模型与原版一致）；
 * - **两端**（出轴端 = 点击面方向、背面端 = 反方向）都能接同轴传动杆并带动它 ——
 *   因为 `create:block/creative_motor_spin` 的轴本就贯穿 0..16 整块、两端可见。
 *
 * 本测试走真实放置口径（placementClip → shaftDirOf → GearNetwork），6 个放置面逐一验证
 * "两端传动杆都转、转速等于马达基准、转向与源一致"。若 [GearKinematics.hasShaftTowards]
 * 退回单向（只认 backDir），背面端会变红。
 */
class CreativeMotorShaftTest {

    private val faces = listOf(BlockFace.UP, BlockFace.DOWN, BlockFace.EAST, BlockFace.WEST, BlockFace.NORTH, BlockFace.SOUTH)

    private fun motorAndShafts(clicked: BlockFace): Triple<GearNetwork.Node, GearNetwork.Node, GearNetwork.Node> {
        val (clip, axis) = GearType.placementClip(GearType.CREATIVE_MOTOR, clicked)
        val motor = GearNetwork.Node(0, 64, 0, GearType.CREATIVE_MOTOR, axis, shaftDir = GearType.shaftDirOf(GearType.CREATIVE_MOTOR, clip))
        // 出轴侧 = 点击面方向（背离被点击的方块）；背面侧 = 反方向
        val out = GearNetwork.Node(clicked.modX, 64 + clicked.modY, clicked.modZ, GearType.SHAFT, axis)
        val back = GearNetwork.Node(-clicked.modX, 64 - clicked.modY, -clicked.modZ, GearType.SHAFT, axis)
        return Triple(motor, out, back)
    }

    @Test
    fun `马达横放竖放6个方向两端传动杆都转`() {
        for (face in faces) {
            val (motor, out, back) = motorAndShafts(face)
            val r = GearNetwork().solveDetailed(listOf(motor, out, back))
            assertEquals(GearType.CREATIVE_MOTOR.baseRpm, r.speeds.getValue(out).rpm, 1e-9, "点击面 $face：出轴侧传动杆应转")
            assertEquals(
                GearType.CREATIVE_MOTOR.baseRpm, r.speeds.getValue(back).rpm, 1e-9,
                "点击面 $face：背面侧传动杆也应转（两端都能输出的有意偏离）",
            )
            // 两端都是同轴 +1 直连，转向都与源一致（不反转）
            assertEquals(false, r.speeds.getValue(out).reversed, "点击面 $face：出轴侧应与源同向")
            assertEquals(false, r.speeds.getValue(back).reversed, "点击面 $face：背面侧应与源同向")
        }
    }

    @Test
    fun `马达侧面垂直方向仍不连边 只放开两端同轴`() {
        // 地面放置（轴 Y）：正东侧放一根竖轴，不应被马达带动（两端口径只放开沿轴两端）
        val (clip, _) = GearType.placementClip(GearType.CREATIVE_MOTOR, BlockFace.UP)
        val motor = GearNetwork.Node(0, 64, 0, GearType.CREATIVE_MOTOR, GearAxis.Y, shaftDir = GearType.shaftDirOf(GearType.CREATIVE_MOTOR, clip))
        val sideShaft = GearNetwork.Node(1, 64, 0, GearType.SHAFT, GearAxis.Y)
        val r = GearNetwork().solveDetailed(listOf(motor, sideShaft))
        assertEquals(0.0, r.speeds[sideShaft]?.rpm ?: 0.0, 1e-9, "马达侧面（垂直轴向）不应连边")
    }

    @Test
    fun `地面马达带动上方传动杆再接齿轮 网络应力非零`() {
        val (motor, shaft, _) = motorAndShafts(BlockFace.UP)
        val cog = GearNetwork.Node(0, 66, 0, GearType.SMALL, GearAxis.Y)
        val load = GearNetwork.Node(0, 67, 0, GearType.SHAFT, GearAxis.Y, stressDemandSU = 100.0)
        val r = GearNetwork().solveDetailed(listOf(motor, shaft, cog, load))
        for (n in listOf(shaft, cog, load)) assertEquals(16.0, r.speeds.getValue(n).rpm, 1e-9, "$n")
        assertTrue(r.networkStress.getValue(motor).demandSU > 0.0, "马达网络应力应计入下游负载")
    }

    @Test
    fun `其它单向件仍按安装面接轴`() {
        val (clip, _) = GearType.placementClip(GearType.MECHANICAL_DRILL, BlockFace.UP)
        assertEquals(Triple(0, -1, 0), GearType.shaftDirOf(GearType.MECHANICAL_DRILL, clip))
    }
}
