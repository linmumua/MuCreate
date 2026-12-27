package com.linmumua.mucreate.machine.logistics

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 机械臂取放点选择的**唯一状态机**。
 *
 * ## 为什么要有这个文件
 *
 * 第十九轮之前存在两套互不相干的状态：`LogisticsListener.pendingArm`（待放置的三态列表：未选 →
 * 输入 → 输出 → **取消**，没有框、左键不删）和 [ArmPointFeature] 展示的已登记点（只有两态 + 框）。
 * 玩家看到的是同一格「有时有框有时没框」，而第三次右键会把点删掉 —— 与官方 Create
 * （`ArmInteractionPointHandler` / `ArmInteractionPoint`）的行为不一致。
 *
 * 现在两者合并成**一个点集合、一套两态循环**：
 *
 * ```
 * 未选 ──右键──> TAKE(输入/淡蓝) ──右键──> DEPOSIT(输出/淡黄) ──右键──> TAKE ──…
 *                   └──────────── 左键：删除（待选与已登记都可删）────────────┘
 * ```
 *
 * **右键永不自带「取消」**：官方只有两态循环，取消是左键的事。`pendingArm` 的第三态已删除。
 *
 * ## 线程
 *
 * 纯函数部分（[ArmPointSelection.click] 等）无副作用、可在任意线程调用；
 * [ArmPointSelectionStore] 用并发表按玩家保存状态，不碰实体、不发包。
 *
 * @author linmumua
 */
object ArmPointSelection {

    /**
     * 点的角色。两态，与官方 `ArmInteractionPoint.Mode` 同口径。
     *
     * - [TAKE] = 输入点：机械臂**从**这里拿取物品，边框淡蓝 `#7FCDE0`；
     * - [DEPOSIT] = 输出点：机械臂**把**物品存储到这里，边框淡黄 `#DDD9A6`。
     */
    enum class Role {
        TAKE,
        DEPOSIT,
        ;

        /** 是否输入方向（[ArmPointMath.PointRef.input] 同义）。 */
        val isInput: Boolean get() = this == TAKE

        companion object {
            fun ofInput(input: Boolean): Role = if (input) TAKE else DEPOSIT
        }
    }

    /** 一个待选点：格子 + 角色。列表顺序就是玩家点击顺序（绑定时按此顺序写入 [ArmTargets]）。 */
    data class Pick(val pos: BPos, val role: Role)

    /**
     * 单个玩家的会话状态。
     *
     * @param picks 待选点，**按格唯一**（一格只有一种角色，与官方一致）
     * @param lastTick 上次处理点击的 tick，用于同一 tick 去重
     * @param clicksThisTick 本 tick 已处理过的格子（主副手 / 双事件链去重）
     */
    data class State(
        val picks: List<Pick> = emptyList(),
        val lastTick: Long = Long.MIN_VALUE,
        val clicksThisTick: List<BPos> = emptyList(),
    ) {
        val isEmpty: Boolean get() = picks.isEmpty()

        /** 该格当前角色；未选返回 null。 */
        fun roleOf(pos: BPos): Role? = picks.firstOrNull { it.pos == pos }?.role

        fun isSelected(pos: BPos): Boolean = picks.any { it.pos == pos }
    }

    // ---------------------------------------------------------------- 纯转换

    /** 两态循环：TAKE → DEPOSIT → TAKE。**不产生「取消」**，取消只由 [remove] 完成。 */
    fun cycle(role: Role): Role = when (role) {
        Role.TAKE -> Role.DEPOSIT
        Role.DEPOSIT -> Role.TAKE
    }

    /**
     * 右键一个格子。
     *
     * - 未选：新增为 [Role.TAKE]（第一次右键立刻是淡蓝输入点）；
     * - 已选：角色循环一次（TAKE ↔ DEPOSIT）；
     * - **同一 tick、同一格只前进一次**：主手 + 副手、或方块事件与家具事件两条链同时到达时，
     *   不会被翻转两次（实机表现为「点一下跳到黄」）。
     * - **换世界即作废旧世界的待选点**：一次选点只针对一台机械臂、一个世界。
     *
     * @param tick 当前 tick（调用方给 `player.ticksLived`），只用于去重
     */
    fun click(state: State, pos: BPos, tick: Long): State {
        if (tick == state.lastTick && pos in state.clicksThisTick) return state
        val clicks = if (tick == state.lastTick) state.clicksThisTick + pos else listOf(pos)
        // 换世界：旧世界的待选点全部作废（不跨世界绑定）
        val base = state.picks.filter { it.pos.world == pos.world }
        val index = base.indexOfFirst { it.pos == pos }
        val picks = if (index < 0) {
            base + Pick(pos, Role.TAKE)
        } else {
            base.toMutableList().also { it[index] = it[index].copy(role = cycle(it[index].role)) }
        }
        return state.copy(picks = picks, lastTick = tick, clicksThisTick = clicks)
    }

