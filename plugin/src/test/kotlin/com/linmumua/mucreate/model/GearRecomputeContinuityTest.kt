package com.linmumua.mucreate.model

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearType
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.logging.Logger
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 回归测试：**网络重算不得让已经在转的齿轮跳角**（对齐 Create 原版"放置新件只改之后角速度"）。
 *
 * 用户实测现象：传动网在转时再放一个齿轮，前面已经在转的齿轮会"卡顿一下或重新开始转"。
 * 根因是重算改变的不仅是时钟斜率，还有每件相对网络的 `ratio = m / maxAbs`：
 * `angle = ratio × clock.angleAt(t)` 中 `clock.angleAt(now)` 已是很大的累计角，`ratio` 一变
 * 乘积就整体跳一段（[TrackerRegistry.recomputeGearNetwork] 的 modifier 分支，历史版本此处
 * 直接 `Drive(clock, ratio, phase)`，没有角度补偿）。
 *
 * 本测试用一个"大齿轮带小齿轮、加小齿轮后最大转速翻倍"的最小场景钉死两条语义：
 * 1. **已有件在重算瞬间显示角连续**（差值 < 0.5°）——修复靠每锚点 `offset`；
 * 2. **相邻啮合件相对相位仍满足 meshPhase 半齿关系**——修复靠新件沿啮合边传播补偿。
 *
 * ## 改坏哪一行会变红
 * - 若 [TrackerRegistry] 里 `RotationDrive.Drive(clock, plan.ratio, plan.phase, offsets.getValue(anchor))`
 *   的 `offset` 又被省成默认 0（等价旧实现）→ 第 1 个测试的"已有件连续"断言变红
 *   （大齿轮角会瞬跳约 `Δratio × Θ(now)` 度，远超 0.5°）。
 * - 若 `resolveComponentOffsets` 里已有件的 `old.rawAngleAt(now) - base` 写错符号/漏减 base
 *   → 第 1 个测试变红。
 * - 若新件的传播系数写成 `δ_邻`（漏乘 `m_新/m_邻`）或写成 `m_邻/m_新` → 第 2 个测试的半齿断言变红。
 * - 若 `Drive.rawAngleAt` 忘了加 `offset` → 两个测试都变红。
 *
 * @author linmumua
 */
class GearRecomputeContinuityTest {

    @AfterTest
    fun reset() {
        // rotation-mode 默认就是 modifier，这里显式复位，避免污染后续测试。
        MuCreateSettings.apply(emptyMap<Any, Any>())
    }

    private fun anchorAt(x: Int, y: Int, z: Int, modelId: String, axis: GearAxis = GearAxis.Y, clip: String = "spin") =
        AnimationAnchor(
            world = "world", x = x, y = y, z = z,
            modelId = modelId, clip = clip, rate = 1.0, axis = axis, yOffset = 0.0, mounted = false,
        )

    /** 反射直接塞锚点（不触达 Bukkit 世界 / tracker 生命周期）。 */
    private fun seedAnchors(registry: TrackerRegistry, vararg anchors: AnimationAnchor) {
        val field = TrackerRegistry::class.java.getDeclaredField("anchors")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val list = field.get(registry) as MutableList<AnimationAnchor>
        list.addAll(anchors)
    }

    private fun newRegistry(): TrackerRegistry {
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        return TrackerRegistry(fakePlugin(), Logger.getLogger("GearRecomputeContinuityTest"))
    }

    /** 最短有符号角差（度），落在 (-180, 180]。 */
    private fun angleDiff(a: Double, b: Double): Double {
        var d = (a - b) % 360.0
        if (d <= -180.0) d += 360.0
        if (d > 180.0) d -= 360.0
        return d
    }

    private fun frac(x: Double): Double = ((x % 1.0) + 1.0) % 1.0
    private fun teeth(type: GearType): Int = if (type == GearType.LARGE) 16 else 8

    /**
     * 齿角取模断言：A 在接触方向 α 上的齿位与 B 在反方向的齿位之和必须 ≡ 1/2，
     * 即 A 的齿始终对着 B 的齿间（与 [com.linmumua.mucreate.gear.GearMeshingTest.assertMeshed] 同口径，
     * 但这里直接吃 Drive 的**实际渲染连续角**，从而把每锚点 offset 也纳入校验）。
     */
    private fun assertMeshedByDrive(
        aType: GearType, bType: GearType, axis: GearAxis,
        aDrive: RotationDrive.Drive, bDrive: RotationDrive.Drive, offset: Triple<Int, Int, Int>,
        tick: Double,
    ) {
        val (u, v) = when (axis) {
            GearAxis.Y -> offset.first to offset.third
            GearAxis.X -> offset.second to offset.third
            GearAxis.Z -> offset.first to offset.second
        }
        val alpha = Math.toDegrees(Math.atan2(v.toDouble(), u.toDouble()))
        val na = teeth(aType)
        val nb = teeth(bType)
        var t = tick
        while (t < tick + 120.0) {
            val aAngle = aDrive.rawAngleAt(t)
            val bAngle = bDrive.rawAngleAt(t)
            val sa = frac((alpha - aAngle) * na / 360.0)
            val sb = frac((alpha + 180.0 - bAngle) * nb / 360.0)
            val err = abs(frac(sa + sb) - 0.5)
            assertTrue(err < 1e-6, "$aType ↔ $bType 在 tick=$t 齿没有交错（误差 $err 齿，说明 offset 破坏了啮合相位）")
            t += 3.7
        }
    }

