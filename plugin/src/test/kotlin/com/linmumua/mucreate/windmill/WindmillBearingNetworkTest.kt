package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearNetwork
import com.linmumua.mucreate.gear.GearType
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 风车轴承接进传动网后的行为（纯逻辑，不需要服务端）。
 *
 * ## 这两组用例在保护什么
 *
 * 把 `WINDMILL_BEARING` 升成动力源（`isSource = true`）是全项目**共享**传动语义的改动，
 * 一旦写错会影响所有传动件。所以必须钉住两条：
 *
 * 1. **未收集到帆数时，它的存在感为零** —— 不能选中为源、不能贡献容量、不能贡献需求。
 *    这是"新功能默认不改变旧行为"的保证，也是本轮能先接语义、后接渲染的前提。
 * 2. **收集到帆数后，它真的以 `clamp(sails/8,1,16)` 出力** —— 且容量按
 *    `512 SU/RPM × |RPM|` 记账（Create `CStress.setCapacity` 口径）。
 *
 * 用的是真实的 [GearNetwork.solveDetailed] 与 `TrackerRegistry` 同款的 `sourceRpm`
 * 回调形状，所以不是"另写一套等效逻辑再自证"。
 *
 * @author linmumua
 */
class WindmillBearingNetworkTest {

    private val network = GearNetwork()

    @BeforeTest
    fun reset() = WindmillSails.clear()

    @AfterTest
    fun clean() = WindmillSails.clear()

    private fun n(
        x: Int,
        type: GearType,
        axis: GearAxis = GearAxis.X,
        shaftDir: Triple<Int, Int, Int>? = null,
        active: Boolean = true,
    ) = GearNetwork.Node(x, 0, 0, type, axis, shaftDir = shaftDir, active = active)

    /** 背面朝 +X 的创造马达，放 x = 0，带动 x = 1 起的下游。 */
    private fun motor(x: Int = 0) = n(x, GearType.CREATIVE_MOTOR, shaftDir = Triple(1, 0, 0))

    /**
     * 背面（接轴端）朝向 [dir] 的风车轴承。
     *
     * [dir] 必须指向**要对接的那个件**：`shaftEnds = BACK` 的件只有背面是轴，
     * 正面接不上（见 `GearType.ShaftEnds.BACK` 与 `GearKinematics.ratio`）。
     */
    private fun windmill(x: Int = 0, dir: Triple<Int, Int, Int> = Triple(1, 0, 0)) = n(
        x, GearType.WINDMILL_BEARING, shaftDir = dir,
        // 与 TrackerRegistry.gearNodes 完全同款：由缓存决定是否驱动
        active = WindmillSails.isDriving(WORLD, x, 0, 0),
    )

    /** 与 TrackerRegistry 同款的源转速回调。 */
    private val sourceRpm: (GearNetwork.Node) -> Double? = { node ->
        if (node.type == GearType.WINDMILL_BEARING) {
            WindmillSails.rpmOf(WORLD, node.x, node.y, node.z)
        } else {
            null
        }
    }

    @Test
    fun `未收集帆数时风车轴承不出力 也不拖累同网的马达`() {
        WindmillSails.clear()
        // 马达在 x=0、轴朝 +X；风车轴承在 x=1、背面朝 −X 对着马达。
        val m = motor(0)
        val w = windmill(1, dir = Triple(-1, 0, 0))

        assertFalse(w.active, "帆数未知 ⇒ 节点不激活")
        val r = network.solveDetailed(listOf(m, w), sourceRpm = sourceRpm)

        // 风车轴承被马达带动，自身不出力
        assertEquals(16.0, r.speeds.getValue(w).rpm, 1e-9, "风车轴承被马达带动，自身不出力")
        // 容量只来自马达一个人：风车轴承贡献 0
        assertEquals(
            GearType.CREATIVE_CAPACITY_SU * 16.0, r.totalCapacitySU, 1e-6,
            "未出力的风车轴承不能凭空供电",
        )
        // 需求也是 0（风车轴承 demandSU = 0，不落成负载）
        assertEquals(0.0, r.totalDemandSU, 1e-9, "风车轴承不是负载")
    }

    @Test
    fun `收集到 8 片帆后以 1 RPM 作为源`() {
        WindmillSails.remember(WORLD, 0, 0, 0, 8)
        val w = windmill(0)
        val shaft = n(1, GearType.SHAFT, shaftDir = Triple(1, 0, 0))

        assertTrue(w.active, "8 片帆达到装配门槛")
        val r = network.solveDetailed(listOf(w, shaft), sourceRpm = sourceRpm)

        assertEquals(1.0, r.speeds.getValue(w).rpm, 1e-9, "8 片帆 = 1 RPM")
        assertEquals(1.0, r.speeds.getValue(shaft).rpm, 1e-9, "下游跟随")
        assertEquals(
            GearType.WINDMILL_BEARING.capacitySU * 1.0, r.totalCapacitySU, 1e-6,
            "容量 = 512 SU/RPM × 1 RPM",
        )
    }

    @Test
    fun `128 片帆达上限 16 RPM 容量 512乘16`() {
        WindmillSails.remember(WORLD, 0, 0, 0, 128)
        val w = windmill(0)
        val r = network.solveDetailed(listOf(w), sourceRpm = sourceRpm)
        assertEquals(16.0, r.speeds.getValue(w).rpm, 1e-9)
        assertEquals(GearType.WINDMILL_BEARING.capacitySU * 16.0, r.totalCapacitySU, 1e-6)
    }

    @Test
    fun `超过 128 片仍封顶 16 RPM`() {
        WindmillSails.remember(WORLD, 0, 0, 0, 200)
        val w = windmill(0)
        val r = network.solveDetailed(listOf(w), sourceRpm = sourceRpm)
        assertEquals(16.0, r.speeds.getValue(w).rpm, 1e-9, "200 片帆不会变成 25 RPM")
    }

    @Test
    fun `不足 8 片帆不装配 不出力`() {
        WindmillSails.remember(WORLD, 0, 0, 0, 7)
        val w = windmill(0)
        val shaft = n(1, GearType.SHAFT, shaftDir = Triple(1, 0, 0))
        assertFalse(w.active, "7 片帆不够装配门槛")
        val r = network.solveDetailed(listOf(w, shaft), sourceRpm = sourceRpm)
        // 没有源 ⇒ 整段停转（GearNetwork 的无源分量口径）
        assertEquals(0.0, r.speeds.getValue(w).rpm, 1e-9)
        assertEquals(0.0, r.totalCapacitySU, 1e-9)
    }

    @Test
    fun `拆掉后忘掉帆数 回到不出力`() {
        WindmillSails.remember(WORLD, 0, 0, 0, 64)
        assertTrue(WindmillSails.isDriving(WORLD, 0, 0, 0))
        assertEquals(8.0, WindmillSails.rpmOf(WORLD, 0, 0, 0))
        WindmillSails.forget(WORLD, 0, 0, 0)
        assertFalse(WindmillSails.isDriving(WORLD, 0, 0, 0), "拆掉之后不能残留上次的帆数")
        assertEquals(null, WindmillSails.rpmOf(WORLD, 0, 0, 0))
    }

    private companion object {
        const val WORLD = "world"
    }
}
