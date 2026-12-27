package com.linmumua.mucreate.preserve

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * **P4-B2 回归**：世界事实必须三态判定，`null` 绝不等于"已失效"。
 *
 * ## 这条测试保护的事故
 *
 * `restoreChunk` 早前用 `stillPresent()` 做布尔判定，其中载体家具那一支是
 * `PreserveCarrier.probeCarrierId(block) == carrierId`：
 *
 * ```
 * probeCarrierId 返回 null（CE 未就绪 / 抛异常 / 该格不是自定义方块）
 *   → null == carrierId 为 false
 *   → stillPresent = false
 *   → retract(...) → PacketFurnitureHost.release → **Host 记录被删**
 * ```
 *
 * 48 件载体家具（座椅/工具箱/邮箱）的 Host 记录是它们的归属与拆除依据，
 * CE 一次 reload 期间触发的区块加载就能把它们成批抹掉，且日志里只有"清理了过期记录"。
 *
 * ## 为什么能离线测
 *
 * 判定被拆成两个**纯函数**（[PreserveDisplay.classifyCarrierPresence] /
 * [PreserveDisplay.classifyZeroCollisionPresence]）与一张**纯决策表**
 * （[PreserveDisplay.actionFor]）。`restoreChunk` 实际走的就是这三个函数
 * （`when (actionFor(presenceOf(...)))`），所以这里断言的就是真实分支，
 * 不是另写一套"平行逻辑"来冒充覆盖。
 *
 * ## 刻意不做的事
 *
 * 不构造 `World`、不伪造 `Block`：那需要 Bukkit 运行时。也**不**用"空集合不变量"
 * 之类的间接断言替代——直接断言三态与动作本身。
 *
 * @author linmumua
 */
class PreserveRestorePresenceTest {

    // ── 载体家具（座椅/工具箱/邮箱）：48 件的判定口径 ──────────────────

    @Test
    fun `相同 id 判为 PRESENT`() {
        assertEquals(
            PreserveDisplay.Presence.PRESENT,
            PreserveDisplay.classifyCarrierPresence("create:black_seat", "create:black_seat"),
        )
        // 带/不带命名空间的期望值都按原样比较（调用方传的是 carrierBlockId 的结果，恒带 create:）
        assertEquals(
            PreserveDisplay.Presence.PRESENT,
            PreserveDisplay.classifyCarrierPresence("create:brass_toolbox", "create:brass_toolbox"),
        )
    }

    @Test
    fun `不同非空 id 判为 ABSENT 这是唯一可确认失效的证据`() {
        // CE 明确说这格是**另一个** CE 方块 → 我们那件确实被替换了
        assertEquals(
            PreserveDisplay.Presence.ABSENT,
            PreserveDisplay.classifyCarrierPresence("create:black_seat", "create:white_seat"),
        )
        assertEquals(
            PreserveDisplay.Presence.ABSENT,
            PreserveDisplay.classifyCarrierPresence("create:black_seat", "create:belt_cell"),
        )
    }

    @Test
    fun `null 判为 UNKNOWN 不得当成失效`() {
        // 这是 P4-B2 的核心：probe 返回 null 可能是 CE 未就绪，也可能是原版方块替换，
        // 两者无法区分 → 必须保守 UNKNOWN（保留记录），绝不能 ABSENT（删记录）。
        assertEquals(
            PreserveDisplay.Presence.UNKNOWN,
            PreserveDisplay.classifyCarrierPresence("create:black_seat", null),
        )
    }

    @Test
    fun `探测抛异常收敛为 null 后同样是 UNKNOWN`() {
        // presenceOf 里用 runCatching{ probeCarrierId(block) }.getOrNull() 收敛异常，
        // 因此"异常"与"null"走同一条路：都必须 UNKNOWN。
        val fromException: String? = runCatching<String?> { error("CE not ready") }.getOrNull()
        assertEquals(
            PreserveDisplay.Presence.UNKNOWN,
            PreserveDisplay.classifyCarrierPresence("create:black_seat", fromException),
        )
    }

    // ── 零碰撞装饰（桌布/窗/栅栏）：维持可替换判据，但异常不得删身份 ──

    @Test
    fun `零碰撞装饰按可替换判据 PRESENT 与 ABSENT`() {
        assertEquals(
            PreserveDisplay.Presence.PRESENT,
            PreserveDisplay.classifyZeroCollisionPresence(true),
            "该格仍可替换 → 装饰仍应存在",
        )
        assertEquals(
            PreserveDisplay.Presence.ABSENT,
            PreserveDisplay.classifyZeroCollisionPresence(false),
            "该格被实体方块占住 → 装饰确实没了（既有判据，保留）",
        )
    }

    @Test
    fun `零碰撞装饰读取异常判为 UNKNOWN 不得删唯一身份`() {
        // runCatching{ block.isReplaceable }.getOrNull() 在抛异常时给 null
        val fromException: Boolean? = runCatching<Boolean> { error("block read failed") }.getOrNull()
        assertEquals(
            PreserveDisplay.Presence.UNKNOWN,
            PreserveDisplay.classifyZeroCollisionPresence(fromException),
        )
        assertEquals(
            PreserveDisplay.Presence.UNKNOWN,
            PreserveDisplay.classifyZeroCollisionPresence(null),
        )
    }

