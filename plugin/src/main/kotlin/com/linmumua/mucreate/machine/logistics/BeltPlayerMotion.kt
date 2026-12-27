package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.GearAxis
import kotlin.math.abs
import kotlin.math.pow

/**
 * 玩家站在传送带上时该被怎样搬（纯数学，不碰 Bukkit）。
 *
 * ## 为什么玩家不能复用 [BeltEntityMotion]
 *
 * 原版 Create `BeltMovementHandler.transportEntity` 对**所有**实体都调
 * `entityIn.move(MoverType.SELF, movement)`：那是一次「带碰撞的真实位移」，
 * 只改位置、不改实体 velocity，所以玩家自己的输入、跳跃、冲刺一点都不受影响；
 * 并且 `livingEntity.zza != 0 || livingEntity.xxa != 0` 时原版**直接跳过横向居中**。
 *
 * 而 Bukkit/Paper 没有公开的 `move`：`paper-api 26.1.2` 的 `org.bukkit.entity.Entity`
 * 只有 `setVelocity` 和 `teleport`（已核验，无 `move(MoverType, Vector)`）。
 * `CraftEntity#setVelocity` 的实现是 `setDeltaMovement(v)` + `hurtMarked = true`，
 * 而 `ServerEntity` 在该标记置位时用 `sendToTrackingPlayersAndSelf` 把
 * `ClientboundSetEntityMotionPacket` **发给玩家本人** —— 这个包是三轴整体覆盖。
 *
 * 结论（也是本类的边界）：把带位移写成「三轴整体覆盖速度」时，横向会被拉中、
 * 跳跃的 Y 会被顶掉、冲刺/逆行会被带速钳住 —— 正是用户报的「吸中减速」。
 * 所以玩家路径改成**只叠加沿带轴的有限冲量**，横向与竖直分量一律原样写回。
 *
 * ## 冲量的推导（不是拍脑袋的补偿系数）
 *
 * 玩家站在地面上时，每 tick 水平速度按 `f = 0.6 × 0.91 = 0.546` 衰减
 * （方块滑度 × 空气阻尼，原版 `LivingEntity.travel`）。一轮 [period] tick 里
 * 位移依次是 `v, vf, vf², …`，一轮总位移 `D = v(1-f^p)/(1-f)`。
 *
 * ⚠ `f` 是**载体方块**的滑度 0.6。站到别的方块上这个推导就不成立，且误差成倍
 * （冰面约 4.2 倍带速，见 [GROUND_FRICTION]），所以 [impulseFor] 要求脚下必须是
 * 本插件的 `create:belt_cell` 载体格，解析不到就不搬。
 *
 * 要让**平均**速度等于带速 `s`（这样玩家和带上的物品同速，不会比物品慢）：
 * - 稳态速度 `v* = s · p(1-f)/(1-f^p)`；
 * - 每轮要补的冲量 `a = v*(1-f^p) = s · p · (1-f)`。
 *
 * `a` 与 `p` 的指数无关，只和 `s`、`p`、`f` 线性相关 —— 这就是「真实受力数学」：
 * 每轮补回的动量恰好抵掉这一轮摩擦损耗并维持带速位移。
 * 有界性可直接看出：`v_{n+1} = v_n·f^p + a` 是不动点 `a/(1-f^p)` 的等比收敛，
 * 从任何初值出发都收敛到 `v*`，不会无界累加；停带（`a = 0`）就只是自然衰减。
 *
 * 因为冲量是**叠加**而不是覆盖：
 * - 冲刺（0.2806 格/tick）叠上冲量后更快，不会被钳回带速；
 * - 逆行（沿轴负速度）叠上小冲量后仍是负的，输入方向被保留，不强制改向带向；
 * - 带贡献和自主输入是两个独立可加项，可区分、可单独验证。
 *
 * @author linmumua
 */
object BeltPlayerMotion {

