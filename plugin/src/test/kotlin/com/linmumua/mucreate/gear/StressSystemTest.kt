package com.linmumua.mucreate.gear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 应力系统（SU）的回归测试：容量求和、需求求和、过载判定。
 *
 * 这些用例锁定的是**为什么**：
 * - 容量只能由**成功求解的动力源**贡献 —— 若把任意源节点都算作供电，一条没解出速度、
 *   上层即将 pause 的传动网也能"带动"负载，玩家会看到停转的机器仍然不报过载；
 * - 需求必须把**所有**被求解的负载累加 —— 逐条链分别判定会让"每条链都不过载、
 *   合起来却超了"的布局正常工作，那是虚构的物理；
 * - 过载判定必须是网络级的单次比较 —— Create 的应力系统就是总需求 vs 总容量。
 *
 * 数值口径：手摇曲柄 [GearType.CRANK] 的容量是 256 SU（见 [GearType.capacitySU]）。
 *
 * @author linmumua
 */
class StressSystemTest {

    private val network = GearNetwork()

    /**
     * 立式节点写法：参数顺序是 x / z / 类型，y 默认 0，只关心同一层布局。
     *
     * @param stressDemandSU 该节点的应力需求（SU）；测试用它显式模拟加工机械负载
     */
    private fun node(
        x: Int,
        z: Int,
        type: GearType = GearType.SMALL,
        y: Int = 0,
        axis: GearAxis = GearAxis.Y,
        stressDemandSU: Double = 0.0,
    ) = GearNetwork.Node(x, y, z, type, axis, stressDemandSU)

    @Test
    fun `单源单负载不过载`() {
        // 曲柄(0,1,0) 沿自身轴对上负载(0,0,0)：曲柄只做同轴直连，这条链成立。
        val crank = node(0, 0, GearType.CRANK, y = 1)
        val load = node(0, 0, stressDemandSU = 100.0)
        val result = network.solveDetailed(listOf(crank, load))

        assertEquals(256.0, result.totalCapacitySU, 1e-9, "曲柄的容量必须被计入")
        assertEquals(100.0, result.totalDemandSU, 1e-9, "负载的应力需求必须被计入")
        assertFalse(result.isOverloaded, "100 SU 的负载落在 256 SU 的容量内，不该报过载")
        assertTrue(result.speeds.containsKey(load), "负载必须真的被带动，否则上面两个求和没有意义")
    }

    @Test
    fun `多负载超容量过载`() {
        // 一个曲柄带两个各需 150 SU 的负载：150 + 150 = 300 > 256。
        // 若改成逐条链判定，两条链各自 150 < 256 都会"通过"，这正是要钉住的反例。
        val crank = node(0, 0, GearType.CRANK, y = 1)
        val first = node(0, 0, stressDemandSU = 150.0)
        val second = node(0, 0, stressDemandSU = 150.0, y = 2)
        val result = network.solveDetailed(listOf(crank, first, second))

        assertEquals(256.0, result.totalCapacitySU, 1e-9)
        assertEquals(300.0, result.totalDemandSU, 1e-9, "多个负载必须累加，不能只算最大的那个")
        assertTrue(result.isOverloaded, "总需求超总容量必须报过载")
    }

    @Test
    fun `源增容后恢复`() {
        // 先只有 1 个曲柄带 300 SU：过载。
        val crank = node(0, 0, GearType.CRANK, y = 1)
        val load = node(0, 0, stressDemandSU = 300.0)

        val before = network.solveDetailed(listOf(crank, load))
        assertEquals(256.0, before.totalCapacitySU, 1e-9)
        assertEquals(300.0, before.totalDemandSU, 1e-9)
        assertTrue(before.isOverloaded, "300 SU 超 256 SU 容量，必须先过载")

        // 再并上一个曲柄：容量翻倍，负载不变 → 恢复。
        val secondCrank = node(5, 0, GearType.CRANK, y = 1)
        val after = network.solveDetailed(listOf(crank, secondCrank, load))
        assertEquals(512.0, after.totalCapacitySU, 1e-9, "第二个曲柄的容量必须叠加进来")
        assertEquals(300.0, after.totalDemandSU, 1e-9, "增容不该改变需求")
        assertFalse(after.isOverloaded, "容量翻倍后同样的负载必须恢复正常")
    }

    // ------------------------------------------------------------------ Create 6.0.10 CStress 口径

    /** 沿 X 轴一条直线：有水的水车放 x = 0（8 RPM × 32 SU/RPM = 256 SU），z 用来隔开独立网络。 */
    private fun line(x: Int, type: GearType, z: Int = 0) =
        GearNetwork.Node(x, 0, z, type, GearAxis.X, active = true)

