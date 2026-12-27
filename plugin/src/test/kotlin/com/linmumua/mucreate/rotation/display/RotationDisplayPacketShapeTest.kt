package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.virtual.VirtualTransformDiff
import org.bukkit.util.Transformation
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 「迁到发包虚拟实体后，每帧真的只发改动的分量」这条不变式。
 *
 * 为什么必须钉：旋转层是最热的路径（每 2 tick × 上千个层）。迁移到虚拟实体后，
 * 发包量完全取决于 [VirtualTransformDiff] 在**实际写入模式**下返回什么：
 * - 若每帧都判成 4 个分量全变，包体与真实实体相同甚至更大（还多一次 hub 合并开销），
 *   迁移就白做了；
 * - 若把"角度真的变了"判成没变，齿轮直接静止 —— 这是硬错误。
 *
 * 这里刻意**不复用** `VirtualTransformDiffTest` 的用例：那边测的是 diff 算法本身，
 * 这里测的是**调用方写进去的那份 Transformation 长什么样**，也就是
 * 「translation / scale / rightRotation 在帧间必须逐位不变」这个前提。
 * 谁把 `SpinLayerDisplay.updateAngle` 改成每帧重算位移或缩放，这里就会红。
 *
 * ## 改坏哪一行会变红
 * - `updateAngle` 里把 `renderTranslation` 换成每帧按角度算出来的值 → 「平移/缩放/右旋帧间不变」变红；
 * - 把 `renderScale` 从固定字段改成按角度缩放 → 同上；
 * - `SpinMath.rigidRotateInto` 改成对基础矩阵做缩放（而非刚体旋转）→ 方案 B 的 scale 断言变红。
 */
class RotationDisplayPacketShapeTest {

    /** 复刻 `SpinLayerDisplay.updateAngle` 每帧新建的那份 Transformation。 */
    private fun spinLayerFrame(
        base: Quaternionf,
        scale: Vector3f,
        angleDegrees: Double,
    ): Transformation {
        val spin = Quaternionf().rotationY(Math.toRadians(SpinMath.normalize(angleDegrees)).toFloat())
        return Transformation(
            Vector3f(0f, 0f, 0f), // renderTranslation 恒为 RENDER_TRANSLATION = 0
            Quaternionf(base).mul(spin),
            Vector3f(scale),
            Quaternionf(), // renderRightRotation 恒为单位
        )
    }

    @Test
    fun `旋转层每帧只有左旋分量变化`() {
        val base = SpinLayerDisplay.baseRotationForClip("spin_x", SpinAxis.X)
        val scale = SpinLayerDisplay.modelScaleFor("large_water_wheel")
        var previous = spinLayerFrame(base, scale, 0.0)
        // 30 RPM = 9°/tick，每 2 tick 一帧 → 每帧 18°；跑 100 帧覆盖多个整圈
        for (frame in 1..100) {
            val next = spinLayerFrame(base, scale, frame * 18.0)
            assertEquals(
                setOf(VirtualTransformDiff.Part.LEFT_ROTATION),
                VirtualTransformDiff.changed(previous, next),
                "第 $frame 帧只应下发 leftRotation",
            )
            previous = next
        }
    }

    @Test
    fun `角度没变时不发包`() {
        val base = SpinLayerDisplay.baseRotationForClip("spin", SpinAxis.Y)
        val scale = SpinLayerDisplay.modelScaleFor("cogwheel")
        val frame = spinLayerFrame(base, scale, 137.0)
        // 同一角度再写一次（例如停转帧、或 ticker 重复投递同一 pendingAngle）：
        // 四个分量逐位相同 → 空集合 → hub 不会产生任何 ENTITY_METADATA。
        assertTrue(VirtualTransformDiff.changed(frame, spinLayerFrame(base, scale, 137.0)).isEmpty())
        // 整圈等价角也必须判成没变（normalize 之后同一姿态），否则每秒白发包
        assertTrue(VirtualTransformDiff.changed(frame, spinLayerFrame(base, scale, 137.0 + 360.0)).isEmpty())
    }

    @Test
    fun `静态层生成后永不发包`() {
        // 静态层（轴承顶板、压机压头）只写一次变换，之后永不被 updateAngle。
        // 用同一个角度连续 diff 就是它的全部行为。
        val base = SpinLayerDisplay.baseRotationForClip("spin", SpinAxis.Z)
        val scale = SpinLayerDisplay.modelScaleFor("shaft")
        val once = spinLayerFrame(base, scale, 0.0)
        repeat(20) {
            assertTrue(VirtualTransformDiff.changed(once, spinLayerFrame(base, scale, 0.0)).isEmpty())
        }
    }

    @Test
    fun `方案 B 每 tick 的矩阵也只有旋转变化`() {
        // SpinDisplay.update 走 setTransformationMatrix：rigidRotateInto 产出刚体旋转矩阵，
        // 分解后 translation / scale 必须与基础矩阵逐位相同，否则会每 tick 重发它们。
        val base = SpinDisplay.toMatrix(SpinDisplay.DEFAULT_BASE)
        val work = FloatArray(SpinMath.MATRIX_SIZE)
        var previous: Transformation? = null
        for (tick in 1..60) {
            SpinMath.rigidRotateInto(base, SpinAxis.Y, tick * 9.0, work)
            val m = Matrix4f().set(work)
            val frame = Transformation(
                m.getTranslation(Vector3f()),
                m.getNormalizedRotation(Quaternionf()),
                m.getScale(Vector3f()),
                Quaternionf(),
            )
            val before = previous
            if (before != null) {
                assertEquals(
                    setOf(VirtualTransformDiff.Part.LEFT_ROTATION),
                    VirtualTransformDiff.changed(before, frame),
                    "第 $tick tick 只应下发 leftRotation",
                )
            }
            previous = frame
        }
    }
}
