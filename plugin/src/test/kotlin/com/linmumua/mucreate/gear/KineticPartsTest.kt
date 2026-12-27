package com.linmumua.mucreate.gear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 第 1 批动力部件的传动规则。
 *
 * 每条用例钉住的是**玩家可见的机械行为**（下游转不转、往哪转、转多快、过不过载），
 * 所以规则一旦被改坏（比如离合器充能不再断开、换挡器不再反向），转速或方向的断言就会失败。
 *
 * 布局约定：沿 X 轴的一条直线，x 递增；动力源都放在 x = 0。
 *
 * @author linmumua
 */
class KineticPartsTest {

    private val network = GearNetwork()

    private fun n(
        x: Int,
        type: GearType,
        axis: GearAxis = GearAxis.X,
        y: Int = 0,
        z: Int = 0,
        shaftDir: Triple<Int, Int, Int>? = null,
        powered: Boolean = false,
        active: Boolean = true,
    ) = GearNetwork.Node(x, y, z, type, axis, shaftDir = shaftDir, powered = powered, active = active)

    /** 背面（接轴端）朝 +X 的创造马达：放在 x = 0，带动 x = 1 起的下游。 */
    private fun motor(x: Int = 0) = n(x, GearType.CREATIVE_MOTOR, shaftDir = Triple(1, 0, 0))

    private fun GearNetwork.SolveResult.rpm(node: GearNetwork.Node) = speeds.getValue(node).rpm
    private fun GearNetwork.SolveResult.rev(node: GearNetwork.Node) = speeds.getValue(node).reversed

    // ------------------------------------------------------------------ 动力源

    @Test
    fun `创造马达是动力源 以16RPM带动同轴传动杆`() {
        val m = motor()
        val shaft = n(1, GearType.SHAFT)
        val r = network.solveDetailed(listOf(shaft, m))

        assertTrue(GearType.CREATIVE_MOTOR.isSource)
        assertEquals(16.0, r.rpm(m), 1e-9, "马达默认 16 RPM")
        assertEquals(16.0, r.rpm(shaft), 1e-9, "同轴下游跟随马达转速")
        assertTrue(r.totalCapacitySU >= GearType.CREATIVE_CAPACITY_SU, "马达容量视为无限")
    }

    // ------------------------------------------------------------------ 离合器

    @Test
    fun `离合器未充能时贯通 充能后下游转速为0`() {
        val m = motor()
        val clutchOff = n(1, GearType.CLUTCH)
        val tail = n(2, GearType.SHAFT)
        val off = network.solveDetailed(listOf(m, clutchOff, tail))
        assertEquals(16.0, off.rpm(tail), 1e-9, "未充能的离合器是一根普通的轴")

        val clutchOn = clutchOff.copy(powered = true)
        val on = network.solveDetailed(listOf(m, clutchOn, tail))
        assertEquals(16.0, on.rpm(m), 1e-9, "上游马达自身不受影响")
        assertEquals(0.0, on.rpm(tail), 1e-9, "充能离合器不向下游输出，下游必须停转（不能按自身基准空转）")
        // 这条断言原先写的是 0.0，那是错的：Create `ClutchBlockEntity.getRotationSpeedModifier`
        // 只在 `face != getSourceFacing()` 时返回 0，输入侧返回 1 ——
        // 离合器本体随输入侧照转，断的是"往下游的那一面"，不是整块。
        // 旧断言把"离合器整块停转"钉成了契约，会让本体看起来像断了电。
        assertEquals(16.0, on.rpm(clutchOn), 1e-9, "离合器本体随输入侧转（原版只切非输入面）")
        assertFalse(on.rev(clutchOn), "本体转向与输入侧一致（原版该面 modifier = +1）")
    }

