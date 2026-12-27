package com.linmumua.mucreate.machine.logistics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 溜槽「下不去的时候怎么办」的判定测试。
 *
 * 为什么必须测：修复前，溜槽下方是实心方块时会把物品**掉出去**——物品在方块内部生成，
 * 立刻被顶出或卡进缝里，表现为「溜槽往外吐东西」，而不是原版的「堵住了、在槽里等着」。
 * 这个错误不抛异常、不掉日志，只能靠断言 `SOLID → HOLD` 抓住。
 *
 * 依据 Create 6.0.10 `ChuteBlockEntity.handleDownwardOutput`：容器 → 下一节溜槽 →
 * （横向朝向 / 朝下漏斗 / `canSupportRigidBlock`）返回 false 让物品留在槽里 → 否则才掉出。
 *
 * @author linmumua
 */
class ChuteLogicTest {

    @Test
    fun `下方是实心方块时物品必须留在槽里`() {
        assertEquals(
            ChuteLogic.Sink.HOLD,
            ChuteLogic.sinkFor(ChuteLogic.Below.SOLID),
            "原版 handleDownwardOutput 对 canSupportRigidBlock 的下方返回 false：物品留在槽里等，不许掉出去",
        )
    }

    @Test
    fun `下方是空气时才从槽底掉出`() {
        assertEquals(
            ChuteLogic.Sink.DROP,
            ChuteLogic.sinkFor(ChuteLogic.Below.OPEN),
            "只有下方是空气/非实心（原版允许掉落）时才掉出为掉落物",
        )
    }

    @Test
    fun `被堵住和掉出去是两个不同结果，不能混为一谈`() {
        // 历史 bug 正是把 SOLID 当成 OPEN 处理（都掉出去）。
        assertTrue(
            ChuteLogic.sinkFor(ChuteLogic.Below.SOLID) != ChuteLogic.sinkFor(ChuteLogic.Below.OPEN),
            "实心方块与空气必须走不同分支，否则又回到「往方块里掉物品」",
        )
    }

    @Test
    fun `容器 置物台 传送带 下一节溜槽各自有独立去向`() {
        assertEquals(ChuteLogic.Sink.TO_CONTAINER, ChuteLogic.sinkFor(ChuteLogic.Below.CONTAINER))
        assertEquals(ChuteLogic.Sink.TO_DEPOT, ChuteLogic.sinkFor(ChuteLogic.Below.DEPOT))
        assertEquals(ChuteLogic.Sink.TO_BELT, ChuteLogic.sinkFor(ChuteLogic.Below.BELT))
        assertEquals(ChuteLogic.Sink.TO_CHUTE, ChuteLogic.sinkFor(ChuteLogic.Below.CHUTE))
        // 这四种都要真的把物品交出去，不许算成「留在槽里」
        listOf(
            ChuteLogic.Below.CONTAINER,
            ChuteLogic.Below.DEPOT,
            ChuteLogic.Below.BELT,
            ChuteLogic.Below.CHUTE,
        ).forEach { below ->
            assertNotEquals(
                ChuteLogic.Sink.HOLD,
                ChuteLogic.sinkFor(below),
                "$below 是能接走物品的目标，不该被判成 HOLD",
            )
        }
    }
}
