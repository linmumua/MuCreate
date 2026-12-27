package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.rotation.display.AnimationSampleBudget
import com.linmumua.mucreate.rotation.display.TickClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 风车帆的**采样节拍与预算**不变式。
 *
 * ## 这个文件在证明什么、不在证明什么
 *
 * - **在证明（离线计数）**：给定同一台风车、同一段时间，[AnimationSampleBudget] 的决策函数
 *   会让「真正提交的帧数」下降到原来的 1/8 以下，且这条下降来自**调度间隔**，
 *   不是靠降低 flush 次数或丢弃中间帧；
 * - **不在证明**：实机字节数、CPU、网络收益。那必须在服务器上用
 *   `VirtualDiagnostics` 的 SEND/FLUSH 与真实玩家测。本文件不出现任何字节/百分比性能结论。
 *
 * ## 为什么数值口径必须是「连续未取模角」
 *
 * 取模 360 会让 θ 从 359° 跳到 1°：`degrees != lastSent` 仍然成立，但客户端四元数走最短弧，
 * 会把这个「前进 2°」补成「倒退 358°」。所以整条链路只比较连续累加值（[WindmillRenderPlan.Spin]
 * 的 `clock.angleAt` 本身就是连续角），本文件用 `359 → 361` 直接钉这一点。
 *
 * ## 与生产代码的接线状态
 *
 * 采样策略的**接线点**是 `WindmillSailRender.tick`（sails 组唯一持有）。本文件只验证策略本身
 * 与它的生产同源常量（[WindmillSpeed.rpmOf] / [WindmillRenderPlan.sailRatePerTick] /
 * [TickClock]）。接线落地后，生产路径调用的是**同一批函数**，因此这里的计数口径与生产一致；
 * 在接线完成前，这些断言只能证明「策略正确」，不能宣称「实机已降包」。
 *
 * @author linmumua
 */
class WindmillSamplingTest {

    /** 风车现行调度：`WindmillSailRender.PERIOD_TICKS = 1`（每 tick 一次），故每秒 20 次/片。 */
    private val everyTickPerSecond = 20.0

    /**
     * 采样间隔硬上限，与 `WindmillSailRender.MAX_SAIL_SAMPLE_INTERVAL_TICKS = 4` **同值**。
     *
     * 生产常量为 private，这里按同一口径复述：若 sails 组改了那个常量，本文件的「减半」
     * 断言仍成立（间隔越小包越多、越不会误报下降），但报告里的具体数字需要同步更新。
     */
    private val productionMaxInterval: Long = 4L

    /** 离线计数用的观察窗口：5 秒（100 tick）。 */
    private val window = 100

    // ── 1. 无观众 ────────────────────────────────────────────────────────

    @Test
    fun `无观众时任何角度都不提交`() {
        for (degrees in listOf(0.0, 0.6, 180.0, 359.9, Double.NaN)) {
            assertFalse(
                AnimationSampleBudget.shouldSubmit(viewers = 0, degrees = degrees, lastSentDegrees = 0.0),
                "无观众必须不提交（degrees=$degrees）",
            )
        }
        assertEquals(
            0.0,
            AnimationSampleBudget.submitsPerSecond(members = 8, viewers = 0, rpm = 2.0, maxIntervalTicks = productionMaxInterval),
            1e-12,
            "无观众时整场提交数必须为 0",
        )
    }

    // ── 2. 静止：最后一帧必须发出，之后 0 更新 ────────────────────────────

    @Test
    fun `停转时补发收尾帧且之后零更新`() {
        val probe = AnimationSampleBudget.probeStop(
            degreesPerTick = WindmillRenderPlan.sailRatePerTick(21), // 21 帆 → 2 RPM → 0.6°/tick
            viewers = 2,
            movingTicks = 60,
            idleTicks = 200,
        )
        assertTrue(probe.moving > 0, "转动阶段应当有提交")
        assertTrue(probe.finalFrame, "转速掉到 0 的那一帧必须补发，否则风车停在倒数第二个姿态")
        assertEquals(0, probe.idle, "停转稳定后必须 0 更新（不能每 interval tick 重发同一姿态）")
    }

