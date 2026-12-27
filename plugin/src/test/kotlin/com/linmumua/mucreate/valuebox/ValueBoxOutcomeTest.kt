package com.linmumua.mucreate.valuebox

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 本轮修复点的纯函数单测：
 * - [decideOutcomeAction]：ArcMenu 的 9 种 `ArcMenuOpenOutcomeKind` 分支决策 —— 只有 OPENED 保留会话，其余一律清理。
 * - [menuIdFor] / [isValidMenuId]：每玩家菜单 id 符合 ArcMenu 的 `namespace:path` 规则。
 *
 * 注意：这里**不引用** `ValueBoxFeature` 对象本身（它引用 ArcMenu 类型，测试 classpath 没有 ArcMenu jar），
 * 只调用同文件里的顶层纯函数（`ValueBoxFeatureKt`），它们只依赖 String / UUID。
 */
class ValueBoxOutcomeTest {

    @Test
    fun `九种 OpenOutcomeKind：只有 OPENED 保留，其余八种全部清理`() {
        assertEquals(OutcomeAction.KEEP, decideOutcomeAction("OPENED"))
        val others = listOf(
            "ROUTE_HANDLED", "REJECTED", "SUPERSEDED", "CANCELLED", "TIMED_OUT",
            "PLAYER_LEFT", "OWNER_DISABLED", "ERROR",
        )
        for (k in others) {
            assertEquals(OutcomeAction.CLEANUP, decideOutcomeAction(k), "kind=$k 应清理会话")
        }
        // 拿不到 kind（异常兜底）也按清理处理，绝不把会话永久卡住
        assertEquals(OutcomeAction.CLEANUP, decideOutcomeAction(null))
    }

    @Test
    fun `九种 kind 恰好一个 KEEP、八个 CLEANUP`() {
        val all = listOf(
            "OPENED", "ROUTE_HANDLED", "REJECTED", "SUPERSEDED", "CANCELLED",
            "TIMED_OUT", "PLAYER_LEFT", "OWNER_DISABLED", "ERROR",
        )
        assertEquals(9, all.size)
        assertEquals(1, all.count { decideOutcomeAction(it) == OutcomeAction.KEEP })
        assertEquals(8, all.count { decideOutcomeAction(it) == OutcomeAction.CLEANUP })
    }

    @Test
    fun `每玩家菜单 id 形如 namespace-path 且通过校验`() {
        val uid = UUID.fromString("550e8400-e29b-41d4-a716-446655440000")
        val id = menuIdFor("mucreate:valuebox", uid)
        assertEquals("mucreate:valuebox/550e8400-e29b-41d4-a716-446655440000", id)
        assertTrue(isValidMenuId(id), "生成的菜单 id 应合法：$id")
        // 与 UltimateShop 的 ushoparc:<uuid>/a 同为 namespace:path/nested-path 形式
        assertTrue(isValidMenuId("ushoparc:550e8400-e29b-41d4-a716-446655440000/a"))
    }

    @Test
    fun `非法菜单 id 被拒绝`() {
        assertFalse(isValidMenuId("valuebox"), "缺 namespace: 应非法")
        assertFalse(isValidMenuId("mucreate:VALUEBOX"), "大写路径应非法")
        assertFalse(isValidMenuId("MuCreate:valuebox"), "大写命名空间应非法")
        assertFalse(isValidMenuId(":valuebox"), "空 namespace 应非法")
        assertFalse(isValidMenuId("mucreate:"), "空 path 应非法")
        // 合法样例
        assertTrue(isValidMenuId("mucreate:valuebox"))
        assertTrue(isValidMenuId("myaddon:shop"))
    }
}