    @Test
    fun `充能离合器接受任一侧作为输入 另一侧都不反灌`() {
        // 输入从 -X 侧进（马达在 x=0）
        val left = network.solveDetailed(
            listOf(
                motor(),
                n(1, GearType.CLUTCH, powered = true),
                n(2, GearType.SHAFT),
            )
        )
        assertEquals(16.0, left.rpm(n(1, GearType.CLUTCH, powered = true)), 1e-9, "-X 侧输入时本体转")
        assertEquals(0.0, left.rpm(n(2, GearType.SHAFT)), 1e-9, "+X 侧不输出")

        // 输入从 +X 侧进（马达在 x=3，背面朝 -X）
        val m = n(3, GearType.CREATIVE_MOTOR, shaftDir = Triple(-1, 0, 0))
        val mid = n(2, GearType.SHAFT)
        val clutch = n(1, GearType.CLUTCH, powered = true)
        val head = n(0, GearType.SHAFT)
        val right = network.solveDetailed(listOf(m, mid, clutch, head))
        assertEquals(16.0, right.rpm(clutch), 1e-9, "+X 侧输入时本体同样转（原版与输入方向无关）")
        assertEquals(16.0, right.rpm(mid), 1e-9)
        assertEquals(0.0, right.rpm(head), 1e-9, "-X 侧不反灌")
    }

    @Test
    fun `充能离合器的连通方向是单向的`() {
        val powered = GearKinematics.Part(GearType.CLUTCH, GearAxis.X, powered = true)
        val shaft = GearKinematics.Part(GearType.SHAFT, GearAxis.X)
        // 上游 → 离合器：有边（接受）
        assertEquals(1.0, GearKinematics.ratio(shaft, powered, Triple(1, 0, 0)), "离合器接受上游")
        // 离合器 → 下游：没有边（不输出）
        assertEquals(0.0, GearKinematics.ratio(powered, shaft, Triple(1, 0, 0)), "离合器不向下游输出")
        // 垂直于自转轴的方向仍然不接受（它只有一根沿轴的轴）
        assertEquals(0.0, GearKinematics.ratio(powered, shaft, Triple(0, 1, 0)), "垂直方向不接受")

        // 未充能时两端都通，且两个方向对称
        val off = GearKinematics.Part(GearType.CLUTCH, GearAxis.X)
        assertEquals(1.0, GearKinematics.ratio(off, shaft, Triple(1, 0, 0)))
        assertEquals(1.0, GearKinematics.ratio(shaft, off, Triple(1, 0, 0)))
    }

    @Test
    fun `充能离合器把下游负载隔离出上游应力`() {
        val m = motor()
        val press = n(2, GearType.MECHANICAL_PRESS)

        // 未充能：辊压机被带动，需求 8 SU/RPM × 16 RPM
        val off = network.solveDetailed(listOf(m, n(1, GearType.CLUTCH), press))
        assertEquals(8.0 * 16.0, off.totalDemandSU, 1e-9, "贯通时下游负载计入应力")

        // 充能：下游自成无源分量，转速 0 ⇒ 需求 0，不拖累上游
        val clutch = n(1, GearType.CLUTCH, powered = true)
        val on = network.solveDetailed(listOf(m, clutch, press))
        assertEquals(0.0, on.rpm(press), 1e-9, "下游停转")
        assertEquals(0.0, on.totalDemandSU, 1e-9, "断开的下游不应继续吃上游应力")
        assertFalse(on.isOverloaded)
        assertTrue(on.conflicts.isEmpty(), "隔离是两条独立网，不是矛盾")
        // 应力表按分量读数：离合器与上游同网（有容量、无需求），下游那网是空的
        assertEquals(0.0, on.networkStress.getValue(clutch).demandSU, 1e-9)
        assertEquals(0.0, on.networkStress.getValue(press).demandSU, 1e-9)
    }

    @Test
    fun `充能离合器两侧各接一个源时两侧互相独立`() {
        // 左侧创造马达 16 RPM，右侧手摇曲柄 32 RPM，中间是充能的离合器。
        // 离合器充能后两侧是两条**独立传动网**（原版只有输入面通动力），
        // 所以两侧各按自己的源转，谁也不会被对方改写成 0，也不该报环形矛盾。
        val m = motor()
        val clutch = n(1, GearType.CLUTCH, powered = true)
        val crank = n(2, GearType.CRANK, active = true)
        val r = network.solveDetailed(listOf(m, clutch, crank))

        assertEquals(16.0, r.rpm(m), 1e-9, "左侧按自己的源转")
        assertEquals(32.0, r.rpm(crank), 1e-9, "右侧按自己的源转，不被左侧改写")
        assertEquals(16.0, r.rpm(clutch), 1e-9, "离合器归它实际接上的那条网（这里是左侧）")
        assertTrue(r.conflicts.isEmpty(), "两条独立网在离合器边界相遇，不是环形矛盾")
    }

