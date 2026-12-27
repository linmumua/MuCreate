package com.linmumua.mucreate.rotation.display

/**
 * 「方案 B」的纯计算层：角度与旋转矩阵。**不碰 Bukkit / 模型 / JOML**，单测直接覆盖。
 *
 * 两件事：
 * 1. 角度：θ = 全局服务器 tick × 每 tick 度数 × 方向 + 相位。
 *    转速/方向会变，所以真正的状态是 [SpinMath.Timeline]——它以「上次变速那一刻的角度」
 *    作为新的相位基准继续算，**变速时角度连续**，绝不跳回 0°；
 * 2. 矩阵：绕任一坐标轴的 4×4 旋转，以及「旋转 × 基础矩阵」的刚体旋转。
 *    前乘（R × base）而不是后乘，才能把**离开方块中心的位移**一起转起来
 *    （侧向摆放的盘面、偏心部件必须这样转，否则变成原地自转、位置还错）。
 *
 * 为什么角度和矩阵要抽成纯函数：display 实体的角度错 1 度、轴选错一个分量，
 * 在客户端只表现为「看着怪」，无法用肉眼定位；只有单测能钉住这些不变式。
 *
 * 矩阵布局与 JOML `Matrix4f` 完全一致：**列主序**，`m[col * 4 + row]`，
 * 因此可以直接 `Matrix4f().set(array)` 交给 `setTransformationMatrix`。
 *
 * 思路参考 defCoreLib（`DisplayAnimation.java` 44-50 行的 `rotate`、`CustomBlockRegistry.java`
 * 的 tickAnimations），**只借思路，未复制代码**（该项目为非商业许可证）。
 *
 * @author linmumua
 */
object SpinMath {

    /** 4×4 矩阵的元素个数。 */
    const val MATRIX_SIZE: Int = 16

    /** 取模周期：一整圈。角度只在这个周期内才有几何意义。 */
    const val WRAP: Double = 360.0

    // ──────────────────────────────────────────────────────────────────
    // 角度
    // ──────────────────────────────────────────────────────────────────

    /**
     * 带方向的有符号转速（度 / tick）。
     *
     * @param degreesPerTick 转速大小（**恒正**，只表示「转多快」）
     * @param direction 方向：负数 = 反着转，其余为正向。用符号表达方向，
     *        与传动网「倍率可正可负」的口径一致（负倍率即反转）。
     */
    fun signedRate(degreesPerTick: Double, direction: Int): Double =
        if (direction < 0) -degreesPerTick else degreesPerTick

    /**
     * 无状态角度公式：θ = tick × 每 tick 度数 × 方向 + 相位（单位：度，**不取模**）。
     *
     * 不取模是有意的：调用方要做「角度有没有倒退/跳跃」这类判断时必须看得见真实值；
     * 只有真正拿去建矩阵时才由 [normalize] 收进一圈（见 [rigidRotateInto]）。
     *
     * 常态应该用 [Timeline]（它额外处理变速连续性）；这个函数只用于「锚点钉在 tick 0」的场景
     * 与单测对照。
     */
    fun angleAt(tick: Long, degreesPerTick: Double, direction: Int, phaseDegrees: Double): Double =
        tick.toDouble() * signedRate(degreesPerTick, direction) + phaseDegrees

    /** 把角度收进 [0, 360)。负数、超过一圈都能正确落位（先 floorMod 再加回）。 */
    fun normalize(degrees: Double): Double {
        val m = degrees % WRAP
        return if (m < 0) m + WRAP else m
    }

