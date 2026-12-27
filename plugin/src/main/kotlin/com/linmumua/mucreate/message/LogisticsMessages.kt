package com.linmumua.mucreate.message

import com.linmumua.mucreate.MuCreateTheme
import org.bukkit.entity.Player

/**
 * 动力臂（机械臂）选点/取放相关的**播报门面**。
 *
 * ## 为什么单独一层
 *
 * 选点流程（`LogisticsListener` / `ArmPointFeature`）需要一套稳定的播报 API，但
 * 文案要可热重载、颜色要与官方一致、动作栏要走优先级仲裁。让调用方自己去拼
 * MiniMessage 会立刻退回"各处硬编码色值/措辞"的老问题，所以这里把这四件事收在一处：
 *
 * 1. **措辞**来自 `messages/arm.yml`（改完 `/mucreate reload` 生效）；
 * 2. **颜色**只用 [MuCreateTheme] 的语义色（[MuCreateTheme.TAKE] / [MuCreateTheme.DEPOSIT]，
 *    与官方 Create `extract_from` / `deposit_to` 一致），调用方不传色值；
 * 3. **动作栏**统一走 [ActionBarOut]：操作反馈用 [Source.OPERATION]（高优先、有 TTL），
 *    常驻指针用 [Source.POINTER]（低优先，清不掉别人的内容）；
 * 4. **官方口径**：`从 <目标> 中拿取物品` / `将物品存储至 <目标>` / `动力臂当前有 N 个输入…`
 *    逐字取自本地 `create-1.21.1-6.0.10.jar` 的 `assets/create/lang/zh_cn.json`。
 *
 * ## 调用方约定
 *
 * - 只传**目标名**（[pointTake] / [pointDeposit] 的 `target`），不要传颜色、不要拼前后缀；
 * - 反馈一律走 [actionBar] 而不是 `player.sendActionBar` —— 直接发会被指针箭头清屏；
 * - 需要"错误原因不被节流吞"的失败提示，用 [Source.OPERATION] 之外的
 *   [ActionBarSource.ALERT]（见 [reject]），不要自己造节流。
 *
 * @author linmumua
 */
object LogisticsMessages {

    /**
     * 动作栏来源（本门面只暴露选点流程用到的两种）。
     *
     * 映射到通用枚举 [ActionBarSource]：保留独立的枚举是为了让调用方**不能**随手
     * 传一个"更高优先"的值把别人的反馈顶掉；确有需要时再显式用 [ActionBarSource]。
     */
    enum class Source(val channel: ActionBarSource) {
        /** 操作反馈：高优先、60 tick 寿命。 */
        OPERATION(ActionBarSource.OPERATION),

        /** 常驻指针类内容：低优先，清不掉操作反馈。 */
        POINTER(ActionBarSource.POINTER),
    }

    // ---------------------------------------------------------------- 取放点文案

    /** 官方原文「从 <target> 中拿取物品」（TAKE #7FCDE0）。 */
    fun pointTake(target: String): String =
        MuText.lineOr("arm.extract_from", MuCreateTheme.pointAction(input = true, target = target), "target" to target)

    /** 官方原文「将物品存储至 <target>」（DEPOSIT #DDD9A6）。 */
    fun pointDeposit(target: String): String =
        MuText.lineOr("arm.deposit_to", MuCreateTheme.pointAction(input = false, target = target), "target" to target)

    /**
     * 绑定成功的汇总：`动力臂当前有 N 个输入， M 个输出。`
     *
     * 单个数量为 0 也照常出文案（"0 个输入"是有效信息：说明现在只能往外放）。
     */
    fun pointsSummary(take: Int, deposit: Int): String = MuText.lineOr(
        "arm.summary",
        "动力臂当前有 $take 个输入， $deposit 个输出。",
        "inputs" to take.toString(),
        "outputs" to deposit.toString(),
    )

