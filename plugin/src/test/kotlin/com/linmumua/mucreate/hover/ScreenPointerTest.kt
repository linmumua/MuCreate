package com.linmumua.mucreate.hover

import com.linmumua.mucreate.placement.AimQuadrant.Corner
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Location
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [ScreenPointer] 的换算回归测试。
 *
 * 这个功能的全部效果都汇成"屏幕上那一个小箭头放哪、长什么样"，一旦画错，玩家看到的是
 * 一个**看起来像那么回事、实际指错方向**的图标 —— 比不显示更难发现。所以这里把四件事钉死：
 *
 * 1. **`P = 2d` 校准**（[ScreenPointer.component]）：ActionBar 整体居中会把前后空格抵消一半，
 *    前缀 advance 必须是目标像素位移的 2 倍。把 `* PREFIX_FACTOR` 去掉、或把 [ScreenPointer.space]
 *    的正负表写反，`箭头前缀恰好等于目标像素的两倍` 立即变红。
 * 2. **样式必须挂在组件上**：删掉 `.font(ScreenPointer.FONT_KEY)`，`整行只有空格与一个箭头字形`
 *    的字体断言变红 —— 这正是"用 String 重载 → 默认字体 → 豆腐块"的那个 bug。
 * 3. **码位与屏幕象限的对应**：把 [ScreenPointer.arrowFor] 的符号判断或 [ScreenPointer.Arrow]
 *    的码位互换，`四个屏幕象限映射到四个码位` 变红（不能只靠肉眼在游戏里看）。
 * 4. **相机基向量的口径**：`相机基向量与 Bukkit 的视线一致` 用真实 [Location] 对拍，
 *    改 [ScreenPointer.screenBasis] 里任何一个正弦/余弦或符号都会变红。
 *
 * @author linmumua
 */
class ScreenPointerTest {

    // ---------------------------------------------------------------- 空格校准

    /** 单个位移值必须编码成 advance 完全相等的字符序列。 */
    @Test
    fun `空格编码逐位精确`() {
        assertEquals("", ScreenPointer.space(0))
        // 64 正好是一档：只需要一个字符
        assertEquals(1, ScreenPointer.space(64).length)
        assertEquals(64, advanceSum(ScreenPointer.space(64)))
        assertEquals(-64, advanceSum(ScreenPointer.space(-64)))
        // 13 = 8 + 4 + 1，−13 = −8 − 4 − 1
        assertEquals(13, advanceSum(ScreenPointer.space(13)))
        assertEquals(-13, advanceSum(ScreenPointer.space(-13)))
    }

    /**
     * 全量程可逆：−200..200 每个整数都能被精确拼出来。
     *
     * 贪心面额表里少一档（例如删掉 1 或 2）会让这条立刻变红 —— 那种情况下大部分位移会多出
     * 一两个像素的偏差，屏幕上表现为"箭头没对准准星"，肉眼极难定位。
     */
    @Test
    fun `任意位移都能精确编码`() {
        for (advance in -200..200) {
            assertEquals(advance, advanceSum(ScreenPointer.space(advance)), "advance = $advance")
        }
    }

    /**
     * `P = 2d`：前缀 advance 必须恰好是目标像素位移的两倍。
     *
     * 把 [ScreenPointer.PREFIX_FACTOR] 改回 1（"看起来更直接"的写法）会让箭头只移动 d/2，
     * 这条测试是它唯一的护栏。
     */
    @Test
    fun `箭头前缀恰好等于目标像素的两倍`() {
        for (pixels in -ScreenPointer.MAX_SHIFT_PIXELS..ScreenPointer.MAX_SHIFT_PIXELS) {
            val text = literal(ScreenPointer.component(sampleHud(pixels = pixels)))
            val prefix = text.dropLast(1)
            assertEquals(pixels * 2, advanceSum(prefix), "pixels = $pixels")
        }
    }

    /**
     * 整行的构成：前缀全是 space 字符、末尾恰有一个箭头字形，字体是 `create:pointer`、颜色白色。
     *
     * 三种改坏方式分别变红：漏 `.font(...)`（字体为 null）、把颜色写成别的、用普通 `' '` 当空格
     * （`advanceOf` 返回 null）。
     */
    @Test
    fun `整行只有空格与一个箭头字形`() {
        val hud = sampleHud(pixels = 7)
        val component = ScreenPointer.component(hud)
        val text = literal(component)
        // 前缀全部是 space 码位
        for (ch in text.dropLast(1)) {
            assertNotNull(ScreenPointer.advanceOf(ch), "前缀里有非 space 字符: ${ch.code}")
        }
        // 末尾就是选中的箭头码位，且不是 space 字符
        assertEquals(hud.arrow.glyph, text.last())
        assertNull(ScreenPointer.advanceOf(text.last()))
        // 字体与颜色：缺资源包 vs 缺字体是两个不同的 bug，样式必须挂在组件上
        assertEquals(ScreenPointer.FONT_KEY, component.style().font())
        assertEquals(NamedTextColor.WHITE, component.style().color())
    }