    /**
     * 一条自转的时间线：以 (基准 tick, 基准角) 为锚点，按**定值斜率**线性推进。
     *
     * 为什么不是「每次都套 [angleAt]」：转速/方向会变。若变速后仍用
     * `tick × 新转速 + 相位` 重算，角度会瞬间跳到另一个值（例如从 900° 跳到 27°），
     * 客户端表现就是齿轮「啪」地弹一下。改法是把**变速时刻当前的角度**当作新相位基准：
     * `[retime]` 记录 (tick, angleAt(tick))，之后继续线性推进。这与传动网
     * `RotationDrive.Clock.retime` 是同一套思路（本类刻意不依赖它，保持纯函数）。
     *
     * 不可变：[retime] 返回新实例，读路径无锁、无共享可变状态。
     */
    class Timeline internal constructor(
        /** 基准 tick。 */
        @JvmField val baseTick: Long,
        /** 基准 tick 处的角度（度）。 */
        @JvmField val baseAngle: Double,
        /** 转速大小（度 / tick，恒正）。 */
        @JvmField val degreesPerTick: Double,
        /** 方向（符号语义见 [signedRate]）。 */
        @JvmField val direction: Int,
    ) {
        /** 有符号转速（度 / tick）。 */
        val rate: Double get() = signedRate(degreesPerTick, direction)

        /** 全局时间 [tick] 处的角度（度，不取模）。 */
        fun angleAt(tick: Long): Double = baseAngle + (tick - baseTick).toDouble() * rate

        /**
         * 变速：在 [tick] 处换斜率，**保持该 tick 的角度严格不变**（连续，不跳回 0°）。
         *
         * 这里刻意**不做取模**：基准角就是要原样承接上一段的角度，
         * 否则「变速瞬间角度不变」这个不变式只能成立到 360° 的整数倍。
         * 大角度带来的精度损失由建矩阵时的 [normalize] 兜住（`cos/sin` 之前先收进一圈）。
         */
        fun retime(tick: Long, degreesPerTick: Double, direction: Int): Timeline =
            Timeline(tick, angleAt(tick), degreesPerTick, direction)

        override fun toString(): String =
            "Timeline(base=$baseTick@${"%.3f".format(baseAngle)}°, rate=${"%.3f".format(rate)}°/tick)"
    }

    /**
     * 从「锚点钉在 tick 0」开始的时间线：此时 [Timeline.angleAt] 恰好等于
     * `tick × 每 tick 度数 × 方向 + 相位`，与无状态公式同口径。
     */
    fun start(degreesPerTick: Double, direction: Int, phaseDegrees: Double = 0.0): Timeline =
        Timeline(0L, phaseDegrees, degreesPerTick, direction)

    // ──────────────────────────────────────────────────────────────────
    // 矩阵
    // ──────────────────────────────────────────────────────────────────