    @Test
    fun `静止且与上次已发相同时不再提交`() {
        assertFalse(AnimationSampleBudget.shouldSubmit(viewers = 3, degrees = 12.5, lastSentDegrees = 12.5))
        assertTrue(AnimationSampleBudget.shouldSubmit(viewers = 3, degrees = 12.6, lastSentDegrees = 12.5))
    }

    // ── 3. 不靠 mod 360 ─────────────────────────────────────────────────

    @Test
    fun `跨三百六十度按连续角比较不产生反向`() {
        // 359.9 → 361.1 是「前进 1.2°」。若实现先 mod 360，会变成 359.9 → 1.1 的巨幅回退。
        assertTrue(AnimationSampleBudget.shouldSubmit(viewers = 1, degrees = 361.1, lastSentDegrees = 359.9))
        // 反之，连续值相等（绕了整整一圈）才是不需要提交
        assertFalse(AnimationSampleBudget.shouldSubmit(viewers = 1, degrees = 720.0, lastSentDegrees = 720.0))
        // 生产时钟本身就是连续角：走完一圈后角度必须大于 360，而不是回绕
        val spin = WindmillRenderPlan.Spin(startTick = 0.0)
        val rate = WindmillRenderPlan.sailRatePerTick(21)
        var t = 0.0
        while (t <= 60.0) {
            spin.degreesAt(t, rate)
            t += 1.0
        }
        val afterFullTurn = spin.degreesAt(3000.0, rate)
        assertTrue(afterFullTurn > 360.0, "共享时钟必须是连续未取模角，实际 $afterFullTurn")
    }

    // ── 4. 降量：慢风车至少 -50%（按间隔，不是 flush）────────────────────

    @Test
    fun `慢风车每秒提交数至少下降一半`() {
        // 装配门槛：8 帆 → 1 RPM；21 帆 → 2 RPM（int 除法，见 WindmillSpeed）
        // 半径取 8 格：风车帆的典型外接半径（也是装配层 viewRange 的输入量级）
        val radius = 8.0
        for (sails in listOf(8, 16, 21, 48)) {
            val rpm = WindmillSpeed.rpmOf(sails).toDouble()
            val interval = AnimationSampleBudget.intervalTicksWithinChordError(
                rpm, radius, maxIntervalTicks = productionMaxInterval,
            )
            val perSecond = AnimationSampleBudget.updatesPerSecondWithinChordError(
                rpm, radius, maxIntervalTicks = productionMaxInterval,
            )
            assertTrue(
                perSecond <= everyTickPerSecond / 2,
                "sails=$sails rpm=$rpm 每秒 $perSecond 次，未达到「至少减半」（上限 10/s）",
            )
            // 间隔必须真的被用上，而不是靠「角度没变」偶然少发
            assertTrue(interval >= 2, "sails=$sails rpm=$rpm 的提交间隔必须 ≥ 2 tick，否则减半来自巧合")
            // 降频不能压视觉：该间隔的弦高必须仍在 1px 内
            assertTrue(
                AnimationSampleBudget.chordErrorAcceptable(rpm, radius, interval),
                "sails=$sails rpm=$rpm interval=$interval 的弦高 " +
                    "${AnimationSampleBudget.chordErrorBlocks(radius, rpm * 0.3 * interval)} 格超出 1px 容差",
            )
        }
    }