    @Test
    fun `充能离合器的求解结果与输入列表顺序无关`() {
        val m = motor()
        val clutch = n(1, GearType.CLUTCH, powered = true)
        val crank = n(2, GearType.CRANK, active = true)

        val forward = network.solveDetailed(listOf(m, clutch, crank))
        val reversed = network.solveDetailed(listOf(crank, clutch, m))

        assertEquals(forward.speeds, reversed.speeds, "播种顺序由坐标与源身份决定，不依赖调用方给的顺序")
        assertEquals(forward.conflicts, reversed.conflicts)
        assertEquals(16.0, reversed.rpm(clutch), 1e-9)
        assertEquals(32.0, reversed.rpm(crank), 1e-9)
    }

    // ------------------------------------------------------------------ 换挡器

    @Test
    fun `换挡器充能后输出反向 输入侧不变`() {
        val m = motor()
        val gs = n(1, GearType.GEARSHIFT, powered = true)
        val tail = n(2, GearType.SHAFT)
        val r = network.solveDetailed(listOf(m, gs, tail))

        assertFalse(r.rev(gs), "换挡器本体随输入侧转")
        assertTrue(r.rev(tail), "充能后输出端反向")
        assertEquals(16.0, r.rpm(tail), 1e-9, "反向不改变转速")
        assertTrue(r.conflicts.isEmpty(), "往返两条边必须自洽，不能被判成环形冲突")
    }

    @Test
    fun `换挡器未充能时不反向`() {
        val m = motor()
        val gs = n(1, GearType.GEARSHIFT)
        val tail = n(2, GearType.SHAFT)
        val r = network.solveDetailed(listOf(m, gs, tail))
        assertFalse(r.rev(tail))
    }

    @Test
    fun `换挡器反向与动力从哪侧进入无关 都是输出侧反向`() {
        // 马达放在右边（x=3，背面朝 -X），从 +X 侧输入
        val m = n(3, GearType.CREATIVE_MOTOR, shaftDir = Triple(-1, 0, 0))
        val head = n(0, GearType.SHAFT)
        val gs = n(1, GearType.GEARSHIFT, powered = true)
        val mid = n(2, GearType.SHAFT)
        val r = network.solveDetailed(listOf(head, gs, mid, m))
        assertFalse(r.rev(mid), "输入侧（靠马达）不反向")
        assertTrue(r.rev(head), "另一侧反向")
    }

    // ------------------------------------------------------------------ 链传动

    @Test
    fun `链盒相邻同轴时联动`() {
        // 两个 X 轴链盒在 Z 方向相邻（垂直于自身轴的平面内）
        val m = motor()
        val a = n(1, GearType.ENCASED_CHAIN_DRIVE)
        val b = n(1, GearType.ENCASED_CHAIN_DRIVE, z = 1)
        val r = network.solveDetailed(listOf(m, a, b))
        assertEquals(16.0, r.rpm(b), 1e-9, "同轴向正交相邻的链盒 ratio = +1")
        assertFalse(r.rev(b), "链传动不反向")
    }

    @Test
    fun `链盒相邻但轴向不同时不联动`() {
        val m = motor()
        val a = n(1, GearType.ENCASED_CHAIN_DRIVE)
        val b = n(1, GearType.ENCASED_CHAIN_DRIVE, z = 1, axis = GearAxis.Z)
        val r = network.solveDetailed(listOf(m, a, b))
        assertEquals(16.0, r.rpm(a), 1e-9)
        assertEquals(0.0, r.rpm(b), 1e-9, "轴向不同的链盒不连边，b 无源应停转")
        assertEquals(
            0.0,
            GearKinematics.ratio(a.part, b.part, Triple(0, 0, 1)),
        )
    }

    @Test
    fun `链盒沿自身轴相邻时走同轴对接而非链传动`() {
        // 沿 X 轴相邻的两个 X 轴链盒：是普通同轴 +1，不应因为"不在垂直平面内"而断开
        val a = GearKinematics.Part(GearType.ENCASED_CHAIN_DRIVE, GearAxis.X)
        assertEquals(1.0, GearKinematics.ratio(a, a, Triple(1, 0, 0)))
    }

