package com.linmumua.mucreate.machine.world

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 机械手伸缩曲线：必须与 Create `getHandOffset` 同口径，且伸出峰值落在实际放置那一刻，
 * 否则玩家看到"手还没伸出方块就出现了"或手穿透前方方块。
 */
class DeployerHandMotionTest {

    private val eps = 1e-5f

    @Test
    fun `伸出量按 clamp(进度) × (reach + 姿态) 计算`() {
        assertEquals(0f, DeployerHandMotion.handOffset(0f, 1.25f, 0.25f), eps)
        assertEquals(0.75f, DeployerHandMotion.handOffset(0.5f, 1.25f, 0.25f), eps)
        assertEquals(0.5f, DeployerHandMotion.handOffset(1f, DeployerHandMotion.REACH_BLOCKED, DeployerHandMotion.POSE_POINTING), eps)
        // 进度越界被钳住：负进度不会反向缩进机身
        assertEquals(0f, DeployerHandMotion.handOffset(-3f, 1.25f, 0.25f), eps)
    }

    @Test
    fun `伸出量不超过 Create 上限 1_3125 格`() {
        // 空前方 + 手持 = 1.5，超过上限必须截到 1.3125，否则手伸出前方格
        assertEquals(DeployerHandMotion.MAX_OFFSET, DeployerHandMotion.handOffset(1f, DeployerHandMotion.REACH_FREE, DeployerHandMotion.POSE_HOLDING), eps)
        assertEquals(DeployerHandMotion.MAX_OFFSET, DeployerHandMotion.handOffset(5f, 10f, 1f), eps)
        for (i in 0..100) {
            val v = DeployerHandMotion.handOffset(i / 50f, 2f, 0.25f)
            assertTrue(v in 0f..DeployerHandMotion.MAX_OFFSET, "进度 ${i / 50f} 偏移 $v 越界")
        }
    }

    @Test
    fun `周期端点（动作时刻）完全伸出，半周期完全收回`() {
        val cycle = 40
        assertEquals(1f, DeployerHandMotion.cycleProgress(cycle, cycle), eps)
        assertEquals(1f, DeployerHandMotion.cycleProgress(cycle + 7, cycle), eps)
        assertEquals(0f, DeployerHandMotion.cycleProgress(cycle / 2, cycle), eps)
        // 周期刚重置（动作刚发生）仍在伸出位，随后单调收回
        assertEquals(1f, DeployerHandMotion.cycleProgress(0, cycle), eps)
        assertTrue(DeployerHandMotion.cycleProgress(5, cycle) > DeployerHandMotion.cycleProgress(10, cycle))
        assertTrue(DeployerHandMotion.cycleProgress(30, cycle) < DeployerHandMotion.cycleProgress(35, cycle))
    }

    @Test
    fun `停转周期（无限长）进度为 0 即停在收回位`() {
        assertEquals(0f, DeployerHandMotion.cycleProgress(5, Int.MAX_VALUE), eps)
        assertEquals(0f, DeployerHandMotion.cycleProgress(5, 0), eps)
    }

    @Test
    fun `偏移向量沿 FACING 法向`() {
        assertEquals(Triple(0f, 1f, 0f), DeployerHandMotion.offsetVector(Triple(0, 1, 0), 1f))
        assertEquals(Triple(-0.5f, 0f, 0f), DeployerHandMotion.offsetVector(Triple(-1, 0, 0), 0.5f))
        assertEquals(Triple(0f, 0f, 1.3125f), DeployerHandMotion.offsetVector(Triple(0, 0, 1), 1.3125f))
    }
}
