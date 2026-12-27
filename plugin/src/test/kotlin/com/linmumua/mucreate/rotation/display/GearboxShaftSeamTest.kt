package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearDirection
import org.bukkit.block.BlockFace
import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 齿轮箱半轴与**同轴相邻贯通件**的跨路径接缝：两条渲染路径必须画出同一个物理转动。
 *
 * ## 这条接缝为什么必测
 *
 * 齿轮箱的 4 根半轴由运动层画（[MotionLayerTicker]，ItemDisplay 绕模型局部 +Z 转），
 * 同一根轴上的相邻贯通件（转轴 / 贯通件）由旋转层画（[SpinLayerDisplay]，ItemDisplay 绕模型
 * 局部 +Y 转）。玩家看到的是它们**连在同一根轴上**：两段只要差一个符号，接缝处就是
 * "一根轴上的两截朝相反方向转"——肉眼立刻可见，而四根半轴**之间**的相对关系（端口表）
 * 却可能完全正确，所以只看端口表查不出这个缺陷。
 *
 * ## 口径（独立复算，不把实现再调用一遍）
 *
 * 两段都用 JOML 真算姿态四元数，再取"相对静止姿态的**增量**旋转"对比：
 *
 * - 半轴：`V(θ) = gearboxBaseRotation(face) · R_z(θ)`，θ = [MotionLayerTicker.gearboxShaftAngle]；
 * - 贯通件：`V'(a) = baseRotationForClip("spin", 轴) · R_y(a)`，a = 该轴的**世界轴口径**角度。
 *
 * 增量 = `V(θ) · V(0)⁻¹`。它才是"观察者看到的自转"（静止姿态的朝向是常量，不该混进来）。
 * 两个增量在三个探针向量上的作用逐分量相等，才算同一个转动。
 *
 * ## 相邻贯通件的角从哪来
 *
 * `a = raw × worldSign`：网络里同一根刚性轴上的相邻件与齿轮箱端口同速，
 * 端口的世界口径符号就是 [GearDirection.gearboxPortWorldSign]（Create
 * `RotationPropagator.getAxisModifier` 口径）。这是本测试唯一的"外部输入假设"，
 * 显式写在这里而不是从被测函数里取，避免用被测实现证明自己。
 *
 * ## 改坏什么会变红
 * - 把半轴换算退回"只乘朝外符号"（漏掉 X 轴自转手性）→ 东/西两根半轴立刻与贯通件反向；
 * - 给齿轮箱单独乘一个全局 `-1` → 另外两个轴的接缝立刻反向；
 * - 把自转手性塞进端口表而不是模型角换算层 → [缺自转手性时只有 X 轴端口反向 其余端口一致] 变红。
 */
class GearboxShaftSeamTest {

    private val probes = listOf(
        Vector3f(1f, 0f, 0f),
        Vector3f(0f, 1f, 0f),
        Vector3f(0f, 0f, 1f),
    )

    /** 一次采样的原始机体角（度）。取非整圈、非 180 的值，避免"碰巧对上"。 */
    private val rawDegrees = 7.5

    /** 半轴的姿态：`baseRotation(face) · R_z(θ)`，θ 由生产函数给出。 */
    private fun shaftPose(face: BlockFace, raw: Double, boxAxis: GearAxis, source: BlockFace?): Quaternionf {
        val deg = MotionLayerTicker.gearboxShaftAngle(face, raw, boxAxis, source)
        return Quaternionf(MotionLayerTicker.gearboxBaseRotation(face))
            .mul(Quaternionf().rotationZ(Math.toRadians(deg).toFloat()))
    }

    /** 同轴相邻贯通件的姿态：旋转层基座 · `R_y(a)`。 */
    private fun throughShaftPose(axis: GearAxis, degrees: Double): Quaternionf =
        Quaternionf(SpinLayerDisplay.baseRotationForClip("spin", axis.toSpinAxis()))
            .mul(Quaternionf().rotationY(Math.toRadians(degrees).toFloat()))