    /**
     * 左键一个格子：删掉它的待选状态（已登记点的删除由 [ArmPointFeature.deletePointAt]
     * 写 [LogisticsStore]，两者共用同一份「点集合」语义）。
     *
     * @return 与入参引用相同表示**没有这个待选点**（调用方据此判断是否该拦这次左键）
     */
    fun remove(state: State, pos: BPos): State {
        if (state.picks.none { it.pos == pos }) return state
        return state.copy(picks = state.picks.filterNot { it.pos == pos })
    }

    /** 只保留当前世界的待选点（玩家换世界 / 传送后清理会话）。 */
    fun keepWorld(state: State, world: String): State {
        val kept = state.picks.filter { it.pos.world == world }
        return if (kept.size == state.picks.size) state else state.copy(picks = kept)
    }

    /** 清空会话。 */
    fun cleared(state: State): State = state.copy(picks = emptyList(), clicksThisTick = emptyList())

    // ---------------------------------------------------------------- 放置绑定

    /**
     * 放置成功后的绑定结果。
     *
     * @param targets 成功绑定到该机械臂的取放点（已按世界 + 作用范围过滤）
     * @param dropped 落在范围外 / 别的世界、**没有**绑定成功的点（用于播报，不静默吞掉）
     * @param remaining 绑定后剩下的会话：成功放置一律清空
     */
    data class Binding(val targets: ArmTargets, val dropped: List<Pick>, val remaining: State)

    /** 待选点是否可绑定到这台机械臂（同世界且不超距）。 */
    fun bindable(pick: Pick, arm: BPos, range: Int = LogisticsWorld.ARM_RANGE): Boolean =
        pick.pos.world == arm.world && pick.pos.distSq(arm) <= range * range

    /**
     * 放置**成功**时的一次性绑定：范围内的点按选取顺序写入 [ArmTargets]，会话清空。
     *
     * 手上的物品由 [LogisticsListener] 的放置链落块，这里只改登记表语义，不落任何物品。
     */
    fun bind(state: State, arm: BPos, range: Int = LogisticsWorld.ARM_RANGE): Binding {
        val kept = state.picks.filter { bindable(it, arm, range) }
        val dropped = state.picks.filterNot { bindable(it, arm, range) }
        return Binding(targets = targetsOf(kept), dropped = dropped, remaining = cleared(state))
    }

    /**
     * 放置**失败**：会话**原样保留**，一个点都不丢。
     *
     * 明确写成函数而不是「什么都不做」，是为了让「失败不丢会话」成为可测试的合同，
     * 而不是依赖调用方忘记清空的巧合。
     */
    fun failed(state: State): State = state

    /** 待选点 → [ArmTargets]（输入在前、输出在后，各自保持点击顺序）。 */
    fun targetsOf(picks: List<Pick>): ArmTargets = ArmTargets(
        inputs = picks.filter { it.role == Role.TAKE }.map { it.pos },
        outputs = picks.filter { it.role == Role.DEPOSIT }.map { it.pos },
    )

    /** 待选点 → 展示用的 [ArmPointMath.PointRef] 列表（输入在前、输出在后）。 */
    fun refsOf(picks: List<Pick>): List<ArmPointMath.PointRef> =
        picks.filter { it.role == Role.TAKE }.map { ArmPointMath.PointRef(true, it.pos) } +
            picks.filter { it.role == Role.DEPOSIT }.map { ArmPointMath.PointRef(false, it.pos) }

