package com.linmumua.mucreate.message

/**
 * 动作栏（ActionBar）内容的**来源**。
 *
 * ## 为什么需要"来源"这个概念
 *
 * ActionBar 是全服共享的**单槽位**：任何一次 `sendActionBar` 都会覆盖上一条。
 * 之前的节流状态机 [com.linmumua.mucreate.hover.ActionBarGovernor] 只有"一份内容"，
 * 于是出现了一个真实症状 —— 玩家瞄着齿轮时屏幕上一直有指向箭头，机械臂的取放反馈
 * 打上去，下一 tick（100 ms 内）箭头状态机发现"内容又变了"，把**刚刚生效的操作反馈**
 * 清掉或覆盖。反过来，玩家按需求想要的是：
 *
 * - 一次**操作反馈/失败原因**必须让人看见，不能被指针箭头擦掉；
 * - 指针箭头是**常驻**的（它可以一直在），但不该去抢一次性的反馈；
 * - 高优先内容有**寿命**（TTL）：几秒后自动让位，屏幕回到常驻内容，而不是永久占着。
 *
 * ## 优先级与 TTL
 *
 * | 来源 | 优先级 | TTL | 同值重发 | 用途 |
 * |---|---|---|---|---|
 * | [POINTER] | 10 | 无（每 tick 续约） | 否 | 斜位啮合指向箭头（常驻） |
 * | [HINT] | 20 | 40 tick | 否 | 操作过程中的中性提示 |
 * | [OPERATION] | 30 | 60 tick | 否 | 一次操作确实生效（分配方法切换、口径确认等） |
 * | [ALERT] | 40 | 80 tick | **是** | 失败 / 拒绝 / 错误原因 |
 *
 * [ALERT] 为什么要"同值重发"：错误原因被节流吞掉等于没告诉玩家为什么失败 ——
 * 连续两次按到同一个被拒绝的按钮，第二次也必须有反馈。它仍受优先级与 TTL 约束，
 * 所以不会变成每 tick 刷屏（ALERT 由事件驱动，不是由 tick 驱动）。
 *
 * @property priority 数字越大越"不让位"：低优先来源不能覆盖、也不能清除它
 * @property ttlTicks 一次显示的有效期；0 表示"无固定寿命，由后续 offer 续约"（常驻型）
 * @property repeatsAllowed 内容完全相同时是否仍要重发
 */
enum class ActionBarSource(val priority: Int, val ttlTicks: Long, val repeatsAllowed: Boolean) {
    POINTER(10, 0L, false),
    HINT(20, 40L, false),
    OPERATION(30, 60L, false),
    ALERT(40, 80L, true),
}

/**
 * 每个玩家的动作栏**仲裁器**：决定这一 tick 屏幕上到底该不该换内容。
 *
 * 纯逻辑（不碰 Bukkit、不需要服务端），因此每一条规则都能被单测钉住，
 * 见 `message/ActionBarArbiterTest`。
 *
 * ## 四条规则
 *
 * 1. **优先级抢占**：高优先来源可以覆盖低优先；低优先来源在对方未过期时什么都做不了
 *    （既发不出内容，也清除不掉对方的内容 —— 这正是"指针箭头不许擦掉机械臂反馈"）。
 * 2. **同值去重 + 保活**：同一来源连续给出同一份内容时不发包，直到沉默满 [KEEP_ALIVE_TICKS]
 *    才补一次。原版客户端的 ActionBar 约 60 tick 后淡出，20 tick 保活留了两次余量。
 * 3. **TTL 过期**：高优先内容活到 [ActionBarSource.ttlTicks] 之后自动让位；
 *    下一次低优先 offer 会立刻接管（不会出现"高优先过期了但屏幕一直是空的"）。
 * 4. **按来源清除**：只有**当前持有者**能清屏，且只在"确实有内容"时发一次空包。
 *
 * 线程：由 [ActionBarOut] 按玩家持有，可能被区域线程与事件线程同时碰到，
 * 因此所有入口都加锁（临界区只有几次字段比较，代价可忽略）。
 *
 * @param keepAliveTicks 相同内容的最长沉默时间（tick）
 */
class ActionBarArbiter(private val keepAliveTicks: Long = KEEP_ALIVE_TICKS) {

    /** 当前占有屏幕的来源；null = 屏幕上没有我们的东西。 */
    private var holder: ActionBarSource? = null

    /** 当前内容标识（指针箭头是 `ScreenPointer.Hud`，文本类是解析后的字符串）。 */
    private var key: Any? = null

    /** 上次真正下发的 tick（保活计时起点）。 */
    private var sinceTick = 0L