    @Test
    fun `可调链盒充能后向外ratio为2 未充能为1`() {
        val m = motor()
        val adj = n(1, GearType.ADJUSTABLE_CHAIN_GEARSHIFT, powered = true)
        val out = n(1, GearType.ENCASED_CHAIN_DRIVE, z = 1)
        val r = network.solveDetailed(listOf(m, adj, out))
        assertEquals(16.0, r.rpm(adj), 1e-9)
        assertEquals(32.0, r.rpm(out), 1e-9, "充能可调链盒向外传出 ×2")
        assertTrue(r.conflicts.isEmpty(), "×2 / ×0.5 往返自洽")

        assertEquals(2.0, GearKinematics.ratio(adj.part, out.part, Triple(0, 0, 1)))
        assertEquals(0.5, GearKinematics.ratio(out.part, adj.part, Triple(0, 0, -1)))

        val plain = network.solveDetailed(listOf(m, adj.copy(powered = false), out))
        assertEquals(16.0, plain.rpm(out), 1e-9, "未充能时 ratio = 1")
    }

    // ------------------------------------------------------------------ 水车

    @Test
    fun `水车无水时不出力 当作贯通件`() {
        val wheel = n(0, GearType.WATER_WHEEL, active = false)
        val shaft = n(1, GearType.SHAFT)
        val r = network.solveDetailed(listOf(wheel, shaft))
        assertEquals(0.0, r.rpm(wheel), 1e-9)
        assertEquals(0.0, r.rpm(shaft), 1e-9, "无水水车不能带动下游")
        assertEquals(0.0, r.totalCapacitySU, 1e-9, "无水水车不贡献容量")
    }

    @Test
    fun `水车有水时出力 8RPM 256SU`() {
        val wheel = n(0, GearType.WATER_WHEEL, active = true)
        val shaft = n(1, GearType.SHAFT)
        val r = network.solveDetailed(listOf(wheel, shaft))
        assertEquals(8.0, r.rpm(shaft), 1e-9)
        assertFalse(r.rev(shaft), "本批出力方向固定为正")
        assertEquals(32.0 * 8.0, r.totalCapacitySU, 1e-9, "32 SU/RPM × 8 RPM")
    }

    @Test
    fun `大型水车有水时 4RPM 512SU`() {
        val wheel = n(0, GearType.LARGE_WATER_WHEEL, active = true)
        val r = network.solveDetailed(listOf(wheel))
        assertEquals(4.0, r.rpm(wheel), 1e-9)
        assertEquals(128.0 * 4.0, r.totalCapacitySU, 1e-9)
    }

    @Test
    fun `水车轮缘检测 只看轴向两侧以外的4格`() {
        val rim = KineticEnvironment.rimOffsets(GearType.WATER_WHEEL, GearAxis.X)
        assertEquals(
            setOf(Triple(0, 1, 0), Triple(0, -1, 0), Triple(0, 0, 1), Triple(0, 0, -1)),
            rim.toSet(),
        )
        // 轴向两侧的水不算
        assertFalse(KineticEnvironment.hasWater(GearType.WATER_WHEEL, GearAxis.X) { it == Triple(1, 0, 0) })
        assertTrue(KineticEnvironment.hasWater(GearType.WATER_WHEEL, GearAxis.X) { it == Triple(0, -1, 0) })
    }

    @Test
    fun `大型水车检查垂直平面内3x3外圈8格`() {
        val rim = KineticEnvironment.rimOffsets(GearType.LARGE_WATER_WHEEL, GearAxis.Z)
        assertEquals(8, rim.size)
        assertTrue(rim.all { it.third == 0 }, "全部落在垂直于 Z 的平面内")
        assertTrue(Triple(1, 1, 0) in rim, "包含角格")
    }

    // ------------------------------------------------------------------ 负载

    @Test
    fun `负载需求按系数乘转速累加`() {
        val m = motor()
        val press = n(1, GearType.MECHANICAL_PRESS)
        val r = network.solveDetailed(listOf(m, press))
        assertEquals(8.0 * 16.0, r.totalDemandSU, 1e-9, "辊压机 8 SU/RPM × 16 RPM")
    }

