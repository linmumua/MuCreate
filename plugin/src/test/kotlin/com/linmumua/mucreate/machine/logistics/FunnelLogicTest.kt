package com.linmumua.mucreate.machine.logistics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 漏斗**一次搬运数量**的口径测试。
 *
 * 为什么必须测：这两个数字原来写反了（安山 64 / 黄铜 1），实机表现是
 * 「安山漏斗一次甩出一整组、黄铜漏斗反而一次只挪 1 个」，而**不会报错、不会打日志**。
 * 数量差 64 倍只体现在产线速度上，只能靠断言方向来钉住。
 *
 * 依据 Create 6.0.10 `FunnelBlockEntity.getAmountToExtract()`：
 * 普通漏斗吐出（`EXTRACTING`）时 `supportsAmountOnFilter()` 为真，于是
 * 「过滤槽不生效 → 1」（安山没有过滤槽）、「过滤槽生效但为空 → 默认计数 64」（黄铜）。
 *
 * @author linmumua
 */
class FunnelLogicTest {

    @Test
    fun `安山漏斗一次只搬 1 个`() {
        assertEquals(
            1,
            FunnelLogic.extractAmount(brass = false),
            "安山漏斗没有过滤槽 → supportsAmountOnFilter 为真但 filtering.isActive() 为假 → getAmountToExtract 返回 1",
        )
    }

    @Test
    fun `黄铜漏斗一次搬满一组`() {
        assertEquals(
            64,
            FunnelLogic.extractAmount(brass = true),
            "黄铜漏斗过滤槽生效且为空 → getAmountFromFilter() 取默认计数 64（upTo=true 即最多 64）",
        )
    }

    @Test
    fun `两种漏斗的数量方向不能反过来`() {
        // 这条断言的是「方向」，不是具体数字：原版里更高级的黄铜漏斗必须比安山漏斗搬得多。
        // 若有人把两个分支调换（历史 bug 就是这样），这里立刻失败。
        assertTrue(
            FunnelLogic.extractAmount(brass = true) > FunnelLogic.extractAmount(brass = false),
            "黄铜漏斗（可配数量）必须比安山漏斗（固定 1 个）搬得多，否则就是两个分支写反了",
        )
        assertNotEquals(
            FunnelLogic.ANDESITE_AMOUNT,
            FunnelLogic.BRASS_AMOUNT,
            "两者口径相同就说明数量逻辑退化成了一个常量",
        )
    }

    @Test
    fun `黄铜漏斗的数量上限是整组而不是无上限`() {
        // UPTO 语义：取「最多 64」，不是「必须凑够 64」，也不能超过一组的容量。
        assertEquals(BeltStacking.MAX_STACK, FunnelLogic.extractAmount(brass = true))
    }

    @Test
    fun `正常放置的漏斗是吐出模式`() {
        // 原版 FunnelBlock.getStateForPlacement: EXTRACTING = !sneak → 不潜行即 extracting=true，
        // determineCurrentMode 给出 EXTRACT（背面容器 → 正面），对应本插件的 PUSH。
        assertEquals(
            FunnelMode.PUSH,
            FunnelLogic.placementMode(sneaking = false),
            "不潜行放下必须吐出：这一对曾写反，玩家正常放下的漏斗做了潜行才该做的事",
        )
    }

    @Test
    fun `潜行放置的漏斗是吸入模式`() {
        assertEquals(
            FunnelMode.PULL,
            FunnelLogic.placementMode(sneaking = true),
            "潜行放下 = extracting=false = COLLECT（正面 → 背面容器），对应本插件的 PULL",
        )
    }

    @Test
    fun `放置模式的两种取值不能相同`() {
        // 防退化：若有人把 placementMode 写成一个常量，潜行就失去了意义。
        assertNotEquals(
            FunnelLogic.placementMode(sneaking = true),
            FunnelLogic.placementMode(sneaking = false),
            "潜行与非潜行必须是两种模式，否则潜行放置等于没有功能",
        )
    }
}
