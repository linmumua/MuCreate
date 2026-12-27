package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearDirection
import org.bukkit.block.BlockFace
import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 运动层的**发包预算**与"静止就得真的不发"这条不变式。
 *
 * ## 为什么必须用计数来测，而不是看代码里有没有 restartInterpolation
 *
 * 用户的抱怨是具体的：「静止时每 2 tick、4 根半轴 → 每观众 40 条 metadata/秒」。
 * 这个数字要么被算出来、要么就没修好；而"代码里现在只在变了才重启插值"这种阅读结论
 * 在下次重构里随时会失效。所以这里直接拿 [MotionPoseGate]（生产代码里 [MotionDisplay.apply]
 * 的唯一判定处）喂真实角度序列，**数它会放行几帧**，再用同样的口径把包量算出来。
 *
 * ## 计数口径
 *
 * - 扫描周期：[TickClock.MOTION_GLOBAL_PERIOD_TICKS]（2 tick），一个方块 4 根半轴；
 * - 一帧放行 = 一次 `restartInterpolation` + 一次 `setTransformation` = 该部件一条 metadata；
 * - 观众数不计入（[com.linmumua.mucreate.virtual.VirtualEntityHub] 对每个观众发一份，
 *   无观众时直接丢弃脏标记，所以"每观众"就是这个计数本身）。
 */
class MotionBudgetTest {

    private val period = TickClock.MOTION_GLOBAL_PERIOD_TICKS.toInt()

    // ------------------------------------------------------------ 闸门：静止 = 0 帧

    @Test
    fun `静止时第一帧之后完全不再提交`() {
        val gate = MotionPoseGate(Quaternionf(), Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)
        val first = Quaternionf().rotationZ(Math.toRadians(7.5).toFloat())
        assertTrue(gate.poseChanged(first, Vector3f()), "生成后第一帧姿态不同，必须放行")
        gate.record(first, Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)

        // 之后 250 次运行（2 tick × 250 = 500 tick ≈ 25 秒）都算同一个姿态。
        var writes = 0
        repeat(250) {
            val again = Quaternionf().rotationZ(Math.toRadians(7.5).toFloat())
            if (gate.poseChanged(again, Vector3f())) {
                gate.record(again, Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)
                writes++
            }
        }
        assertEquals(0, writes, "静止的齿轮箱在 500 tick 内必须一条 metadata 都不发")
    }

    @Test
    fun `四根半轴静止时每观众 0 条 每秒`() {
        val parts = 4
        val gates = List(parts) { MotionPoseGate(Quaternionf(), Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS) }
        val poses = List(parts) { i ->
            Quaternionf(MotionLayerTicker.gearboxBaseRotation(GearDirection.gearboxPorts(GearAxis.Y)[i]))
                .mul(Quaternionf().rotationZ(Math.toRadians(if (i % 2 == 0) 7.5 else -7.5).toFloat()))
        }
        // 先各自写一帧（真实运行中发生在转速从 0 变为 0 之前，这里直接灌入初值）。
        gates.forEachIndexed { i, g -> g.record(poses[i], Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS) }

        var writes = 0
        val runs = 100 // 200 tick = 10 秒
        repeat(runs) {
            gates.forEachIndexed { i, g ->
                if (g.poseChanged(poses[i], Vector3f())) {
                    g.record(poses[i], Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)
                    writes++
                }
            }
        }
        val perSecond = writes.toDouble() / (runs * period / 20.0)
        assertEquals(0.0, perSecond, 1e-9, "静止齿轮箱（4 轴）每观众每秒必须 0 条，实测 $perSecond")
    }

