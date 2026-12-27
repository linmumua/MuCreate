package com.linmumua.mucreate.gear

import com.linmumua.mucreate.model.RotationDrive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 「工作方块接入动力」的回归测试。
 *
 * ## 锁定的**为什么**
 *
 * 用户实测：工作方块旁边放一颗小齿轮，齿轮在转（64 RPM），但机器本身拿不到转速，
 * 放下去根本没用。根因是 [GearKinematics.ratio] 的**新部件重载**只实现了"轴端对接"
 * （规则 5），完全没有"齿面啮合"分支：于是内部**带小齿轮**的工作方块（原版
 * `implements ICogWheel` 的动力搅拌器 / 石磨 / 动力合成器 / 动力泵）永远建不出
 * `齿轮 → 机器` 的边，机器所在连通分量没有来源，转速一路是 0。
 *
 * 修复后这些机器按 Create `RotationPropagator.getRotationSpeedModifier` 的齿面规则接入
 * （见 [GearKinematics.cogMesh]，已用 CFR 反编译 6.0.10 字节码逐条核对）：
 * - 相邻小齿轮（同轴向、正交侧面）→ `-1`；
 * - 相邻大齿轮（同轴向、斜位相邻）→ 大的带小的 `-2` / 小的带大的 `-0.5`。
 *
 * 而只带轴的机器（压机 / 锯 / 鼓风机 / 钻头 / 粉碎轮 / 转盘 / 机械手 / 弹射置物台 …）
 * 原版**不是** `ICogWheel`，侧向齿轮**不应**连边 —— 这条"不该连"的断言同样重要，
 * 否则会凭空多出物理上不存在的传动。
 *
 * @author linmumua
 */
class MachineMeshTest {

    /** 齿面啮合：把两件包成 [GearKinematics.Part]，走**网络实际使用的**新部件重载。 */
    private fun mesh(
        a: GearType, aAxis: GearAxis,
        b: GearType, bAxis: GearAxis,
        offset: Triple<Int, Int, Int>,
    ): Double = GearKinematics.ratio(
        GearKinematics.Part(a, aAxis),
        GearKinematics.Part(b, bAxis),
        offset,
    )

    /**
     * 内部带小齿轮的四台工作方块（原版 `ICogWheel`、`isSmallCog = true`）及其自转轴。
     * 轴取自各 Block 的 `getRotationAxis`：搅拌器 / 石磨恒为 Y，合成器 / 泵取水平朝向轴。
     */
    private val smallCogMachines = listOf(
        GearType.MECHANICAL_MIXER to GearAxis.Y,
        GearType.MILLSTONE to GearAxis.Y,
        GearType.MECHANICAL_CRAFTER to GearAxis.X,
        GearType.MECHANICAL_PUMP to GearAxis.X,
    )

    /** 垂直于 [axis] 的正交单位步（用于"小齿轮侧面"）。 */
    private fun perpStep(axis: GearAxis): Triple<Int, Int, Int> = when (axis) {
        GearAxis.X -> Triple(0, 0, 1)
        GearAxis.Y -> Triple(1, 0, 0)
        GearAxis.Z -> Triple(1, 0, 0)
    }

    /** 垂直于 [axis] 的斜向格（两个分量都是 ±1），用于大小齿轮的斜位啮合。 */
    private fun diagonal(axis: GearAxis): List<Triple<Int, Int, Int>> = GearKinematics.largeSmallMeshOffsets(axis)

    // ============================================================ 1. 内部小齿轮：被侧向小齿轮啮合

    @Test
    fun `四台内部带小齿轮的机器 旁边小齿轮 同轴侧面 得到 -1 反向`() {
        for ((machine, axis) in smallCogMachines) {
            assertTrue(machine.isSmallCog, "$machine 应被识别为内部带小齿轮")
            // 小齿轮驱动机器：机器件经 -1 → 反向、同速
            val r = mesh(GearType.SMALL, axis, machine, axis, perpStep(axis))
            assertEquals(-1.0, r, "$machine 旁边小齿轮（轴 $axis、侧面）应啮合 -1")
            // 反过来（机器驱动小齿轮）同样 -1，|ratio| 必须互逆
            val back = mesh(machine, axis, GearType.SMALL, axis, negate(perpStep(axis)))
            assertEquals(-1.0, back, "$machine → 小齿轮 反向也应为 -1")
        }
    }

    @Test
    fun `四台内部带小齿轮的机器 旁边大齿轮 斜位 大带小 -2`() {
        for ((machine, axis) in smallCogMachines) {
            for (off in diagonal(axis)) {
                val r = mesh(GearType.LARGE, axis, machine, axis, off)
                assertEquals(-2.0, r, "$machine（轴 $axis）被大齿轮斜位 $off 驱动应为 -2")
            }
        }
    }