    @Test
    fun `水车带4个粉碎轮刚好满载 第5个过载且整网停转 隔壁网络不受影响`() {
        // 业务原因：Create 里粉碎轮 8 SU/RPM，水车 8 RPM 时每台吃 64 SU；
        // 4 台 = 256 = 水车容量，等于不算过载（Create 判定是 需求 > 容量）。
        val wheel = line(0, GearType.WATER_WHEEL)
        val crushers = (1..4).map { line(it, GearType.CRUSHING_WHEEL) }
        val full = network.solveDetailed(listOf(wheel) + crushers)
        assertEquals(256.0, full.totalCapacitySU, 1e-9, "水车容量 = 32 SU/RPM × 8 RPM")
        assertEquals(256.0, full.totalDemandSU, 1e-9, "需求 = 8 SU/RPM × 8 RPM × 4")
        assertFalse(full.isOverloaded, "需求恰好等于容量时不过载")

        // 第 5 台：320 > 256 → 这条网所有节点（含水车本身）生效转速归零；
        // 另一条独立的水车网不能被连坐（Create 的 KineticNetwork 按网判定）。
        val fifth = line(5, GearType.CRUSHING_WHEEL)
        val otherWheel = line(0, GearType.WATER_WHEEL, z = 10)
        val otherLoad = line(1, GearType.CRUSHING_WHEEL, z = 10)
        val over = network.solveDetailed(listOf(wheel) + crushers + listOf(fifth, otherWheel, otherLoad))
        assertEquals(320.0, over.networkStress.getValue(wheel).demandSU, 1e-9)
        assertTrue(over.networkStress.getValue(wheel).isOverloaded)
        val eff = over.effectiveSpeeds
        (listOf(wheel, fifth) + crushers).forEach {
            assertEquals(0.0, eff.getValue(it).rpm, 1e-9, "过载网络整段停转：$it")
        }
        assertFalse(over.networkStress.getValue(otherWheel).isOverloaded, "隔壁网络 64 SU < 256 SU")
        assertEquals(8.0, eff.getValue(otherLoad).rpm, 1e-9, "隔壁网络照常转")
    }

    @Test
    fun `创造马达容量按 16384 SU每RPM 乘实际转速`() {
        // 业务原因：Create 6.0.10 的创造马达是 setCapacity(16384) + 发电机口径，
        // 16 RPM 时 262144 SU，而不是"无穷大"——足够多的负载照样能把它压垮。
        val motor = GearNetwork.Node(0, 0, 0, GearType.CREATIVE_MOTOR, GearAxis.X, shaftDir = Triple(1, 0, 0))
        val shaft = line(1, GearType.SHAFT)
        val r = network.solveDetailed(listOf(motor, shaft))
        assertEquals(16384.0 * 16.0, r.totalCapacitySU, 1e-9)
        assertEquals(0.0, r.totalDemandSU, 1e-9, "传动杆在 Create 里是 setNoImpact")
    }

    @Test
    fun `负载与容量数值逐项对齐 Create 6_0_10 CStress 默认值`() {
        // 数值来源：反编译 create-1.21.1-6.0.10.jar 的 AllBlocks / BuilderTransformers 中
        // CStress.setImpact / setCapacity / setNoImpact 的常量。改错任何一个都会让应力表与原版不符。
        val impacts = mapOf(
            GearType.CRUSHING_WHEEL to 8.0, GearType.MECHANICAL_PRESS to 8.0,
            GearType.MILLSTONE to 4.0, GearType.MECHANICAL_MIXER to 4.0,
            GearType.MECHANICAL_DRILL to 4.0, GearType.MECHANICAL_SAW to 4.0, GearType.DEPLOYER to 4.0,
            GearType.MECHANICAL_PUMP to 4.0, GearType.MECHANICAL_PISTON to 4.0, GearType.STICKY_MECHANICAL_PISTON to 4.0,
            GearType.ROPE_PULLEY to 4.0, GearType.HOSE_PULLEY to 4.0, GearType.ELEVATOR_PULLEY to 4.0,
            GearType.TURNTABLE to 4.0, GearType.MECHANICAL_BEARING to 4.0, GearType.CLOCKWORK_BEARING to 4.0,
            GearType.ENCASED_FAN to 2.0, GearType.MECHANICAL_CRAFTER to 2.0, GearType.WEIGHTED_EJECTOR to 2.0,
        )
        impacts.forEach { (t, v) -> assertEquals(v, t.demandSU, 1e-9, "$t 的 stressImpact") }

        val relays = listOf(
            GearType.SHAFT, GearType.SMALL, GearType.LARGE, GearType.GEARBOX, GearType.CLUTCH, GearType.GEARSHIFT,
            GearType.ENCASED_CHAIN_DRIVE, GearType.ADJUSTABLE_CHAIN_GEARSHIFT, GearType.SEQUENCED_GEARSHIFT,
            GearType.FLYWHEEL, GearType.ROTATION_SPEED_CONTROLLER, GearType.SPEEDOMETER, GearType.STRESSOMETER,
            GearType.GANTRY_SHAFT, GearType.METAL_GIRDER_ENCASED_SHAFT,
        )
        relays.forEach { assertEquals(0.0, it.demandSU, "$it 是传动件，Create 里 setNoImpact") }

        assertEquals(32.0 * 8.0, GearType.WATER_WHEEL.capacitySU * GearType.WATER_WHEEL.baseRpm, 1e-9)
        assertEquals(128.0 * 4.0, GearType.LARGE_WATER_WHEEL.capacitySU * GearType.LARGE_WATER_WHEEL.baseRpm, 1e-9)
        // 手摇曲柄 Create 为 8 SU/RPM × 32 RPM；本项目固定转速 32，故写成定值 256，二者等价
        assertEquals(8.0 * 32.0, GearType.CRANK.capacitySU, 1e-9)
        assertEquals(16384.0, GearType.CREATIVE_MOTOR.capacitySU, 1e-9)
    }
}