    @Test
    fun `负载累加超过容量时过载停机`() {
        // 有水的水车 256 SU；串两台粉碎轮 8 × 8 × 2 = 128，再加一台辊压机 64，总 192 不过载
        val wheel = n(0, GearType.WATER_WHEEL, active = true)
        val c1 = n(1, GearType.CRUSHING_WHEEL)
        val c2 = n(2, GearType.CRUSHING_WHEEL)
        val press = n(3, GearType.MECHANICAL_PRESS)
        val ok = network.solveDetailed(listOf(wheel, c1, c2, press))
        assertEquals(192.0, ok.totalDemandSU, 1e-9)
        assertFalse(ok.isOverloaded)

        // 再加两台辊压机：192 + 128 = 320 > 256
        val p2 = n(4, GearType.MECHANICAL_PRESS)
        val p3 = n(5, GearType.MECHANICAL_PRESS)
        val over = network.solveDetailed(listOf(wheel, c1, c2, press, p2, p3))
        assertEquals(320.0, over.totalDemandSU, 1e-9)
        assertTrue(over.isOverloaded, "总需求超过总容量必须过载（上层据此整网停转）")
    }

    @Test
    fun `各负载系数按Create默认值`() {
        assertEquals(2.0, GearType.ENCASED_FAN.demandSU)
        assertEquals(4.0, GearType.MECHANICAL_DRILL.demandSU)
        assertEquals(4.0, GearType.MECHANICAL_SAW.demandSU)
        assertEquals(4.0, GearType.MECHANICAL_MIXER.demandSU)
        assertEquals(4.0, GearType.MILLSTONE.demandSU)
        assertEquals(8.0, GearType.CRUSHING_WHEEL.demandSU)
        assertEquals(8.0, GearType.MECHANICAL_PRESS.demandSU)
    }

    // ------------------------------------------------------------------ 单向部件

    @Test
    fun `单向部件只在背面一侧连边 正面放传动杆不连边`() {
        // 钻头在 x=1，背面朝 -X（接 x=0 的马达），正面朝 +X
        val m = motor()
        val drill = n(1, GearType.MECHANICAL_DRILL, shaftDir = Triple(-1, 0, 0))
        val front = n(2, GearType.SHAFT)
        val r = network.solveDetailed(listOf(m, drill, front))
        assertEquals(16.0, r.rpm(drill), 1e-9, "背面接上马达，钻头转")
        assertEquals(0.0, GearKinematics.ratio(drill.part, front.part, Triple(1, 0, 0)), "钻头正面没有轴，不连边")
        // 前面的传动杆与马达不在同一分量：它的结果与单独求解它时完全一样（旧口径的孤立传动杆）
        val alone = network.solveDetailed(listOf(front)).speeds.getValue(front)
        assertEquals(alone, r.speeds.getValue(front), "正面传动杆不能被马达带动")
        assertEquals(4.0 * 16.0, r.totalDemandSU, 1e-9, "只有钻头这一个负载被带动")
    }

    @Test
    fun `单向部件背面朝反方向时不连边`() {
        val m = motor()
        val fan = n(1, GearType.ENCASED_FAN, shaftDir = Triple(1, 0, 0))
        val r = network.solveDetailed(listOf(m, fan))
        assertEquals(0.0, r.rpm(fan), 1e-9, "正面对着马达的鼓风机接不上")
    }

    @Test
    fun `搅拌器从顶部接轴 石磨从底部接轴`() {
        val mixer = GearKinematics.Part(GearType.MECHANICAL_MIXER, GearAxis.Y)
        val millstone = GearKinematics.Part(GearType.MILLSTONE, GearAxis.Y)
        val shaftY = GearKinematics.Part(GearType.SHAFT, GearAxis.Y)
        assertEquals(1.0, GearKinematics.ratio(mixer, shaftY, Triple(0, 1, 0)), "mixer 上方的轴能连")
        assertEquals(0.0, GearKinematics.ratio(mixer, shaftY, Triple(0, -1, 0)), "mixer 下方不连")
        assertEquals(1.0, GearKinematics.ratio(millstone, shaftY, Triple(0, -1, 0)), "millstone 下方能连")
        assertEquals(0.0, GearKinematics.ratio(millstone, shaftY, Triple(0, 1, 0)), "millstone 上方不连")
    }

