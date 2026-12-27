package com.linmumua.mucreate.virtual

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 可见性策略与下发差量。
 *
 * [VirtualSync.diff] 是 join / 换维度 / 走远走近 / 隐藏 的唯一收敛点：
 * 它错了就会出现「玩家一直看得见已经该销毁的实体」或「每 tick 重复发同一个实体」
 * （后者在客户端表现为实体闪烁），所以把两边都钉死。
 *
 * @author linmumua
 */
class VirtualVisibilityTest {

    private val alice = UUID.randomUUID()
    private val bob = UUID.randomUUID()

    @Test
    fun `All 对所有玩家放行`() {
        assertTrue(VirtualVisibility.All.allows(alice))
        assertTrue(VirtualVisibility.All.allows(bob))
    }

    @Test
    fun `None 谁都不放行`() {
        assertFalse(VirtualVisibility.None.allows(alice))
    }

    @Test
    fun `Only 只放行白名单内玩家`() {
        val only = VirtualVisibility.Only()
        assertFalse(only.allows(alice))
        assertTrue(only.add(alice))
        assertTrue(only.allows(alice))
        assertFalse(only.allows(bob))

        assertTrue(only.remove(alice))
        assertFalse(only.allows(alice))
        // 重复移除返回 false，可幂等调用
        assertFalse(only.remove(alice))
    }

    @Test
    fun `Only 的 snapshot 是拷贝`() {
        val only = VirtualVisibility.Only()
        only.add(alice)
        val snap = only.snapshot()
        only.add(bob)
        assertEquals(setOf(alice), snap, "snapshot 之后新增的玩家不应出现在旧快照里")
    }

    // ── 差量 ──────────────────────────────────────────────────────────

    @Test
    fun `目标为空时全部销毁`() {
        val (add, remove) = VirtualSync.diff(current = setOf(1, 2), desired = emptySet())
        assertTrue(add.isEmpty())
        assertEquals(setOf(1, 2), remove)
    }

    @Test
    fun `已下发为空时全部补发`() {
        val (add, remove) = VirtualSync.diff(current = emptySet(), desired = setOf(3, 4))
        assertEquals(setOf(3, 4), add)
        assertTrue(remove.isEmpty())
    }

    @Test
    fun `完全一致时不动`() {
        val (add, remove) = VirtualSync.diff(setOf(1, 2, 3), setOf(1, 2, 3))
        assertTrue(add.isEmpty())
        assertTrue(remove.isEmpty())
    }

    @Test
    fun `交集部分不重复下发`() {
        // 走进新实体范围：老的保留，只补新增
        val (add, remove) = VirtualSync.diff(current = setOf(1, 2), desired = setOf(2, 3))
        assertEquals(setOf(3), add)
        assertEquals(setOf(1), remove)
    }

    @Test
    fun `玩家换维度时整份重来`() {
        // 换世界后目标集合变成新世界的实体：旧世界的全销毁、新世界的全补发
        val (add, remove) = VirtualSync.diff(current = setOf(10, 11), desired = setOf(20))
        assertEquals(setOf(20), add)
        assertEquals(setOf(10, 11), remove)
    }

    @Test
    fun `重复收敛是幂等的`() {
        val desired = setOf(5, 6)
        var current = setOf(1, 2)
        repeat(3) {
            val (add, remove) = VirtualSync.diff(current, desired)
            current = (current - remove) + add
            assertEquals(desired, current)
        }
    }
}