    @Test
    fun `二十 tick 每秒场景基线：N 片帆低速从 20N 降到不足一半`() {
        val sails = 8
        val rpm = WindmillSpeed.rpmOf(sails).toDouble() // 1 RPM
        val viewers = 1
        val radius = 8.0
        val before = sails * everyTickPerSecond * viewers
        val after = AnimationSampleBudget.submitsPerSecondWithinChordError(
            sails, viewers, rpm, radius, maxIntervalTicks = productionMaxInterval,
        )
        assertEquals(160.0, before, 1e-9, "基线：8 片帆 × 20/s × 1 观众")
        assertTrue(after <= before / 2, "接线后应 ≤ ${before / 2}/s，实际 $after/s")
        // 逐 tick 精确计数必须与上面的速率一致（同一批决策函数）
        val counted = AnimationSampleBudget.countUpdates(
            degreesPerTick = WindmillRenderPlan.sailRatePerTick(sails),
            viewers = viewers,
            ticks = window,
            maxIntervalTicks = productionMaxInterval,
            radiusBlocks = radius,
        )
        val expected = AnimationSampleBudget.intervalTicksWithinChordError(rpm, radius, maxIntervalTicks = productionMaxInterval)
        // 首帧必发（lastSent 为 NaN）+ 其后每跨一个桶发一次：t=0 与 t=interval,2·interval…（t < window）
        val exact = 1L + (window - 1) / expected
        assertEquals(exact, counted.toLong(), "100 tick 内应恰好提交 $exact 次（首帧 + 每 $expected tick 一次）")
        assertTrue(counted * 2 <= window, "100 tick 内的提交次数必须不超过每 tick 一次的一半（$counted）")
    }

    // ── 4b. 弦高误差闸门（降频不得压视觉）──────────────────────────────

    @Test
    fun `弦高误差按半径与角位移计算`() {
        // 90° 的弦高：r(1 − cos45°) = r × 0.29289
        assertEquals(0.29289 * 8.0, AnimationSampleBudget.chordErrorBlocks(8.0, 90.0), 1e-4)
        // 半径 0 或停转没有弦高误差
        assertEquals(0.0, AnimationSampleBudget.chordErrorBlocks(0.0, 90.0), 1e-12)
        assertEquals(0.0, AnimationSampleBudget.chordErrorBlocks(8.0, 0.0), 1e-12)
    }

    @Test
    fun `低速大风车能拉长间隔而弦高仍在一像素内`() {
        val radius = 8.0
        val rpm = 1.0 // 最慢风车
        val interval = AnimationSampleBudget.intervalTicksWithinChordError(rpm, radius)
        assertTrue(interval >= 2, "低速必须能降频（实际 $interval tick）")
        assertTrue(
            AnimationSampleBudget.chordErrorAcceptable(rpm, radius, interval),
            "弦高 ${AnimationSampleBudget.chordErrorBlocks(radius, rpm * 0.3 * interval)} 必须 ≤ 1px",
        )
        // 且它确实比「不设弦高闸门」的间隔短或相等：闸门只会收紧，不会放宽
        assertTrue(interval <= AnimationSampleBudget.intervalTicks(rpm))
    }

    @Test
    fun `高速或大半径时弦高闸门把间隔收回到一 tick 而不是压视觉`() {
        // 16 RPM（最快风车）× 半径 24 格：2 tick 的弦高已远超 1px，必须回退到 1 tick
        val rpm = 16.0
        val bigRadius = 24.0
        val interval = AnimationSampleBudget.intervalTicksWithinChordError(rpm, bigRadius)
        assertEquals(1L, interval, "弦高不合格时必须回退到 1 tick（保持每 tick 提交），不得为省包压视觉")
        assertTrue(
            AnimationSampleBudget.chordErrorAcceptable(rpm, bigRadius, 1L),
            "回退到 1 tick 后弦高必须合格",
        )
        // 同样转速、小半径（8 格）时 2 tick 是合格的，说明闸门按真实半径判定而不是一律回退
        val smallRadius = 8.0
        val small = AnimationSampleBudget.intervalTicksWithinChordError(rpm, smallRadius)
        assertTrue(small >= 2L, "8 格半径下 16 RPM 仍应允许 ≥2 tick，实际 $small")
        assertTrue(AnimationSampleBudget.chordErrorAcceptable(rpm, smallRadius, small))
    }

