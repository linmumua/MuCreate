package com.linmumua.mucreate.machine.processing

import com.linmumua.mucreate.gear.GearAxis
import kotlin.math.abs
import kotlin.math.ln

/**
 * 粉碎轮缝隙的纯规则：处理时长、伤害、实体筛选、产物方向（不依赖 Bukkit，便于单测）。
 *
 * 数值逆向自 Create 6.0.10 `CrushingWheelControllerBlockEntity.tick` /
 * `CrushingWheelControllerBlock.updateSpeed`/`checkEntityForProcessing` / `CKinetics.crushingDamage`：
 *
 * - `crushingspeed = |轮转速| / 50`；
 * - 每 tick：`speed = crushingspeed × 4`；
 *   未出配方时 `rate = clamp(speed / log2(堆叠数), 0.25, 20)`（堆叠数 1 时 log2=0，除得 +∞，取上限 20），
 *   已出配方后 `rate = clamp(speed, 0.25, 20)`；`remainingTime -= rate`。
 *   `remainingTime < 20` 且未出配方 → 出配方（整堆每个各摇一次），当 tick 结束；
 *   之后 `remainingTime ≤ 0` → 吐出产物。`remainingTime` 初值 = 配方 `processing_time`。
 * - 伤害：缝隙里的非物品实体**每 tick** `hurt(create:crush, crushingDamage)`，默认 4，
 *   **不随转速缩放**（转速只决定转 / 不转）。原版受击无敌帧使实际效果为每 10 tick 4 点，
 *   所以本插件每个调度周期（10 tick）打一次 4 点，结果相同。
 *   创造模式玩家、和平难度下的玩家不处理。`create:crush` 带 `bypasses_armor` 标签。
 *
 * @author linmumua
 */
object CrushingWheelRules {

    /** Create 默认 `crushingDamage`。 */
    const val CRUSH_DAMAGE = 4.0

    /** 出配方阈值：`remainingTime < 20`。 */
    private const val APPLY_THRESHOLD = 20f

    private const val MIN_RATE = 0.25f
    private const val MAX_RATE = 20f

    /** 控制器的 crushingspeed。 */
    fun crushingSpeed(rpm: Double): Float = (abs(rpm) / 50.0).toFloat()

    /**
     * 一整堆（[count] 个）从进入缝隙到吐出产物的 tick 数，逐 tick 模拟原版。
     *
     * @return 停转返回 null；超过 [ProcessingSpeed.MAX_DURATION_TICKS] 时夹到上限
     */
    fun processTicks(baseDurationTicks: Int, rpm: Double, count: Int): Int? {
        require(baseDurationTicks >= 1) { "基准时长必须 ≥ 1 tick：$baseDurationTicks" }
        require(count >= 1) { "堆叠数必须 ≥ 1：$count" }
        if (!ProcessingSpeed.isWorking(rpm)) return null
        val speed = crushingSpeed(rpm) * 4f
        // 与原版同为 float 运算：count=1 时 log2=0，speed/0 = +∞，夹到 20
        val log2 = ln(count.toDouble()).toFloat() / ln(2.0).toFloat()
        var remaining = baseDurationTicks.toFloat()
        var applied = false
        var ticks = 0
        while (ticks < ProcessingSpeed.MAX_DURATION_TICKS) {
            val rate = (if (applied) speed else speed / log2).coerceIn(MIN_RATE, MAX_RATE)
            remaining -= rate
            ticks++
            if (remaining < APPLY_THRESHOLD && !applied) {
                applied = true
                continue
            }
            if (applied && remaining <= 0f) return ticks
        }
        return ProcessingSpeed.MAX_DURATION_TICKS
    }

    /** 缝隙里实体朝中心的水平拉力（格/tick）：偏移 × 0.5，夹到 ±0.2，夹住不让它被弹出。 */
    fun centerPull(offset: Double): Double = (offset * 0.5).coerceIn(-0.2, 0.2)

    /**
     * 轮顶实体朝缝隙的水平推力（格/tick）。[offset] = 缝隙中心 − 实体坐标（单轴）。
     * 偏移 × 0.25 再加 0.1 的底速（同号），夹到 ±0.4：每周期推一次，地面摩擦下单次滑行约 0.9 格，
     * 足够把站在轮顶中心的玩家（距缝隙边 0.5 + 半身宽 0.3）送进缝隙；已在缝隙上方（|offset|<0.05）不推。
     */
    fun topPush(offset: Double): Double {
        if (abs(offset) < 0.05) return 0.0
        return (offset * 0.25 + Math.copySign(0.1, offset)).coerceIn(-0.4, 0.4)
    }

