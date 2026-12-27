package com.linmumua.mucreate.virtual

import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f

/**
 * **整组帧提交**：把一个刚体结构（机械臂五件、风车各片帆、一组旋转层）的当前姿态
 * 作为**一帧**提交给 [VirtualEntityHub]，而不是让调用方逐个 `display.transformation = ...`。
 *
 * ## 为什么需要「组」这一层
 *
 * 每个 [VirtualDisplay] 的 setter 只是「标脏」，真正的发包由 hub 每 tick 合并一次。
 * 于是逐个写会带来三个真实故障：
 *
 * 1. **断肢**：五个部件分两次写，若中间跨了 tick，客户端会先看到「臂身留在原位、
 *    爪子已到新位」的半帧；
 * 2. **插值窗口不重开**：`INTERP_START` 的值恒为 `0`，而 [VirtualDisplay.interpolationDelay]
 *    的 setter 有「值没变就不发包」的去重（性能前提，不能改）。只写变换不强制重开，
 *    客户端会把插值进度钳在 1.0，画面从连续补间退化成「一跳一跳的台阶」；
 * 3. **被 flush 截在半帧**：调用方普遍复用工作区（同一个 `Quaternionf` 每帧原地改），
 *    若 hub 在两次写之间 flush，拿到的是「一半新一半旧」的数据。
 *
 * ## 事务语义（本类的核心约束）
 *
 * 一次 [Frame.commit] 是**全有或全无**：
 * - 提交前对**每一个**成员做完整预检（仍登记、未销毁）；
 * - 任一成员不满足 → 整帧失败，**一个成员都不写**（不会出现「四个部件动了、一个没动」）；
 * - 代数守卫、帧序号分配、值写入、脏槽位标记、代数/序号水位推进，
 *   全部在 [VirtualEntityHub] 的**同一把锁**内完成（见 `VirtualEntityHub.commitFrame`）；
 * - 后端不可用 → 明确失败，不创建任何真实展示实体兜底。
 *
 * ## 帧的身份与顺序
 *
 * - `structureId`：结构身份（例如 `arm@world:1,2,3`）；
 * - `generation`：结构重建代数。重建后必须 +1；**低于已提交代数的帧一律拒绝**，
 *   否则重建后的新结构会被上一代残留的 ticker 改回旧姿态；
 * - `frameSeq`：同一代内的帧序号。默认由 hub 在锁内自增（并发提交因此天然有序）；
 *   若调用方自己维护序号（例如跨 tick 缓存的帧），可用 [Frame.atSequence] 显式给出，
 *   **不大于已提交序号的帧会被拒绝** —— 这就是「同代旧帧不得覆盖新帧」。
 *
 * ## 失败语义
 *
 * [Result.failure] 非空 = 这一帧**没有**成功落到后端。调用方必须据此明确失败，
 * 不能当成功继续（例如不能因为「视觉已提交」就去扣物品或移除原结构）。
 *
 * @author linmumua
 */
object PacketFrameCommitter {

    /**
     * 一个成员的**不可变姿态快照**。
     *
     * 内部只存 16 个 `float`，**不持有**任何 JOML 对象：
     * - 构造时从入参逐分量复制 → 调用方之后怎么改自己的工作区都不影响本对象；
     * - [translation] / [leftRotation] / [scale] / [rightRotation] 每次返回**新的副本**
     *   → 调用方改返回值也污染不到快照，更拿不到内部状态。
     *
     * 这是「不可变姿态快照」的字面实现：先前版本用 `val Vector3f` 直接持有入参，
     * 既不是防御复制，也把内部可变对象泄给了外部，注释与行为不符。
     */
    class PoseSnapshot private constructor(
        private val tx: Float, private val ty: Float, private val tz: Float,
        private val lx: Float, private val ly: Float, private val lz: Float, private val lw: Float,
        private val sx: Float, private val sy: Float, private val sz: Float,
        private val rx: Float, private val ry: Float, private val rz: Float, private val rw: Float,
    ) {

        /** 平移的一份副本（改它不会影响快照）。 */
        val translation: Vector3f get() = Vector3f(tx, ty, tz)

        /** 左旋的一份副本。 */
        val leftRotation: Quaternionf get() = Quaternionf(lx, ly, lz, lw)

        /** 缩放的一份副本。 */
        val scale: Vector3f get() = Vector3f(sx, sy, sz)

        /** 右旋的一份副本。 */
        val rightRotation: Quaternionf get() = Quaternionf(rx, ry, rz, rw)

        /** 展开成 Bukkit 的 [Transformation]（每次现造，不与任何内部状态共享对象）。 */
        fun toTransformation(): Transformation = Transformation(
            Vector3f(tx, ty, tz),
            Quaternionf(lx, ly, lz, lw),
            Vector3f(sx, sy, sz),
            Quaternionf(rx, ry, rz, rw),
        )

        override fun toString(): String =
            "Pose(t=($tx,$ty,$tz) lr=($lx,$ly,$lz,$lw) s=($sx,$sy,$sz) rr=($rx,$ry,$rz,$rw))"

        companion object {

            /** 从一份 [Transformation] 抓快照（逐分量深拷贝）。 */
            fun of(t: Transformation): PoseSnapshot = PoseSnapshot(
                t.translation.x, t.translation.y, t.translation.z,
                t.leftRotation.x, t.leftRotation.y, t.leftRotation.z, t.leftRotation.w,
                t.scale.x, t.scale.y, t.scale.z,
                t.rightRotation.x, t.rightRotation.y, t.rightRotation.z, t.rightRotation.w,
            )
        }
    }