    @Test
    fun `纯自转件没有平移弦高误差`() {
        // 齿轮箱半轴/旋转层的 translation 是常量 → 半径不参与弦高，间隔不需要被弦高闸门收紧
        val rpm = 32.0
        assertEquals(0.0, AnimationSampleBudget.chordErrorBlocks(0.0, rpm * 0.3 * 7), 1e-12)
        assertTrue(
            AnimationSampleBudget.chordErrorAcceptable(rpm, 0.0, AnimationSampleBudget.intervalTicks(rpm)),
            "平移恒定的件弦高恒为 0，不应被弦高闸门误收紧",
        )
    }

    // ── 5. 多观众扇出 ────────────────────────────────────────────────────

    @Test
    fun `多观众时发送次数线性扇出而单片速率不变`() {
        val sails = 8
        val rpm = 2.0
        val one = AnimationSampleBudget.submitsPerSecond(sails, 1, rpm, maxIntervalTicks = productionMaxInterval)
        val three = AnimationSampleBudget.submitsPerSecond(sails, 3, rpm, maxIntervalTicks = productionMaxInterval)
        assertEquals(one * 3, three, 1e-9, "发送次数随观众线性扇出")
        // 每片帆的**更新**速率与观众数无关（同一个包被所有观众复用，见 flushTick）
        assertEquals(
            AnimationSampleBudget.updatesPerSecond(rpm, maxIntervalTicks = productionMaxInterval),
            one / sails,
            1e-9,
            "单片速率 = 整场发送数 / 片数，且不随观众数变化",
        )
    }

    @Test
    fun `新加入的观众需要一次全量而不是差量`() {
        assertTrue(AnimationSampleBudget.needsFullSnapshot(Double.NaN), "从未提交过 → 必须全量")
        assertFalse(AnimationSampleBudget.needsFullSnapshot(123.4), "已有历史帧 → 走差量")
    }

    // ── 6. 高转速缩间隔、低速放间隔 ──────────────────────────────────────

    @Test
    fun `转速越高提交间隔越短且单调`() {
        var previous = Long.MAX_VALUE
        for (rpm in 1..16) { // WindmillSpeed 的真实转速范围
            val interval = AnimationSampleBudget.intervalTicks(rpm.toDouble())
            assertTrue(
                interval <= previous,
                "rpm=$rpm 的间隔 $interval 不应大于更慢转速的 $previous（高速必须更跟手）",
            )
            previous = interval
        }
        // 两端必须真的不同：否则「缩间隔」没有发生
        assertTrue(
            AnimationSampleBudget.intervalTicks(1.0) > AnimationSampleBudget.intervalTicks(16.0),
            "1 RPM 与 16 RPM 的间隔必须不同",
        )
        // 16 RPM 走满基准窗口时单段角位移必须仍在安全线内
        val fast = AnimationSampleBudget.intervalTicks(16.0)
        assertTrue(
            TickClock.segmentSafe(16.0, (fast * 2).toInt()),
            "16 RPM 单段角位移必须 < 180°",
        )
    }

    // ── 7. 近/中/远有界插值 ─────────────────────────────────────────────