    /**
     * 玩家站在地面上时每 tick 水平速度的保留系数：方块滑度 0.6 × 空气阻尼 0.91。
     *
     * **这个常数只对「滑度 0.6 的整格载体」成立**，也就是本插件的 `create:belt_cell`。
     * 冲量是按它推的，站到别的方块上误差不是「略快」而是成倍：
     * 冰/浮冰（滑度 0.98）会把稳态推到 **约 4.2 倍带速**，粘液块（0.8）约 1.67 倍，
     * 灵魂沙（0.4）约 0.71 倍。
     *
     * 所以 [impulseFor] 要求脚下必须是**可信载体格**（[ownsFootprint]），
     * 载体缺失或被外力换成别的方块时宁可不搬，也不拿错误的摩擦系数推冲量。
     */
    const val GROUND_FRICTION = 0.6 * 0.91

    /** 一轮 [period] tick 之后，这一轮开始时的水平速度还剩下多少（`f^period`）。 */
    fun decay(period: Int): Double = GROUND_FRICTION.pow(period)

    /**
     * 能搬动实体的最低转速：原版 `BeltMovementHandler.transportEntity` 的
     * `if (Math.abs(beltBE.getSpeed()) < 1.0f) return;`。
     *
     * 注意这只拦**实体**，物品照走（`BeltInventory` 用 `speed / 480` 没有门槛）——
     * 与 [BeltEntityMotion.movement] 同一口径，玩家不能比生物更早被搬。
     */
    const val MIN_RPM = 1.0

    /**
     * 每轮（[period] tick）施加的沿带轴冲量（格/tick，带符号）。
     *
     * 稳态下玩家的**平均**位移速度等于 [BeltMath.itemSpeed]，与带上的物品同速。
     * 停转 / 低于 [MIN_RPM] 时返回 0（不搬，也不清玩家速度）。
     */
    fun impulsePerCycle(rpm: Double, axis: GearAxis, period: Int): Double {
        if (abs(rpm) < MIN_RPM) return 0.0
        if (period <= 0) return 0.0
        val speed = BeltMath.itemSpeed(rpm)
        if (speed <= 0.0) return 0.0
        val sign = BeltMath.movementSign(axis, rpm)
        if (sign == 0) return 0.0
        return sign * speed * period * (1.0 - GROUND_FRICTION)
    }

    /** 该冲量作用下稳态的瞬时速度（一轮开始时的速度）。 */
    fun steadyVelocity(impulse: Double, period: Int): Double {
        val left = decay(period)
        if (left >= 1.0) return 0.0
        return impulse / (1.0 - left)
    }

    /** 该冲量作用下稳态的每 tick 平均位移（应当等于带速）。 */
    fun steadyAverageSpeed(impulse: Double, period: Int): Double {
        if (period <= 0) return 0.0
        return impulse / (period * (1.0 - GROUND_FRICTION))
    }

    /**
     * 这个玩家此刻该不该被传送带搬。
     *
     * 高度窗口与横向窗口**复用 [BeltEntityMotion] 的常量**，不另写一份：
     * 玩家和生物站在同一条带上，站立面口径必须一致，否则改一处就会两边漂移。
     *
     * @param height     脚底 - 带格底 y
     * @param diffCenter 带中线 - 玩家横向坐标（只用来判断「还在带上」，**不再用来居中**）
     * @param sneaking   潜行的玩家不被运送（Create `canBeTransported`）
     * @param grounded   玩家自报站在地面；滞空一律不搬（原因见类注释的速度包覆盖说明）
     */
    fun appliesTo(height: Double, diffCenter: Double, sneaking: Boolean, grounded: Boolean): Boolean {
        if (sneaking) return false
        // 滞空不搬：速度包是三轴整体覆盖，起跳那一轮写一次就把跳跃的 Y 顶掉了。
        //
        // ⚠ 不要把它「优化」成 `vy <= 0` 之类的速度判据：下落时 vy 也是负的，
        // 那样会在跳跃回落阶段继续写三轴，等于把落地的水平动量也一并覆盖掉。
        // 用 grounded 的唯一代价是：站在带边/坡道接缝上时这个标志可能抖一两轮
        // （表现为偶尔一轮不搬，下一轮补上），这是**未实测**的风险，
        // 抖动只会少搬、不会多搬或误写 Y，比误判成"在空中还能搬"安全得多。
        if (!grounded) return false
        if (height < BeltEntityMotion.MIN_HEIGHT) return false
        if (height > BeltEntityMotion.STAND_SURFACE_Y + BeltEntityMotion.MAX_ABOVE_SURFACE) return false
        if (abs(diffCenter) > BeltEntityMotion.MAX_CENTER_DIFF) return false
        return true
    }