    @Test
    fun `四台内部带小齿轮的机器 旁边大齿轮 斜位 小带大 -0点5`() {
        for ((machine, axis) in smallCogMachines) {
            for (off in diagonal(axis)) {
                val r = mesh(machine, axis, GearType.LARGE, axis, off)
                assertEquals(-0.5, r, "$machine（轴 $axis）带动大齿轮斜位 $off 应为 -0.5")
            }
        }
    }

    // ============================================================ 2. 轴端专用机器：侧向齿轮不连（回退断言）

    /**
     * 只带轴、不是 `ICogWheel` 的机器。行为取决于 `hasShaftTowards` 与朝向：
     * - 压机（`THROUGH`）、粉碎轮（`THROUGH`）：沿自身轴两端均可接轴；
     * - 锯 / 鼓风机 / 钻头（`BACK`）：只有背面一个轴端；
     * - 转盘（`BACK` 固定 -Y）、机械手 / 弹射置物台（`BACK`）：单轴端。
     * 无论哪种，**侧向（垂直于自转轴）放齿轮都不连**：它们 `cog = NONE`。
     */
    private val shaftOnlyMachines = listOf(
        GearType.MECHANICAL_PRESS to GearAxis.X,
        GearType.MECHANICAL_SAW to GearAxis.X,
        GearType.ENCASED_FAN to GearAxis.X,
        GearType.MECHANICAL_DRILL to GearAxis.X,
        GearType.CRUSHING_WHEEL to GearAxis.X,
        GearType.TURNTABLE to GearAxis.Y,
        GearType.DEPLOYER to GearAxis.X,
        GearType.WEIGHTED_EJECTOR to GearAxis.X,
    )

    @Test
    fun `只带轴的机器 不是小齿轮 侧面放齿轮不连边 回退为 0`() {
        for ((machine, axis) in shaftOnlyMachines) {
            assertEquals(GearType.CogClass.NONE, machine.cog, "$machine 不应有齿圈（cog = NONE）")
            // 侧向（垂直轴向）放小齿轮 → 既不是轴端对接、又没有齿圈 → 0
            val r = mesh(GearType.SMALL, axis, machine, axis, perpStep(axis))
            assertEquals(0.0, r, "$machine 侧向放齿轮不应连边（回退必须为 0，不能凭空传动）")
        }
    }

    @Test
    fun `只带轴的机器 仍能从轴端接入 传动杆 +1`() {
        // 压机是 THROUGH：沿自转轴方向的两端都能接传动杆，同轴 +1（不受齿面规则影响）
        val pressAxis = GearAxis.X
        val r = mesh(GearType.SHAFT, pressAxis, GearType.MECHANICAL_PRESS, pressAxis, Triple(1, 0, 0))
        assertEquals(1.0, r, "压机沿轴端接传动杆应为 +1")
    }

    // ============================================================ 3. 回退 / 边界断言（不该连的一律 0）

    @Test
    fun `内部小齿轮机器 大齿轮正交相邻 不啮合`() {
        val (machine, axis) = GearType.MECHANICAL_MIXER to GearAxis.Y
        assertEquals(0.0, mesh(GearType.LARGE, axis, machine, axis, perpStep(axis)), "大齿轮正交贴机器不是斜位，不能啮合")
    }

    @Test
    fun `内部小齿轮机器 与不同自转轴的齿轮 不啮合`() {
        val r = mesh(GearType.SMALL, GearAxis.X, GearType.MECHANICAL_MIXER, GearAxis.Y, Triple(1, 0, 0))
        assertEquals(0.0, r, "不同轴向的齿轮与机器不能啮合")
    }

    @Test
    fun `两台相同的机器 沿轴共轴堆叠 不连边`() {
        // 搅拌器沿 Y 堆叠：轴端 hasShaftTowards=false、齿面小-小要求 offset 垂直于轴 → 都不成立
        val r = mesh(GearType.MECHANICAL_MIXER, GearAxis.Y, GearType.MECHANICAL_MIXER, GearAxis.Y, Triple(0, 1, 0))
        assertEquals(0.0, r)
    }

    @Test
    fun `隔两格不啮合`() {
        val (machine, axis) = GearType.MECHANICAL_MIXER to GearAxis.Y
        assertEquals(0.0, mesh(GearType.SMALL, axis, machine, axis, Triple(2, 0, 0)), "隔两格的齿轮不能连机器")
    }

    // ============================================================ 4. 相位：机器按小齿轮（8 齿）对齿