    /** 一帧的提交结果。 */
    class Result(
        val structureId: String,
        val generation: Int,
        val frameSeq: Long,
        /** 本帧请求的成员数。 */
        val requested: Int,
        /** 真正落到后端的成员数；[ok] 为真时等于 [requested]。 */
        val committed: Int,
        /** 非空 = 本帧失败（原因）；此时 [committed] 一定是 `0`（整组零写入）。 */
        val failure: String?,
    ) {
        val ok: Boolean get() = failure == null

        override fun toString(): String =
            "Frame($structureId gen=$generation seq=$frameSeq committed=$committed/$requested" +
                (failure?.let { " failure=$it" } ?: "") + ")"
    }

    /**
     * 帧守卫的**纯逻辑**部分（无 Bukkit 依赖，可直接单测）。
     *
     * 单独提出来是因为它正是「旧帧覆盖新帧」这类 bug 的唯一判定处：
     * 混在加锁与发包里就只能靠实机复现来验证。
     */
    internal object FrameGuard {

        /** 守卫结论。 */
        sealed interface Verdict {
            data class Accept(val frameSeq: Long) : Verdict
            data class Reject(val reason: String) : Verdict
        }

        /**
         * 判定一帧是否可提交。
         *
         * @param generation 本帧代数
         * @param requestedSeq 调用方指定的帧序号；`null` = 由 hub 自增
         * @param lastGeneration 该结构已提交的最大代数（从未提交为 `null`）
         * @param lastSeq 该结构已提交的最大帧序号（从未提交为 `null`）
         */
        fun decide(generation: Int, requestedSeq: Long?, lastGeneration: Int?, lastSeq: Long?): Verdict {
            if (lastGeneration != null && generation < lastGeneration) {
                return Verdict.Reject(
                    "代数过期：已提交 generation=$lastGeneration，本帧是 $generation（结构已重建，拒绝旧帧）",
                )
            }
            val last = lastSeq ?: 0L
            if (requestedSeq != null && requestedSeq <= last) {
                return Verdict.Reject(
                    "帧序号过期：已提交 seq=$last，本帧是 $requestedSeq（同代旧帧不得覆盖新帧）",
                )
            }
            return Verdict.Accept(requestedSeq ?: (last + 1L))
        }
    }

    /** 结构身份 → 已提交的最大代数（诊断用；真正的守卫在 hub 的锁内完成）。 */
    internal val generations = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** 结构身份 → 已提交的最大帧序号（诊断用）。 */
    internal val sequences = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 开始一帧。
     *
     * @param structureId 结构身份（同一次装配内必须稳定）
     * @param generation 结构代数（重建后 +1）
     */
    fun frame(structureId: String, generation: Int): Frame = Frame(structureId, generation)

    /**
     * 结构被拆除：清掉它的代数/序号记录。
     *
     * 只回收本类与 hub 的诊断记录；不影响已创建的实体（拆除实体是调用方的事）。
     */
    fun release(structureId: String) {
        forget(structureId)
        VirtualEntityHub.releaseFrameState(structureId)
    }

    /**
     * 只清本类的两张诊断表，**不动** hub 的水位。
     *
     * 给 [VirtualEntityHub] 内部用：那里在「最后一名成员消失」时调用，此时 hub 的水位
     * 已经由它自己清掉了，不能再回调 [release]（会绕回来）。
     */
    internal fun forget(structureId: String) {
        generations.remove(structureId)
        sequences.remove(structureId)
    }

