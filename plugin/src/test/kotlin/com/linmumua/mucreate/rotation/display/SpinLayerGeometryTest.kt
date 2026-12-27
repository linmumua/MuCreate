package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.model.AnimationAnchor
import org.yaml.snakeyaml.Yaml
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 旋转层几何与去重 key 的不变式。
 *
 * 这些数值是「模型看起来小一圈/偏半格」的根因检查点：
 * - ItemDisplay + `display_transform: none` 把方块模型以**实体原点为中心**渲染，
 *   0..16 像素 = 1 格，模型像素 8 对齐实体位置；
 * - 因此实体必须在方块中心，缩放必须是 1，平移必须是 0；
 * - 同一个锚点只允许一个 `SpinLayerDisplay`，key 必须包含所有会改变姿态/位置的字段。
 */
class SpinLayerGeometryTest {

    private val eps = 1.0e-9

    private fun assertNear(expected: Double, actual: Double, message: String) {
        assertTrue(abs(expected - actual) <= eps, "$message：期望 $expected，实际 $actual")
    }

    @Test
    fun `方块中心实体坐标带 yOffset`() {
        val (x, y, z) = SpinLayerDisplay.entityCenter(3, 64, -7, 0.25)
        assertNear(3.5, x, "实体 X")
        assertNear(64.75, y, "实体 Y")
        assertNear(-6.5, z, "实体 Z")

        val (x0, y0, z0) = SpinLayerDisplay.entityCenter(-2, 5, 9)
        assertNear(-1.5, x0, "无 yOffset 实体 X")
        assertNear(5.5, y0, "无 yOffset 实体 Y")
        assertNear(9.5, z0, "无 yOffset 实体 Z")
    }

    @Test
    fun `模型像素八对齐实体位置且十六像素等于一格`() {
        assertEquals(16.0, SpinLayerDisplay.MODEL_PIXELS_PER_BLOCK)
        assertEquals(8.0, SpinLayerDisplay.MODEL_CENTER_PIXEL)
        assertNear(1.0, SpinLayerDisplay.RENDER_SCALE.toDouble(), "旋转层缩放必须为 1")
        assertNear(0.0, SpinLayerDisplay.RENDER_TRANSLATION.toDouble(), "旋转层平移必须为 0")

        val origin = SpinLayerDisplay.modelPixelToBlockOffset(0.0, 0.0, 0.0)
        assertNear(0.0, origin.first, "像素 0 → 方块最小角 X")
        assertNear(0.0, origin.second, "像素 0 → 方块最小角 Y")
        assertNear(0.0, origin.third, "像素 0 → 方块最小角 Z")

        val center = SpinLayerDisplay.modelPixelToBlockOffset(8.0, 8.0, 8.0)
        assertNear(0.5, center.first, "像素 8 → 方块中心 X")
        assertNear(0.5, center.second, "像素 8 → 方块中心 Y")
        assertNear(0.5, center.third, "像素 8 → 方块中心 Z")

        val far = SpinLayerDisplay.modelPixelToBlockOffset(16.0, 16.0, 16.0)
        assertNear(1.0, far.first, "像素 16 → 方块最大角 X")
        assertNear(1.0, far.second, "像素 16 → 方块最大角 Y")
        assertNear(1.0, far.third, "像素 16 → 方块最大角 Z")
    }

    @Test
    fun `cogwheel_spin 的十八像素外径对应一格加两侧各一像素`() {
        // 生成模型 Cogwheel 的 from/to 为 -1..17（bbmodel -9..9 加 8）。
        // 按 0..16 体系，它比标准格每侧多 1 像素，即外径 18/16 = 1.125 格。
        val min = SpinLayerDisplay.modelPixelToBlockOffset(-1.0, 0.0, -1.0)
        val max = SpinLayerDisplay.modelPixelToBlockOffset(17.0, 16.0, 17.0)
        assertNear(-0.0625, min.first, "齿轮左缘（相对方块最小角）")
        assertNear(1.0625, max.first, "齿轮右缘（相对方块最小角）")
        assertNear(0.0, min.second, "轴底")
        assertNear(1.0, max.second, "轴顶")
    }