    @Test
    fun `内部小齿轮机器 的啮合相位与同坐标小齿轮一致`() {
        for ((machine, axis) in smallCogMachines) {
            for ((x, y, z) in listOf(Triple(0, 0, 0), Triple(1, 0, 0), Triple(3, -2, 5))) {
                val pm = RotationDrive.meshPhase(machine, axis, x, y, z)
                val pg = RotationDrive.meshPhase(GearType.SMALL, axis, x, y, z)
                assertEquals(pg, pm, "$machine@($x,$y,$z) 的啮合相位应等同小齿轮")
            }
        }
    }

    @Test
    fun `只带轴机器 无啮合相位`() {
        for ((machine, axis) in shaftOnlyMachines) {
            assertEquals(0.0, RotationDrive.meshPhase(machine, axis, 0, 0, 0), "$machine 没有齿圈，相位应为 0")
        }
    }

    // ============================================================ 5. 与旧齿轮规则一致（单一来源）

    @Test
    fun `cogMesh 对纯齿轮与旧 ratio 完全一致`() {
        // 齿轮（SMALL / LARGE）的 cog 角色就是 SMALL / LARGE，cogMesh 必须与旧 ratio 逐点对齐，
        // 否则"机器啮合"用了另一套规则、与纯齿轮啮合分叉。
        // 注意：沿自转轴的**同轴相邻**是"轴对轴"（旧 ratio 规则 1 给 +1、由新部件重载的
        // 规则 5 负责），不是齿面啮合；cogMesh 只描述齿面，故跳过这类偏移。
        val pairs = listOf(
            GearType.SMALL to GearType.SMALL,
            GearType.LARGE to GearType.SMALL,
            GearType.SMALL to GearType.LARGE,
            GearType.LARGE to GearType.LARGE,
        )
        for (axis in GearAxis.entries) {
            for (dx in -2..2) for (dy in -2..2) for (dz in -2..2) {
                val off = Triple(dx, dy, dz)
                // 跳过同轴单步（沿 axis 的 ±1）：那是轴端对接，不属于齿面啮合
                val alongAxis = when (axis) {
                    GearAxis.X -> off.second == 0 && off.third == 0
                    GearAxis.Y -> off.first == 0 && off.third == 0
                    GearAxis.Z -> off.first == 0 && off.second == 0
                }
                if (alongAxis && (Math.abs(off.first) + Math.abs(off.second) + Math.abs(off.third)) == 1) continue
                for ((a, b) in pairs) {
                    val legacy = GearKinematics.ratio(a, axis, b, axis, off)
                    val viaCog = GearKinematics.cogMesh(a.cog, axis, b.cog, axis, off)
                    assertEquals(legacy, viaCog, "cogMesh 与旧 ratio 在 $a→$b 轴 $axis 偏移 $off 处不一致")
                }
            }
        }
    }

    // ============================================================ 6. 网络整合：机器真能拿到非零转速

    @Test
    fun `网络求解 曲柄-小齿轮-搅拌器 搅拌器得到 32RPM 反转`() {
        val network = GearNetwork()
        // 曲柄（源，32 RPM）→ 小齿轮 → 搅拌器（内部小齿轮，侧面啮合 -1）
        val crank = GearNetwork.Node(0, 0, 0, GearType.CRANK, GearAxis.Y, active = true)
        val gear = GearNetwork.Node(0, 1, 0, GearType.SMALL, GearAxis.Y)
        val mixer = GearNetwork.Node(1, 1, 0, GearType.MECHANICAL_MIXER, GearAxis.Y)
        val solved = network.solve(listOf(crank, gear, mixer))

        val gearSpeed = solved.getValue(gear)
        assertEquals(32.0, gearSpeed.rpm, 1e-9, "曲柄同轴带动小齿轮应为 32 RPM")
        val mixerSpeed = solved.getValue(mixer)
        assertEquals(32.0, mixerSpeed.rpm, 1e-9, "搅拌器应被侧面小齿轮带动到 32 RPM（同速）")
        assertTrue(mixerSpeed.reversed, "小-小侧向啮合必然反向，搅拌器应反转")
    }

    @Test
    fun `网络求解 只带轴机器侧向放齿轮 机器仍然 0RPM`() {
        val network = GearNetwork()
        val crank = GearNetwork.Node(0, 0, 0, GearType.CRANK, GearAxis.Y, active = true)
        val gear = GearNetwork.Node(0, 1, 0, GearType.SMALL, GearAxis.Y)
        // 压机（THROUGH，朝向轴=X）侧向放齿轮：不连边 → 与源不连通 → 0 RPM
        val press = GearNetwork.Node(1, 1, 0, GearType.MECHANICAL_PRESS, GearAxis.X)
        val solved = network.solve(listOf(crank, gear, press))
        assertEquals(0.0, solved.getValue(press).rpm, 1e-9, "轴端专用机器侧向放齿轮拿不到转速（回退）")
    }

    private fun negate(o: Triple<Int, Int, Int>) = Triple(-o.first, -o.second, -o.third)
}