    /**
     * 运动时的包量：**按生产节拍**（策略间隔 + 分桶 + 姿态闸门）离线复算每观众每秒的帧数。
     *
     * 三个档位分别钉住"降频降在哪、没降在哪"：
     * - 256 RPM：间隔 2、窗口 2 —— 与降频前**完全一致**（高速端不能被降，否则画面变台阶）；
     * - 32 RPM：间隔 4、窗口 8 —— 包数从 10/秒/轴 降到 5/秒/轴（慢速端的主要收益）；
     * - 静止：0。
     */
    @Test
    fun `按生产节拍复算 高速不降 慢速降半`() {
        fun framesPerSecondPerPart(rpm: Double, seconds: Int = 20): Double {
            val ticks = seconds * AnimationSampleBudget.TICKS_PER_SECOND
            val interval = MotionLayerTicker.gearboxSampleIntervalTicksFor(rpm)
            val foresight = MotionLayerTicker.gearboxForesightTicks(rpm, interval)
            var bucket = AnimationSampleBudget.NO_BUCKET
            var lastRpm = Double.NaN
            var lastInterval = 0L
            var raw = 0.0
            val gate = MotionPoseGate(Quaternionf(), Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)
            val face = BlockFace.EAST
            var writes = 0
            var tick = 0
            while (tick <= ticks) {
                val now = tick.toDouble()
                val cadenceChanged = rpm != lastRpm || interval != lastInterval
                if (AnimationSampleBudget.dueNow(now, interval, bucket, cadenceChanged)) {
                    bucket = AnimationSampleBudget.bucketOf(now, interval)
                    lastInterval = interval
                    lastRpm = rpm
                    // 相邻两帧相隔一个采样间隔，机体角按这个间隔推进。
                    raw += TickClock.degreesPerTick(rpm) * interval
                    val angle = Math.toRadians(
                        MotionLayerTicker.gearboxShaftAngle(face, raw, GearAxis.Y, BlockFace.EAST),
                    ).toFloat()
                    val pose = Quaternionf(MotionLayerTicker.gearboxBaseRotation(face))
                        .mul(Quaternionf().rotationZ(angle))
                    if (gate.poseChanged(pose, Vector3f())) {
                        gate.record(pose, Vector3f(), foresight)
                        writes++
                    }
                }
                tick += period
            }
            return writes.toDouble() / seconds
        }

        val high = framesPerSecondPerPart(256.0)
        assertEquals(10.0, high, 0.2, "256 RPM 必须与降频前一致（每 2 tick 一帧），实测 $high")

        val normal = framesPerSecondPerPart(32.0)
        assertEquals(5.0, normal, 0.2, "32 RPM 应降到每 4 tick 一帧 ≈5/秒，实测 $normal")

        val slow = framesPerSecondPerPart(4.0)
        assertEquals(5.0, slow, 0.2, "4 RPM 同样 5/秒（窗口被 8 tick 上限兜住），实测 $slow")

        // 静止：只有"从转速掉到 0"的那一帧收尾，20 秒里 1 帧 ⇒ ≤0.05/秒。
        val still = framesPerSecondPerPart(0.0)
        assertTrue(still <= 0.05, "静止后每 20 秒最多 1 条收尾帧，实测 $still 条/秒")
    }

    /**
     * 停转收尾：转速掉到 0 后必须**正好再放行一帧**（把最终角度交付客户端），之后归零。
     *
     * 少这一帧的表现是"半轴停在上一帧外推出去的过冲角度上"，肉眼可见地比相邻件多转一点。
     */
    @Test
    fun `停转后交付最后一帧 然后归零`() {
        val gate = MotionPoseGate(Quaternionf(), Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)
        val spinning = Quaternionf().rotationZ(Math.toRadians(120.0).toFloat())
        gate.record(spinning, Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)

        // 停转后目标角定格在 120.5°（外推出的一点点），与上一帧不同 → 必须放行。
        val settled = Quaternionf().rotationZ(Math.toRadians(120.5).toFloat())
        assertTrue(gate.poseChanged(settled, Vector3f()), "停转的最后一帧必须交付")
        gate.record(settled, Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)

        // 之后无论跑多少次都不再放行。
        var extra = 0
        repeat(50) {
            val settledAgain = Quaternionf().rotationZ(Math.toRadians(120.5).toFloat())
            if (gate.poseChanged(settledAgain, Vector3f())) extra++
        }
        assertEquals(0, extra, "停转收尾帧之后必须安静")
    }

