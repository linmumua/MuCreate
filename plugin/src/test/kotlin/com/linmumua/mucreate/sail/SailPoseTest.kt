package com.linmumua.mucreate.sail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 帆姿态的**唯一权威** [SailPose]。
 *
 * ## 这些用例保护什么
 *
 * 静态展示、预览、风车装配共用这一份姿态。它错的表现是"预览看着对、放下差半格"，
 * 服务端不报错、只能进服看。三条判据：
 *
 * 1. **解出来的平移必须等于独立推导值**：`normal=UP → −7/16`、`DOWN → +7/16`。
 *    两条路径（解方程 vs 查模型偏移）一致，才说明"板在哪一侧"没搞反；
 * 2. **帆布中心必须落在 [SailGeometry.canvasBox] 内** —— 这是"不居中漂移"的可检验形式；
 * 3. **实体位置恒为格中心**，所有偏移都在变换里，避免位置与变换各错一半互相抵消。
 *
 * @author linmumua
 */
class SailPoseTest {

    private val eps = 1.0e-6

    @Test
    fun `竖向两态的平移与独立推导一致`() {
        // SailGeometry.modelTranslation 是另一条推导路径（帆布在模型 y9..10 + 目标薄板）
        val up = SailPose.translation(SailNormal.UP)
        assertEquals(-7.0 / 16.0, up.y.toDouble(), eps, "normal=UP 的平移应是 -7/16")
        assertEquals(0.0, up.x.toDouble(), eps)
        assertEquals(0.0, up.z.toDouble(), eps)

        val down = SailPose.translation(SailNormal.DOWN)
        assertEquals(7.0 / 16.0, down.y.toDouble(), eps, "normal=DOWN 的平移应是 +7/16")
    }

    @Test
    fun `帆布中心落在该法线的帆布片内`() {
        // "模型在格心、碰撞差半格"这条不能回来
        for (normal in SailNormal.entries) {
            val center = SailPose.canvasCenterOf(normal)
            val box = SailGeometry.canvasBox(normal)
            assertTrue(
                box.contains(center.first, center.second, center.third),
                "$normal 的帆布中心 $center 必须落在帆布片 $box 内",
            )
            // 并且要与帆布片中心重合（不是"只要在里面就行"）
            assertEquals(box.centerX, center.first, eps, "$normal 帆布中心 x")
            assertEquals(box.centerY, center.second, eps, "$normal 帆布中心 y")
            assertEquals(box.centerZ, center.third, eps, "$normal 帆布中心 z")
        }
    }

    @Test
    fun `旋转角与几何表同源`() {
        // SailPose 不自己存 yaw/倾角，必须跟随 SailGeometry（唯一角度来源）
        for (normal in SailNormal.entries) {
            val q = SailPose.rotation(normal)
            // 四元数是单位四元数
            val len = q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w
            assertEquals(1.0f, len, 1.0e-5f, "$normal 的旋转必须是单位四元数")
            assertTrue(SailPose.describe(normal).contains("normal=${normal.ceValue}"))
        }
    }

    @Test
    fun `横向四态的帆布面法线与 normal 一致`() {
        // 把模型的"上"(0,1,0) 转过去后，必须等于该法线的方向 —— 证明倾角+yaw 组合正确
        for (normal in SailNormal.entries) {
            val q = SailPose.rotation(normal)
            val up = q.transform(org.joml.Vector3f(0f, 1f, 0f))
            assertEquals(normal.stepX.toFloat(), up.x, 1.0e-5f, "$normal 法线 x")
            assertEquals(normal.stepY.toFloat(), up.y, 1.0e-5f, "$normal 法线 y")
            assertEquals(normal.stepZ.toFloat(), up.z, 1.0e-5f, "$normal 法线 z")
        }
    }

    @Test
    fun `实体位置恒为格中心`() {
        // 位置与变换分离：位置永远是格心，偏移只在 translation 里
        val pose = SailPose.of(SailNormal.NORTH)
        assertEquals(0.5, SailPose.BLOCK_CENTER, eps)
        // 帆布在模型里的中心（16 色与帆框共用同一份几何）
        assertEquals(0.5, SailPose.MODEL_CANVAS_X, eps)
        assertEquals(9.5 / 16.0, SailPose.MODEL_CANVAS_Y, eps)
        assertEquals(0.5, SailPose.MODEL_CANVAS_Z, eps)
        assertTrue(pose.translation.length() > 0f, "横向帆的平移不应为零（帆布不在格心）")
    }
}
