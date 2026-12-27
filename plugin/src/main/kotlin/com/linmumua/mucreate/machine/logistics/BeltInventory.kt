package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.GearAxis
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/** 带端结局（Create `BeltInventory.Ending`）：margin = 物品停在离端头多远。 */
enum class BeltEnding(val margin: Double) { EJECT(0.0), INSERT(0.25), BLOCKED(0.45) }

/** 加工器对带上物品的答复（Create `BeltProcessingBehaviour.ProcessingResult`）。 */
sealed class BeltStep<out T> {
    /** 不处理，物品继续走。 */
    object Pass : BeltStep<Nothing>()

    /** 锁在格中心等待（加工中）。 */
    object Hold : BeltStep<Nothing>()

    /** 用产物替换该物品（空表 = 消耗掉），解锁后继续走。 */
    data class Replace<T>(val stacks: List<T>) : BeltStep<T>()

    /**
     * Create `TransportedResult.convertToAndLeaveHeld`：[outputs] 放在本条目前方（朝运动方向）放行前进，
     * [held]（剩余原料）留在原位置继续锁定；held 为 null 时等同于 [Replace]。
     */
    data class ReplaceAndHold<T>(val outputs: List<T>, val held: T?) : BeltStep<T>()
}

/** 带上的一件物品。[pos] 沿 start→end 计（0 = start 格外沿，start 格中心 = 0.5）。 */
class BeltEntry<T>(var stack: T, var pos: Double, var side: Double = 0.0, val angle: Int = 0) {
    var locked = false
}

/**
 * 一条传送带的带内库存，口径取自 Create 6.0.10 `BeltInventory.tick`：
 * - 从最前面的物品往后逐个推进；与前一件的间距不足 [SPACING] 就停（`diff <= 1 → noMovement`）；
 * - 快到端头时按 [BeltEnding.margin] 缩短可走距离，到头 EJECT / INSERT 交给 exit；
 * - 经过格中心时问加工器，Hold 就锁在中心 + 1/512（同 Create，避免放行后再触发）；
 * - 横向偏移按 `diff * |move| * 6` 收向中线。
 *
 * 纯逻辑，泛型 T 便于单测。所有公开方法同步，跨区域线程的插入/取出与本带 tick 互斥。
 *
 * @author linmumua
 */
class BeltInventory<T>(val length: Int) {

    private val items = ArrayList<BeltEntry<T>>()

    @Synchronized
    fun entries(): List<BeltEntry<T>> = ArrayList(items)

    @get:Synchronized
    val isEmpty: Boolean get() = items.isEmpty()

    /** Create `canInsertAtFromSide`：插入点前后 [INSERT_GAP]（不足一格）内没有别的物品，即该位置未被占用。 */
    @Synchronized
    fun canInsert(pos: Double): Boolean = items.none { abs(it.pos - pos) < INSERT_GAP }

    @Synchronized
    fun insert(stack: T, pos: Double, side: Double = 0.0, angle: Int = 0, force: Boolean = false): BeltEntry<T>? {
        val p = pos.coerceIn(0.0, length.toDouble())
        if (!force && !canInsert(p)) return null
        return BeltEntry(stack, p, side, angle).also { items += it }
    }

    /**
     * **可堆叠插入**：该位置已有同种条目且没堆满时并进去，否则按 [insert] 新建一个条目。
     *
     * 条目不叠（仍然一格一个 [BeltEntry]），但条目内的数量可以堆到 [cap]。
     * 调用方用 [amountOf] / [sameKind] 给出「怎么算同种」「怎么读写数量」，
     * 这样本类不必依赖 Bukkit 的 ItemStack，单测可以用简单类型覆盖同一套逻辑。
     *
     * @param amountOf 读该条目当前数量
     * @param setAmount 写该条目数量
     * @param sameKind 两件是否同种、可以合并
     * @param cap 该物品的数量上限（不可堆叠物品传 1）
     * @param incoming 本次要放入的数量
     * @return 实际进入带内的数量（调用方据此算「放不下的留在来源」）；0 = 一点都没进去
     */
    @Synchronized
    fun insertMerged(
        stack: T,
        incoming: Int,
        pos: Double,
        side: Double = 0.0,
        angle: Int = 0,
        cap: Int,
        amountOf: (T) -> Int,
        setAmount: (T, Int) -> Unit,
        sameKind: (T, T) -> Boolean,
    ): Int {
        if (incoming <= 0) return 0
        val p = pos.coerceIn(0.0, length.toDouble())
        // 同一格（INSERT_GAP 内）已有的同种条目：先尝试并进去
        val near = items.filter { abs(it.pos - p) < INSERT_GAP && sameKind(it.stack, stack) }
            .minByOrNull { abs(it.pos - p) }
        if (near != null) {
            val (merged, rest) = BeltStacking.merge(amountOf(near.stack), incoming, cap)
            val moved = incoming - rest
            if (moved <= 0) return 0
            setAmount(near.stack, merged)
            return moved
        }
        if (!canInsert(p)) return 0
        val moved = minOf(incoming, cap)
        val copy = stack
        setAmount(copy, moved)
        items += BeltEntry(copy, p, side, angle)
        return moved
    }