    /** 相对静止姿态的增量旋转 `V(θ) · V(0)⁻¹`：观察者看到的那一次自转。 */
    private fun increment(pose: (Double) -> Quaternionf, theta: Double): Quaternionf {
        val moving = pose(theta)
        val still = pose(0.0)
        return Quaternionf(moving).mul(Quaternionf(still).invert())
    }

    /** 两个四元数是否表示同一个转动：在三个探针上的作用逐分量相等（`q` 与 `−q` 视为相同）。 */
    private fun sameRotation(a: Quaternionf, b: Quaternionf): Boolean = probes.all { probe ->
        val p = a.transform(Vector3f(probe))
        val q = b.transform(Vector3f(probe))
        abs(p.x - q.x) < 1e-5 && abs(p.y - q.y) < 1e-5 && abs(p.z - q.z) < 1e-5
    }

    private fun assertSameRotation(expected: Quaternionf, actual: Quaternionf, message: String) {
        for (probe in probes) {
            val a = expected.transform(Vector3f(probe))
            val b = actual.transform(Vector3f(probe))
            assertTrue(
                abs(a.x - b.x) < 1e-5 && abs(a.y - b.y) < 1e-5 && abs(a.z - b.z) < 1e-5,
                "$message：探针 $probe 期望 $a，实际 $b",
            )
        }
    }

    /**
     * 主轴用例：三轴 × 四来源面 × 四端口 × 正反转速，半轴的增量转动必须等于同轴贯通件的。
     */
    @Test
    fun `三轴 来源面 端口 正反转 下 半轴与同轴贯通件同物理角向`() {
        var cells = 0
        for (boxAxis in GearAxis.entries) {
            val ports = GearDirection.gearboxPorts(boxAxis)
            for (source in ports) {
                for (port in ports) {
                    val worldSign = GearDirection.gearboxPortWorldSign(
                        boxAxis, GearDirection.vectorOf(source), GearDirection.vectorOf(port),
                    )
                    assertTrue(worldSign != 0, "自转轴=$boxAxis 来源=$source 端口=$port 必须是有效端口边")
                    val shaftAxis = GearDirection.axisOf(port)
                    for (direction in listOf(1.0, -1.0)) {
                        val raw = rawDegrees * direction
                        val shaft = { t: Double -> shaftPose(port, t, boxAxis, source) }
                        val through = { a: Double -> throughShaftPose(shaftAxis, a) }
                        assertSameRotation(
                            increment(through, raw * worldSign),
                            increment(shaft, raw),
                            "自转轴=$boxAxis 来源=$source 端口=$port 轴=$shaftAxis 转速符号=$direction",
                        )
                        cells++
                    }
                }
            }
        }
        assertEquals(3 * 4 * 4 * 2, cells, "3 轴 × 4 来源面 × 4 端口 × 正反转，一格都不能少")
    }