    // ---------------------------------------------------------------- 码位映射

    /**
     * 四个屏幕象限 ↔ 四个码位。
     *
     * yaw = 0、pitch = 0 = 面朝南：屏幕右 = 西（−X）、屏幕上 = +Y。逐项手推：
     * - `(+1, +1, 0)` 东 + 上 → 屏幕**左**、上 → ↖；
     * - `(−1, +1, 0)` 西 + 上 → 屏幕**右**、上 → ↗；
     * - `(+1, −1, 0)` 东 + 下 → 屏幕**左**、下 → ↙；
     * - `(−1, −1, 0)` 西 + 下 → 屏幕**右**、下 → ↘。
     *
     * 第二组换成 yaw = 90（面朝西，屏幕右 = 北 −Z），验证不是把世界方位当屏幕方位：
     * `(0, +1, +1)` 上 + 南 → 屏幕**左**、上 → ↖。
     */
    @Test
    fun `四个屏幕象限映射到四个码位`() {
        val south = ScreenPointer.screenBasis(0f, 0f)
        assertEquals(ScreenPointer.Arrow.UP_LEFT, ScreenPointer.arrowFor(Triple(1, 1, 0), south))
        assertEquals(ScreenPointer.Arrow.UP_RIGHT, ScreenPointer.arrowFor(Triple(-1, 1, 0), south))
        assertEquals(ScreenPointer.Arrow.DOWN_LEFT, ScreenPointer.arrowFor(Triple(1, -1, 0), south))
        assertEquals(ScreenPointer.Arrow.DOWN_RIGHT, ScreenPointer.arrowFor(Triple(-1, -1, 0), south))

        val west = ScreenPointer.screenBasis(90f, 0f)
        assertEquals(ScreenPointer.Arrow.UP_LEFT, ScreenPointer.arrowFor(Triple(0, 1, 1), west))
        assertEquals(ScreenPointer.Arrow.UP_RIGHT, ScreenPointer.arrowFor(Triple(0, 1, -1), west))

        // 码位本身不能重复（四个角各用一个字形）
        assertEquals(4, ScreenPointer.Arrow.entries.map { it.glyph }.toSet().size)
    }

    // ---------------------------------------------------------------- 水平位移

    /**
     * 水平位移按投影线性映射：正对右向量 → +MAX，正对左 → −MAX，纯竖直 → 0。
     *
     * yaw = 0 时屏幕右 = (−1, 0, 0)，所以世界 **西**（−X）方向的分量给出正向位移。
     */
    @Test
    fun `水平位移按投影线性映射`() {
        val south = ScreenPointer.screenBasis(0f, 0f)
        // (−1, 0, 0)：与 right 同向，长度 1 → 满偏
        assertEquals(ScreenPointer.MAX_SHIFT_PIXELS, ScreenPointer.horizontalOffset(Triple(-1, 0, 0), south))
        // (+1, 0, 0)：反向 → 负满偏
        assertEquals(-ScreenPointer.MAX_SHIFT_PIXELS, ScreenPointer.horizontalOffset(Triple(1, 0, 0), south))
        // (0, 1, 0)：纯竖直（与 right 垂直）→ 中线
        assertEquals(0, ScreenPointer.horizontalOffset(Triple(0, 1, 0), south))
        // 真实斜位 (−1, 0, +1)：与 right 同向、长度 √2 → 投影 +1/√2 → round(+22.63) = +23
        assertEquals(23, ScreenPointer.horizontalOffset(Triple(-1, 0, 1), south))
        // 镜像的那一格 (−1, 0, −1) 投影相同（right 没有 y/z 分量以外的轴，Z 分量不参与横向投影）
        assertEquals(23, ScreenPointer.horizontalOffset(Triple(-1, 0, -1), south))
        // 任何斜位都不越界
        for (offset in listOf(Triple(1, 1, 0), Triple(-1, 1, 0), Triple(0, -1, 1), Triple(1, -1, 0))) {
            assertTrue(abs(ScreenPointer.horizontalOffset(offset, south)) <= ScreenPointer.MAX_SHIFT_PIXELS)
        }
    }

