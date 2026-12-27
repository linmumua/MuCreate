package com.linmumua.mucreate.rotation.display

/**
 * **采样节拍与发包预算的纯策略**：风车帆、旋转层、运动层（齿轮箱半轴）共用同一套
 * 「多久提交一帧 / 这一 tick 该不该提交」的判定，避免每个生产者各写一份取模逻辑。
 *
 * ## 本类不做什么（这些是别的唯一写者的领域）
 *
 * - **不新建时钟**。全部数值来自 [TickClock]：前视量 [TickClock.foresightTicksFor]、
 *   更新间隔 [TickClock.updateIntervalTicks]、全局分桶 [TickClock.bucketOf]。
 *   本类只是把它们收成一个生产者可以直接调用的入口，不持有任何状态、不推进任何水位；
 * - **不写实体、不碰 Hub**。它只回答「该不该提交」与「一帧覆盖几个成员」的**计数**问题；
 *   真正的组帧提交仍走 `PacketFrameCommitter` / `VirtualEntityHub`（由 packet 组持有）；
 * - **不做 mod 360**。角度一律按**连续未取模**的 θ 比较：取模会在 360°→0° 的瞬间
 *   把「前进」判成「回退」，画面反向抽一下，而 `degrees != lastSent` 的连续比较天然没有这个问题。
 *
 * ## 三条不变式（测试逐条钉住）
 *
 * 1. **无观众不提交**：[shouldSubmit] 在 `viewers <= 0` 时恒为 `false`；
 * 2. **静止最后一帧后 0 更新**：角度与上次已发**逐位相等**就不再提交 —— 注意是「已发」不是
 *    「算出」，否则极小增量会被永久吞掉（`SpinLayerPacketBudgetTest` 已就这一点立过案）；
 * 3. **单段 < 180°、高速缩间隔、低速放间隔**：由 [intervalTicks] 直接继承 [TickClock] 的
 *    角度闸门，本类不另设常量。
 *
 * ## 关于「至少 -50%」的口径
 *
 * 本类只提供**决策**与**计数**，不产生任何带宽数字。离线能证明的是
 * 「同一场景下 `shouldSubmit` 返回 true 的次数下降」，这**不等于**实测发包字节下降；
 * 后者必须在实机上用 `VirtualDiagnostics` 的 SEND/FLUSH 计数与真实玩家验证。
 *
 * @author linmumua
 */
internal object AnimationSampleBudget {

    /** Minecraft 每秒 tick 数。场景计数用；不是可调参数。 */
    const val TICKS_PER_SECOND: Int = 20

    /**
     * 度/tick → RPM 的反算（[TickClock.DEGREES_PER_TICK_PER_RPM] 的逆）。
     *
     * 风车/运动层手里是「度/tick」的速率，而 [TickClock] 的窗口按 RPM 反推；
     * 这层换算放在这里，避免每个生产者自己乘一个 `1 / 0.3` 的魔数。
     */
    fun rpmOf(degreesPerTick: Double): Double =
        if (!degreesPerTick.isFinite()) 0.0 else degreesPerTick / TickClock.DEGREES_PER_TICK_PER_RPM

    /**
     * 该转速（与距离 LOD 档）下的**提交间隔**（tick，恒 ≥ 1）。
     *
     * - 低速 → 前视量大 → 间隔大 → 每秒提交少；
     * - 高速 → 前视量被 170° 角度闸门收窄 → 间隔小 → 每秒提交多（跟手，不靠丢帧）。
     *
     * @param rpm 视觉转速（已含 [TickClock.visualRateScale] 降速；<= 0 表示停转）
     * @param lodFactor 距离 LOD 档（1/2/4，见 [TickClock.foresightTicksFor]）
     * @param maxIntervalTicks 可选上限。旋转层不传（沿用 60 tick 的既有上限）；
     *        风车这类「一圈很长」的结构可传更小的值，避免几十 tick 的前视造成可见滞后。
     */
    fun intervalTicks(rpm: Double, lodFactor: Int = 1, maxIntervalTicks: Long = Long.MAX_VALUE): Long {
        val foresight = TickClock.foresightTicksFor(rpm, lodFactor)
        val interval = TickClock.updateIntervalTicks(foresight)
        // 上限不能把间隔压到 0：0 会让 bucketOf 退化成每 tick 都算新桶（等于不节流）
        return interval.coerceIn(1L, maxIntervalTicks.coerceAtLeast(1L))
    }