    /**
     * 回归复现：**修复前的换算**（只乘朝外符号 [GearDirection.gearboxPortOutwardSign]）
     * 在自转轴为 X 的端口上必然与贯通件反向，其余端口一致。
     *
     * 这条用例钉住"缺的是哪一半"：谁把渲染手性直接塞进朝外表（让端口表变成两种口径混用），
     * 这里立刻变红 —— 端口表是网络与渲染共用的业务表，不允许掺进渲染手性。
     */
    @Test
    fun `缺自转手性时只有 X 轴端口反向 其余端口一致`() {
        var flipped = 0
        var consistent = 0
        for (boxAxis in GearAxis.entries) {
            val ports = GearDirection.gearboxPorts(boxAxis)
            for (source in ports) {
                for (port in ports) {
                    val worldSign = GearDirection.gearboxPortWorldSign(
                        boxAxis, GearDirection.vectorOf(source), GearDirection.vectorOf(port),
                    )
                    val shaftAxis = GearDirection.axisOf(port)
                    // 修复前的换算：朝外符号，不含自转手性。
                    val legacySign = GearDirection.gearboxPortOutwardSign(boxAxis, source, port)
                    val legacyPose = { t: Double ->
                        Quaternionf(MotionLayerTicker.gearboxBaseRotation(port))
                            .mul(Quaternionf().rotationZ(Math.toRadians(t * legacySign).toFloat()))
                    }
                    val throughPose = { a: Double -> throughShaftPose(shaftAxis, a) }
                    val same = sameRotation(
                        increment(throughPose, rawDegrees * worldSign),
                        increment(legacyPose, rawDegrees),
                    )
                    if (shaftAxis == GearAxis.X) {
                        assertTrue(!same, "自转轴=$boxAxis 端口=$port（自转轴 X）：修复前必须与贯通件反向，否则本用例失去意义")
                        flipped++
                    } else {
                        assertTrue(same, "自转轴=$boxAxis 端口=$port（自转轴 $shaftAxis）：非 X 轴端口修复前就应一致")
                        consistent++
                    }
                }
            }
        }
        // 3 轴 × 4 来源面里，只有 Y 箱与 Z 箱各带 2 个 X 轴端口（X 箱的端口是 U/D/S/N）：
        // 4×2 + 4×2 = 16 格反向，其余 32 格一致。
        assertEquals(16, flipped, "反向的必须正好是 16 格（Y 箱 8 + Z 箱 8）")
        assertEquals(32, consistent, "其余 32 格在修复前就应一致")
    }

    /**
     * 手性只翻方向、**不改幅度**：|模型角| 恒等于 |原始角|。
     *
     * 防的是"用全局缩放 / 全局 −1 把接缝调过去"这类改法 —— 那会一并改掉画出来的转速，
     * 或把另外两个轴也翻掉（主轴用例会红）。
     */
    @Test
    fun `模型角只翻符号 不改变幅值`() {
        for (boxAxis in GearAxis.entries) {
            val ports = GearDirection.gearboxPorts(boxAxis)
            for (source in ports) {
                for (port in ports) {
                    val angle = MotionLayerTicker.gearboxShaftAngle(port, rawDegrees, boxAxis, source)
                    assertEquals(rawDegrees, abs(angle), 1e-9, "自转轴=$boxAxis 来源=$source 端口=$port：幅值必须保持")
                }
            }
        }
    }

    /** 来源面未知（渲染侧 `null`）时同样成立：接线未就绪不能把接缝画错。 */
    @Test
    fun `来源面未知时接缝依然对齐`() {
        var cells = 0
        for (boxAxis in GearAxis.entries) {
            val effective = GearDirection.baseSourceFace(boxAxis)
            for (port in GearDirection.gearboxPorts(boxAxis)) {
                val worldSign = GearDirection.gearboxPortWorldSign(
                    boxAxis, GearDirection.vectorOf(effective), GearDirection.vectorOf(port),
                )
                val shaftAxis = GearDirection.axisOf(port)
                val shaft = { t: Double -> shaftPose(port, t, boxAxis, null) }
                val through = { a: Double -> throughShaftPose(shaftAxis, a) }
                assertSameRotation(
                    increment(through, rawDegrees * worldSign),
                    increment(shaft, rawDegrees),
                    "自转轴=$boxAxis 端口=$port（来源面未知，按 $effective 渲染）",
                )
                cells++
            }
        }
        assertEquals(12, cells, "3 轴 × 4 端口")
    }

    /**
     * 半轴模型必须真的沿**朝外**方向伸出：基座把模型 +Z 送到端口面自己的方向。
     *
     * 这是接缝的几何前提 —— 若基座把 +Z 送到面内，上面那些"同轴"假设就不成立。
     */
    @Test
    fun `半轴朝外 三轴全部端口`() {
        for (boxAxis in GearAxis.entries) {
            for (port in GearDirection.gearboxPorts(boxAxis)) {
                val outward = Vector3f(port.modX.toFloat(), port.modY.toFloat(), port.modZ.toFloat())
                val v = MotionLayerTicker.gearboxBaseRotation(port).transform(Vector3f(0f, 0f, 1f))
                assertTrue(
                    abs(v.x - outward.x) < 1e-5 && abs(v.y - outward.y) < 1e-5 && abs(v.z - outward.z) < 1e-5,
                    "自转轴=$boxAxis 端口=$port：+Z 应指向 $outward，实际 $v",
                )
            }
        }
    }

