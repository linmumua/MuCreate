package com.linmumua.mucreate.virtual

import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 变换差异检测的不变式。
 *
 * 这里的每一条都对应一个真实的发包/贴图故障：
 * - 只改旋转却检测不到 → 齿轮不转（画面完全静止）；
 * - 没改却检测成改了 → 每 tick 白发 4 个字段，带宽和客户端重建全浪费；
 * - 把"四元数整体取反"当成变了 → 每帧都发包（q 与 -q 是同一个旋转）；
 * - 把"逐分量符号不同"误判成相同 → 90° 与 -90° 被当成一样，转向反了。
 *
 * @author linmumua
 */
class VirtualTransformDiffTest {

    private fun t(
        translation: Vector3f = Vector3f(),
        left: Quaternionf = Quaternionf(),
        scale: Vector3f = Vector3f(1f, 1f, 1f),
        right: Quaternionf = Quaternionf(),
    ) = Transformation(translation, left, scale, right)

    private fun axisAngle(deg: Float, axis: Vector3f): Quaternionf {
        val half = (deg * PI / 180.0 / 2.0).toFloat()
        val s = sin(half)
        return Quaternionf(axis.x * s, axis.y * s, axis.z * s, cos(half)).normalize()
    }

    @Test
    fun `from 为 null 时四个分量都算变化`() {
        val changed = VirtualTransformDiff.changed(null, t())
        assertEquals(VirtualTransformDiff.Part.entries.toSet(), changed)
    }

    @Test
    fun `完全相同的变换判定为未变化`() {
        val a = t(Vector3f(1f, 2f, 3f), axisAngle(30f, Vector3f(0f, 1f, 0f)), Vector3f(2f, 2f, 2f))
        val b = t(Vector3f(1f, 2f, 3f), axisAngle(30f, Vector3f(0f, 1f, 0f)), Vector3f(2f, 2f, 2f))
        assertTrue(VirtualTransformDiff.changed(a, b).isEmpty())
    }

    @Test
    fun `只改左旋时只报左旋`() {
        val a = t(left = axisAngle(0f, Vector3f(0f, 1f, 0f)))
        val b = t(left = axisAngle(45f, Vector3f(0f, 1f, 0f)))
        assertEquals(setOf(VirtualTransformDiff.Part.LEFT_ROTATION), VirtualTransformDiff.changed(a, b))
    }

    @Test
    fun `平移与缩放分别被识别`() {
        val a = t()
        assertEquals(
            setOf(VirtualTransformDiff.Part.TRANSLATION),
            VirtualTransformDiff.changed(a, t(translation = Vector3f(0.1f, 0f, 0f))),
        )
        assertEquals(
            setOf(VirtualTransformDiff.Part.SCALE),
            VirtualTransformDiff.changed(a, t(scale = Vector3f(2f, 2f, 2f))),
        )
    }

    @Test
    fun `多个分量同时变化时全部报出`() {
        val a = t()
        val b = t(
            translation = Vector3f(0f, 1f, 0f),
            left = axisAngle(90f, Vector3f(1f, 0f, 0f)),
            scale = Vector3f(0.5f, 0.5f, 0.5f),
        )
        assertEquals(
            setOf(
                VirtualTransformDiff.Part.TRANSLATION,
                VirtualTransformDiff.Part.LEFT_ROTATION,
                VirtualTransformDiff.Part.SCALE,
            ),
            VirtualTransformDiff.changed(a, b),
        )
    }

    @Test
    fun `右旋变化单独识别`() {
        val a = t()
        val b = t(right = axisAngle(10f, Vector3f(0f, 0f, 1f)))
        assertEquals(setOf(VirtualTransformDiff.Part.RIGHT_ROTATION), VirtualTransformDiff.changed(a, b))
    }

    /** q 与 -q 表示同一个旋转：整体取反不该触发发包。 */
    @Test
    fun `四元数整体取反不算变化`() {
        val q = axisAngle(37f, Vector3f(0.3f, 0.7f, 0.2f).normalize())
        val negated = Quaternionf(-q.x, -q.y, -q.z, -q.w)
        assertTrue(
            VirtualTransformDiff.sameRotation(q, negated),
            "q 与 -q 是同一个旋转，不应被判为不同",
        )
        assertTrue(VirtualTransformDiff.changed(t(left = q), t(left = negated)).isEmpty())
    }

    /**
   - +90° 与 -90° 绕同一轴是**不同**旋转，逐分量取绝对值会误判成相同。
     */
    @Test
    fun `正负九十度不是同一个旋转`() {
        val plus = axisAngle(90f, Vector3f(1f, 0f, 0f))
        val minus = axisAngle(-90f, Vector3f(1f, 0f, 0f))
        assertFalse(
            VirtualTransformDiff.sameRotation(plus, minus),
            "+90° 与 -90° 是不同旋转，不能因为分量符号对称就当成相同",
        )
        assertEquals(
            setOf(VirtualTransformDiff.Part.LEFT_ROTATION),
            VirtualTransformDiff.changed(t(left = plus), t(left = minus)),
        )
    }

    @Test
    fun `微小的连续旋转仍然能被检出`() {
        // 慢速齿轮：每 tick 0.05°，分量差约 4e-4，容差 1e-6 必须能分辨
        val a = axisAngle(0f, Vector3f(0f, 1f, 0f))
        val b = axisAngle(0.05f, Vector3f(0f, 1f, 0f))
        assertEquals(
            setOf(VirtualTransformDiff.Part.LEFT_ROTATION),
            VirtualTransformDiff.changed(t(left = a), t(left = b)),
        )
    }

    @Test
    fun `未归一化四元数只要方向相同就算相同`() {
        val unit = axisAngle(20f, Vector3f(0f, 1f, 0f))
        val scaled = Quaternionf(unit).mul(3.0f)
        assertTrue(
            VirtualTransformDiff.sameRotation(unit, scaled),
            "长度不同但方向相同的四元数应视为同一旋转",
        )
    }
}