    /** [intervalTicks] 的「度/tick」入参重载（风车手里就是这个单位）。 */
    fun intervalTicksForDegreesPerTick(
        degreesPerTick: Double,
        lodFactor: Int = 1,
        maxIntervalTicks: Long = Long.MAX_VALUE,
    ): Long = intervalTicks(rpmOf(degreesPerTick), lodFactor, maxIntervalTicks)

    // ---------------------------------------------------------------- 弦高误差闸门

    /**
     * 默认弦高容差：**1 个模型像素 = 1/16 格**。
     *
     * 为什么必须有这一档：客户端的 Display 插值对 `leftRotation` 走四元数（沿圆弧），
     * 但 `translation` 是**线性**插值 —— 风车帆的平移量 `R(θ)Bᵢ − Bᵢ` 正是随 θ 变化的，
     * 于是两帧之间帆会沿**弦**走而不是沿圆弧走。降频（把间隔拉长）会让这段弦变长、
     * 弦高变大，视觉上是帆「切进圆里」。所以降频不能只保证「单段 < 180°」，
     * 还必须按半径与角位移验证弦高，超差就退回更短的间隔。
     *
     * 1/16 格 = 1 px 是模型贴图的固有像素栅格：低于 1 px 的偏移在方块模型上看不出来。
     */
    const val DEFAULT_CHORD_TOLERANCE_BLOCKS: Double = 1.0 / 16.0

    /**
     * 圆弧用弦近似时的最大偏移（格）：`r × (1 − cos(Δθ / 2))`。
     *
     * @param radiusBlocks 该件到旋转轴的距离（格）
     * @param deltaDegrees 两次提交之间的角位移（度）
     */
    fun chordErrorBlocks(radiusBlocks: Double, deltaDegrees: Double): Double {
        if (!radiusBlocks.isFinite() || radiusBlocks <= 0.0) return 0.0
        if (!deltaDegrees.isFinite()) return Double.POSITIVE_INFINITY
        val half = Math.toRadians(deltaDegrees / 2.0)
        return radiusBlocks * (1.0 - kotlin.math.cos(half))
    }

    /**
     * 在**弦高误差 ≤ [toleranceBlocks]** 的前提下允许的最长提交间隔（tick，恒 ≥ 1）。
     *
     * 先取 [intervalTicks]（转速/LOD 决定的上界），再从它往回收，直到弦高合格。
     * **连 1 tick 都不合格时返回 1** —— 不为了省包把视觉压坏：这时唯一的代价是
     * 该件保持每 tick 提交（等于优化前），并由调用方在诊断里看到「无法降频」。
     *
     * 只有**平移随角度变化**的件需要这一档（风车帆、任何绕轴公转的刚体）。
     * 纯自转件（齿轮箱半轴、旋转层）平移是常量，弦高恒为 0，用 [intervalTicks] 即可。
     *
     * ## 同源要求（这是本闸门成立的前提）
     *
     * 客户端对 `translation` 是**线性**插值。只有当实体写入的 `interpolationDuration`
     * **不大于**提交间隔时，客户端才会在两帧之间补完，渲染点恰好落在弦上，
     * `r·(1−cos(Δθ/2))` 才是**精确**的最大偏差。
     *
     * 若窗口比间隔长（例如 2 倍），新帧到达时客户端还没补完，会从当前渲染值重新定目标，
     * 渲染点变成一串圆周点的**凸组合**，向心漂移量级 `r·Δθ²` —— 约为单弦高的 **8 倍**，
     * 肉眼可见「帆切进圆里」。因此生产侧必须让窗口与间隔同源；
     * 本类不再提供「按任意窗口保守限速」的可选参数，避免有人用它把几何误差合法化。
     * 对照实验见 `WindmillSamplingTest` 里「窗口 2 倍会坏」的行为用例。
     *
     * @param radiusBlocks 该件到旋转轴的最大半径（格）；风车取结构外接球半径
     * @param toleranceBlocks 允许的最大弦高（格），默认 [DEFAULT_CHORD_TOLERANCE_BLOCKS]
     */
    fun intervalTicksWithinChordError(
        rpm: Double,
        radiusBlocks: Double,
        lodFactor: Int = 1,
        maxIntervalTicks: Long = Long.MAX_VALUE,
        toleranceBlocks: Double = DEFAULT_CHORD_TOLERANCE_BLOCKS,
    ): Long {
        val upper = intervalTicks(rpm, lodFactor, maxIntervalTicks)
        val perTick = TickClock.degreesPerTick(rpm)
        // 停转 / 非法转速：没有角位移，就不存在弦高误差
        if (!perTick.isFinite() || perTick <= 0.0) return upper
        var ticks = upper
        while (ticks > 1L && chordErrorBlocks(radiusBlocks, perTick * ticks) > toleranceBlocks) {
            ticks--
        }
        return ticks
    }