    @Test
    fun `只有插值时长变化也必须放行一次`() {
        val gate = MotionPoseGate(Quaternionf(), Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)
        val pose = Quaternionf().rotationZ(0.5f)
        // 先建立基线：闸门初值是单位四元数，未 record 之前 pose 当然算"变了"。
        // 本用例要验证的是"姿态不变、只有插值时长变化"这一条，所以必须先把 pose 记为已写过的姿态。
        gate.record(pose, Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)
        assertTrue(!gate.poseChanged(pose, Vector3f()), "姿态没变")
        assertTrue(gate.interpolationChanged(2), "插值时长从默认值变到 2 必须放行")
        gate.record(pose, Vector3f(), 2)
        assertTrue(!gate.interpolationChanged(2), "记录后同一时长不再放行")
    }

    /**
     * 容差边界：容差必须小到不吞掉最慢可视档位的推进，又大到能吸收浮点末位抖动。
     *
     * 最慢档按 0.1 RPM 取（≈0.03°/tick，一个采样周期 0.06°），远大于 1e-6 的容差。
     */
    @Test
    fun `容差不会吞掉慢速运动`() {
        val gate = MotionPoseGate(Quaternionf(), Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)
        val before = Quaternionf().rotationZ(0f)
        gate.record(before, Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)

        val slowStep = Math.toRadians(TickClock.degreesPerTick(0.1) * period).toFloat()
        assertTrue(slowStep > MotionPoseGate.POSE_EPSILON * 100, "0.1 RPM 一个周期的推进必须远大于容差")
        assertTrue(
            gate.poseChanged(Quaternionf().rotationZ(slowStep), Vector3f()),
            "0.1 RPM 的推进必须被放行，否则慢速件会卡帧",
        )
        // 而真正相同的姿态不放行。
        assertTrue(!gate.poseChanged(Quaternionf().rotationZ(0f), Vector3f()), "同一姿态不放行")
    }

    @Test
    fun `平移变化同样被识别`() {
        val gate = MotionPoseGate(Quaternionf(), Vector3f(), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)
        assertTrue(gate.poseChanged(Quaternionf(), Vector3f(0f, 0.0625f, 0f)), "活塞杆位移必须放行")
        gate.record(Quaternionf(), Vector3f(0f, 0.0625f, 0f), MotionDisplay.DEFAULT_INTERPOLATION_TICKS)
        assertTrue(!gate.poseChanged(Quaternionf(), Vector3f(0f, 0.0625f, 0f)), "同一位移不放行")
    }

    // ------------------------------------------------------------ 采样节拍与最短弧