    /**
     * 只取**当前世界**的待选点。
     *
     * 展示层必须用这条而不是直接用 [State.picks]：玩家在 A 世界选点后换到 B 世界，手里的旧
     * pos 仍是 A 世界的坐标；照旧拿去 spawn 就会在 B 世界按 A 的坐标生成「幽灵框」
     * （看不到任何目标，却有一片框飘在空处）。
     *
     * 与 [keepWorld] 分工：[keepWorld] 负责**清掉**旧世界的点（会话不跨世界残留），
     * 本函数负责**展示侧永不信别的世界的点**；两道保险互不替代。
     */
    fun picksIn(picks: List<Pick>, world: String): List<Pick> = picks.filter { it.pos.world == world }

    /**
     * 放置登记的**幂等决议**。
     *
     * ## 为什么必须有
     *
     * [bind] 是「取出并清空」：同一个玩家的第二次放置事件拿到的必然是空会话。
     * 若调用方无条件 `arms[pos] = binding.targets`，第二次就会把已绑好的点**覆盖成空**。
     * 虽然目前新旧两条放置链互斥，但「一次放置只绑定一次」是合同，
     * 不能靠「当前链路恰好互斥」这种巧合成立。
     *
     * @param existing 该格已有的登记（`null` = 还没登记过）
     * @param binding 本次放置的绑定结果
     * @return 应写入登记表的值；`null` = **不要动**（保留现有点）
     */
    fun applyBinding(existing: ArmTargets?, binding: Binding): ArmTargets? =
        // 空绑定 + 已登记 = 重复/多余的放置事件 → 保留原登记，不覆盖
        if (binding.targets.isEmpty && existing != null) null else binding.targets
}

/**
 * 按玩家保存 [ArmPointSelection.State] 的会话表 —— **待选点的唯一来源**。
 *
 * [LogisticsListener] 写、[ArmPointFeature] 读：这样「有没有框」和「右键循环到哪一态」
 * 读的是同一份数据，不会再出现「列表里是输出点、框还是蓝色」这类分叉。
 *
 * 会话生命周期：
 * - 右键累加 / 循环；
 * - 放置成功后由 [bind] 清空（**只**在成功时清）；
 * - 放置失败由 [ArmPointSelection.failed] 原样保留；
 * - 退出登录 [clear]、换世界 [keepWorld]、插件停用 [clearAll]。
 *
 * @author linmumua
 */
object ArmPointSelectionStore {

    private val states = ConcurrentHashMap<UUID, ArmPointSelection.State>()

    fun of(playerId: UUID): ArmPointSelection.State = states[playerId] ?: ArmPointSelection.State()

    fun picksOf(playerId: UUID): List<ArmPointSelection.Pick> = of(playerId).picks

    /** 右键：写回并返回新状态（用 `compute` 保证同一玩家并发右键不互相覆盖）。 */
    fun click(playerId: UUID, pos: BPos, tick: Long): ArmPointSelection.State {
        val next = states.compute(playerId) { _, old ->
            ArmPointSelection.click(old ?: ArmPointSelection.State(), pos, tick)
        } ?: ArmPointSelection.State()
        return next
    }

    /**
     * 左键：删掉该格的待选状态。
     *
     * @return true = 确实删掉了一个待选点（调用方应拦掉这次左键）
     */
    fun remove(playerId: UUID, pos: BPos): Boolean {
        var removed = false
        states.compute(playerId) { _, old ->
            val state = old ?: return@compute null
            val next = ArmPointSelection.remove(state, pos)
            if (next === state) {
                state
            } else {
                removed = true
                if (next.isEmpty) null else next
            }
        }
        return removed
    }

    /** 放置成功：绑定并清空会话。 */
    fun bind(playerId: UUID, arm: BPos, range: Int = LogisticsWorld.ARM_RANGE): ArmPointSelection.Binding {
        val state = states.remove(playerId) ?: ArmPointSelection.State()
        return ArmPointSelection.bind(state, arm, range)
    }

    /** 放置失败：会话原样保留（从表里读出来再写回，语义上等价于「什么都没发生」）。 */
    fun keepOnFailure(playerId: UUID): ArmPointSelection.State = ArmPointSelection.failed(of(playerId))

    fun keepWorld(playerId: UUID, world: String) {
        states.computeIfPresent(playerId) { _, old ->
            val next = ArmPointSelection.keepWorld(old, world)
            if (next.isEmpty) null else next
        }
    }

    fun clear(playerId: UUID) {
        states.remove(playerId)
    }

    fun clearAll() {
        states.clear()
    }

    /** 单测 / 诊断用：当前有多少会话。 */
    fun size(): Int = states.size
}