    /** 该间隔下弦高是否合格（测试与诊断共用同一判定）。 */
    fun chordErrorAcceptable(
        rpm: Double,
        radiusBlocks: Double,
        intervalTicks: Long,
        toleranceBlocks: Double = DEFAULT_CHORD_TOLERANCE_BLOCKS,
    ): Boolean {
        val perTick = TickClock.degreesPerTick(rpm)
        if (!perTick.isFinite() || perTick <= 0.0) return true
        return chordErrorBlocks(radiusBlocks, perTick * intervalTicks) <= toleranceBlocks
    }

    /**
     * **啮合组件**的提交间隔（tick）：窗口由组内**最快成员**的转速决定。
     *
     * 直接调用 [TickClock.componentForesightTicks]（phase 组的唯一入口），而不是
     * 「反正它等于 foresightTicksFor 就自己写一遍」—— 这样组件口径只有一个来源，
     * 将来那边改了公式（例如按观众 LOD 聚合）本方法自动跟随，测试也会一起动。
     *
     * ## 为什么慢成员必须用这个而不是 [intervalTicks]
     *
     * 生产上同一组（同一个 `drive.clock` 实例）的成员共用**一个** lookAhead 与**一个**分桶：
     * 组窗由最快成员定（保证它的单段仍 < 180°），慢成员被**拉齐**到同一间隔。
     * 若按慢成员自己的转速算间隔，算出的包数会明显低于实机 —— 那是把
     * 「为同步而增加的包」错记成「下降」，属于编造收益。
     *
     * @param maxRpm 组内**最大**视觉转速
     * @param lodFactor 组内最近观众的 LOD 档
     */
    fun componentIntervalTicks(
        maxRpm: Double,
        lodFactor: Int = 1,
        maxIntervalTicks: Long = Long.MAX_VALUE,
    ): Long {
        val lookAhead = TickClock.componentForesightTicks(maxRpm, lodFactor)
        val interval = TickClock.updateIntervalTicks(lookAhead)
        return interval.coerceIn(1L, maxIntervalTicks.coerceAtLeast(1L))
    }

    /** 组件口径下的每成员每秒提交次数。 */
    fun componentUpdatesPerSecond(
        maxRpm: Double,
        lodFactor: Int = 1,
        maxIntervalTicks: Long = Long.MAX_VALUE,
    ): Double {
        if (!maxRpm.isFinite() || maxRpm <= 0.0) return 0.0
        return TICKS_PER_SECOND.toDouble() / componentIntervalTicks(maxRpm, lodFactor, maxIntervalTicks)
    }

