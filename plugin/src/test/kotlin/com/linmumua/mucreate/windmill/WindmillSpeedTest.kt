package com.linmumua.mucreate.windmill

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 风车转速映射的单测。
 *
 * ## 业务原因
 *
 * 帆数 → RPM 是**整数除法 + clamp**（Create `WindmillBearingBlockEntity#getGeneratedSpeed`）：
 *
 * ```java
 * int sails = getSailBlocks() / windmillSailsPerRPM;   // int 除法，余数丢弃
 * return (float) Mth.clamp(sails, 1, 16) * direction;
 * ```
 *
 * 最容易写错的两处：
 * - 用**浮点除法** ⇒ 9 片帆算出 1.125 RPM，原版不存在的转速；
 * - 把 clamp 写成 `[0,16]` ⇒ 帆不够时以 0 RPM "转"，与"装配失败"混为一谈。
 *
 * 另外要钉住**上限**：200 片帆仍然是 16 RPM，不是 25 —— 风车的收益是应力容量，
 * 不是无限转速，漏了上限会让大风机直接超速自毁（见 `GearType.MAX_RPM` 那套机制）。
 *
 * @author linmumua
 */
class WindmillSpeedTest {

    @Test
    fun `任务给定的五个锚点`() {
        assertEquals(1, WindmillSpeed.rpmOf(8))
        assertEquals(2, WindmillSpeed.rpmOf(16))
        assertEquals(8, WindmillSpeed.rpmOf(64))
        assertEquals(16, WindmillSpeed.rpmOf(128))
        assertEquals(16, WindmillSpeed.rpmOf(200), "超过 16 RPM 一律夹到 16")
    }

    @Test
    fun `整数除法余数丢弃`() {
        // 8~15 都是 1 RPM：不是 1.0~1.875 的连续值
        for (s in 8..15) assertEquals(1, WindmillSpeed.rpmOf(s), "$s 片帆应是 1 RPM")
        // 16~23 都是 2 RPM
        for (s in 16..23) assertEquals(2, WindmillSpeed.rpmOf(s), "$s 片帆应是 2 RPM")
        // 63 片 = 7 RPM（63/8 = 7，余 7 丢弃），64 片才跳到 8
        assertEquals(7, WindmillSpeed.rpmOf(63))
        assertEquals(8, WindmillSpeed.rpmOf(64))
    }

    @Test
    fun `下限是 1 而不是 0`() {
        // 原版公式 Mth.clamp(sails, 1, 16)：帆不足时公式本身仍给 1
        assertEquals(1, WindmillSpeed.rpmOf(0))
        assertEquals(1, WindmillSpeed.rpmOf(1))
        assertEquals(1, WindmillSpeed.rpmOf(7))
    }

    @Test
    fun `上限是 16`() {
        // 127/8 = 15（整数除法）：还差一片才到 16
        assertEquals(15, WindmillSpeed.rpmOf(127))
        assertEquals(16, WindmillSpeed.rpmOf(128), "128 片是 16 RPM 的起点")
        assertEquals(16, WindmillSpeed.rpmOf(129))
        assertEquals(16, WindmillSpeed.rpmOf(Int.MAX_VALUE), "再多的帆也不超过 16 RPM")
    }

    @Test
    fun `装配门槛是 8 片帆`() {
        assertFalse(WindmillSpeed.isAssembled(0), "没有帆不装配")
        assertFalse(WindmillSpeed.isAssembled(7), "差一片也不装配")
        assertTrue(WindmillSpeed.isAssembled(8), "8 片刚好装配")
        assertTrue(WindmillSpeed.isAssembled(64))
        // 装配门槛与转速下限是两件事：不装配时不该谈转速
        assertEquals(1, WindmillSpeed.rpmOf(7), "公式照实实现，装配门槛由 isAssembled 单独表达")
    }

    @Test
    fun `转速单调不减`() {
        var prev = WindmillSpeed.rpmOf(0)
        for (s in 1..300) {
            val cur = WindmillSpeed.rpmOf(s)
            assertTrue(cur >= prev, "帆数增加时转速不能下降：$s")
            assertTrue(cur in WindmillSpeed.MIN_RPM..WindmillSpeed.MAX_RPM, "始终落在 1..16")
            prev = cur
        }
    }
}
