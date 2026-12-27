package com.linmumua.mucreate.windmill

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 成员句柄槽的**跨线程发布**语义（[MemberSlots]）。
 *
 * ## 这些用例保护什么
 *
 * `Rig.displays` / `Rig.statics` 的写入方（轴承区域线程 / 帆区域线程）与读取方
 * （global tick 线程）之间**没有天然的 happens-before**。用普通数组时不会崩溃，
 * 但会出两类极难复现的故障：
 *
 * 1. tick 线程持续读到 `null` → 每 tick 都判"缺成员" → 反复派发补建；
 * 2. 补建线程建好并写入，tick 线程仍读到旧的 `null` → **再建一个**，
 *    前一个句柄没人持有 → 成为**孤儿虚拟实体**（玩家看到重叠帆，且再也摘不掉）。
 *
 * 所以槽位必须用 `AtomicReferenceArray`（volatile 语义）。这里用真实的多线程读写
 * 验证"写进去就一定读得到"，而不是断言某个实现细节。
 *
 * @author linmumua
 */
class WindmillMemberSlotsTest {

    @Test
    fun `写入之后其他线程必须能读到`() {
        val slots = MemberSlots<String>(4)
        val writer = Thread {
            slots[0] = "sail-0"
            slots[3] = "sail-3"
        }
        writer.start()
        writer.join()

        assertEquals("sail-0", slots[0], "另一个线程写入后必须可见（不能是 null）")
        assertEquals("sail-3", slots[3])
        assertNull(slots[1], "没写过的槽位仍然是 null")
    }

    @Test
    fun `并发写入时单槽读取总是完整的值且不倒退`() {
        // ## 这里**不**断言"同一次读取里所有槽位同轮"
        //
        // 那是本用例第一版的写法，也是 flaky 的根源：读取方先读 slot0 得知轮次，
        // 再逐个读 slot1..7 —— 每次 `get` 都是**独立的原子读**，写入方完全可能在这中间
        // 推进到下一轮。于是"跨槽不同轮"是**必然且正确**的现象，不是发布缺陷。
        // [MemberSlots] 承诺的是**单槽**的发布可见性（volatile 语义），
        // 而不是"多槽一致性快照"；生产侧也没有任何地方依赖后者：
        // `scanMembers` / `commitFrame` 都是逐槽独立判断"这一片有效吗"，
        // 半新半旧的一帧只是少转一片、下一 tick 就补上。
        //
        // 真正该钉住的两条：
        // 1. **不撕裂**：每次读到的一定是某个完整写入值（不会读到半截字符串）；
        // 2. **不倒退**：单写者顺序写同一槽位时，读者看到轮次单调不减
        //    （volatile 发布的基本保证；倒退才说明发布顺序被打乱）。
        val size = 8
        val slots = MemberSlots<String>(size)
        val rounds = 400
        val malformed = AtomicInteger(0)
        val backwards = AtomicInteger(0)
        val start = CountDownLatch(1)
        val done = CountDownLatch(1)

        val reader = Thread {
            start.await()
            var lastRound = -1
            while (done.count > 0) {
                val value = slots[0] ?: continue
                // 完整值形如 "r{round}#0"：两段都必须能解析出来
                val round = value.removePrefix("r").substringBefore('#').toIntOrNull()
                val index = value.substringAfter('#', "").toIntOrNull()
                if (round == null || index == null) {
                    malformed.incrementAndGet()
                    continue
                }
                if (round < lastRound) backwards.incrementAndGet()
                lastRound = round
            }
        }
        reader.start()
        start.countDown()
        for (r in 0 until rounds) {
            for (i in 0 until size) slots[i] = "r$r#$i"
        }
        done.countDown()
        reader.join(TimeUnit.SECONDS.toMillis(5))

        assertEquals(0, malformed.get(), "单槽读取不能读到半截值（引用发布必须是完整值）")
        assertEquals(0, backwards.get(), "单写者顺序写时读者看到的轮次不能倒退")
    }

    @Test
    fun `写入结束后所有槽位都能读到最后一轮`() {
        // join 之后读的是"最终状态"：这是 happens-before 的确定性检查（不涉及并发窗口）
        val size = 8
        val slots = MemberSlots<String>(size)
        val rounds = 200
        val writer = Thread {
            for (r in 0 until rounds) {
                for (i in 0 until size) slots[i] = "r$r#$i"
            }
        }
        writer.start()
        writer.join(TimeUnit.SECONDS.toMillis(5))

        val finalRound = rounds - 1
        for (i in 0 until size) {
            assertEquals("r$finalRound#$i", slots[i], "第 $i 槽必须能看到最后一次写入（否则就是丢失更新）")
        }
        assertEquals(size, slots.toList().size, "全部槽位都非空")
    }

    @Test
    fun `可以清空单槽且遍历只看到当前快照`() {
        val slots = MemberSlots<String>(3)
        slots[0] = "a"
        slots[1] = "b"
        slots[2] = "c"
        assertEquals(listOf("a", "b", "c"), slots.toList())

        slots[1] = null
        assertEquals(listOf("a", "c"), slots.toList(), "摘掉的句柄不该再出现")
        assertEquals(3, slots.size, "容量不随摘除变化（下标必须与 placements 对齐）")

        val seen = ArrayList<String?>()
        slots.forEach { seen += it }
        assertEquals(3, seen.size, "forEach 必须覆盖全部下标（含空槽）")
    }
}