    /**
     * 全局 tick 分桶。所有生产者（N 片帆 / 一组齿轮 / 各旋转层）**共用同一分桶**，
     * 于是同一 tick 里该发的件一起发 —— 这是「所有帆一个 phase/time、齿轮共享节拍」的
     * 数值保证，不是靠各自计数器碰巧对齐。
     */
    fun bucketOf(nowTick: Double, intervalTicks: Long): Long = TickClock.bucketOf(nowTick, intervalTicks)

    /**
     * 本 tick 是否到了提交窗口。
     *
     * @param lastBucket 上一次提交所在的分桶（首次调用传 [NO_BUCKET]）
     * @param intervalChanged 本帧的间隔相对上一帧是否变了（转速变化 / 停转）。
     *        **必须**传 true 时立即提交：否则「转速掉到 0」那一帧可能正好落在旧桶里，
     *        最后一帧永远发不出去，风车会停在倒数第二个姿态上。
     */
    fun dueNow(
        nowTick: Double,
        intervalTicks: Long,
        lastBucket: Long,
        intervalChanged: Boolean = false,
    ): Boolean {
        if (intervalChanged) return true
        if (lastBucket == NO_BUCKET) return true
        return bucketOf(nowTick, intervalTicks) != lastBucket
    }

    /** 「还没提交过」的分桶哨兵（真实分桶可以等于任意 long，所以用一个不可能被 floorDiv 产出的值）。 */
    const val NO_BUCKET: Long = Long.MIN_VALUE

    /**
     * 到了窗口之后，这一帧**是否值得真的提交**。
     *
     * 三件事合在一起才叫「有内容可发」：
     * 1. 有观众（`viewers <= 0` → 不发）；
     * 2. 角度是有限值；
     * 3. 与**上次已发**的角度不同（连续未取模比较，静止即 0 更新）。
     *
     * @param lastSentDegrees 上次**真正提交成功**的角度；[Double.NaN] = 还没有过一帧
     *        （首次必定提交，对应「加入/装配时先发一帧全量」）
     */
    fun shouldSubmit(viewers: Int, degrees: Double, lastSentDegrees: Double): Boolean {
        if (viewers <= 0) return false
        if (!degrees.isFinite()) return false
        if (lastSentDegrees.isNaN()) return true
        return degrees != lastSentDegrees
    }

    /**
     * 该实体是否需要**一次全量**（首次/新观众加入）。
     *
     * 只回答「有没有历史帧」：真正给新观众补全量是 Hub 的 reconcile 职责，
     * 这里不重复实现，只让调用方能区分「首帧」与「差量帧」。
     */
    fun needsFullSnapshot(lastSentDegrees: Double): Boolean = lastSentDegrees.isNaN()

    /** 该转速下每片/每件每秒的提交次数（= 20 / 间隔）。停转时为 0。 */
    fun updatesPerSecond(rpm: Double, lodFactor: Int = 1, maxIntervalTicks: Long = Long.MAX_VALUE): Double {
        if (!rpm.isFinite() || rpm <= 0.0) return 0.0
        return TICKS_PER_SECOND.toDouble() / intervalTicks(rpm, lodFactor, maxIntervalTicks)
    }

    /**
     * 整个场景每秒的**提交次数**（= 成员数 × 观众数 × 每件每秒）。
     *
     * 口径说明：这里的「提交」是**一次 metadata 更新**。同一个包会被所有观众复用
     * （见 `VirtualEntityHub.flushTick` 的「同帧只建包一次」），所以
     * `members × viewers` 是**发送次数**，不是**建包次数**；建包次数是 `members × 每秒`。
     * 本方法不猜字节数。
     */
    fun submitsPerSecond(
        members: Int,
        viewers: Int,
        rpm: Double,
        lodFactor: Int = 1,
        maxIntervalTicks: Long = Long.MAX_VALUE,
    ): Double {
        if (members <= 0 || viewers <= 0) return 0.0
        return members.toDouble() * viewers * updatesPerSecond(rpm, lodFactor, maxIntervalTicks)
    }