    /** 取走 [pos] 附近 [radius] 内的物品（玩家空手取回 / 机械臂），最近的在前。 */
    @Synchronized
    fun takeNear(pos: Double, radius: Double, max: Int = Int.MAX_VALUE): List<BeltEntry<T>> {
        val hit = items.filter { abs(it.pos - pos) <= radius }.sortedBy { abs(it.pos - pos) }.take(max)
        items.removeAll(hit.toSet())
        return hit
    }

    @Synchronized
    fun peekNear(pos: Double, radius: Double): BeltEntry<T>? =
        items.filter { abs(it.pos - pos) <= radius }.minByOrNull { abs(it.pos - pos) }

    @Synchronized
    fun clear(): List<BeltEntry<T>> = ArrayList(items).also { items.clear() }

    /**
     * 推进 [delta] 格（带符号，正 = 朝 end）。
     *
     * @param process 物品经过 / 锁在某格中心时询问加工器（参数为格序号 0..length-1）
     * @param exit    物品到端头时交出，返回余量（null = 全部交出）
     * @return 本轮离开带的物品（交出或被加工消耗）
     */
    @Synchronized
    fun tick(
        delta: Double,
        ending: BeltEnding,
        process: (Int, BeltEntry<T>) -> BeltStep<T> = { _, _ -> BeltStep.Pass },
        exit: (BeltEntry<T>) -> T?,
    ): List<BeltEntry<T>> {
        val removed = ArrayList<BeltEntry<T>>()
        if (delta == 0.0 || items.isEmpty()) return removed
        val forward = delta > 0
        val len = length.toDouble()
        fun toU(p: Double) = if (forward) p else len - p
        fun fromU(u: Double) = if (forward) u else len - u
        fun segOf(u: Double) = floor(fromU(u)).toInt().coerceIn(0, length - 1)
        val added = ArrayList<BeltEntry<T>>()

        /** 返回 true = 条目被消耗。[centerU] 为本次所在格中心（ReplaceAndHold 锁定位置）。 */
        fun apply(e: BeltEntry<T>, step: BeltStep<T>, centerU: Double): Boolean {
            when (step) {
                BeltStep.Pass -> e.locked = false
                BeltStep.Hold -> e.locked = true
                is BeltStep.Replace -> {
                    e.locked = false
                    if (step.stacks.isEmpty()) { removed += e; return true }
                    e.stack = step.stacks[0]
                    step.stacks.drop(1).forEach { added += BeltEntry(it, e.pos, e.side, e.angle) }
                }
                is BeltStep.ReplaceAndHold -> {
                    val held = step.held
                    if (held == null) return apply(e, BeltStep.Replace(step.outputs), centerU)
                    // 原料留在格中心继续锁定；产物放在其前方（已过中心，不会被同一加工位再次捕获）
                    e.stack = held
                    e.pos = fromU(centerU + LOCK_NUDGE)
                    e.locked = true
                    val outPos = fromU(centerU + 2 * LOCK_NUDGE)
                    step.outputs.forEach { added += BeltEntry(it, outPos, e.side, e.angle) }
                }
            }
            return false
        }

        fun centerOf(u: Double) = floor(u) + 0.5

        val move = abs(delta)
        var front: BeltEntry<T>? = null
        for (e in items.sortedByDescending { toU(it.pos) }) {
            val stackInFront = front
            front = e
            val u = toU(e.pos)
            if (e.locked) {
                apply(e, process(segOf(u), e), centerOf(u))
                continue
            }
            var movement = move
            if (stackInFront != null) {
                val diff = toU(stackInFront.pos) - u
                if (diff <= SPACING) continue
                movement = min(movement, diff - SPACING)
            }
            var toEnd = len - u
            if (toEnd < movement + 1.0) toEnd -= ending.margin
            val limited = min(movement, toEnd).coerceAtLeast(0.0)
            val next = u + limited
            // 本步经过的格中心：u <= c <= next
            var c = floor(u - 0.5) + 0.5
            if (c < u) c += 1.0
            var stopped = false
            var gone = false
            while (c <= next && c < len) {
                val step = process(segOf(c), e)
                if (step == BeltStep.Hold) {
                    e.pos = fromU(c + LOCK_NUDGE)
                    e.locked = true
                    stopped = true
                    break
                }
                if (apply(e, step, c)) { gone = true; break }
                if (e.locked) { stopped = true; break }
                c += 1.0
            }
            if (gone || stopped) continue
            e.pos = fromU(next)
            val dSide = -e.side
            e.side += (dSide * limited * 6.0).coerceIn(-abs(dSide), abs(dSide))
            if (limited < movement && ending != BeltEnding.BLOCKED && next >= len - ending.margin - 1e-9) {
                val rest = exit(e)
                if (rest == null) removed += e else e.stack = rest
            }
        }
        items.removeAll(removed.toSet())
        items += added
        return removed
    }