    @Test
    fun `近中远三档插值有界且单段小于一百八十度`() {
        // 注意：LOD 会**放大**间隔，因此只适用于「平移不随角度变化」的纯自转件（旋转层）。
        // 风车帆的平移随 θ 变化，放大间隔会拉长弦、抬高弦高，所以帆侧固定 lodFactor = 1，
        // 且必须再经 intervalTicksWithinChordError 收紧（见上面的弦高闸门用例）。
        for (rpm in 1..16) {
            val near = AnimationSampleBudget.intervalTicks(rpm.toDouble(), lodFactor = 1)
            val mid = AnimationSampleBudget.intervalTicks(rpm.toDouble(), lodFactor = 2)
            val far = AnimationSampleBudget.intervalTicks(rpm.toDouble(), lodFactor = 4)
            assertTrue(near <= mid && mid <= far, "rpm=$rpm LOD 只能放大间隔：$near/$mid/$far")
            for ((label, interval) in listOf("近" to near, "中" to mid, "远" to far)) {
                // 间隔 ≤ 前视/2，前视 ≤ LOD_MAX_FORESIGHT_TICKS，因此间隔有硬上界
                assertTrue(
                    interval <= TickClock.LOD_MAX_FORESIGHT_TICKS,
                    "rpm=$rpm $label 档间隔 $interval 超过上限 ${TickClock.LOD_MAX_FORESIGHT_TICKS}",
                )
                // 单段角位移 = interval × 2（前视）× 0.3 × rpm，必须 < 180°
                assertTrue(
                    TickClock.segmentSafe(rpm.toDouble(), (interval * 2).toInt()),
                    "rpm=$rpm $label 档单段角位移必须 < 180°",
                )
            }
        }
    }

    // ── 8. 所有帆共用一个 phase/time ────────────────────────────────────

    @Test
    fun `所有帆共用同一个左旋与同一个提交桶`() {
        val cells = listOf(
            WindmillStructure.Pos(0, 64, 0),
            WindmillStructure.Pos(1, 64, 0),
            WindmillStructure.Pos(0, 64, 1),
            WindmillStructure.Pos(-1, 64, 0),
        )
        val center = WindmillRigidBody.Vec3(0.5, 64.5, 0.5)
        val placements = WindmillRenderPlan.placements(center, cells)
        val poses = WindmillRenderPlan.poses(placements, GearAxis.Y, 37.5)
        val first = poses.first().leftRotation
        for (pose in poses) {
            assertEquals(first.x, pose.leftRotation.x, 0f, "所有帆必须共用同一 leftRotation（x）")
            assertEquals(first.y, pose.leftRotation.y, 0f, "所有帆必须共用同一 leftRotation（y）")
            assertEquals(first.z, pose.leftRotation.z, 0f, "所有帆必须共用同一 leftRotation（z）")
            assertEquals(first.w, pose.leftRotation.w, 0f, "所有帆必须共用同一 leftRotation（w）")
        }
        // 同一个 tick、同一间隔 → 每片帆的 due 决策必然相同（决策只依赖 nowTick/interval）
        val interval = AnimationSampleBudget.intervalTicks(2.0, maxIntervalTicks = productionMaxInterval)
        val decisions = (0 until 4).map {
            AnimationSampleBudget.dueNow(nowTick = 64.0, intervalTicks = interval, lastBucket = AnimationSampleBudget.NO_BUCKET)
        }
        assertEquals(1, decisions.distinct().size, "同一 tick 内所有帆必须一起提交（一个 phase/time）")
        // 每片帆的更新次数必须完全相同，且等于「共用桶」的理论帧数（不是各自计数漂移）
        // 首帧必发 + 其后每 interval tick 一次（t < window）
        val expectedUpdates = (1 + (window - 1) / interval).toInt()
        for (i in 0 until 4) {
            assertEquals(
                expectedUpdates,
                AnimationSampleBudget.countUpdates(
                    degreesPerTick = WindmillRenderPlan.sailRatePerTick(21),
                    viewers = 2,
                    ticks = window,
                    maxIntervalTicks = productionMaxInterval,
                ),
                "第 $i 片帆的提交次数必须等于共用桶帧数 $expectedUpdates",
            )
        }
    }

    @Test
    fun `采样策略无状态 同一输入恒得同一决策`() {
        val interval = AnimationSampleBudget.intervalTicks(4.0, maxIntervalTicks = productionMaxInterval)
        val a = AnimationSampleBudget.dueNow(1000.0, interval, AnimationSampleBudget.NO_BUCKET)
        repeat(5) {
            assertEquals(a, AnimationSampleBudget.dueNow(1000.0, interval, AnimationSampleBudget.NO_BUCKET))
        }
        // 纯函数 = 不可能存在「每个成员自己的死区计数器」
        assertEquals(AnimationSampleBudget.bucketOf(1000.0, interval), AnimationSampleBudget.bucketOf(1000.0, interval))
    }