    /**
     * 同 [updatesPerSecond]，但间隔先过弦高闸门（[intervalTicksWithinChordError]）。
     *
     * 风车帆这类**平移随角度变化**的刚体必须用这个口径：直接用 [updatesPerSecond]
     * 会算出「弦高超出 1 px」的间隔，等于为了省包牺牲视觉。
     */
    fun updatesPerSecondWithinChordError(
        rpm: Double,
        radiusBlocks: Double,
        lodFactor: Int = 1,
        maxIntervalTicks: Long = Long.MAX_VALUE,
        toleranceBlocks: Double = DEFAULT_CHORD_TOLERANCE_BLOCKS,
    ): Double {
        if (!rpm.isFinite() || rpm <= 0.0) return 0.0
        val interval = intervalTicksWithinChordError(rpm, radiusBlocks, lodFactor, maxIntervalTicks, toleranceBlocks)
        return TICKS_PER_SECOND.toDouble() / interval
    }

    /** 同 [submitsPerSecond]，但间隔先过弦高闸门。 */
    fun submitsPerSecondWithinChordError(
        members: Int,
        viewers: Int,
        rpm: Double,
        radiusBlocks: Double,
        lodFactor: Int = 1,
        maxIntervalTicks: Long = Long.MAX_VALUE,
        toleranceBlocks: Double = DEFAULT_CHORD_TOLERANCE_BLOCKS,
    ): Double {
        if (members <= 0 || viewers <= 0) return 0.0
        return members.toDouble() * viewers *
            updatesPerSecondWithinChordError(rpm, radiusBlocks, lodFactor, maxIntervalTicks, toleranceBlocks)
    }

    /**
     * 离线**精确计数**：从 [startTick] 起连续 [ticks] 个 tick，按本策略真正会提交的次数。
     *
     * 逐 tick 调用 [dueNow] / [shouldSubmit]（与生产者接线后调的是同一批函数），
     * 角度按 `startDegrees + degreesPerTick * i` **连续累加、不取模**。
     *
     * ## 为什么要把「推进转速」和「间隔转速」分开
     *
     * 啮合组件（同一台齿轮箱的四根半轴、同一条传动网里的一组齿轮）在生产上**共用组前视窗**：
     * 窗口由**组内最快成员**决定（最快成员单段仍 < 180°），慢成员被**拉齐**到同一个间隔。
     * 如果计数时让每个慢成员按自己的转速算间隔，算出来的包数会明显低于实机 ——
     * 那是把「为同步而增加的包」错记成「下降」，属于编造收益。
     *
     * 所以：`degreesPerTick` 决定**角度怎么走**，[intervalRpm] 决定**多久提交一次**。
     * 单件场景传 `null`（默认 = 自身转速）；组件场景传组内 maxRpm。
     *
     * 这个数**只**代表决策次数；把它当成实测降包收益是错的（实机还要过 Hub 去重、
     * 观众可见性与网络）。测试里必须标注「离线计数」。
     *
     * ## 一处口径上界
     *
     * 组件口径下，生产在 `maxRpm × 0.3 × interval < 0.25`（组内几乎不动）时会**恢复**
     * 0.25° 角度死区，实际提交次数会**少于**本方法算出的值。也就是说本方法是该情形的
     * **上界**：只会少报收益，不会多报。
     */
    fun countUpdates(
        degreesPerTick: Double,
        viewers: Int,
        ticks: Int,
        startTick: Double = 0.0,
        startDegrees: Double = 0.0,
        lodFactor: Int = 1,
        maxIntervalTicks: Long = Long.MAX_VALUE,
        intervalRpm: Double? = null,
        radiusBlocks: Double? = null,
        toleranceBlocks: Double = DEFAULT_CHORD_TOLERANCE_BLOCKS,
    ): Int {
        if (ticks <= 0 || viewers <= 0) return 0
        val effectiveRpm = intervalRpm ?: rpmOf(degreesPerTick)
        val interval = if (radiusBlocks != null) {
            intervalTicksWithinChordError(effectiveRpm, radiusBlocks, lodFactor, maxIntervalTicks, toleranceBlocks)
        } else {
            intervalTicks(effectiveRpm, lodFactor, maxIntervalTicks)
        }
        var bucket = NO_BUCKET
        var lastSent = Double.NaN
        var updates = 0
        for (i in 0 until ticks) {
            val now = startTick + i
            val degrees = startDegrees + degreesPerTick * i
            // 本场景内转速恒定：间隔不变，因此 intervalChanged 恒为 false（不会凭空多出收尾帧）
            if (!dueNow(now, interval, bucket, false)) continue
            bucket = bucketOf(now, interval)
            if (!shouldSubmit(viewers, degrees, lastSent)) continue
            lastSent = degrees
            updates++
        }
        return updates
    }

