package com.linmumua.mucreate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 语义配色表的口径测试。
 *
 * 业务原因：颜色是全插件共享的契约。如果色值或标签格式写错，界面上会直接显示成
 * `<#E8B464>` 这样的裸文本，或颜色悄悄变成默认白——两边都不会报错，只能靠这里抓。
 */
class MuCreateThemeTest {

    @Test
    fun `十六进制格式补齐六位并带井号`() {
        assertEquals("#E8B464", MuCreateTheme.hex(0xE8B464))
        assertEquals("#009688", MuCreateTheme.hex(0x9688))
    }

    @Test
    fun `颜色标签开闭一致且含原文`() {
        val s = MuCreateTheme.value("16")
        assertEquals("<#8FE3D2>16</#8FE3D2>", s)
        assertTrue(s.contains("16"))
    }

    @Test
    fun `输入点用淡蓝 输出点用淡黄 且互不相同`() {
        assertEquals("<#4FC3F7>置物台</#4FC3F7>", MuCreateTheme.input("置物台"))
        assertEquals("<#E8B464>置物台</#E8B464>", MuCreateTheme.output("置物台"))
        assertTrue(MuCreateTheme.INPUT != MuCreateTheme.OUTPUT)
    }

    @Test
    fun `动作描述按输入输出给出不同句式`() {
        val take = MuCreateTheme.pointAction(input = true, target = "置物台")
        assertTrue(take.contains("从"), take)
        assertTrue(take.contains("中拿取物品"), take)
        // 文案用**官方 Create 机械臂**的 TAKE 色（与 messages/arm.yml 同一口径）；
        // 世界里的取放点边框仍用 INPUT/OUTPUT，两套口径服务两个场景，是刻意分开的
        assertTrue(take.contains(MuCreateTheme.hex(MuCreateTheme.TAKE)), take)

        val store = MuCreateTheme.pointAction(input = false, target = "置物台")
        assertTrue(store.contains("将物品存储至"), store)
        assertTrue(store.contains(MuCreateTheme.hex(MuCreateTheme.DEPOSIT)), store)
    }

    /**
     * 取/放文案色必须与官方 Create 一致（本地 `create-1.21.1-6.0.10.jar` 的
     * `assets/create/lang/zh_cn.json` 里 `extract_from` / `deposit_to` 用的强调色）。
     *
     * 钉色值而不是只钉"互不相同"：玩家会拿插件文案和原版机械臂对比，
     * 色号偏一点就会被看出来；写错时这里直接变红。
     */
    @Test
    fun `取放文案用官方机械臂色`() {
        assertEquals(0x7FCDE0, MuCreateTheme.TAKE)
        assertEquals(0xDDD9A6, MuCreateTheme.DEPOSIT)
        assertTrue(MuCreateTheme.TAKE != MuCreateTheme.DEPOSIT)
    }

    @Test
    fun `语义色与 HUD 品牌色一致`() {
        // 与 hud/HudEncoding.PALETTE 同源：标题金、数值青绿、成功、失败、说明、分隔
        assertEquals(0xE8B464, MuCreateTheme.TITLE)
        assertEquals(0x8FE3D2, MuCreateTheme.VALUE)
        assertEquals(0x55FF55, MuCreateTheme.SUCCESS)
        assertEquals(0xFF5555, MuCreateTheme.DANGER)
        assertEquals(0xAAAAAA, MuCreateTheme.MUTED)
        assertEquals(0x555555, MuCreateTheme.DIVIDER)
    }
}