    /** 单位矩阵（列主序）。 */
    fun identity(): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f,
    )

    /** 纯平移矩阵（列主序）。测试与构造基础矩阵时用。 */
    fun translation(tx: Double, ty: Double, tz: Double): FloatArray {
        val m = identity()
        m[12] = tx.toFloat()
        m[13] = ty.toFloat()
        m[14] = tz.toFloat()
        return m
    }

    /**
     * 绕 [axis] 轴旋转 [degrees] 度的旋转矩阵（列主序），写到 [out]。
     *
     * 角度先 [normalize]：矩阵对 360° 取模是不变式，先收进一圈可以避免大角度
     * （tick 上百万时是上千万度）在 `toRadians` 里丢掉精度。
     */
    fun rotationInto(axis: SpinAxis, degrees: Double, out: FloatArray) {
        require(out.size >= MATRIX_SIZE) { "out 至少要 $MATRIX_SIZE 个元素，实际 ${out.size}" }
        fillRotation(axis, normalize(degrees), out, 0)
    }

    /** [rotationInto] 的分配式包装，仅用于测试/一次性场景；每 tick 的热路径用 into 版本。 */
    fun rotation(axis: SpinAxis, degrees: Double): FloatArray =
        FloatArray(MATRIX_SIZE).also { rotationInto(axis, degrees, it) }

    /**
     * 刚体旋转：`out = R(axis, degrees) × base`（**前乘**）。
     *
     * 为什么前乘：基础矩阵里带「离开方块中心的位移」（偏心部件、侧向盘面）。
     * 前乘把整块显示当作刚体绕**方块中心**（= 实体自身位置）转，
     * 位移量随之公转；后乘则是「先转再位移」，位移不跟着转，位置就错了。
     * 这也是 `DisplayAnimation.java` 注释里强调 pre-multiply 的原因（思路借鉴，代码未复制）。
     *
     * 零分配：[out] 由调用方复用（每 tick 每实例都会调用，不能在这里 new）。
     */
    fun rigidRotateInto(base: FloatArray, axis: SpinAxis, degrees: Double, out: FloatArray) {
        require(base.size >= MATRIX_SIZE) { "base 至少要 $MATRIX_SIZE 个元素，实际 ${base.size}" }
        require(out.size >= MATRIX_SIZE) { "out 至少要 $MATRIX_SIZE 个元素，实际 ${out.size}" }
        // 先把 R 写进 out 当草稿，再原地把它换成 R × base。
        // 原地相乘是安全的：逐行处理，先取出 R 的这一整行（4 个数）再写回同一行的 4 个输出列，
        // 被覆盖的正是本行已取出的元素，其它行不会读它。
        fillRotation(axis, normalize(degrees), out, 0)
        for (row in 0 until 4) {
            val r0 = out[row].toDouble()
            val r1 = out[4 + row].toDouble()
            val r2 = out[8 + row].toDouble()
            val r3 = out[12 + row].toDouble()
            for (col in 0 until 4) {
                val cb = col * 4
                out[cb + row] = (
                    r0 * base[cb] + r1 * base[cb + 1] + r2 * base[cb + 2] + r3 * base[cb + 3]
                    ).toFloat()
            }
        }
    }

    /** `out = a × b`（列主序）。[out] 可以与 [a]/[b] 是同一个数组吗？—— 不可以，必须是独立数组。 */
    fun mulInto(a: FloatArray, b: FloatArray, out: FloatArray) {
        for (col in 0 until 4) {
            val cb = col * 4
            for (row in 0 until 4) {
                var sum = 0.0
                for (k in 0 until 4) sum += a[k * 4 + row] * b[cb + k]
                out[cb + row] = sum.toFloat()
            }
        }
    }

    /** 取矩阵的平移分量 (m12, m13, m14)，即「原点被映射到哪里」。测试用。 */
    fun translationOf(m: FloatArray): DoubleArray =
        doubleArrayOf(m[12].toDouble(), m[13].toDouble(), m[14].toDouble())

    /** 用矩阵变换一个点。测试用（验证「绕方块中心」= 原点不动、偏心位移被转起来）。 */
    fun applyPoint(m: FloatArray, x: Double, y: Double, z: Double): DoubleArray = doubleArrayOf(
        m[0] * x + m[4] * y + m[8] * z + m[12],
        m[1] * x + m[5] * y + m[9] * z + m[13],
        m[2] * x + m[6] * y + m[10] * z + m[14],
    )

    /**
     * 把绕 [axis] 轴、已 [normalize] 过的 [degrees] 度的旋转写进 [out]（列主序，从 [offset] 起）。
     *
     * 右手系标准矩阵：
     * ```
     * [ t·x²+c    t·x·y-s·z  t·x·z+s·y ]
     * [ t·x·y+s·z t·y²+c     t·y·z-s·x ]
     * [ t·x·z-s·y t·y·z+s·x  t·z²+c    ]
     * ```
     * 逐轴核对（+90°，右手系）：
     * - X：(0,1,0) → (0,0,1)；
     * - Y：(1,0,0) → (0,0,-1)；
     * - Z：(1,0,0) → (0,1,0)。
     */
    private fun fillRotation(axis: SpinAxis, degrees: Double, out: FloatArray, offset: Int) {
        val rad = Math.toRadians(degrees)
        val c = Math.cos(rad)
        val s = Math.sin(rad)
        val t = 1.0 - c
        val x = axis.vx
        val y = axis.vy
        val z = axis.vz

        val r00 = t * x * x + c
        val r01 = t * x * y - s * z
        val r02 = t * x * z + s * y
        val r10 = t * x * y + s * z
        val r11 = t * y * y + c
        val r12 = t * y * z - s * x
        val r20 = t * x * z - s * y
        val r21 = t * y * z + s * x
        val r22 = t * z * z + c

        // 列主序：out[col*4 + row]
        out[offset] = r00.toFloat()
        out[offset + 1] = r10.toFloat()
        out[offset + 2] = r20.toFloat()
        out[offset + 3] = 0f
        out[offset + 4] = r01.toFloat()
        out[offset + 5] = r11.toFloat()
        out[offset + 6] = r21.toFloat()
        out[offset + 7] = 0f
        out[offset + 8] = r02.toFloat()
        out[offset + 9] = r12.toFloat()
        out[offset + 10] = r22.toFloat()
        out[offset + 11] = 0f
        out[offset + 12] = 0f
        out[offset + 13] = 0f
        out[offset + 14] = 0f
        out[offset + 15] = 1f
    }
}