    /** 停转探针的结果。 */
    class StopProbe(
        /** 转动阶段的提交次数。 */
        val moving: Int,
        /** 转速掉到 0 的那一帧是否补发了收尾帧（必须为 true）。 */
        val finalFrame: Boolean,
        /** 停转稳定后（[idleTicks] 个 tick）的提交次数（必须为 0）。 */
        val idle: Int,
    )

    /**
     * 离线验证「停转最后一帧必须发出、之后 0 更新」。
     *
     * 分三段，全部调用与生产者相同的 [dueNow] / [shouldSubmit]：
     * 1. 以 [degreesPerTick] 走 [movingTicks] 个 tick；
     * 2. 转速变 0 的那一帧：间隔随之改变 → `intervalChanged = true` → 必须提交一次收尾帧；
     * 3. 之后 [idleTicks] 个 tick 角度不再变化 → `shouldSubmit` 恒 false → 0 更新。
     *
     * 这条正是「静止最后一帧后 0 meta」的判定处：若生产者漏了第 2 段，风车会停在
     * 倒数第二个姿态上（差一段角度，肉眼可见）；若漏了第 3 段的比较，停转后仍会每
     * interval tick 重复发同一个姿态。
     */
    fun probeStop(
        degreesPerTick: Double,
        viewers: Int,
        movingTicks: Int,
        idleTicks: Int,
        startTick: Double = 0.0,
        lodFactor: Int = 1,
        maxIntervalTicks: Long = Long.MAX_VALUE,
    ): StopProbe {
        if (viewers <= 0) return StopProbe(0, false, 0)
        val rpm = rpmOf(degreesPerTick)
        val interval = intervalTicks(rpm, lodFactor, maxIntervalTicks)
        var bucket = NO_BUCKET
        var lastSent = Double.NaN
        var moving = 0
        for (i in 0 until movingTicks.coerceAtLeast(0)) {
            val now = startTick + i
            val degrees = degreesPerTick * i
            if (!dueNow(now, interval, bucket, false)) continue
            bucket = bucketOf(now, interval)
            if (!shouldSubmit(viewers, degrees, lastSent)) continue
            lastSent = degrees
            moving++
        }
        // ② 转速变 0：间隔改变 → 必须补一帧（角度取停止时刻的连续值）
        val stopTick = startTick + movingTicks.coerceAtLeast(0)
        val stopDegrees = degreesPerTick * movingTicks.coerceAtLeast(0)
        val stoppedInterval = intervalTicks(0.0, lodFactor, maxIntervalTicks)
        val finalFrame = dueNow(stopTick, stoppedInterval, bucket, true) &&
            shouldSubmit(viewers, stopDegrees, lastSent)
        if (finalFrame) lastSent = stopDegrees
        // ③ 停转保持：角度不再变化 → 0 更新
        var idle = 0
        var idleBucket = bucketOf(stopTick, stoppedInterval)
        for (i in 1..idleTicks.coerceAtLeast(0)) {
            val now = stopTick + i
            if (!dueNow(now, stoppedInterval, idleBucket, false)) continue
            idleBucket = bucketOf(now, stoppedInterval)
            if (!shouldSubmit(viewers, stopDegrees, lastSent)) continue
            lastSent = stopDegrees
            idle++
        }
        return StopProbe(moving, finalFrame, idle)
    }
}
