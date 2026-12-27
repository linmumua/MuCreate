package com.linmumua.mucreate.virtual

import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 组帧提交的**纯逻辑**不变式。
 *
 * 这里刻意只测不依赖服务端的两块：
 * 1. [PacketFrameCommitter.PoseSnapshot] 的不可变性（防御复制 + 不泄露内部可变 JOML）；
 * 2. [PacketFrameCommitter.FrameGuard] 的帧守卫（代数/序号），也就是
 *    「同代旧帧不得覆盖新帧」的唯一判定处。
 *
 * ## 为什么必须钉这两条
 *
 * - **快照可变**会让「整组帧」变成假象：调用方复用工作区（`SpinLayerDisplay` 每帧原地改
 *   同一个 `Quaternionf`），若快照只是持有引用，提交后值会跟着变，
 *   上一帧的包和这一帧的包指向同一份数据 → 客户端看到跳变或静止。
 * - **守卫缺失**会让重建后的新结构被上一代残留 ticker 改回旧姿态，
 *   而且这种回退只在「重建瞬间正好有一帧在飞」时出现，实机极难复现。
 *
 * 真正的加锁事务（`VirtualEntityHub.commitFrame`）需要 Bukkit 环境，不在本文件覆盖范围；
 * 它靠「守卫纯函数 + 单一临界区」把可测部分压到这里，剩下的只有锁的粒度。
 */
class PacketFrameCommitterTest {

    // ── PoseSnapshot：防御复制 ───────────────────────────────────────────

    @Test
    fun `构造后修改入参不影响快照`() {
        val translation = Vector3f(1f, 2f, 3f)
        // rotationY 的参数是**弧度角**，不是四元数分量：y = sin(0.5 / 2) ≈ 0.2474。
        // 因此期望值只能取「构造时那份四元数的真实分量」，不能把角度当分量比。
        val left = Quaternionf().rotationY(0.5f)
        val expectedLeft = Quaternionf(left)
        val scale = Vector3f(2f, 2f, 2f)
        val right = Quaternionf()
        val source = Transformation(translation, left, scale, right)

        val snapshot = PacketFrameCommitter.PoseSnapshot.of(source)

        // 调用方复用工作区：原地改入参的每个分量
        translation.set(9f, 9f, 9f)
        left.set(0f, 0f, 0f, 1f)
        scale.set(0.5f, 0.5f, 0.5f)
        right.set(0.1f, 0.2f, 0.3f, 0.4f)

        val frozen = snapshot.toTransformation()
        assertEquals(1f, frozen.translation.x, "快照必须保留构造时的平移")
        assertEquals(2f, frozen.translation.y)
        assertEquals(3f, frozen.translation.z)
        // 四个分量逐个比：入参已被改成单位四元数，若快照只是持引用，这里必然对不上
        assertEquals(expectedLeft.x, frozen.leftRotation.x, "快照必须保留构造时的左旋 x")
        assertEquals(expectedLeft.y, frozen.leftRotation.y, "快照必须保留构造时的左旋 y")
        assertEquals(expectedLeft.z, frozen.leftRotation.z, "快照必须保留构造时的左旋 z")
        assertEquals(expectedLeft.w, frozen.leftRotation.w, "快照必须保留构造时的左旋 w")
        assertEquals(2f, frozen.scale.x, "快照必须保留构造时的缩放")
        assertEquals(0f, frozen.rightRotation.x, "快照必须保留构造时的右旋")
    }

    @Test
    fun `读取属性返回副本 改返回值污染不到快照`() {
        val snapshot = PacketFrameCommitter.PoseSnapshot.of(
            Transformation(Vector3f(1f, 2f, 3f), Quaternionf(), Vector3f(1f, 1f, 1f), Quaternionf()),
        )

        val first = snapshot.translation
        first.set(7f, 7f, 7f)

        assertEquals(1f, snapshot.translation.x, "对外必须给副本，不能泄露内部状态")
        assertEquals(2f, snapshot.translation.y)
        assertEquals(3f, snapshot.translation.z)

        // 两次 toTransformation 之间也不能共享对象
        val a = snapshot.toTransformation()
        val b = snapshot.toTransformation()
        a.translation.set(5f, 5f, 5f)
        assertEquals(1f, b.translation.x, "两次展开不能共享同一份可变对象")
    }