    /**
     * 单点超距：目标格离机械臂超过 [range] 格。
     *
     * 与 [pointsOutsideRange]（官方"因距离限制移除了 N 个点"的批量口径）分开：
     * 这是**单个**点被拒绝时的即时反馈，官方没有对应句子，用插件自己的措辞。
     */
    fun outOfRange(range: Int): String =
        MuText.lineOr("arm.out_of_range", "目标点超出机械臂范围（$range 格）", "range" to range.toString())

    /** 官方原文「由于距离限制，<count> 个已选定的交互点已被移除。」 */
    fun pointsOutsideRange(count: Int): String = MuText.lineOr(
        "arm.points_outside_range",
        "由于距离限制，$count 个已选定的交互点已被移除。",
        "count" to count.toString(),
    )

    /**
     * 左键删除一个已存在的取放点：`已删除 输入点 置物台`。
     *
     * @param take true = 输入点（TAKE 色），false = 输出点（DEPOSIT 色）
     */
    fun pointRemoved(take: Boolean, target: String): String {
        val role = if (take) {
            MuCreateTheme.take(MuText.lineOr("arm.role_take", "输入点"))
        } else {
            MuCreateTheme.deposit(MuText.lineOr("arm.role_deposit", "输出点"))
        }
        return MuText.lineOr("arm.point_removed", "已删除 $role $target", "role" to role, "target" to target)
    }

    /**
     * 目标模型范围解析不出来（bounds 未知）。
     *
     * 必须能播报而不是静默拒绝：否则玩家只会看到"点了没反应"。
     * 文案不给具体尺寸，避免在未知时伪造数字。
     */
    fun boundsUnknown(target: String): String =
        MuText.lineOr("arm.bounds_unknown", "无法读取 $target 的模型范围（资源包可能未加载）", "target" to target)

    /**
     * 边框**物品**取不到（CE 物品 / `item_model` / 贴图没就绪）。
     *
     * 与 [boundsUnknown] 分开：那条是「这一格的模型解析不出来」，这条是「整个边框资源没就绪」，
     * 排查方向完全不同（前者看目标模型，后者看 CE 包是否释放并 reload）。
     * 由 `ArmPointFeature` 按会话 + 角色各播报一次，不是每 tick。
     */
    fun frameResourceMissing(target: String): String =
        MuText.lineOr(
            "arm.frame_resource_missing",
            "边框资源未就绪，暂时无法显示 $target 的选框（请检查 CraftEngine 资源包）",
            "target" to target,
        )

    // ---------------------------------------------------------------- 动作栏

    /**
     * 把一段 MiniMessage（或 `§` 文本）发到动作栏，**经优先级仲裁**。
     *
     * [source] 决定谁能占屏：[Source.OPERATION] 抢得过常驻箭头，且不会被箭头清屏；
     * 相同内容按 [ActionBarArbiter.KEEP_ALIVE_TICKS] 保活、不重复发包。
     *
     * ## 两种文本语法
     *
     * 含 `§` 的走 legacy 反序列化，其余走 MiniMessage（见 [MuText.componentOf]）。
     * 因此**带动态片段时请优先用 `§`**：玩家名、方块 id、拒绝原因里出现 `<`/`>` 时，
     * MiniMessage 会把它当标签解析，轻则丢字重则抛异常；legacy 不解析标签，天然安全。
     * 反过来，如果模板来自消息层章节文件（可能是 MiniMessage），就不要再往里塞 `§`。
     *
     * @param force 相同内容也要重发。默认 false（去重是常态）；
     *   需要"玩家连按同一个操作，每次都要看到反馈"时传 true
     */
    fun actionBar(player: Player, source: Source, miniMessage: String, force: Boolean = false) {
        ActionBarOut.tellComponent(player, source.channel, MuText.componentOf(miniMessage), force = force)
    }

    /**
     * 失败播报：走最高优先的 [ActionBarSource.ALERT]，**同一条原因连续两次也会重发**。
     *
     * 用统一的 `actionbar.error` 模板（`操作失败：{reason}`），不要自己拼红色前缀。
     */
    fun reject(player: Player, reason: String) {
        ActionBarOut.reject(player, reason)
    }
}
