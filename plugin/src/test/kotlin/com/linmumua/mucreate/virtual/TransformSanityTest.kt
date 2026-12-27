package com.linmumua.mucreate.virtual

import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 组帧写入前的姿态合法性预检（[TransformSanity]）。
 *
 * 这组测试锁的是**为什么**要在写第一个成员之前整组预检：
 * - 一个 NaN 的平移或全零四元数会让客户端整帧渲染成 NaN 方向（部件消失/甩出去），
 *   而 `commitFrame` 的契约是"全有或全无" —— 检查若混在应用循环里，
 *   就会出现"前四个部件写了、第五个抛异常"的半组状态，也就是断肢；
 * - 反过来，**零缩放不能拒绝**：现有代码用它表达"暂时看不见但实体仍在"，
 *   一律拒绝会让这些件永久不再刷新（这是"不要无依据收紧"的那一侧）。
 *
 * @author linmumua
 */
class TransformSanityTest {

    private fun pose(
        translation: Vector3f = Vector3f(),
        left: Quaternionf = Quaternionf(),
        scale: Vector3f = Vector3f(1f, 1f, 1f),
        right: Quaternionf = Quaternionf(),
    ): Transformation = Transformation(translation, left, scale, right)

    @Test
    fun `合法姿态通过且无理由`() {
        assertNull(TransformSanity.check(pose(), null, "arm/base"))
        assertNull(TransformSanity.check(pose(), 3, "arm/base"))
    }

    @Test
    fun `不改姿态的帧只校验插值时长`() {
        // pose = null 表示"本帧不动姿态"（只重开插值/改时长），此时不应因姿态被拒
        assertNull(TransformSanity.check(null, 2, "static"))
        assertNotNull(TransformSanity.check(null, -1, "static"), "负插值时长必须被拒绝")
    }

    @Test
    fun `平移含 NaN 或 Infinity 一律拒绝`() {
        assertNotNull(TransformSanity.check(pose(translation = Vector3f(Float.NaN, 0f, 0f)), null, "a"))
        assertNotNull(TransformSanity.check(pose(translation = Vector3f(0f, Float.POSITIVE_INFINITY, 0f)), null, "a"))
        assertNotNull(TransformSanity.check(pose(translation = Vector3f(0f, 0f, Float.NEGATIVE_INFINITY)), null, "a"))
    }

    @Test
    fun `缩放含 NaN 或 Infinity 一律拒绝但零缩放放行`() {
        assertNotNull(TransformSanity.check(pose(scale = Vector3f(Float.NaN, 1f, 1f)), null, "a"))
        assertNotNull(TransformSanity.check(pose(scale = Vector3f(1f, Float.POSITIVE_INFINITY, 1f)), null, "a"))
        // 零缩放是既有"隐藏但保留实体"的语义：只要求有限，不要求非零
        assertNull(TransformSanity.check(pose(scale = Vector3f(0f, 0f, 0f)), null, "hidden"))
    }

    @Test
    fun `退化四元数被拒绝`() {
        // 全零四元数不是合法旋转：客户端拿它插值会得到 NaN 方向
        assertNotNull(
            TransformSanity.check(pose(left = Quaternionf(0f, 0f, 0f, 0f)), null, "spin"),
        )
        assertNotNull(
            TransformSanity.check(pose(right = Quaternionf(0f, 0f, 0f, 0f)), null, "spin"),
        )
    }

    @Test
    fun `四元数含 NaN 被拒绝`() {
        assertNotNull(TransformSanity.check(pose(left = Quaternionf(Float.NaN, 0f, 0f, 1f)), null, "spin"))
        assertNotNull(TransformSanity.check(pose(right = Quaternionf(0f, 0f, Float.NaN, 1f)), null, "spin"))
    }

    @Test
    fun `未归一化的四元数不被拒绝`() {
        // 调用方给的多半是若干单位四元数的乘积，长度 0.999… 很常见；
        // 强制归一化会引入与既有显示不一致的微小旋转，所以只要求非退化。
        val almostUnit = Quaternionf(0f, 0f, 0f, 0.9999f)
        assertNull(TransformSanity.check(pose(left = almostUnit), null, "spin"))
        val doubled = Quaternionf(0f, 0f, 0f, 2f)
        assertNull(TransformSanity.check(pose(left = doubled), null, "spin"))
    }

    @Test
    fun `拒绝原因带得出是哪个成员`() {
        val reason = TransformSanity.check(pose(translation = Vector3f(Float.NaN, 0f, 0f)), null, "rig5/upper#1000007")
        assertNotNull(reason)
        assertTrue("rig5/upper#1000007" in reason, "原因里必须能定位到成员：$reason")
    }

    @Test
    fun `大角度但合法的旋转不被拒绝`() {
        // 179° 仍是一个合法姿态：单段角位移的安全由前后帧的窗口负责（TickClock），
        // 不是这里该管的事 —— 这里拒绝它会把正常的快速旋转误杀。
        val q = Quaternionf().rotationY(Math.toRadians(179.0).toFloat())
        assertNull(TransformSanity.check(pose(left = q), 2, "spin"))
        // JOML 的 Quaternionf 只提供 lengthSquared()，范数要自己开方
        assertEquals(1f, kotlin.math.sqrt(q.lengthSquared()), 1e-4f)
    }
}