    /**
     * 抽样人工核对（防"自证"）：三格典型值写成字面量，与 [GearDirection] 两张表手推的结果一致。
     *
     * 口径：模型角符号 = 朝外符号（世界符号 × 轴符号）× 自转手性（X = −1，Y/Z = +1）。
     * - AXIS = Y、来源 EAST、端口 EAST：世界 +1，轴符号 +1 ⇒ 朝外 +1；X 轴手性 −1 ⇒ 模型角 −raw；
     * - AXIS = Y、来源 EAST、端口 SOUTH：世界 −1，轴符号 +1 ⇒ 朝外 −1；Z 轴手性 +1 ⇒ 模型角 −raw；
     * - AXIS = Y、来源 WEST、端口 EAST：世界 −1，轴符号 +1 ⇒ 朝外 −1；X 轴手性 −1 ⇒ 模型角 **+raw**
     *   （这就是"朝外口径与手性同时取反"的那一格，最容易抄错）。
     */
    @Test
    fun `典型格的模型角与手推结果一致`() {
        assertEquals(
            -rawDegrees,
            MotionLayerTicker.gearboxShaftAngle(BlockFace.EAST, rawDegrees, GearAxis.Y, BlockFace.EAST),
            1e-9,
            "AXIS=Y 来源 EAST 端口 EAST：朝外 +1 × 手性 −1 = −1",
        )
        assertEquals(
            -rawDegrees,
            MotionLayerTicker.gearboxShaftAngle(BlockFace.SOUTH, rawDegrees, GearAxis.Y, BlockFace.EAST),
            1e-9,
            "AXIS=Y 来源 EAST 端口 SOUTH：朝外 −1 × 手性 +1 = −1",
        )
        assertEquals(
            rawDegrees,
            MotionLayerTicker.gearboxShaftAngle(BlockFace.EAST, rawDegrees, GearAxis.Y, BlockFace.WEST),
            1e-9,
            "AXIS=Y 来源 WEST 端口 EAST：朝外 −1 × 手性 −1 = +1",
        )
    }

    /**
     * "朝外口径与自转手性同时取反"那一格（AXIS = Y、来源 WEST、端口 EAST）单独算一遍矩阵：
     *
     * 该端口朝外是 +X，但世界符号是 −1（对面那根半轴反向），朝外口径因此是 −1；
     * 再乘 X 轴手性 −1 回到 +1。**两个 −1 抵消，不是漏乘**：
     * 相邻贯通件在世界符号 −1 下画成绕 +X 转 +raw，半轴也必须绕 +X 转 +raw。
     */
    @Test
    fun `朝外口径与手性同时取反的那一格仍然同向`() {
        val port = BlockFace.EAST
        val angle = MotionLayerTicker.gearboxShaftAngle(port, rawDegrees, GearAxis.Y, BlockFace.WEST)
        assertEquals(rawDegrees, angle, 1e-9, "该格模型角应为 +raw")
        val base = Quaternionf(MotionLayerTicker.gearboxBaseRotation(port))
        val aboutOutwardInWorld = Quaternionf(base)
            .mul(Quaternionf().rotationZ(Math.toRadians(angle).toFloat()))
            .mul(Quaternionf(base).invert())
        // 朝外 +X，绕它转 +raw 就是绕 +X 转 +raw。
        assertSameRotation(
            Quaternionf().rotationX(Math.toRadians(rawDegrees).toFloat()),
            aboutOutwardInWorld,
            "来源 WEST 时 EAST 半轴应绕 +X 转 +raw",
        )
        // 相邻贯通件（X 轴、世界符号 −1）画出来正是绕 +X 转 +raw。
        val through = increment({ a -> throughShaftPose(GearAxis.X, a) }, -rawDegrees)
        assertSameRotation(through, aboutOutwardInWorld, "半轴必须与同轴贯通件同向")
    }
}