    // ── 决策表：护栏（UNKNOWN 只能 KEEP） ────────────────────────────

    @Test
    fun `UNKNOWN 只能映射为 KEEP 绝不清理`() {
        assertEquals(
            PreserveDisplay.PresenceAction.KEEP,
            PreserveDisplay.actionFor(PreserveDisplay.Presence.UNKNOWN),
            "证据不足必须保留记录、跳过复建；一旦映射成 CLEAR 就是 P4-B2 复发",
        )
    }

    @Test
    fun `只有 ABSENT 才允许 CLEAR`() {
        assertEquals(
            PreserveDisplay.PresenceAction.CLEAR,
            PreserveDisplay.actionFor(PreserveDisplay.Presence.ABSENT),
        )
        assertEquals(
            PreserveDisplay.PresenceAction.REPUBLISH,
            PreserveDisplay.actionFor(PreserveDisplay.Presence.PRESENT),
        )
    }

    @Test
    fun `三种存在性只有一种会清理记录`() {
        // 全枚举扫一遍：CLEAR 只允许由 ABSENT 产生（防止将来有人加新状态忘了这张表）
        val clearing = PreserveDisplay.Presence.entries
            .filter { PreserveDisplay.actionFor(it) == PreserveDisplay.PresenceAction.CLEAR }
        assertEquals(
            listOf(PreserveDisplay.Presence.ABSENT),
            clearing,
            "只有确认失效（ABSENT）才能清理记录；UNKNOWN/PRESENT 都不许删身份",
        )
    }

    @Test
    fun `载体与零碰撞两条判定在证据不足时都收敛到 UNKNOWN`() {
        // 把两条判定并列断言，防止将来只修好其中一条
        assertEquals(
            PreserveDisplay.Presence.UNKNOWN,
            PreserveDisplay.classifyCarrierPresence("create:black_seat", null),
        )
        assertEquals(
            PreserveDisplay.Presence.UNKNOWN,
            PreserveDisplay.classifyZeroCollisionPresence(null),
        )
        // 而两者在"有明确证据"时仍能各自给出确定结论（避免把 UNKNOWN 做成万能兜底）
        assertEquals(
            PreserveDisplay.Presence.ABSENT,
            PreserveDisplay.classifyCarrierPresence("create:black_seat", "create:oak_window"),
        )
        assertEquals(
            PreserveDisplay.Presence.ABSENT,
            PreserveDisplay.classifyZeroCollisionPresence(false),
        )
    }

    // ── 来源读取失败的护栏 ──────────────────────────────────────────

    @Test
    fun `来源读取抛异常收敛为 null 后判 UNKNOWN`() {
        // presenceOf 里三处世界读取（取方块 / isReplaceable / CE 探测）都用
        // runCatching{...}.getOrNull() 收敛。这里模拟"读取抛异常 → null"这一条真实路径。
        val blockRead: Any? = runCatching<Any> { error("world unloaded / chunk not ready") }.getOrNull()
        assertEquals(
            PreserveDisplay.Presence.UNKNOWN,
            PreserveDisplay.presenceFromRead(blockRead) { PreserveDisplay.Presence.PRESENT },
            "取方块抛异常时必须判 UNKNOWN，否则异常会冲出 presenceOf 打断整个区块的恢复",
        )
    }

    @Test
    fun `来源读取失败绝不被当成失效`() {
        // 护栏：读取失败（null）无论交给什么 decider，都不能变成 ABSENT。
        assertEquals(
            PreserveDisplay.Presence.UNKNOWN,
            PreserveDisplay.presenceFromRead<Boolean>(null) { PreserveDisplay.classifyZeroCollisionPresence(it) },
        )
        assertEquals(
            PreserveDisplay.Presence.UNKNOWN,
            PreserveDisplay.presenceFromRead<String>(null) { PreserveDisplay.classifyCarrierPresence("create:black_seat", it) },
        )
    }

    @Test
    fun `来源读取成功时仍按真实证据判定`() {
        // 避免 presenceFromRead 变成"永远 UNKNOWN"的万能兜底
        assertEquals(
            PreserveDisplay.Presence.ABSENT,
            PreserveDisplay.presenceFromRead(false) { PreserveDisplay.classifyZeroCollisionPresence(it) },
        )
        assertEquals(
            PreserveDisplay.Presence.PRESENT,
            PreserveDisplay.presenceFromRead(true) { PreserveDisplay.classifyZeroCollisionPresence(it) },
        )
        assertEquals(
            PreserveDisplay.Presence.ABSENT,
            PreserveDisplay.presenceFromRead("create:white_seat") {
                PreserveDisplay.classifyCarrierPresence("create:black_seat", it)
            },
        )
        assertEquals(
            PreserveDisplay.Presence.PRESENT,
            PreserveDisplay.presenceFromRead("create:black_seat") {
                PreserveDisplay.classifyCarrierPresence("create:black_seat", it)
            },
        )
    }
}