    /** 当前记录的最大代数（诊断用；从未提交过为 `null`）。 */
    fun generationOf(structureId: String): Int? = generations[structureId]

    /** 当前记录的最大帧序号（诊断用）。 */
    fun sequenceOf(structureId: String): Long? = sequences[structureId]

    /**
     * 一帧的组装器。**不是线程安全的**，请在一个线程上组装完立刻 [commit]。
     *
     * ```kotlin
     * val r = PacketFrameCommitter.frame("arm@$key", generation)
     *     .pose(base, basePose, interpolationTicks)
     *     .pose(lower, lowerPose, interpolationTicks)
     *     .commit()
     * if (!r.ok) { /* 整帧没落地：不扣物品、不宣称已装配 */ }
     * ```
     */
    class Frame internal constructor(
        private val structureId: String,
        private val generation: Int,
    ) {

        private val entries = ArrayList<VirtualEntityHub.GroupEntry>(8)

        private var requestedSeq: Long? = null

        /**
         * 加入一个成员。
         *
         * @param pose 本帧姿态；`null` = 本帧不改姿态（只重开插值 / 改插值时长）
         * @param interpolationTicks 本帧插值时长；`null` = 不改
         * @param forceInterpolationRestart 是否强制重发插值起点。默认 `true`：
         *        这是「每帧都要重开窗口」的唯一正确默认值；只有「静态层只写一次变换」
         *        这类场景才显式传 `false`。
         */
        fun pose(
            display: VirtualDisplay,
            pose: PoseSnapshot?,
            interpolationTicks: Int? = null,
            forceInterpolationRestart: Boolean = true,
        ): Frame {
            entries += VirtualEntityHub.GroupEntry(
                display = display,
                pose = pose?.toTransformation(),
                interpolationTicks = interpolationTicks,
                forceInterpolationRestart = forceInterpolationRestart,
            )
            return this
        }

        /** [pose] 的便捷重载：直接给一份 [Transformation]（提交前会被逐分量深拷贝）。 */
        fun pose(
            display: VirtualDisplay,
            transformation: Transformation,
            interpolationTicks: Int? = null,
            forceInterpolationRestart: Boolean = true,
        ): Frame = pose(display, PoseSnapshot.of(transformation), interpolationTicks, forceInterpolationRestart)

        /**
         * 显式指定本帧序号（默认由 hub 在锁内自增）。
         *
         * 用途：调用方自己按 tick 编号排帧时，用它保证「同代旧帧不得覆盖新帧」——
         * 不大于已提交序号的帧会被整帧拒绝。
         */
        fun atSequence(frameSeq: Long): Frame {
            requestedSeq = frameSeq
            return this
        }

        /** 已加入的成员数。 */
        val size: Int get() = entries.size

        /**
         * 提交整组。
         *
         * 所有守卫与写入都在 [VirtualEntityHub.commitFrame] 的**同一把锁**内完成：
         * 代数检查、序号分配/比较、逐成员预检、值写入、脏槽位标记、水位推进。
         * 因此不存在「守卫通过后被别的帧插队」或「写了一半个成员」的窗口。
         */
        fun commit(): Result {
            if (entries.isEmpty()) {
                return Result(
                    structureId, generation, requestedSeq ?: (PacketFrameCommitter.sequenceOf(structureId) ?: 0L),
                    0, 0, "空帧（没有成员）",
                )
            }
            if (!VirtualEntityHub.requireAvailable("PacketFrameCommitter[$structureId]")) {
                return Result(
                    structureId, generation, requestedSeq ?: (PacketFrameCommitter.sequenceOf(structureId) ?: 0L),
                    entries.size, 0,
                    "发包后端不可用：" + (VirtualEntityHub.unavailableReason ?: "未知"),
                )
            }
            val outcome = VirtualEntityHub.commitFrame(structureId, generation, requestedSeq, entries)
            if (outcome.failure == null) {
                // 只有真的整组写进去了才更新诊断水位
                PacketFrameCommitter.generations.merge(structureId, generation) { a, b -> maxOf(a, b) }
                PacketFrameCommitter.sequences.merge(structureId, outcome.frameSeq) { a, b -> maxOf(a, b) }
            }
            return Result(
                structureId, generation, outcome.frameSeq, entries.size, outcome.committed, outcome.failure,
            )
        }
    }
}