    @Test
    fun `采样间隔与插值窗口成对 且不短于扫描周期`() {
        for (rpm in listOf(0.0, 0.5, 1.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0, 256.0, 512.0)) {
            val visualRpm = rpm * TickClock.visualRateScale(rpm, false)
            val interval = MotionLayerTicker.gearboxSampleIntervalTicksFor(visualRpm)
            val foresight = MotionLayerTicker.gearboxForesightTicks(visualRpm, interval)
            assertTrue(interval >= TickClock.MOTION_GLOBAL_PERIOD_TICKS, "rpm=$rpm 间隔不能短于扫描周期")
            assertTrue(
                foresight >= interval,
                "rpm=$rpm 窗口 $foresight 必须 ≥ 间隔 $interval，否则补间走完下一包还没到（画面会一顿一顿）",
            )
            assertTrue(
                TickClock.segmentDegrees(visualRpm, foresight) < TickClock.HARD_SEGMENT_LIMIT,
                "rpm=$rpm 窗口 $foresight 内的单段角位移必须 < 180°（实测 ${TickClock.segmentDegrees(visualRpm, foresight)}°）",
            )
        }
        // 具体档位：高速端与降频前一致（间隔 2），慢速端被 8 tick 窗口兜住（间隔 4）。
        assertEquals(2L, MotionLayerTicker.gearboxSampleIntervalTicksFor(256.0), "256 RPM")
        assertEquals(2L, MotionLayerTicker.gearboxSampleIntervalTicksFor(128.0), "128 RPM")
        assertEquals(2L, MotionLayerTicker.gearboxSampleIntervalTicksFor(64.0), "64 RPM")
        assertEquals(4L, MotionLayerTicker.gearboxSampleIntervalTicksFor(32.0), "32 RPM")
        assertEquals(4L, MotionLayerTicker.gearboxSampleIntervalTicksFor(4.0), "4 RPM")
        assertEquals(4L, MotionLayerTicker.gearboxSampleIntervalTicksFor(0.0), "静止时策略给 30 tick，被上限压到 4")
        // 窗口：高速被角度闸门压回 2~4，慢速到 8 为止（0.4 秒封顶）。
        assertEquals(2, MotionLayerTicker.gearboxForesightTicks(256.0, 2L), "256 RPM 窗口与降频前相同")
        assertEquals(8, MotionLayerTicker.gearboxForesightTicks(32.0, 4L), "32 RPM 窗口 8 tick")
        // 量化规则本身：向下取整到扫描周期，且不短于它。
        assertEquals(2L, MotionLayerTicker.gearboxSampleIntervalTicks(1L), "策略给 1 也要抬到扫描周期")
        assertEquals(2L, MotionLayerTicker.gearboxSampleIntervalTicks(3L), "3 → 2（宁可多采一帧）")
        assertEquals(4L, MotionLayerTicker.gearboxSampleIntervalTicks(4L))
        assertEquals(4L, MotionLayerTicker.gearboxSampleIntervalTicks(30L), "超上限一律封到 4")
    }

    @Test
    fun `全部档位的单段角位移都在最短弧内`() {
        // 生产把**视觉转速**交给窗口计算，而不是原始转速：
        // `MotionLayerTicker.updateGearbox` 先 `visualRpm = rpm × TickClock.visualRateScale(...)` 再调
        // `gearboxSampleIntervalTicksFor(visualRpm)` / `gearboxForesightTicks(visualRpm, ...)`。
        // 而视觉转速对任意原始转速都**渐近收敛**到 [SpinLayerDisplay.MAX_VISUAL_RPM]（288），
        // 永不越过它 —— 所以这里必须按生产域（视觉转速）取值。
        // 直接用原始 rpm 喂窗口是错的：原始 300 RPM 在生产里只是 279.9 的视觉转速，
        // 窗口 2 tick 也只有 167.9°，并不越界。
        for (rpm in 0..512) {
            val visualRpm = rpm * TickClock.visualRateScale(rpm.toDouble(), false)
            val interval = MotionLayerTicker.gearboxSampleIntervalTicksFor(visualRpm)
            val foresight = MotionLayerTicker.gearboxForesightTicks(visualRpm, interval)
            val segment = TickClock.segmentDegrees(visualRpm, foresight)
            assertTrue(
                segment < TickClock.HARD_SEGMENT_LIMIT,
                "rpm=$rpm（视觉 $visualRpm）窗口 $foresight tick 的单段角位移 $segment° 必须 < 180°，" +
                    "否则四元数会走反向",
            )
        }
        // 生产域上界必须**自己**被钉住（不能只靠上面的循环碰巧覆盖）：
        // 服主可以把 max-rotation-speed 调到 600 甚至更高，原始转速再大，视觉转速也**不超过**
        // MAX_VISUAL_RPM（288，浮点上超大输入会取到恰好 288），于是窗口 2 tick 的单段角位移
        // 恒 ≤ 172.8° < 180° —— 这正是"min=2 的钳制无需降到 1"的依据。
        for (rawRpm in listOf(256.0, 300.0, 512.0, 600.0, 1_000.0, 1_000_000.0)) {
            val visualRpm = rawRpm * TickClock.visualRateScale(rawRpm, false)
            assertTrue(
                visualRpm <= SpinLayerDisplay.MAX_VISUAL_RPM,
                "原始 $rawRpm RPM 的视觉转速 $visualRpm 不得超过 MAX_VISUAL_RPM" +
                    "（${SpinLayerDisplay.MAX_VISUAL_RPM}）",
            )
            val interval = MotionLayerTicker.gearboxSampleIntervalTicksFor(visualRpm)
            val foresight = MotionLayerTicker.gearboxForesightTicks(visualRpm, interval)
            val segment = TickClock.segmentDegrees(visualRpm, foresight)
            assertTrue(
                segment < TickClock.HARD_SEGMENT_LIMIT,
                "原始 $rawRpm RPM（视觉 $visualRpm）窗口 $foresight 的单段 $segment° 必须 < 180°",
            )
        }
        // 最坏点：视觉转速取到软上限 288 时，窗口 2 tick 的单段角位移仍留 7.2° 余量。
        assertEquals(
            172.8, TickClock.segmentDegrees(SpinLayerDisplay.MAX_VISUAL_RPM, 2), 1e-9,
            "视觉转速上界 288 配窗口 2 tick 的单段角位移应为 172.8°（< 180°，余量 7.2°）",
        )
    }