    @Test
    fun `四元数与向量展开逐分量一致`() {
        val left = Quaternionf().rotationZ(1.0f)
        val right = Quaternionf().rotationX(0.25f)
        val snapshot = PacketFrameCommitter.PoseSnapshot.of(
            Transformation(Vector3f(0.5f, -0.25f, 1.75f), left, Vector3f(3f, 4f, 5f), right),
        )
        val out = snapshot.toTransformation()
        assertEquals(0.5f, out.translation.x)
        assertEquals(-0.25f, out.translation.y)
        assertEquals(1.75f, out.translation.z)
        assertEquals(left.x, out.leftRotation.x)
        assertEquals(left.y, out.leftRotation.y)
        assertEquals(left.z, out.leftRotation.z)
        assertEquals(left.w, out.leftRotation.w)
        assertEquals(3f, out.scale.x)
        assertEquals(4f, out.scale.y)
        assertEquals(5f, out.scale.z)
        assertEquals(right.x, out.rightRotation.x)
        assertEquals(right.w, out.rightRotation.w)
    }

    // ── FrameGuard：代数与序号 ──────────────────────────────────────────

    @Test
    fun `代数低于已提交代数时拒绝整帧`() {
        val verdict = PacketFrameCommitter.FrameGuard.decide(
            generation = 3, requestedSeq = null, lastGeneration = 5, lastSeq = 10L,
        )
        assertTrue(verdict is PacketFrameCommitter.FrameGuard.Verdict.Reject, "旧代数必须被拒绝：$verdict")
        assertTrue(
            (verdict as PacketFrameCommitter.FrameGuard.Verdict.Reject).reason.contains("代数过期"),
            "拒绝原因要说清是代数过期：${verdict.reason}",
        )
    }

    @Test
    fun `同代数下不大于已提交序号的帧被拒绝`() {
        val stale = PacketFrameCommitter.FrameGuard.decide(
            generation = 7, requestedSeq = 4L, lastGeneration = 7, lastSeq = 5L,
        )
        assertTrue(stale is PacketFrameCommitter.FrameGuard.Verdict.Reject, "旧序号必须被拒绝：$stale")

        val duplicate = PacketFrameCommitter.FrameGuard.decide(
            generation = 7, requestedSeq = 5L, lastGeneration = 7, lastSeq = 5L,
        )
        assertTrue(duplicate is PacketFrameCommitter.FrameGuard.Verdict.Reject, "重复序号必须被拒绝：$duplicate")
    }

    @Test
    fun `更大的序号与更高代数被接受`() {
        val newer = PacketFrameCommitter.FrameGuard.decide(
            generation = 7, requestedSeq = 6L, lastGeneration = 7, lastSeq = 5L,
        )
        assertEquals(
            PacketFrameCommitter.FrameGuard.Verdict.Accept(6L), newer,
            "更新的同代帧必须被接受",
        )

        val rebuilt = PacketFrameCommitter.FrameGuard.decide(
            generation = 8, requestedSeq = null, lastGeneration = 7, lastSeq = 5L,
        )
        assertEquals(
            PacketFrameCommitter.FrameGuard.Verdict.Accept(6L), rebuilt,
            "重建后代数更高，序号继续自增",
        )
    }

    @Test
    fun `未指定序号时在已提交序号上自增`() {
        assertEquals(
            PacketFrameCommitter.FrameGuard.Verdict.Accept(1L),
            PacketFrameCommitter.FrameGuard.decide(0, null, null, null),
            "首帧从 1 开始",
        )
        assertEquals(
            PacketFrameCommitter.FrameGuard.Verdict.Accept(43L),
            PacketFrameCommitter.FrameGuard.decide(2, null, 2, 42L),
            "自增必须基于已提交序号",
        )
    }

    // ── 空帧与诊断记录 ──────────────────────────────────────────────────

    @Test
    fun `空帧明确失败且不写入`() {
        val result = PacketFrameCommitter.frame("empty-test", 0).commit()
        assertFalse(result.ok, "没有成员的帧必须失败：$result")
        assertEquals(0, result.committed, "失败帧的落地数必须为 0")
        assertEquals(0, result.requested)
        assertTrue(result.failure!!.contains("空帧"), "原因要说清是空帧：${result.failure}")
    }

    @Test
    fun `释放结构后诊断水位被清空`() {
        PacketFrameCommitter.release("release-test")
        assertNull(PacketFrameCommitter.generationOf("release-test"))
        assertNull(PacketFrameCommitter.sequenceOf("release-test"))
    }
}