    @Test
    fun `cogwheel_spin 包含 bbmodel 的全部七个元素 不需要静态外壳`() {
        // 这条同时是 BlockPlacement 跳过 cogwheel casing 的依据：
        // 旋转层模型必须自带 Axis（轴）与 GearCaseInner/Outer（中心壳），否则缺的几何
        // 只能由静态外壳补，跳过 casing 就会少件。
        val modelFile = listOf(
            File("../craftengine/create/resourcepack/assets/create/models/block/cogwheel_spin.json"),
            File("craftengine/create/resourcepack/assets/create/models/block/cogwheel_spin.json"),
        ).first { it.isFile }
        val root = Yaml().load<Map<String, Any?>>(modelFile.readText(Charsets.UTF_8))
        val elements = root["elements"] as List<*>
        assertEquals(7, elements.size, "cogwheel_spin.json 必须包含 7 个元素")
        val names = elements.mapNotNull { (it as? Map<*, *>)?.get("name")?.toString() }.toSet()
        assertEquals(
            setOf("Axis", "Gear", "Gear2", "Gear3", "Gear4", "GearCaseInner", "GearCaseOuter"),
            names,
            "cogwheel_spin.json 的元素必须与 create_cogwheel.bbmodel 一一对应",
        )
    }

    @Test
    fun `同一锚点同 key 不同姿态字段必须拆成不同 key`() {
        val base = AnimationAnchor(
            world = "world",
            x = 1,
            y = 64,
            z = -3,
            modelId = "create_cogwheel",
            clip = "spin",
            rate = 1.0,
            axis = GearAxis.Y,
            yOffset = 0.0,
            mounted = false,
        )
        assertEquals(SpinLayerTicker.layerKeyOf(base), SpinLayerTicker.layerKeyOf(base.copy()))
        assertNotEquals(SpinLayerTicker.layerKeyOf(base), SpinLayerTicker.layerKeyOf(base.copy(mounted = true)))
        assertNotEquals(SpinLayerTicker.layerKeyOf(base), SpinLayerTicker.layerKeyOf(base.copy(axis = GearAxis.X)))
        assertNotEquals(SpinLayerTicker.layerKeyOf(base), SpinLayerTicker.layerKeyOf(base.copy(clip = "spin_x")))
        assertNotEquals(SpinLayerTicker.layerKeyOf(base), SpinLayerTicker.layerKeyOf(base.copy(yOffset = 0.25)))
        assertNotEquals(SpinLayerTicker.layerKeyOf(base), SpinLayerTicker.layerKeyOf(base.copy(modelId = "create_large_cogwheel")))
        assertNotEquals(SpinLayerTicker.layerKeyOf(base), SpinLayerTicker.layerKeyOf(base.copy(x = 2)))
    }

    @Test
    fun `大水车 XZ 展示缩放还原建模压缩 其余件保持一比一`() {
        // 大水车模型为装进 [-16,32] 在 XZ 压到 0.64；若展示侧不放大，实机外径只剩约 1.9 格。
        val large = SpinLayerDisplay.modelScaleFor(SpinLayerDisplay.ceIdOfKey("large_water_wheel@1,2,3"))
        assertNear(1.5625, large.x.toDouble(), "大水车 X 缩放")
        assertNear(1.0, large.y.toDouble(), "大水车 Y（轴向）不缩放")
        assertNear(1.5625, large.z.toDouble(), "大水车 Z 缩放")
        assertNear(1.0, (large.x * SpinLayerDisplay.LARGE_WATER_WHEEL_XZ_SCALE).toDouble(), "缩放与压缩比互为倒数")
        for (id in listOf("water_wheel", "flywheel", "crushing_wheel", "cogwheel")) {
            val s = SpinLayerDisplay.modelScaleFor(SpinLayerDisplay.ceIdOfKey("$id@0,0,0"))
            assertNear(1.0, s.x.toDouble(), "$id X"); assertNear(1.0, s.y.toDouble(), "$id Y"); assertNear(1.0, s.z.toDouble(), "$id Z")
        }
    }

    @Test
    fun `大水车展示缩放与生成脚本的压缩比一致`() {
        val script = listOf(File("../tools/wheel_spin_geometry.py"), File("tools/wheel_spin_geometry.py")).first { it.isFile }
        val value = Regex("""^LARGE_WHEEL_XZ_SCALE\s*=\s*([0-9.]+)""", RegexOption.MULTILINE)
            .find(script.readText())!!.groupValues[1].toDouble()
        // Kotlin 侧是 Float，只能比到单精度。
        assertTrue(abs(value - SpinLayerDisplay.LARGE_WATER_WHEEL_XZ_SCALE.toDouble()) <= 1.0e-6, "Kotlin 与 Python 压缩比：$value")
    }
}