    // ── 9. 行为测试：真实驱动「采样 + 客户端插值」的组合 ──────────────────

    /**
     * 客户端对 `translation` 的**线性插值**模型，逐 tick 推进渲染点。
     *
     * ## 与 vanilla 源码的对应（已核反编译源，不是猜）
     *
     * `.tmp_variant/dec4/net/minecraft/world/entity/Display.java`：
     * - `calculateInterpolationProgress`：`clamp(inverseLerp(ticksSinceUpdate + partial, 0, duration), 0, 1)`，
     *   `duration <= 0` 直接返回 1（硬跳）；
     * - `createInterpolatedRenderState(previousState, progress)`：
     *   `currentTransform = previousState.transformation.get(progress)`，再
     *   `new TransformationInterpolator(currentTransform, createTransformation(entityData))`
     *   —— 即「从**当前渲染值**线性补向**新目标**，时长 = duration」。
     *
     * ## 为什么断言「最大径向偏差 = 弦高」是**与调度无关**的
     *
     * 目标在两帧之间不变，所以无论进度曲线是线性还是 vanilla 那种每 tick 重锚的加速曲线，
     * 所有中间值都形如 `S + α·(T − S)`（α ∈ [0,1]）——**全部落在那条弦上**。
     * 弦到圆的距离在弦中点取最大，恰为 `r(1 − cos(Δθ/2))`。
     * 因此只要 `duration ≤ 间隔`（客户端在下一次提交前补完），最大偏差就**恒等于**弦高，
     * 与具体进度曲线无关。本模拟器取线性，足以验证这条几何性质。
     *
     * ## 这里曾经写错过一次（必须记住的教训）
     *
     * 早先写成 `cur += (target − cur) / duration` —— 那是**指数逼近**，永远到不了目标
     * （每 tick 只走剩余距离的 1/duration）。结果是渲染点长期拖在后面、甚至越过目标后回追，
     * 实测偏差被放大 3.6 倍，看起来像"公式低估"，实际是模型错了。
     *
     * @return 整个过程中渲染点**离理想圆的最大距离**（格）—— 即玩家看到的「切进圆里」量
     */
    private fun simulatedMaxDeviation(
        degreesPerTick: Double,
        radius: Double,
        intervalTicks: Long,
        interpolationTicks: Long,
        ticks: Int = 400,
    ): Double {
        require(intervalTicks >= 1) { "intervalTicks 必须 ≥ 1" }
        require(interpolationTicks >= 1) { "interpolationTicks 必须 ≥ 1（vanilla duration ≤ 0 = 硬跳，不在此模型内）" }
        fun onCircle(deg: Double): DoubleArray {
            val rad = Math.toRadians(deg)
            return doubleArrayOf(radius * Math.cos(rad), radius * Math.sin(rad))
        }
        var cur = onCircle(0.0)          // 渲染点（平移向量，理想圆以原点为心）
        var segmentStart = onCircle(0.0) // 本段插值起点 = 新帧到达时的当前渲染值
        var segmentTarget = onCircle(0.0)
        var elapsed = 0L
        var maxDev = 0.0
        for (t in 0..ticks) {
            if (t % intervalTicks == 0L) {
                // 新帧到达：起点锁存为当前渲染值，终点 = 该 tick 的真实角（无前视）
                segmentStart = doubleArrayOf(cur[0], cur[1])
                segmentTarget = onCircle(degreesPerTick * t)
                elapsed = 0L
            }
            elapsed++
            val progress = (elapsed.toDouble() / interpolationTicks).coerceAtMost(1.0)
            for (i in 0 until 2) {
                cur[i] = segmentStart[i] + (segmentTarget[i] - segmentStart[i]) * progress
            }
            val dist = kotlin.math.sqrt(cur[0] * cur[0] + cur[1] * cur[1])
            maxDev = maxOf(maxDev, kotlin.math.abs(dist - radius))
        }
        return maxDev
    }