    /**
     * [ScreenPointer.hud] 是"偏移 + 视角 → 箭头 + 位移"的组合入口，两条分支都要真的被调过。
     *
     * yaw = 0 面朝南、偏移 (1, 1, 0)（东 + 上）：屏幕右 = 西 → 投影 −1/√2 → −23；竖直分量为 +1 → 上。
     */
    @Test
    fun `hud 由偏移与视角组合出箭头与位移`() {
        val hud = ScreenPointer.hud(
            world = "world",
            x = 1, y = 2, z = 3,
            corner = Corner.NORTH_EAST,
            offset = Triple(1, 1, 0),
            yaw = 0f,
            pitch = 0f,
        )
        assertEquals(ScreenPointer.Arrow.UP_LEFT, hud.arrow)
        assertEquals(-23, hud.pixels)
        assertEquals("world", hud.world)
        assertEquals(Triple(1, 2, 3), Triple(hud.gearX, hud.gearY, hud.gearZ))
    }

    // ---------------------------------------------------------------- 相机基向量

    /**
     * `screenBasis` 的 forward 必须与 Bukkit 的 `Location.getDirection()` 逐位一致。
     *
     * 基向量是从 `(right, up)` 反解 forward 的：`up × right = forward`（推导见
     * [ScreenPointer.screenBasis] 的注释）。这条测试把"yaw/pitch 的符号约定"钉在真实
     * Bukkit 实现上，改错任何一个三角函数或符号都会变红 —— 否则箭头会左右/上下镜像，
     * 而这种错在游戏里很容易被当成"资源包贴图反了"排查半天。
     */
    @Test
    fun `相机基向量与 Bukkit 的视线一致`() {
        for (yaw in listOf(0f, 30f, 90f, 135f, 180f, 270f, -45f)) {
            for (pitch in listOf(0f, 45f, -60f, 89f)) {
                val expected = Location(null, 0.0, 0.0, 0.0, yaw, pitch).direction
                val basis = ScreenPointer.screenBasis(yaw, pitch)
                val actual = basis.up.clone().crossProduct(basis.right)
                assertEquals(expected.x, actual.x, 1e-9, "yaw=$yaw pitch=$pitch x")
                assertEquals(expected.y, actual.y, 1e-9, "yaw=$yaw pitch=$pitch y")
                assertEquals(expected.z, actual.z, 1e-9, "yaw=$yaw pitch=$pitch z")
            }
        }
    }

    /**
     * 基向量必须是正交的单位向量，且右向量水平 —— 这是"投影即屏幕坐标"的前提。
     *
     * 竖直看（pitch = ±90）时 `forward × up` 会退化为零向量，所以右向量必须只由 yaw 求出；
     * 这条测试同时覆盖了垂直俯视/仰视两个退化视角。
     */
    @Test
    fun `相机基向量正交且右向量水平`() {
        for (yaw in listOf(0f, 45f, 90f, 180f, 300f)) {
            for (pitch in listOf(-90f, -45f, 0f, 45f, 90f)) {
                val basis = ScreenPointer.screenBasis(yaw, pitch)
                assertEquals(1.0, basis.right.length(), 1e-9, "right 长度 yaw=$yaw pitch=$pitch")
                assertEquals(1.0, basis.up.length(), 1e-9, "up 长度 yaw=$yaw pitch=$pitch")
                assertEquals(0.0, basis.right.dot(basis.up), 1e-9, "正交性 yaw=$yaw pitch=$pitch")
                assertEquals(0.0, basis.right.y, 1e-12, "right 必须水平 yaw=$yaw pitch=$pitch")
                // 屏幕右 = forward × worldUp（右手系），用竖直俯视验证一次具体方向：
                // 面朝南俯视时，屏幕上是南（+Z）
                if (yaw == 0f && pitch == 90f) {
                    assertTrue(basis.up.z > 0.99, "俯视时屏幕上应为 +Z，实际 ${basis.up}")
                }
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    /**
     * 只关心渲染输入的样例：几何字段固定，位移与码位由测试显式给出。
     *
     * 为什么不复用 [ScreenPointer.hud]：那条路会先算出 arrow/pixels，
     * 而这里的测试要**独立**给出 pixels 才能验证"组件里的前缀 = 2 × pixels"这条校准。
     */
    private fun sampleHud(pixels: Int, arrow: ScreenPointer.Arrow = ScreenPointer.Arrow.UP_RIGHT): ScreenPointer.Hud =
        ScreenPointer.Hud(
            world = "world",
            gearX = 12, gearY = 64, gearZ = -30,
            corner = Corner.NORTH_EAST,
            arrow = arrow,
            pixels = pixels,
        )

    /** 取纯文本组件的字面内容（[ScreenPointer.component] 只产出一个文本组件）。 */
    private fun literal(component: Component): String =
        (component as? TextComponent)?.content()
            ?: error("component 不是纯文本组件，无法校验字面内容")

    /** 一段字符串里所有 space 字符的 advance 之和。 */
    private fun advanceSum(text: String): Int {
        var sum = 0
        for (ch in text) {
            val advance = ScreenPointer.advanceOf(ch) ?: error("非 space 字符: ${ch.code}")
            sum += advance
        }
        return sum
    }
}