    @Test
    fun `新增齿轮改变 maxAbs 时已有件显示角在重算瞬间连续`() {
        val registry = newRegistry()
        // 马达（源，16 RPM）在大齿轮正上方，沿 Y 轴同轴 +1 带动大齿轮。
        val motor = anchorAt(0, 2, 0, "create_creative_motor").copy(clip = "spin_up").copy(clip = "spin_up")
        val large = anchorAt(0, 1, 0, "create_large_cogwheel")
        seedAnchors(registry, motor, large)

        val t0 = 1_000.0
        registry.recomputeGearNetwork("world", t0)

        val oldLarge = assertNotNull(registry.driveOf(large), "大齿轮必须有 Drive")
        val oldMotor = assertNotNull(registry.driveOf(motor), "马达必须有 Drive")
        // 前提确认：确实在转（时钟斜率为正）。
        assertTrue(oldLarge.clock.rateAt(t0) > 0.0, "测试前提：初始网络应在转动，rate=${oldLarge.clock.rateAt(t0)}")

        // 推进一段时间后取"重算前该显示的角"。
        val t1 = t0 + 37.0
        val oldLargeAngle = oldLarge.rawAngleAt(t1)
        val oldMotorAngle = oldMotor.rawAngleAt(t1)

        // 新接入一颗与大齿轮啮合的小齿轮 → 小齿轮转速 = 大齿轮 ×2，网络 maxAbs 翻倍。
        val small = anchorAt(1, 1, 1, "create_cogwheel")
        seedAnchors(registry, small)
        registry.recomputeGearNetwork("world", t1)

        val newLarge = assertNotNull(registry.driveOf(large), "重算后大齿轮仍应有 Drive")
        val newMotor = assertNotNull(registry.driveOf(motor), "重算后马达仍应有 Drive")
        val newSmall = assertNotNull(registry.driveOf(small), "新小齿轮必须有 Drive")

        // 场景确实触发了 maxAbs 变化：已有件 ratio 被重新归一（大齿轮约减半）。
        assertTrue(
            abs(newLarge.ratio - oldLarge.ratio) > 0.1,
            "测试前提：加入小齿轮应改变 maxAbs，使大齿轮 ratio 变化（旧=${oldLarge.ratio} 新=${newLarge.ratio}）",
        )
        // 新件确实与已有件同网：共享同一个 Clock 对象。
        assertSame(newLarge.clock, newSmall.clock, "同一条传动网必须共享同一个 Clock")

        // 核心断言：已有件在 now(=t1) 时刻显示角连续（<0.5°）。
        val dLarge = abs(angleDiff(newLarge.rawAngleAt(t1), oldLargeAngle))
        val dMotor = abs(angleDiff(newMotor.rawAngleAt(t1), oldMotorAngle))
        assertTrue(dLarge < 0.5, "大齿轮重算瞬间跳角 ${dLarge}°（应 <0.5°；offect 若缺失会跳 Δratio×Θ≈数十度）")
        assertTrue(dMotor < 0.5, "马达重算瞬间跳角 ${dMotor}°（应 <0.5°）")

        // 之后仍按新角速度连续推进：大齿轮新角速度 = |ratio|×rate，且在一小段内线性。
        val rate = newLarge.clock.rateAt(t1)
        val expectedStep = newLarge.ratio * rate * 10.0
        val actualStep = newLarge.rawAngleAt(t1 + 10.0) - newLarge.rawAngleAt(t1)
        assertEquals(expectedStep, actualStep, 1e-6, "重算后角速度必须与 ratio×rate 一致")
    }

    @Test
    fun `新件与已有啮合邻居仍满足 meshPhase 半齿关系`() {
        val registry = newRegistry()
        val motor = anchorAt(0, 2, 0, "create_creative_motor").copy(clip = "spin_up").copy(clip = "spin_up")
        val large = anchorAt(0, 1, 0, "create_large_cogwheel")
        seedAnchors(registry, motor, large)
        val t0 = 2_000.0
        registry.recomputeGearNetwork("world", t0)

        // 加一颗斜向啮合的小齿轮（offset 小-大 = (1,0,1)，同 Y 轴斜向 → 大-小啮合）。
        val small = anchorAt(1, 1, 1, "create_cogwheel")
        seedAnchors(registry, small)
        val t1 = t0 + 51.0
        registry.recomputeGearNetwork("world", t1)

        val largeDrive = assertNotNull(registry.driveOf(large))
        val smallDrive = assertNotNull(registry.driveOf(small))

        // 大齿轮(16齿) ↔ 小齿轮(8齿)，小相对大的偏移 (1,0,1)：任意时刻齿都必须交错。
        assertMeshedByDrive(
            GearType.LARGE, GearType.SMALL, GearAxis.Y,
            largeDrive, smallDrive, Triple(1, 0, 1), t1,
        )

        // 另验：新件的速度比确实是 -2（大带小），且与已有件共享时钟 —— 保证是"真啮合"而非各转各的。
        assertEquals(-2.0, smallDrive.ratio / largeDrive.ratio, 1e-9, "小/大 ratio 比值应为 -2")
        assertSame(largeDrive.clock, smallDrive.clock)
    }

    // ---------------------------------------------------------------- 测试替身（与 SpinLayerTakeoverTest 同款）

    private fun fakePlugin(): Plugin = Proxy.newProxyInstance(
        Plugin::class.java.classLoader,
        arrayOf(Plugin::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "toString" -> "FakePlugin"
            "hashCode" -> 1
            "equals" -> false
            else -> defaultValueOf(method.returnType)
        }
    } as Plugin

    private fun defaultValueOf(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Character.TYPE -> '\u0000'
        else -> null
    }
}