    /**
     * 跨零（角度从 359° 跨到 361°）**不能反向**。
     *
     * 半轴的角度是累计量（不取模），但这条仍要钉：一旦有人在某处引入 `% 360`，
     * 增量会从 +2° 变成 −358°，客户端四元数最短弧就会把这一帧画成反着抽一下。
     */
    @Test
    fun `跨零时相邻两帧的增量方向一致`() {
        val face = BlockFace.EAST
        val axisVec = Vector3f(face.modX.toFloat(), face.modY.toFloat(), face.modZ.toFloat())
        fun poseAt(raw: Double) = Quaternionf(MotionLayerTicker.gearboxBaseRotation(face))
            .mul(
                Quaternionf().rotationZ(
                    Math.toRadians(MotionLayerTicker.gearboxShaftAngle(face, raw, GearAxis.Y, BlockFace.EAST)).toFloat(),
                ),
            )
        fun increment(fromRaw: Double, toRaw: Double): Quaternionf {
            val a = poseAt(fromRaw)
            val b = poseAt(toRaw)
            return Quaternionf(b).mul(Quaternionf(a).invert())
        }

        // 32 RPM = 9.6°/tick，一个采样周期 19.2°；取一段横跨 360° 的序列。
        val step = TickClock.degreesPerTick(32.0) * period
        val raws = listOf(340.0, 340.0 + step, 340.0 + 2 * step, 340.0 + 3 * step)
        val signs = raws.zipWithNext().map { (from, to) ->
            signedAngleDeg(increment(from, to), axisVec)
        }
        assertTrue(signs.all { it > 0 } || signs.all { it < 0 }, "跨零前后增量方向必须一致，实测 $signs")
        assertTrue(signs.all { abs(it) < 90.0 }, "每段增量应远小于 180°，实测 $signs")
        assertTrue(raws.last() > 360.0, "序列必须真的跨过 360°（实际末值 ${raws.last()}）")
    }

    private fun signedAngleDeg(q: Quaternionf, axis: Vector3f): Double {
        val n = Vector3f(axis).normalize()
        // 取一组与轴垂直的正交基 u, v。
        val u = if (abs(n.x) < 0.9f) Vector3f(1f, 0f, 0f).cross(n) else Vector3f(0f, 1f, 0f).cross(n)
        u.normalize()
        val v = Vector3f(n).cross(u).normalize()
        val rotated = q.transform(Vector3f(u))
        return Math.toDegrees(atan2(rotated.dot(v).toDouble(), rotated.dot(u).toDouble()))
    }
}
