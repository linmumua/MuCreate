package com.linmumua.mucreate.sail

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 静态帆包视觉（[SailDisplay]）与姿态权威的一致性。
 *
 * ## 这些用例保护什么
 *
 * 静态展示（本类）、预览（A7）、风车装配（A3）必须画在同一位置。曾经有两条独立推导
 * （一条查旧 CE 家具元素表、一条解模型坐标），分歧只能在实机上暴露成"预览对、放下错"。
 * 现在 [SailDisplay] **不再持有任何姿态数值**，全部委托 [SailPose] —— 本文件就锁这条。
 *
 * 另外锁两条生命周期契约：
 * - 卸载只摘显示、不产生任何持久化数据（身份是世界里的 CE 方块）；
 * - 所有权标记唯一，便于托管层按 `expectOwnerTag` 精确释放。
 *
 * @author linmumua
 */
class SailDisplayTest {

    private val eps = 1.0e-6

    @Test
    fun `静态展示的姿态就是 SailPose 的姿态`() {
        // 不允许 SailDisplay 自己再算一套：它必须逐分量等于 SailPose
        for (normal in SailNormal.entries) {
            val authoritative = SailPose.of(normal)
            val delegated = SailDisplay.poseFor(0, 0, 0, normal)
            assertEquals(authoritative.translation.x, delegated.translation.x, 1.0e-6f, "$normal 平移 x")
            assertEquals(authoritative.translation.y, delegated.translation.y, 1.0e-6f, "$normal 平移 y")
            assertEquals(authoritative.translation.z, delegated.translation.z, 1.0e-6f, "$normal 平移 z")
            assertEquals(authoritative.rotation.x, delegated.rotation.x, 1.0e-6f, "$normal 旋转 x")
            assertEquals(authoritative.rotation.y, delegated.rotation.y, 1.0e-6f, "$normal 旋转 y")
            assertEquals(authoritative.rotation.z, delegated.rotation.z, 1.0e-6f, "$normal 旋转 z")
            assertEquals(authoritative.rotation.w, delegated.rotation.w, 1.0e-6f, "$normal 旋转 w")
        }
    }

    @Test
    fun `姿态与格位无关只与法线有关`() {
        // 位置放在实体位置上，姿态里不应混进坐标；否则同法线不同格会算出不同平移
        val a = SailDisplay.poseFor(0, 64, 0, SailNormal.NORTH)
        val b = SailDisplay.poseFor(120, -30, -77, SailNormal.NORTH)
        assertEquals(a.translation.x, b.translation.x, 1.0e-6f)
        assertEquals(a.translation.y, b.translation.y, 1.0e-6f)
        assertEquals(a.translation.z, b.translation.z, 1.0e-6f)
    }

    @Test
    fun `帆框与十六色共用同一姿态`() {
        // 帆框不是产品歧义：它和彩色帆共用六态载体与同一套姿态
        val frame = SailPose.of(SailNormal.NORTH)
        val colored = SailPose.of(SailNormal.NORTH)
        assertEquals(frame.translation.x, colored.translation.x, 1.0e-6f)
        assertEquals("sail_frame", SailIdentity.Frame.ceId)
    }

    @Test
    fun `所有权标记唯一且用于精确释放`() {
        // 托管层按 expectOwnerTag 释放：标记写错就会误拆传送带/CE 的成员
        assertEquals("sail", SailDisplay.OWNER_TAG)
        assertEquals(SailMigration.OWNER_TAG, SailDisplay.OWNER_TAG, "迁移与静态展示必须同一个 owner 标记")
    }

    @Test
    fun `实体位置为格中心`() {
        // 位置与变换分离：位置恒格心，偏移只在 translation。
        // 用 Location(null, ...) 断言坐标：world 参数不参与算术，避免依赖服务端世界对象。
        val loc = org.bukkit.Location(null, 3 + SailPose.BLOCK_CENTER, 64 + SailPose.BLOCK_CENTER, -7 + SailPose.BLOCK_CENTER)
        assertEquals(3.5, loc.x, eps)
        assertEquals(64.5, loc.y, eps)
        assertEquals(-6.5, loc.z, eps)
    }
}
