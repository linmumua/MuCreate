package com.linmumua.mucreate.rotation.display

/**
 * 旋转层与运动层**共用的时间口径**：采样周期、前视量、插值窗口、单段角位移安全上限。
 *
 * ## 为什么必须共用一套
 *
 * 两层原来各写一套：
 * - 旋转层：全局每 1 tick 扫一次，每层按 `前视量 / 2` 分桶触发，插值时长 = 前视量；
 * - 运动层：全局每 2 tick 扫一次，**在 `now` 采样**（不前视），插值恒为 3 tick。
 *
 * 两个后果都是可见的：
 * 1. **客户端补间终点与采样时刻错位**：运动层把"此刻"的姿态当作目标，却给客户端 3 tick
 *    去补间 —— 客户端永远在追一个已经过时的目标，而旋转层的目标是"未来某刻"。同一台机器
 *    上两类部件对同一时钟的呈现方式不同，变速时会互相错开；
 * 2. **高速半轴会反向**：插值窗口内的角位移一旦 ≥ 180°，四元数走最短弧就会**反向旋转**。
 *    运动层的 3 tick 固定窗口在 `0.3 × rpm × 3 ≥ 180`（约 189 RPM 以上）时必然进入这个区间，
 *    而服主可以把 `max-rotation-speed` 调到 256 甚至更高。
 *
 * 因此本类把口径收成一组纯函数，两层都从这里取，不再各写一份。
 *
 * ## 明确不做的事
 *
 * - **不**把运动层的插值窗口拉长到旋转层那样的 60 tick：运动层（齿轮箱半轴、活塞、滑轮）
 *   要求"跟着转速立刻变"，几秒的滞后比省几个包更糟。
 * - **不**改旋转层的既有数值关系（[SpinLayerDisplay.interpolationTicksFor] 仍是唯一基准）。
 * - **不**做任何跨机器的相位/转速重新啮合：高速解耦策略保持不变，本类只统一**取数方式**。
 *
 * @author linmumua
 */
internal object TickClock {

    /** 转速 → 每秒角度：1 RPM = 0.3 °/tick（= 9° / 30 RPM，与原版一致）。 */
    const val DEGREES_PER_TICK_PER_RPM: Double = 0.3

    /**
     * 计算窗口上限时用的**设计目标**（度）。
     *
     * 取 170：所有"按角度反推窗口"的地方都以它为目标，给 [HARD_SEGMENT_LIMIT] 留 10° 余量。
     */
    const val MAX_SEGMENT_DEGREES: Double = 170.0

    /**
     * 四元数最短弧的**硬边界**（度）：单段达到 180° 时正转与反转得到同一个四元数，
     * 客户端判不出方向，画面会反向抽一下。
     *
     * 与 [MAX_SEGMENT_DEGREES] 的区别：170 是"算窗口时尽量别超过"的目标，
     * 180 是"绝不能达到"的物理边界。窗口被下限（如运动层至少 2 tick）顶住时，
     * 实际单段角位移可能落在 170~180 之间 —— 那是可接受的，用 170 判会误报不安全。
     */
    const val HARD_SEGMENT_LIMIT: Double = 180.0

    /** 旋转层全局扫描周期（tick）。实际每层按 [updateIntervalTicks] 分桶触发，不是每 tick 都发。 */
    const val SPIN_GLOBAL_PERIOD_TICKS: Long = 1L

    /** 运动层全局扫描周期（tick）。比旋转层慢：运动件数量少、层级电平变化不频繁。 */
    const val MOTION_GLOBAL_PERIOD_TICKS: Long = 2L

    /** 运动层插值/前视的基准时长（tick）。与 [MOTION_GLOBAL_PERIOD_TICKS] 同量级，保证变速跟手。 */
    const val MOTION_BASE_FORESIGHT_TICKS: Int = 3

    /** 运动层前视量的下限（tick）：再短就低于全局扫描周期，等于没有余量。 */
    const val MOTION_MIN_FORESIGHT_TICKS: Int = 2

    /** 距离 LOD 能把前视量放大到的上限（tick）：再长则变速滞后超过 6 秒。 */
    const val LOD_MAX_FORESIGHT_TICKS: Int = 120

    /** 该转速下一 tick 转多少度（幅值）。 */
    fun degreesPerTick(rpm: Double): Double = DEGREES_PER_TICK_PER_RPM * rpm

    /** 该转速在 [ticks] 个 tick 内的角位移（度，幅值）。 */
    fun segmentDegrees(rpm: Double, ticks: Int): Double = degreesPerTick(rpm) * ticks

    /** 该转速在该窗口内是否仍在四元数最短弧的硬边界内（< 180°）。 */
    fun segmentSafe(rpm: Double, ticks: Int): Boolean =
        !rpm.isFinite() || rpm <= 0.0 || segmentDegrees(rpm, ticks) < HARD_SEGMENT_LIMIT

    /**
     * 旋转层的插值时长（= 前视量，tick）：基准值再按距离 LOD 放大，受两道闸门限制。
     *
     * 这两道闸门是"放大但不能破坏最短弧"的唯一手段，取较小值：
     * 1. 角度上限：`floor(170 / (0.3 × rpm))`；
     * 2. 时长上限：[LOD_MAX_FORESIGHT_TICKS]。
     *
     * 结果与基准值 [SpinLayerDisplay.interpolationTicksFor] 取**较大**值：LOD 只能放大不能缩短，
     * 所以 `lodFactor = 1` 时逐位等于基准值，近处观感与优化前完全一致。
     */
    fun foresightTicksFor(rpm: Double, lodFactor: Int): Int {
        val base = SpinLayerDisplay.interpolationTicksFor(rpm)
        if (lodFactor <= 1 || !rpm.isFinite() || rpm <= 0.0) return base
        val angleCap = Math.floor(MAX_SEGMENT_DEGREES / degreesPerTick(rpm)).toInt()
        val scaled = minOf(base * lodFactor, angleCap, LOD_MAX_FORESIGHT_TICKS)
        return maxOf(base, scaled)
    }