    companion object {
        /** 带上物品最小间距（格）。 */
        const val SPACING = 1.0

        /**
         * 插入时与已有物品的最小距离（格）= [SPACING]：同一段（约 1 格）只能有一个物品堆。
         * 曾为 0.5，导致同一格内能塞进两个条目（掉落物连续落下 / 漏斗与掉落物同时进带），展示叠在一起。
         */
        const val INSERT_GAP = SPACING

        /** Create 锁定后把物品挪过中心 1/512，放行后不会被同一加工位再次捕获。 */
        const val LOCK_NUDGE = 1.0 / 512.0
    }
}

/**
 * 带上坐标与世界坐标换算。带上位置 pos 沿 start→end 计，start 格中心 = 0.5。
 *
 * @author linmumua
 */
object BeltCoords {

    /** 世界坐标 (x, z) 在带上的位置（未夹取）。 */
    fun posOf(line: BeltLine, x: Double, z: Double): Double {
        val s = BeltMath.startToEndSign(line)
        val along = if (line.axis == GearAxis.X) x - (line.start.x + 0.5) else z - (line.start.z + 0.5)
        return along * s + 0.5
    }

    /** 世界坐标在带上的横向偏移（相对中线）。 */
    fun sideOf(line: BeltLine, x: Double, z: Double): Double =
        if (line.axis == GearAxis.X) z - (line.start.z + 0.5) else x - (line.start.x + 0.5)

    /** 带上位置 → 相对 start 格中心的 (dx, dz)。 */
    fun offsetOf(line: BeltLine, pos: Double, side: Double): Pair<Double, Double> {
        val d = (pos - 0.5) * BeltMath.startToEndSign(line)
        return if (line.axis == GearAxis.X) d to side else side to d
    }

    /** 某格在带上的序号（0 = start）；不在带上返回 -1。 */
    fun indexOf(line: BeltLine, p: LPos): Int = line.cells.indexOf(p)
}

/**
 * 实体在带上的移动，口径取自 Create 6.0.10 `BeltMovementHandler.transportEntity`
 * （本插件只有水平带，坡道分支不适用）：
 * - `|speed| < 1 RPM` 不动；脚底低于格底 + 0.25 不动；离中线 > 0.75 不动；
 * - 潜行的玩家不被运送（`canBeTransported`）；
 * - 沿带 = 物品同速 `rpm / 480`；居中修正 = `diff * min(|speed|, 0.1) * 4`，有移动输入的生物不居中。
 *
 * **玩家不再走这里**：玩家由 [BeltPlayerMotion] 单独处理（只叠沿轴有限冲量，
 * 不拉中、不顶掉跳跃、不钳带速）。本类仍是物品以外的生物与既有回归的公共口径。
 *
 * **高度窗口的口径（本轮改动）**：带上现在有真实整格碰撞载体
 * （[BeltMath.CARRIER_TOP_Y] = 1.0 格），玩家/生物站在带上时脚底就停在格顶 1.0，
 * 而不是带面模型的 13/16。原窗口上界写死成 `SURFACE_Y + 0.25 = 1.0625`，
 * 站在格顶上只差 1/16 就会掉出窗口 —— 任何浮点漂移、被别的实体顶一下、
 * 或者站在带上的一格薄雪上，都会让人**站着却不再被运送**。
 * 所以上界改为按「真正的站立面高度」算：`max(SURFACE_Y, CARRIER_TOP_Y) + MAX_ABOVE_SURFACE`。
 *
 * @author linmumua
 */
object BeltEntityMotion {

    /** 脚底至少高出格底多少才算站在带上（Create `entity.getY() - 0.25 < pos.getY()` 时跳过）。 */
    const val MIN_HEIGHT = 0.25

    /** 脚底高出站立面超过此值视为离开带面（跳起 / 飞行）。 */
    const val MAX_ABOVE_SURFACE = 0.25

    /**
     * 站立面高度：有碰撞载体时是格顶 [BeltMath.CARRIER_TOP_Y]，没有载体（迁移期的旧带、
     * 或视觉与碰撞都没建起来的格）时退回带面模型高度 [BeltMath.SURFACE_Y]。
     */
    val STAND_SURFACE_Y: Double = maxOf(BeltMath.SURFACE_Y, BeltMath.CARRIER_TOP_Y)

    const val MAX_CENTER_DIFF = 0.75

    /**
     * 每 tick 位移 (沿 X, 沿 Z)；不运送返回 null。
     *
     * @param height     脚底 - 格底 y
     * @param diffCenter 中线坐标 - 实体横向坐标
     */
    fun movement(
        axis: GearAxis, rpm: Double, height: Double, diffCenter: Double,
        sneakingPlayer: Boolean, hasInput: Boolean,
    ): Pair<Double, Double>? {
        if (abs(rpm) < 1.0) return null
        if (sneakingPlayer) return null
        if (height < MIN_HEIGHT || height > STAND_SURFACE_Y + MAX_ABOVE_SURFACE) return null
        if (abs(diffCenter) > MAX_CENTER_DIFF) return null
        val speed = BeltMath.movementSign(axis, rpm) * BeltMath.itemSpeed(rpm)
        val center = if (hasInput) 0.0 else diffCenter * min(abs(speed), 0.1) * 4.0
        return if (axis == GearAxis.X) speed to center else center to speed
    }
}