    /**
     * 把沿轴冲量叠到玩家当前速度上：**只有**轴分量变化，横向与竖直分量原样返回。
     *
     * 这是「不吸中、不顶掉跳跃」的唯一保证点：`vy` 与垂直轴的那个分量
     * 在数学上根本没有被读过、也没有被写过。
     */
    fun combine(vx: Double, vy: Double, vz: Double, axis: GearAxis, impulse: Double): Triple<Double, Double, Double> =
        if (axis == GearAxis.X) Triple(vx + impulse, vy, vz) else Triple(vx, vy, vz + impulse)

    /**
     * 脚下那格必须是**本带的可信载体格**才搬这个玩家。
     *
     * 两道含义合一：
     * - **可信载体**：脚下解析不到载体格（`null`）就不搬。冲量系数只对滑度 0.6 的
     *   本插件载体成立，站到冰面等别的方块上会成倍超速（见 [GROUND_FRICTION]），
     *   所以「解析不到」必须当作**不搬**，不能退回「允许」。
     * - **端点/重叠去重**：脚下那格属于另一条带时放手，交给脚下那条，避免同一轮叠两次冲量。
     *
     * @param underFeetBeltId 脚下**载体格**所属的带 id；null = 脚下不是可信载体格
     *                        （不是带格 / 载体被换成别的东西 / 该格不归本区域读不到）
     */
    fun ownsFootprint(beltId: String, underFeetBeltId: String?): Boolean = underFeetBeltId == beltId

    /**
     * 每周期每实体至多搬一次（兜底）。
     *
     * 脚下归属已经能解掉端点重叠，但两条带的包围盒在拐角处仍可能都命中同一个玩家；
     * 用「本轮周期号」做一次幂等，保证同一轮不会叠加两次。
     */
    fun claim(cycle: Long, lastAppliedCycle: Long?): Boolean = lastAppliedCycle != cycle

    /**
     * 本轮该给这个玩家叠多少沿轴冲量（**0.0 = 不搬**）。
     *
     * 把 [appliesTo] / [ownsFootprint] / [claim] / [impulsePerCycle] 的先后顺序固定在一处，
     * 这样「什么情况下不搬」是纯函数可测的，不必依赖世界或实体。
     * 顺序有意义：`claim` 放在最后，前几项否决时**不会**消耗本轮的幂等名额。
     *
     * @param underFeetBeltId 见 [ownsFootprint]；null 表示脚下不是可信载体格
     * @param lastAppliedCycle 该玩家上一轮被搬的周期号（[claim]）
     */
    fun impulseFor(
        height: Double,
        diffCenter: Double,
        sneaking: Boolean,
        grounded: Boolean,
        beltId: String,
        underFeetBeltId: String?,
        rpm: Double,
        axis: GearAxis,
        period: Int,
        cycle: Long,
        lastAppliedCycle: Long?,
    ): Double {
        if (!appliesTo(height, diffCenter, sneaking, grounded)) return 0.0
        if (!ownsFootprint(beltId, underFeetBeltId)) return 0.0
        if (!claim(cycle, lastAppliedCycle)) return 0.0
        return impulsePerCycle(rpm, axis, period)
    }
}
