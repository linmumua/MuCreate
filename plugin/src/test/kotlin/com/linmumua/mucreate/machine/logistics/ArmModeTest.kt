package com.linmumua.mucreate.machine.logistics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 机械臂「分配方法」回归测试。
 *
 * 锁定的业务结果（取自原版 `ArmBlockEntity.searchForItem / searchForDestination`）：
 * - **轮询调度**必须把多个输出端轮流用上——否则玩家做了分流却永远只往第一个塞，第二端空着，
 *   这是「分配方法」这个界面存在的唯一理由；
 * - **强制轮询调度**必须「等下一个」，不跳过任何一个可用端（跳过就等于退化成轮询调度）；
 * - **第一目标优先**必须永远从 0 开始，谁先能收就用谁；
 * - 面板文案 / 图标与枚举一一对应，模式名对不上就是玩家眼里的错。
 *
 * @author linmumua
 */
class ArmModeTest {

    @Test
    fun `模式循环按原版顺序 轮询 强制轮询 第一优先`() {
        assertEquals(ArmMode.ROUND_ROBIN, ArmMode.DEFAULT)
        assertEquals(ArmMode.FORCED_ROUND_ROBIN, ArmMode.ROUND_ROBIN.next())
        assertEquals(ArmMode.PREFER_FIRST, ArmMode.FORCED_ROUND_ROBIN.next())
        assertEquals(ArmMode.ROUND_ROBIN, ArmMode.PREFER_FIRST.next())
    }

    @Test
    fun `上一个模式与下一个互逆`() {
        for (m in ArmMode.entries) assertEquals(m, m.next().previous())
    }

    @Test
    fun `模式中文名与图标与原版一一对应`() {
        assertEquals("轮询调度", ArmMode.ROUND_ROBIN.label)
        assertEquals("强制轮询调度", ArmMode.FORCED_ROUND_ROBIN.label)
        assertEquals("第一目标优先", ArmMode.PREFER_FIRST.label)
        assertEquals("/armmode/mode_round_robin.png", ArmMode.ROUND_ROBIN.glyph)
        assertEquals("/armmode/mode_forced_round_robin.png", ArmMode.FORCED_ROUND_ROBIN.glyph)
        assertEquals("/armmode/mode_prefer_first.png", ArmMode.PREFER_FIRST.glyph)
    }

    @Test
    fun `存档读到未知或空值落回默认轮询调度`() {
        assertEquals(ArmMode.ROUND_ROBIN, ArmMode.decode(null))
        assertEquals(ArmMode.ROUND_ROBIN, ArmMode.decode(""))
        assertEquals(ArmMode.ROUND_ROBIN, ArmMode.decode("NOPE"))
        assertEquals(ArmMode.FORCED_ROUND_ROBIN, ArmMode.decode("FORCED_ROUND_ROBIN"))
    }

    @Test
    fun `第一目标优先永远从 0 扫全表`() {
        assertEquals(0, ArmSelection.startIndex(ArmMode.PREFER_FIRST, 2))
        assertEquals(3, ArmSelection.scanEnd(ArmMode.PREFER_FIRST, 2, 3))
    }

    @Test
    fun `轮询调度从上一个之后扫到表尾`() {
        assertEquals(2, ArmSelection.startIndex(ArmMode.ROUND_ROBIN, 1))
        assertEquals(3, ArmSelection.scanEnd(ArmMode.ROUND_ROBIN, 1, 3))
        assertEquals(1, ArmSelection.startIndex(ArmMode.ROUND_ROBIN, 0))
    }

    @Test
    fun `强制轮询调度只看下一个点`() {
        assertEquals(2, ArmSelection.startIndex(ArmMode.FORCED_ROUND_ROBIN, 1))
        assertEquals(3, ArmSelection.scanEnd(ArmMode.FORCED_ROUND_ROBIN, 1, 5))
        // 上一个还是 -1 时只看 0 号
        assertEquals(1, ArmSelection.scanEnd(ArmMode.FORCED_ROUND_ROBIN, -1, 5))
    }

    @Test
    fun `选中末尾点时游标绕回开头，否则强制轮询会卡死`() {
        assertEquals(-1, ArmSelection.afterSearch(ArmMode.FORCED_ROUND_ROBIN, 1, 2, 3))
        assertEquals(1, ArmSelection.afterSearch(ArmMode.ROUND_ROBIN, 0, 1, 3))
    }

    @Test
    fun `轮询调度没找到可用的就清回开头`() {
        assertEquals(-1, ArmSelection.afterSearch(ArmMode.ROUND_ROBIN, 1, -1, 3))
    }

    @Test
    fun `强制轮询调度没找到时保持游标等待同一个点`() {
        assertEquals(1, ArmSelection.afterSearch(ArmMode.FORCED_ROUND_ROBIN, 1, -1, 3))
    }

    @Test
    fun `扫描区间不会越界`() {
        for (mode in ArmMode.entries) {
            for (last in -1 until 4) {
                for (size in 0..4) {
                    val start = ArmSelection.startIndex(mode, last)
                    val end = ArmSelection.scanEnd(mode, last, size)
                    assertTrue(end <= size, "$mode last=$last size=$size end=$end")
                    assertTrue(start >= 0, "$mode last=$last start=$start")
                }
            }
        }
    }
}