    @Test
    fun `新部件不与齿轮啮合`() {
        val press = GearKinematics.Part(GearType.MECHANICAL_PRESS, GearAxis.Y)
        val cog = GearKinematics.Part(GearType.SMALL, GearAxis.Y)
        assertEquals(0.0, GearKinematics.ratio(press, cog, Triple(1, 0, 0)), "正交相邻不啮合")
        assertEquals(1.0, GearKinematics.ratio(press, cog, Triple(0, 1, 0)), "沿轴对接仍是同轴 +1")
    }

    // ------------------------------------------------------------------ 动画契约

    @Test
    fun `directionalClipFor 与 shaftDirOfClip 互逆 旧名委托新名`() {
        for (face in listOf(
            org.bukkit.block.BlockFace.UP, org.bukkit.block.BlockFace.DOWN,
            org.bukkit.block.BlockFace.EAST, org.bukkit.block.BlockFace.WEST,
            org.bukkit.block.BlockFace.NORTH, org.bukkit.block.BlockFace.SOUTH,
        )) {
            val clip = GearType.directionalClipFor(face)
            val dir = GearType.shaftDirOfClip(clip)!!
            assertEquals(Triple(face.modX, face.modY, face.modZ), dir, "clip=$clip")
            @Suppress("DEPRECATION")
            assertEquals(clip, GearType.crankClipFor(face))
        }
    }

    @Test
    fun `单向件放置时背面朝向点击面 mixer固定顶部`() {
        // 点东墙的西面（blockFace = WEST）→ 背面朝 EAST
        val (clip, axis) = GearType.placementClip(GearType.MECHANICAL_DRILL, org.bukkit.block.BlockFace.WEST)
        assertEquals("spin_x", clip)
        assertEquals(GearAxis.X, axis)
        val (mClip, mAxis) = GearType.placementClip(GearType.MECHANICAL_MIXER, org.bukkit.block.BlockFace.NORTH)
        assertEquals("spin_up", mClip)
        assertEquals(GearAxis.Y, mAxis)
        val (sClip, _) = GearType.placementClip(GearType.MILLSTONE, org.bukkit.block.BlockFace.UP)
        assertEquals("spin", sClip)
        // 贯通件按轴向
        assertEquals("spin_z" to GearAxis.Z, GearType.placementClip(GearType.CLUTCH, org.bukkit.block.BlockFace.SOUTH))
    }

    // ------------------------------------------------------------------ 第 2 批

    private val batch2Through = listOf(
        GearType.SEQUENCED_GEARSHIFT, GearType.ROTATION_SPEED_CONTROLLER, GearType.SPEEDOMETER,
        GearType.STRESSOMETER, GearType.GANTRY_SHAFT, GearType.METAL_GIRDER_ENCASED_SHAFT,
        GearType.MECHANICAL_PUMP, GearType.MECHANICAL_PISTON, GearType.STICKY_MECHANICAL_PISTON,
        GearType.ROPE_PULLEY, GearType.HOSE_PULLEY, GearType.ELEVATOR_PULLEY,
    )

    private val batch2Back = listOf(
        GearType.TURNTABLE, GearType.MECHANICAL_BEARING, GearType.CLOCKWORK_BEARING,
        GearType.WINDMILL_BEARING, GearType.DEPLOYER, GearType.MECHANICAL_CRAFTER, GearType.WEIGHTED_EJECTOR,
    )

    @Test
    fun `第2批贯通件 ratio 1 串在马达后整条链同速`() {
        val m = motor()
        val chain = batch2Through.mapIndexed { i, t -> n(i + 1, t) }
        val r = network.solveDetailed(listOf(m) + chain)
        chain.forEach {
            assertEquals(16.0, r.rpm(it), 1e-9, "${it.type.id} 应同轴 +1 传递")
            assertFalse(r.rev(it), "${it.type.id} 不应反向")
        }
        assertTrue(r.conflicts.isEmpty())
        assertTrue(batch2Through.none { it.isSource }, "第 2 批没有动力源")
    }

