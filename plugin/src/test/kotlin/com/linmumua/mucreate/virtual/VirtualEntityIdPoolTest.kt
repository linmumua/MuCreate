package com.linmumua.mucreate.virtual

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 虚拟实体 ID 池的不变式。
 *
 * 这些点错了会引发**最难查**的一类症状（客户端把假实体和真实体当成同一个），
 * 所以单独钉死：
 * - 必须是高位段，绝不能从 0/1 开始（会与真实实体 ID 撞车）；
 * - 在用期间绝不能被第二次分配出去（两个虚拟实体抢同一个 ID）；
 * - 回收后要能复用，且复用期间原先的持有者已经失效；
 * - 重复回收是幂等的（销毁路径常常重复触发）。
 *
 * @author linmumua
 */
class VirtualEntityIdPoolTest {

    @Test
    fun `首个分配值从高位段起步`() {
        val pool = VirtualEntityIdPool()
        assertEquals(VirtualEntityIdPool.BASE, pool.allocate())
        assertEquals(VirtualEntityIdPool.BASE + 1, pool.allocate())
    }

    @Test
    fun `真实实体段不会被覆盖`() {
        // 真实实体 ID 从 0 起自增；1 万是单世界很难达到的量级，
        // 池的起点必须在它之上，否则任何一次 spawn 都可能撞车
        assertTrue(VirtualEntityIdPool.BASE >= 10_000, "虚拟段起点过低")
        val pool = VirtualEntityIdPool()
        repeat(100) {
            assertTrue(pool.allocate() >= VirtualEntityIdPool.BASE)
        }
    }

    @Test
    fun `在用期间不会重复分配`() {
        val pool = VirtualEntityIdPool()
        val first = pool.allocate()
        val second = pool.allocate()
        assertTrue(first != second)

        // 回收其中一个，下一个分配必须复用它（而不是再往前推水位）
        assertTrue(pool.release(first))
        val third = pool.allocate()
        assertEquals(first, third)
        assertTrue(pool.isAllocated(third))
        assertTrue(pool.isAllocated(second))
    }

    @Test
    fun `回收后立刻可复用且只复用一次`() {
        val pool = VirtualEntityIdPool()
        val a = pool.allocate()
        val b = pool.allocate()
        pool.release(a)
        pool.release(b)

        val reused = listOf(pool.allocate(), pool.allocate())
        assertEquals(setOf(a, b), reused.toSet(), "回收的两个 ID 应被各复用一次")
        // 都被复用了，接下来必须推进到新水位
        val fresh = pool.allocate()
        assertTrue(fresh != a && fresh != b)
    }

    @Test
    fun `重复回收与未知 ID 回收都是幂等的`() {
        val pool = VirtualEntityIdPool()
        val id = pool.allocate()
        assertTrue(pool.release(id))
        assertFalse(pool.release(id), "第二次回收应返回 false 而不是抛异常")
        assertFalse(pool.release(id + 999), "回收未分配过的 ID 应返回 false")
        assertEquals(0, pool.allocatedCount)
    }

    @Test
    fun `计数与水位随分配回收变化`() {
        val pool = VirtualEntityIdPool()
        assertEquals(0, pool.allocatedCount)
        repeat(5) { pool.allocate() }
        assertEquals(5, pool.allocatedCount)
        assertEquals(VirtualEntityIdPool.BASE + 5, pool.highWater)

        pool.release(VirtualEntityIdPool.BASE)
        assertEquals(4, pool.allocatedCount)
        assertEquals(1, pool.freeCount)
        // 水位不因回收而回退：回退会让"曾经发出过的 ID"与"新分配的 ID"重叠
        assertEquals(VirtualEntityIdPool.BASE + 5, pool.highWater)
    }

    @Test
    fun `自定义起点可用`() {
        val pool = VirtualEntityIdPool(base = 5_000_000)
        assertEquals(5_000_000, pool.allocate())
        assertTrue(pool.isAllocated(5_000_000))
    }
}