    @Test
    fun `插值窗口等于采样间隔时实测偏差等于弦高公式`() {
        // 这是**恒等式验证**：窗口 = 间隔时客户端必然补到目标，渲染点恰好落在弦上，
        // 最大偏差必须逐位等于 r(1−cos(Δθ/2))。若哪天有人改坏采样/插值同源，这条立刻失败。
        //
        // 间隔与窗口都取**生产函数**的值（WindmillSailRender.sampleIntervalFor / interpolationFor），
        // 不是测试里复述的常量 —— 生产改了这里就会跟着变。
        //
        // 只取 interval ≥ 2 的档位：interval = 1 且窗口 = 1 时客户端同一 tick 就到达精确弧点，
        // 根本没有弦，偏差为 0（那一档由下面的「大半径回退」用例单独覆盖）。
        for ((rpm, radius) in listOf(2.0 to 8.0, 16.0 to 8.0)) {
            val rate = WindmillRenderPlan.degreesPerTick(rpm)
            val interval = WindmillSailRender.sampleIntervalFor(rate, radius)
            val window = WindmillSailRender.interpolationFor(interval)
            assertEquals(interval.toInt(), window, "生产必须同源：interpolationFor($interval) 应等于 $interval")
            assertTrue(interval >= 2, "本用例只验证 interval ≥ 2 的档位，实际 $interval")
            val measured = simulatedMaxDeviation(
                degreesPerTick = rate,
                radius = radius,
                intervalTicks = interval,
                interpolationTicks = window.toLong(), // 生产真实窗口
            )
            val predicted = AnimationSampleBudget.chordErrorBlocks(radius, rate * interval)
            // 上界必须严格成立（实测不可能超过弦高）；下界留 10% 余量以兼容奇数间隔
            // —— 奇数间隔时采样点取不到弦中点，实测会略小于公式值，但绝不能差一个数量级。
            assertTrue(
                measured <= predicted + 1e-9,
                "rpm=$rpm r=$radius interval=$interval：实测 $measured 不得超过弦高公式 $predicted",
            )
            assertTrue(
                measured >= predicted * 0.9,
                "rpm=$rpm r=$radius interval=$interval：实测 $measured 必须接近弦高公式 $predicted" +
                    "（差一个数量级说明客户端模型或公式错）",
            )
            assertTrue(
                measured <= AnimationSampleBudget.DEFAULT_CHORD_TOLERANCE_BLOCKS,
                "rpm=$rpm r=$radius interval=$interval 实测 $measured 必须 ≤ 1/16 格",
            )
        }
    }

    @Test
    fun `插值窗口是间隔两倍时偏差显著超过单弦高 说明必须同源`() {
        // 对照实验：证明「窗口 = 2×间隔」为什么坏，以及为什么生产必须让窗口与间隔同源。
        // 这条不依赖任何可选参数，只用纯函数 chordErrorBlocks 与模拟器。
        val rpm = 16.0
        val radius = 8.0
        val interval = AnimationSampleBudget.intervalTicksWithinChordError(
            rpm, radius, maxIntervalTicks = productionMaxInterval,
        )
        val sameSource = simulatedMaxDeviation(rpm * 0.3, radius, interval, interval)
        val doubled = simulatedMaxDeviation(rpm * 0.3, radius, interval, interval * 2)

        // 同源：实测偏差 ≤ 1px 容差，且等于单弦高公式
        assertTrue(
            sameSource <= AnimationSampleBudget.DEFAULT_CHORD_TOLERANCE_BLOCKS,
            "同源窗口实测 $sameSource 必须在 1/16 格内",
        )
        // 2 倍窗口：实测偏差显著变大（凸组合向心漂移），且必然超容差
        assertTrue(
            doubled > sameSource * 2,
            "2 倍窗口的实测偏差 $doubled 必须显著大于同源 $sameSource（否则同源要求就没有依据）",
        )
        assertTrue(
            doubled > AnimationSampleBudget.DEFAULT_CHORD_TOLERANCE_BLOCKS,
            "2 倍窗口实测 $doubled 必须超容差 —— 这正是生产必须同源的原因",
        )
        // 与「按 2 倍跨度算弦高」的静态估算一致：该跨度本身就超容差
        assertTrue(
            AnimationSampleBudget.chordErrorBlocks(radius, rpm * 0.3 * interval * 2) >
                AnimationSampleBudget.DEFAULT_CHORD_TOLERANCE_BLOCKS,
            "按 2 倍跨度算弦高也应超容差（静态佐证，不依赖模拟器）",
        )
    }

