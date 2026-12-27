package com.linmumua.mucreate.machine.logistics

/**
 * 漏斗一次搬运的**数量口径**。
 *
 * ## 为什么需要它
 * 原版两种漏斗的数量规则**不对称**，而且是反直觉的：慢的是安山，快的是黄铜。
 * 依据 Create 6.0.10 `FunnelBlockEntity`：
 *
 * ```java
 * // supportsAmountOnFilter(): 普通漏斗只有在 EXTRACTING（吐出）时才算「支持数量」
 * boolean extractor = blockState.getBlock() instanceof FunnelBlock && state.getValue(FunnelBlock.EXTRACTING);
 * // supportsFiltering(): 只有黄铜漏斗 / 黄铜带式漏斗有过滤槽
 * return AllBlocks.BRASS_BELT_FUNNEL.has(blockState) || AllBlocks.BRASS_FUNNEL.has(blockState);
 *
 * public int getAmountToExtract() {
 *     if (!supportsAmountOnFilter()) return 64;
 *     int amountToExtract = invManipulation.getAmountFromFilter(); // 过滤槽计数，默认 64
 *     if (!filtering.isActive()) amountToExtract = 1;             // 过滤槽不生效（安山）→ 1
 *     return amountToExtract;
 * }
 * ```
 *
 * 代入本插件的两种漏斗（都是普通 `FunnelBlock`，且**没有**过滤槽 UI）：
 * - 安山漏斗吐出：`supportsAmountOnFilter()` 为真 → 过滤槽不生效 → **1 个/次**；
 * - 黄铜漏斗吐出：过滤槽生效但为空 → `getAmountFromFilter()` 取默认计数 → **最多 64 个/次**。
 *
 * 也就是说「安山整组、黄铜单件」恰好是反的：那会把吞吐差 64 倍，且黄铜漏斗（原版里
 * 更高级的那台）反而变成瓶颈。数量写在常量里、判定抽成纯函数，单测就能钉住这个方向。
 *
 * 取出模式恒为 `ExtractionCountMode.UPTO`（原版过滤槽默认 `upTo = true`）：安山取 1、
 * 黄铜取「最多 64」，都不是「必须凑够 64」，余量必须留在来源容器里。
 *
 * @author linmumua
 */
object FunnelLogic {

    /** 安山漏斗每次搬运量（原版 `getAmountToExtract()` 在过滤槽不生效时的 1）。 */
    const val ANDESITE_AMOUNT = 1

    /** 黄铜漏斗每次搬运量（原版 `getAmountFromFilter()` 的默认计数 64）。 */
    const val BRASS_AMOUNT = 64

    /**
     * 该漏斗一次最多搬几个。
     *
     * @param brass `true` = 黄铜漏斗（`create:brass_funnel`），`false` = 安山漏斗（`create:andesite_funnel`）
     */
    fun extractAmount(brass: Boolean): Int = if (brass) BRASS_AMOUNT else ANDESITE_AMOUNT

    /**
     * 放置时该拿哪种模式（依据 Create 6.0.10 `FunnelBlock.getStateForPlacement`）：
     *
     * ```java
     * boolean sneak = context.getPlayer() != null && context.getPlayer().isShiftKeyDown();
     * state = state.setValue(EXTRACTING, !sneak);   // 不潜行 → extracting = true
     * ```
     *
     * 而 `FunnelBlockEntity.determineCurrentMode()` 是 `EXTRACTING ? EXTRACT : COLLECT`，
     * `activateExtractor()` 又从**背面**容器（`facing.getOpposite()`）取物品往正面吐。
     * 所以原版是「**正常放下 = 吐出**，潜行放下 = 吸入」：
     *
     * - 不潜行 → [FunnelMode.PUSH]（≡ EXTRACT：背面容器 → 正面）；
     * - 潜行 → [FunnelMode.PULL]（≡ COLLECT：正面 → 背面容器）。
     *
     * 这一对**曾经写反过**：正常放置的漏斗做了原版潜行才做的事，玩家第一眼就觉得"漏斗反了"。
     * 抽成纯函数是为了让方向能被单测钉住（见 `FunnelLogicTest`）。
     *
     * @param sneaking 放置瞬间玩家是否潜行
     */
    fun placementMode(sneaking: Boolean): FunnelMode = if (sneaking) FunnelMode.PULL else FunnelMode.PUSH
}