    /**
     * **一个传动组件（同一条传动网，共享同一个 [RotationDrive.Clock]）统一的前视窗**（tick）。
     *
     * ## 为什么必须按组件统一，而不是逐件各自算
     *
     * 逐件各自算时，同组里快慢不同的成员会拿到**不同的前视窗**（例如 32 RPM 小齿轮 15 tick、
     * 16 RPM 大齿轮 31 tick）。稳态匀速下没问题（客户端线性补间恰好还原线性角），但一停一启就散：
     * 停转瞬间每层最后一包都是"前视到 `now + 自己的窗`"，而时钟冻结后这一目标都是同一个冻结角 F，
     * 于是各层从各自当前位置**以不同速率爬向 F、爬不同时长**。爬行速率比 = `rate_i × (S − L_i) / W_i`，
     * 只有 `W` 相同时才与真实传动比一致；`W` 不同时啮合关系在停/启瞬态被破坏，低速（窗宽 15/31、
     * 爬行可持续 1.5 秒）肉眼可见"停启不同步/齿对齿"。
     *
     * 因此组件内所有成员必须共用**同一个目标采样时刻、同一个前视窗、同一个分桶**。
     *
     * ## 取值口径：最快成员约束 < 180°，最近观众决定 LOD
     *
     * - 用组内**最大**转速（最快成员）算前视窗：单段角位移 `0.3 × rpm × W` 对最快成员最大，
     *   所以它对 `W` 最敏感，由它决定上限才能保证全组都 < 180°（慢成员单段只会更小，永远安全）；
     * - [lodFactor] 由组内**最近观众**的距离档位给出（见 `SpinLayerTicker.lodFactorFor`），
     *   整组统一放大：能看见整组的地方，整组一起降频，不会出现"半组近看、半组远看"而错开。
     *
     * @param maxRpm 组内最大视觉转速（RPM，已含视觉降速缩放）
     * @param lodFactor 组内最近观众的距离 LOD 档位（1 / 2 / 4）
     */
    fun componentForesightTicks(maxRpm: Double, lodFactor: Int): Int = foresightTicksFor(maxRpm, lodFactor)

    /**
     * 该前视量对应的**更新间隔**（tick）：前视量的一半，至少 1 tick。
     *
     * 间隔必须 ≤ 前视量 / 2，这样上一段插值还没走完下一包就到了，
     * 客户端不会出现"插值完了在等包"的静止空档。
     */
    fun updateIntervalTicks(foresightTicks: Int): Long = (foresightTicks / 2).coerceAtLeast(1).toLong()

    /** 目标采样时刻：现在 + 前视量。客户端插值终点正好落在这一时刻。 */
    fun targetTick(now: Double, foresightTicks: Int): Double = now + foresightTicks

    /**
     * 分桶：把"该不该在这一 tick 发"折算成 `floor(now / interval)` 是否变化。
     *
     * 用**全局 tick** 分桶（而不是每层自己的计数器）是修"相邻件错位"的关键：
     * 各层生成/进入视野的时刻不同，按各自的计数器取模就会在不同 tick 下发，
     * 一旦变速，客户端补间的追赶误差不同步，同轴相邻件就会错开。
     */
    fun bucketOf(now: Double, intervalTicks: Long): Long =
        Math.floorDiv(now.toLong(), intervalTicks.coerceAtLeast(1))

    /**
     * 运动层（连续旋转件，如齿轮箱半轴）的前视量（tick）。
     *
     * 从 [MOTION_BASE_FORESIGHT_TICKS] 起，按最短弧上限往回收，不低于
     * [MOTION_MIN_FORESIGHT_TICKS]。返回值同时用作**插值时长**与**前视量**，
     * 因此单段角位移恒 < [HARD_SEGMENT_LIMIT]（180°）；转速高到 2 tick 都逼近 180° 时，
     * 调用方还应叠加 [visualRateScale] 把视觉转速压回来。
     *
     * 例：32 RPM（9.6°/tick）→ 3 tick / 28.8°；256 RPM（76.8°/tick）→ 2 tick / 153.6°。
     */
    fun motionForesightTicks(rpm: Double): Int {
        if (!rpm.isFinite() || rpm <= 0.0) return MOTION_BASE_FORESIGHT_TICKS
        val angleCap = Math.floor(MAX_SEGMENT_DEGREES / degreesPerTick(rpm)).toInt()
        return minOf(MOTION_BASE_FORESIGHT_TICKS, maxOf(MOTION_MIN_FORESIGHT_TICKS, angleCap))
    }

    /**
     * 视觉降速系数（`0..1`，1 = 按真实转速显示）。直接复用旋转层那套单调压缩曲线。
     *
     * 只有实际转速超过 [SpinLayerDisplay.SAFE_VISUAL_RPM]（默认 `max-rotation-speed = 256`）
     * 时才 < 1；默认配置下**恒为 1**，因此运动层在默认配置下的视觉转速完全不变。
     */
    fun visualRateScale(rpm: Double, highSpeed: Boolean): Double =
        SpinLayerDisplay.visualRateScaleFor(rpm, highSpeed)
}