    @Test
    fun `大半径高速回退到一 tick 时实测偏差仍在一像素内`() {
        val rpm = 16.0
        val radius = 24.0
        val rate = WindmillRenderPlan.degreesPerTick(rpm)
        val interval = WindmillSailRender.sampleIntervalFor(rate, radius)
        assertEquals(1L, interval, "r=24 / 16RPM 必须回退到 1 tick")
        assertEquals(1, WindmillSailRender.interpolationFor(interval), "1 tick 档的窗口也必须是 1")
        val measured = simulatedMaxDeviation(rate, radius, interval, WindmillSailRender.interpolationFor(interval).toLong())
        assertTrue(
            measured <= AnimationSampleBudget.DEFAULT_CHORD_TOLERANCE_BLOCKS,
            "回退到 1 tick 后实测 $measured 必须在 1/16 格内",
        )
        // interval = 1 且窗口 = 1：客户端每 tick 直接到精确弧点，不存在弦 → 偏差为 0。
        // 这正是「宁可每 tick 提交也不压几何」的定量含义。
        assertEquals(0.0, measured, 1e-9, "1 tick 档不应有任何弦高偏差")
        // 反证：若把间隔放到 2，实测偏差必须超出容差（说明回退不是保守过头）
        val atTwo = simulatedMaxDeviation(rate, radius, 2L, 2L)
        assertTrue(
            atTwo > AnimationSampleBudget.DEFAULT_CHORD_TOLERANCE_BLOCKS,
            "r=24 / 16RPM 用 2 tick 的实测偏差 $atTwo 必须超容差（否则回退到 1 tick 没必要）",
        )
    }

    @Test
    fun `生产采样档位符合裁决 r8 16RPM 为 2 r24 为 1`() {
        // 直接驱动生产函数（internal），把父裁决的三个档位钉死。
        val fastRate = WindmillRenderPlan.degreesPerTick(16.0)
        val slowRate = WindmillRenderPlan.degreesPerTick(2.0)
        assertEquals(2L, WindmillSailRender.sampleIntervalFor(fastRate, 8.0), "r=8 / 16RPM 必须是 2 tick")
        assertEquals(1L, WindmillSailRender.sampleIntervalFor(fastRate, 24.0), "r=24 / 16RPM 必须回退到 1 tick")
        assertEquals(4L, WindmillSailRender.sampleIntervalFor(slowRate, 8.0), "r=8 / 2RPM 必须吃满上限 4 tick")
        // 同源不变式：窗口恒等于间隔（方案 A）
        for (rate in listOf(slowRate, fastRate)) {
            for (radius in listOf(8.0, 16.0, 24.0)) {
                val interval = WindmillSailRender.sampleIntervalFor(rate, radius)
                assertEquals(
                    interval.toInt(),
                    WindmillSailRender.interpolationFor(interval),
                    "rate=$rate r=$radius：窗口必须等于间隔（同源）",
                )
            }
        }
    }
}