    @Test
    fun `第2批负载系数`() {
        val expected = mapOf(
            GearType.SEQUENCED_GEARSHIFT to 0.0, GearType.ROTATION_SPEED_CONTROLLER to 0.0,
            GearType.SPEEDOMETER to 0.0, GearType.STRESSOMETER to 0.0, GearType.GANTRY_SHAFT to 0.0,
            GearType.METAL_GIRDER_ENCASED_SHAFT to 0.0,
            GearType.MECHANICAL_PUMP to 4.0, GearType.MECHANICAL_PISTON to 4.0, GearType.STICKY_MECHANICAL_PISTON to 4.0,
            GearType.ROPE_PULLEY to 4.0, GearType.HOSE_PULLEY to 4.0, GearType.ELEVATOR_PULLEY to 4.0,
            GearType.TURNTABLE to 4.0, GearType.MECHANICAL_BEARING to 4.0, GearType.CLOCKWORK_BEARING to 4.0,
            GearType.WINDMILL_BEARING to 0.0, GearType.DEPLOYER to 4.0,
            GearType.MECHANICAL_CRAFTER to 2.0, GearType.WEIGHTED_EJECTOR to 2.0,
        )
        expected.forEach { (t, v) -> assertEquals(v, t.demandSU, "${t.id} 的 SU/RPM") }

        // 需求真的进了应力汇总：马达 16 RPM 带活塞 + 合成器（背面朝 -X 接马达）= 4×16 + 2×16
        val m = motor()
        val piston = n(1, GearType.MECHANICAL_PISTON)
        val crafter = n(2, GearType.MECHANICAL_CRAFTER, shaftDir = Triple(-1, 0, 0))
        val r = network.solveDetailed(listOf(m, piston, crafter))
        assertEquals(6.0 * 16.0, r.totalDemandSU, 1e-9)
    }

    @Test
    fun `第2批单向件只在背面接轴`() {
        for (t in batch2Back) {
            val back = t.fixedShaftDir ?: Triple(-1, 0, 0)
            val axis = if (t.fixedShaftDir != null) GearAxis.Y else GearAxis.X
            val part = GearKinematics.Part(t, axis, if (t.fixedShaftDir != null) null else back)
            val shaft = GearKinematics.Part(GearType.SHAFT, axis)
            val front = Triple(-back.first, -back.second, -back.third)
            assertEquals(1.0, GearKinematics.ratio(part, shaft, back), "${t.id} 背面应能接轴")
            assertEquals(0.0, GearKinematics.ratio(part, shaft, front), "${t.id} 正面不能接轴")
        }
        assertEquals(Triple(0, -1, 0), GearType.TURNTABLE.fixedShaftDir, "转盘从底部接轴")
        assertEquals(Triple(0, -1, 0), GearType.WEIGHTED_EJECTOR.fixedShaftDir, "弹射置物台从底部接轴")
        // 风车轴承已升级为**动力源**（由帆驱动，clamp(sails/8, 1, 16) RPM）。
        // 但它是否真的出力取决于结构里的帆数：帆数未知 / 不足 8 片时
        // `WindmillSails.isDriving` 为 false，节点 active = false，
        // 于是它退化成 demandSU = 0 的普通件 —— 与加入风车之前完全一致。
        assertTrue(GearType.WINDMILL_BEARING.isSource, "风车轴承是靠帆出力的动力源")
        assertEquals(
            512.0, GearType.WINDMILL_BEARING.capacitySU,
            "容量 512 SU/RPM（已核 Create 6.0.10 AllBlocks 的 CStress.setCapacity 常量）",
        )
        assertTrue(GearType.WINDMILL_BEARING.capacityPerRpm, "发电机容量按转速缩放，与水车同口径")
        assertEquals(0.0, GearType.WINDMILL_BEARING.demandSU, "发电件不是负载")
    }