    /** 一个调度周期（≥10 tick，即一个无敌帧窗口）内应造成的伤害。停转为 0。 */
    fun damageFor(rpm: Double): Double = if (ProcessingSpeed.isWorking(rpm)) CRUSH_DAMAGE else 0.0

    /**
     * 该实体是否应受粉碎伤害。
     *
     * @param living 是否为生物（物品、矿车等不受伤）
     * @param creativeOrSpectator 是玩家且处于创造 / 旁观
     * @param peacefulPlayer 是玩家且世界难度为和平
     */
    fun shouldHurt(living: Boolean, rpm: Double, creativeOrSpectator: Boolean, peacefulPlayer: Boolean): Boolean =
        living && ProcessingSpeed.isWorking(rpm) && !creativeOrSpectator && !peacefulPlayer

    /**
     * 原版无配方物品的处理时长：`itemInserted` 找不到配方时 `remainingTime = 100`，
     * 随后 `applyRecipe` 走 else 分支 `inventory.clear()` —— 物品被粉碎销毁、不产出任何东西。
     */
    const val NO_RECIPE_TICKS = 100

    /** 缝隙上方参与捕获的格数：下落物品 10 tick 能下落约 2 格，只看缝隙一格会被整段漏掉。 */
    const val CAPTURE_ABOVE = 2

    /**
     * 水平面缝隙（两轮上下叠放）的侧面捕获半径（格）。
     *
     * 缝隙是水平面时，上方/下方都是轮子，物品只能从缝隙水平面内、沿出口轴的两侧
     * 进入。只取 1 格：这是传送带末端/轮缘能把物品送进缝隙的最小距离，
     * 再放大就会把旁边路过的传送带上的无关物品也吸进来。
     */
    const val CAPTURE_SIDE = 1

    /**
     * 掉落物是否应被这条缝隙捕获。
     *
     * 与原版 `checkEntityForProcessing` 一致：**不看配方**（无配方物品同样被吸入并最终销毁），
     * 只排除刚从本缝隙吐出的产物（`BypassCrushingWheel`，否则碎石 → 沙砾 → 沙子会被同一缝隙连锁加工、
     * 或产物原地打转）。
     *
     * @param bypassKey 物品上的"刚从某缝隙吐出"标记，没有为 null
     */
    fun shouldCapture(bypassKey: String?, gapKey: String): Boolean = bypassKey != gapKey

    /**
     * 相对缝隙高度 [dy] 处的掉落物是否在捕获范围内。
     *
     * 缝隙是空气（原版有控制器方块托住物品，这里没有），一个 10 tick 周期内下落物品可能已穿过缝隙：
     * 缝隙下一格里**仍在下落**的也算；已经落地的不算（那是落在下方地面 / 传送带上的东西，比如刚吐出的产物）。
     */
    fun inCaptureRange(dy: Int, onGround: Boolean): Boolean = when {
        dy == -1 -> !onGround
        dy in 0..CAPTURE_ABOVE -> true
        else -> false
    }

    /**
     * 水平面缝隙（两轮上下叠放）的侧面捕获口径（水平面内）。
     *
     * 原版里控制器方块托住物品，物品从轮缘切向被带进缝隙；本插件没有控制器方块，
     * 只能在缝隙同层、沿出口轴的两侧各看 [CAPTURE_SIDE] 格。**只接受出口轴上的
     * 一格直线邻格**，垂直于出口轴方向（传送带横向路过）的物品一律不吸，避免误吞。
     * 竖直方向的范围由调用方用 [inCaptureRange]（同层 + 上方 [CAPTURE_ABOVE] 格 +
     * 下方仍在下落的 1 格）另行判定：物品从侧面落入时不会停在缝隙同层等我们扫。
     *
     * @param dx 相对缝隙的 X 偏移
     * @param dz 相对缝隙的 Z 偏移
     * @param exitAxis 出口轴，必须是水平轴；传入 Y 视为不匹配
     */
    fun inSideCaptureRange(dx: Int, dz: Int, exitAxis: GearAxis): Boolean = when (exitAxis) {
        GearAxis.X -> dz == 0 && abs(dx) <= CAPTURE_SIDE
        GearAxis.Z -> dx == 0 && abs(dz) <= CAPTURE_SIDE
        GearAxis.Y -> false
    }

