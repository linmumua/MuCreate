package com.linmumua.mucreate.preview

import com.linmumua.mucreate.sail.SailGeometry
import com.linmumua.mucreate.sail.SailNormal
import com.linmumua.mucreate.sail.SailPose
import org.joml.Vector3f
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [SailPose] 的**独立几何预期**（与 A4 的 `sail/SailPoseTest` 互补，不重复它已锁的条目）。
 *
 * ## 为什么预览包里还要留一份
 *
 * 预览是"玩家先看见、再落下"的那一端，一旦姿态与静态展示差半格，玩家看到的就是
 * "预览在这、放下偏了"。A4 的 `sail/SailPoseTest` 从"实现应当满足什么"出发；
 * 本类刻意从**独立算出来的期望值**出发（模型元素坐标、帆布盒中心、模型 +Y/−Y 方向），
 * 只保留 A4 尚未覆盖的三条不变量：
 *
 * 1. **帆框必须落在薄板那一侧**：模型里帆框在帆布的模型 −Y 侧，薄板恒在 `−normal` 侧。
 *    转完之后两者仍须同侧 —— 抓的是"帆布与薄板互相镜像"（六态 normal 断言全过、
 *    只有量帆框位置才发现的错）。
 * 2. **帆布中心必须正好等于帆布盒中心**（而非仅"落在盒内"）：半格以内的偏差会在这条上露馅。
 * 3. **同一法线反复解算必须完全一致**：预览每 tick 调一次，姿态不稳定会让
 *    "目标没变"被误判成变了（每 tick 重建变换包）或反之（不更新）。
 *
 * 纯函数，不需要起服务器。
 *
 * @author linmumua
 */
class SailPoseCrossCheckTest {

    /** 1/16 格的万分之一：足以分辨"对齐"与"错半格"，又能容下 float 三角函数的尾数误差。 */
    private val eps = 1.0e-6

    @Test
    fun `帆框必须落在薄板那一侧`() {
        // 模型：帆框 y 5..9、帆布 y 9..10 ⇒ 帆框在帆布的模型 −Y 一侧。
        // 几何：碰撞薄板恒在 −normal 一侧（SailGeometry.plateBox 的规律）。
        // 所以转完之后"帆框那一侧"必须仍是 −normal ⇒ 框夹在帆布与薄板之间、帆布朝外。
        // 若把帆布的贴面搞成外侧（镜像），这条会以 2 倍的偏移失败，而六态 normal 断言全绿。
        val modelFrameSide = Vector3f(0f, -1f, 0f)
        for (normal in SailNormal.entries) {
            val rotated = SailPose.rotation(normal).transform(Vector3f(modelFrameSide))
            val face = normal.blockFace
            assertEquals(-face.modX.toDouble(), rotated.x.toDouble(), eps, "$normal x")
            assertEquals(-face.modY.toDouble(), rotated.y.toDouble(), eps, "$normal y")
            assertEquals(-face.modZ.toDouble(), rotated.z.toDouble(), eps, "$normal z")
        }
    }

    @Test
    fun `帆布中心正好落在帆布盒中心而不是仅仅在盒内`() {
        // "落在盒内"放得过松：14/16 处也算在盒内，但那是半格级的错。
        // 这里要求与 canvasBox 的中心逐个分量相等（期望值直接从几何层取，不经过 SailPose）。
        for (normal in SailNormal.entries) {
            val box = SailGeometry.canvasBox(normal)
            val (cx, cy, cz) = SailPose.canvasCenterOf(normal)
            assertEquals(box.centerX, cx, eps, "$normal centerX")
            assertEquals(box.centerY, cy, eps, "$normal centerY")
            assertEquals(box.centerZ, cz, eps, "$normal centerZ")
        }
    }

    @Test
    fun `同一个法线反复解算得到完全相同的姿态`() {
        // 预览每 50ms 调一次；若姿态含任何"现取时间/现取随机"的成分，
        // PreviewState 的值相等判断会失真：要么每 tick 重发变换包，要么目标变了不更新。
        for (normal in SailNormal.entries) {
            val a = SailPose.of(normal)
            val b = SailPose.of(normal)
            // 两侧都取 Double 再比：Vector3f/Quaternionf 的分量是 Float，
            // 而 kotlin.test 的容差重载按第三参数分两套（Float 容差 / Double 容差），
            // Float 实参配 Double 容差两边都不匹配；Float→Double 是精确拓宽，不损失精度。
            assertEquals(a.translation.x.toDouble(), b.translation.x.toDouble(), eps, "$normal tx")
            assertEquals(a.translation.y.toDouble(), b.translation.y.toDouble(), eps, "$normal ty")
            assertEquals(a.translation.z.toDouble(), b.translation.z.toDouble(), eps, "$normal tz")
            assertEquals(a.rotation.x.toDouble(), b.rotation.x.toDouble(), eps, "$normal rx")
            assertEquals(a.rotation.y.toDouble(), b.rotation.y.toDouble(), eps, "$normal ry")
            assertEquals(a.rotation.z.toDouble(), b.rotation.z.toDouble(), eps, "$normal rz")
            assertEquals(a.rotation.w.toDouble(), b.rotation.w.toDouble(), eps, "$normal rw")
        }
    }

    @Test
    fun `六态的平移量恒为 7_16 格`() {
        // 帆布盒中心离格中心恒为 5.5/16（薄板 3/16 厚 + 帆布半片 1/16，其余是空格的一半），
        // 模型里的帆布中心离实体原点 1.5/16，两者同向叠加 ⇒ 平移量恒为 7/16。
        // 这条对**横向四态**同样成立，而 A4 的查表只覆盖竖向两态 —— 于是"横向符号写反"
        // 会在这里变成 0.25 而不是 0.4375 并被抓到。
        for (normal in SailNormal.entries) {
            val t = SailPose.translation(normal)
            val magnitude = kotlin.math.sqrt(
                t.x.toDouble() * t.x + t.y.toDouble() * t.y + t.z.toDouble() * t.z,
            )
            assertEquals(7.0 / 16.0, magnitude, eps, "$normal 平移量")
        }
    }
}