    @Test
    fun `轴恒水平的部件按玩家朝向取轴 不看点击面`() {
        val horizontal = GearType.entries.filter { it.horizontalByFacing }.toSet()
        assertEquals(
            setOf(
                GearType.MECHANICAL_PRESS, GearType.ROPE_PULLEY, GearType.HOSE_PULLEY, GearType.ELEVATOR_PULLEY,
                GearType.ROTATION_SPEED_CONTROLLER, GearType.METAL_GIRDER_ENCASED_SHAFT,
                GearType.MECHANICAL_PISTON, GearType.STICKY_MECHANICAL_PISTON,
                GearType.SPEEDOMETER, GearType.STRESSOMETER,
            ),
            horizontal,
        )
        assertEquals("spin_z" to GearAxis.Z, GearType.horizontalClipFor(org.bukkit.block.BlockFace.NORTH))
        assertEquals("spin_x" to GearAxis.X, GearType.horizontalClipFor(org.bukkit.block.BlockFace.WEST))
    }

    @Test
    fun `动力合成器接轴端在玩家朝向那一侧 不看点击面`() {
        // 这条断言是「哪些件是 4 向 facing + 背面接轴」的**白名单**：
        // 加一件就必须在这里显式登记，避免有人顺手给别的件打开 backByFacing
        // （那会静默改掉它的放置朝向与接轴面）。
        // 动力压路机同样成立：Create 的 RollerBlock 是 HorizontalDirectionalBlock，
        // 放置时 FACING = 玩家水平反向（正面朝玩家、背后接轴），与动力合成器同口径。
        assertEquals(
            setOf(GearType.MECHANICAL_CRAFTER, GearType.MECHANICAL_ROLLER),
            GearType.entries.filter { it.backByFacing }.toSet(),
        )
        // 玩家朝北看 → 合成器正面朝南（朝玩家），背面朝北：接轴端 = NORTH → spin_z，背面 (0,0,-1)
        val (clip, axis) = GearType.facingBackClipFor(org.bukkit.block.BlockFace.NORTH)
        assertEquals("spin_z", clip)
        assertEquals(GearAxis.Z, axis)
        assertEquals(Triple(0, 0, -1), GearType.shaftDirOfClip(clip))
        val (eClip, eAxis) = GearType.facingBackClipFor(org.bukkit.block.BlockFace.EAST)
        assertEquals("spin_x" to GearAxis.X, eClip to eAxis)

        // 落到传动上：背面（北侧 z-1）的轴能带动，正面（南侧 z+1）的不能
        val crafter = GearKinematics.Part(GearType.MECHANICAL_CRAFTER, axis, GearType.shaftDirOfClip(clip))
        val shaftZ = GearKinematics.Part(GearType.SHAFT, GearAxis.Z)
        assertEquals(1.0, GearKinematics.ratio(crafter, shaftZ, Triple(0, 0, -1)))
        assertEquals(0.0, GearKinematics.ratio(crafter, shaftZ, Triple(0, 0, 1)))
    }

    @Test
    fun `每个部件都有中文名 且按ceId反查得到`() {
        for (t in GearType.entries) {
            assertNotEquals("name.${t.id}", DrivetrainText.displayName(t), "${t.id} 缺少文案")
            assertEquals(t, GearType.byId(t.id))
            assertEquals(t, GearType.byModelId("create_${t.id}"), "模型 id 契约 create_<ceId>")
        }
    }

    // ------------------------------------------------------------------ 兼容

    @Test
    fun `无动力源的网络一律不转`() {
        // 旧口径给"纯旧部件"留了按基准转速转的兜底，于是放下一个孤零零的齿轮它也会转，
        // 玩家无法分辨"接上了动力"和"没接上"。现在无源就是 0，与新部件一致。
        val a = n(0, GearType.SMALL, axis = GearAxis.Y)
        val r = network.solveDetailed(listOf(a))
        assertEquals(0.0, r.rpm(a), 1e-9, "没有动力源就必须停下")
    }

    @Test
    fun `新部件不受相邻同尺寸限制`() {
        val verdict = PlacementRules.validate(GearType.WATER_WHEEL, GearAxis.X) { dx, _, _ ->
            if (dx == 0) PlacementRules.Placed(GearType.LARGE, GearAxis.Y) else null
        }
        assertTrue(verdict.allowed)
        assertNotEquals(GearType.ShaftEnds.LEGACY, GearType.WATER_WHEEL.shaftEnds)
    }
}