    /** 进度签名：同一实体、同种物品、同堆叠数才继承进度（堆叠变了时长也变）。 */
    fun signature(entityId: String, material: String, count: Int): String = "$entityId:$material:$count"

    /**
     * 整堆处理：原版 `applyRecipe` 对堆里每个物品各摇一次，再把产物合并。
     *
     * 守恒约束：每个 `chance=1` 的产物恰好产出 `amount × count` 个；合并只改堆划分。
     */
    fun rollStack(
        outputs: List<ProcessingRecipes.Output>,
        count: Int,
        random: () -> Double,
    ): List<ProcessingRecipes.Output> {
        val merged = ArrayList<ProcessingRecipes.Output>()
        repeat(count) {
            ProcessingRecipes.roll(outputs, random).forEach { o ->
                val i = merged.indexOfFirst { it.sameItemAs(o) }
                if (i < 0) merged += o else merged[i] = merged[i].copy(amount = merged[i].amount + o.amount)
            }
        }
        return merged
    }

    /** 把合并后的个数按 [maxStack] 拆成若干份（每份 1..maxStack，总数不变）。 */
    fun splitStacks(total: Int, maxStack: Int): List<Int> {
        val cap = maxStack.coerceAtLeast(1)
        val out = ArrayList<Int>()
        var left = total
        while (left > 0) {
            val n = minOf(cap, left)
            out += n
            left -= n
        }
        return out
    }

    /**
     * 出口轴：垂直于缝隙轴 [gapAxis] 和轮轴 [wheelAxis] 的那条轴。
     *
     * 例如两轮沿 X 并排（gap=X）、轮轴 Z → 出口 Y；两轮上下叠放（gap=Y）、轮轴 X → 出口 Z。
     */
    fun exitAxis(gapAxis: GearAxis, wheelAxis: GearAxis): GearAxis {
        require(gapAxis != wheelAxis) { "缝隙轴与轮轴不能相同：$gapAxis" }
        return GearAxis.entries.first { it != gapAxis && it != wheelAxis }
    }

    /**
     * 产物吐出方向（单位偏移）。严格对齐 Create 6.0.10
     * `CrushingWheelBlock.updateControllers` 的 FACING 推导：
     *
     * ```java
     * controllerADO = round(signum(be.getSpeed())) * side.getAxisDirection().getStep();
     * controllerDirVec = wheelAxisVec.cross(sideAxisVec);
     * controllerNewDirection = getNearest(controllerDirVec * controllerADO);
     * ```
     *
     * 这里取缝隙轴**负端**那只轮作参考：它朝另一只轮的方向永远是缝隙轴正方向，
     * `side.getAxisDirection().getStep()` 恒为 +1，所以方向符号只剩
     * `cross(轮轴, 缝隙轴正向) × sign(参考轮转速)`。这样 `pair(a,b)` 与 `pair(b,a)`
     * 会得到同一个出口（见 [CrushingWheelPairing.CrushingPair.referenceRpm]）。
     *
     * 因此：
     * - 两轮水平并排（缝隙 X/Z）时出口竖直：正转朝上、反转朝下（原版如此，不是固定向下）；
     * - 两轮上下叠放（缝隙 Y）时出口水平：随 [signedRpm] 符号左右翻转。
     *
     * @param signedRpm 参考轮（缝隙轴负端那只轮）的 signedRpm
     */
    fun outputDirection(
        gapAxis: GearAxis,
        wheelAxis: GearAxis,
        signedRpm: Double,
    ): Triple<Int, Int, Int> {
        val exit = exitAxis(gapAxis, wheelAxis)
        val crossSign = when (wheelAxis) {
            GearAxis.X -> when (gapAxis) {
                GearAxis.Y -> 1   // X × Y = +Z
                GearAxis.Z -> -1  // X × Z = -Y
                GearAxis.X -> 0
            }
            GearAxis.Y -> when (gapAxis) {
                GearAxis.X -> -1  // Y × X = -Z
                GearAxis.Z -> 1   // Y × Z = +X
                GearAxis.Y -> 0
            }
            GearAxis.Z -> when (gapAxis) {
                GearAxis.X -> 1   // Z × X = +Y
                GearAxis.Y -> -1  // Z × Y = -X
                GearAxis.Z -> 0
            }
        }
        val turn = if (signedRpm < 0) -1 else 1
        val sign = crossSign * turn
        return when (exit) {
            GearAxis.X -> Triple(sign, 0, 0)
            GearAxis.Y -> Triple(0, sign, 0)
            GearAxis.Z -> Triple(0, 0, sign)
        }
    }
}