    /** 持有内容的失效时刻；[Long.MAX_VALUE] = 不过期（常驻型来源）。 */
    private var expiresAt = Long.MAX_VALUE

    /**
     * 请求显示一份内容。
     *
     * @param source 来源（决定优先级 / TTL / 是否允许同值重发）
     * @param key 内容标识；null 等价于 [release]（"这个来源现在没有内容"）
     * @param tick 单调递增的 tick（由调用方给出，便于单测）
     * @param force 即使内容与上次完全相同也重发（错误原因用；与 [ActionBarSource.ALERT] 同效）
     */
    @Synchronized
    fun offer(source: ActionBarSource, key: Any?, tick: Long, force: Boolean = false): Step {
        if (key == null) return release(source, tick)
        expireIfNeeded(tick)

        val current = holder
        // 低优先来源在对方未过期时既不能覆盖、也不能顶掉 —— 直接什么都不做
        if (current != null && current.priority > source.priority) return Step.Idle

        val sameContent = current == source && key == this.key
        if (sameContent) {
            // 错误原因不能被节流吞：同一条失败连续发生时仍要显示
            val repeat = force || source.repeatsAllowed
            if (!repeat && tick - sinceTick < keepAliveTicks) return Step.Idle
        }
        holder = source
        this.key = key
        sinceTick = tick
        expiresAt = if (source.ttlTicks <= 0L) Long.MAX_VALUE else tick + source.ttlTicks
        return Step.Send(key)
    }

    /**
     * 按来源清除。
     *
     * 只有**当前持有者**清除才会真的发空包：低优先来源（例如指针箭头）在机械臂反馈
     * 显示期间调用本方法必须什么都不做，否则就是"箭头清屏把别人的反馈擦掉"。
     * 屏幕上本来就是空的时候也不发包（否则就是每 tick 一个空包）。
     */
    @Synchronized
    fun release(source: ActionBarSource, tick: Long): Step {
        expireIfNeeded(tick)
        if (holder != source) return Step.Idle
        val hadContent = key != null
        holder = null
        key = null
        sinceTick = tick
        expiresAt = Long.MAX_VALUE
        return if (hadContent) Step.Send(null) else Step.Idle
    }

    /**
     * 忘掉"屏幕上有什么"，但**不**发清除包。
     *
     * 用于换世界 / 死亡 / 停用：客户端那一行已经随场景重建消失，补空包纯属噪音。
     * 效果是下一次同内容也会重新下发（`key` 已为 null）。
     */
    @Synchronized
    fun forget() {
        holder = null
        key = null
        sinceTick = 0L
        expiresAt = Long.MAX_VALUE
    }

    /**
     * 只忘掉**某一个来源**的内容，不发清除包。
     *
     * 用于"这个来源要重发同一份内容"的场景：指针箭头切换显示通道（shader ↔ actionbar）时，
     * 内容标识没变但真正渲染出来的字符不同，必须让它重新下发一次。
     * 只清自己的状态：如果当前持有者是别的来源（例如正在显示的操作反馈），一个字节都不动。
     */
    @Synchronized
    fun forget(source: ActionBarSource) {
        if (holder != source) return
        holder = null
        key = null
        sinceTick = 0L
        expiresAt = Long.MAX_VALUE
    }

    /** 屏幕上的内容是否由 [source] 提供（[ActionBarOut.showing] 用它回填"现在有没有显示"）。 */
    @Synchronized
    fun isShowing(source: ActionBarSource): Boolean = holder == source && key != null

    /** 当前内容标识；null = 屏幕上没有我们的东西。诊断用。 */
    @Synchronized
    fun current(): Any? = key

    /** TTL 到期就地作废。不发包：让位给下一个 offer，ActionBar 自己会按原版时长淡出。 */
    private fun expireIfNeeded(tick: Long) {
        if (tick < expiresAt) return
        holder = null
        key = null
        sinceTick = tick
        expiresAt = Long.MAX_VALUE
    }

    /** 一次决策的结果。 */
    sealed interface Step {
        /** 什么都不发（被更高优先占用、内容没变、或没到保活时刻）。 */
        data object Idle : Step

        /**
         * 发一份内容。
         *
         * @param key 要显示的内容标识；null 表示发空 ActionBar 清除
         */
        data class Send(val key: Any?) : Step
    }

    companion object {
        /**
         * 相同内容的保活间隔（tick）。
         *
         * 20 tick = 1 秒，是原版 ActionBar 60 tick 显示时长的 1/3：即便一次保活被区域线程
         * 延迟、或中间被别的插件覆盖，也还有两次机会在淡出前续上，同时把发包频率压到 1 Hz。
         */
        const val KEEP_ALIVE_TICKS = 20L
    }
}
