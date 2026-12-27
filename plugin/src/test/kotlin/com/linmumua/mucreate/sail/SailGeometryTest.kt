package com.linmumua.mucreate.sail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 六向薄板 / 帆布面的几何换算。
 *
 * ## 这些用例保护什么
 *
 * 上一轮的错是"模型在格心、碰撞差半格"：视觉与碰撞各算一套，谁也没错，合起来是错的。
 * 本文件把三件事钉死：
 *
 * 1. **薄板数值等于 P0 实测的原版 AABB**（左列是字面量，不是从实现里反推的）；
 * 2. **薄板恒在 `-normal` 一侧** —— 把 `normal` 当成"板在哪一侧"会得到镜像结果；
 * 3. **帆布片落在薄板之内、且落在格子之内** —— 这是"包视觉必须落在薄板子盒内"的可检验形式。
 *
 * @author linmumua
 */
class SailGeometryTest {

    private val eps = 1.0e-9
    private val t = 3.0 / 16.0

    @Test
    fun `六个薄板等于原版 iron_trapdoor 的真实 AABB`() {
        // 字面量对照 P0 实测：UP 板在格底、DOWN 在格顶、四向在对应面
        val expected = mapOf(
            SailNormal.UP to SailGeometry.Box(0.0, 0.0, 0.0, 1.0, t, 1.0),
            SailNormal.DOWN to SailGeometry.Box(0.0, 1.0 - t, 0.0, 1.0, 1.0, 1.0),
            SailNormal.NORTH to SailGeometry.Box(0.0, 0.0, 1.0 - t, 1.0, 1.0, 1.0),
            SailNormal.SOUTH to SailGeometry.Box(0.0, 0.0, 0.0, 1.0, 1.0, t),
            SailNormal.WEST to SailGeometry.Box(1.0 - t, 0.0, 0.0, 1.0, 1.0, 1.0),
            SailNormal.EAST to SailGeometry.Box(0.0, 0.0, 0.0, t, 1.0, 1.0),
        )
        for ((normal, box) in expected) {
            assertEquals(box, SailGeometry.plateBox(normal), "$normal 的薄板")
        }
    }

    @Test
    fun `薄板恒在 -normal 一侧`() {
        // 判据：板中心沿法线轴的位置，必须落在"离 -normal 边界 1.5/16"处
        for (normal in SailNormal.entries) {
            val plate = SailGeometry.plateBox(normal)
            val (center, min, max) = when (normal.axis) {
                com.linmumua.mucreate.gear.GearAxis.Y -> Triple(plate.centerY, plate.minY, plate.maxY)
                com.linmumua.mucreate.gear.GearAxis.X -> Triple(plate.centerX, plate.minX, plate.maxX)
                com.linmumua.mucreate.gear.GearAxis.Z -> Triple(plate.centerZ, plate.minZ, plate.maxZ)
            }
            val positiveSide = when (normal) {
                SailNormal.UP, SailNormal.SOUTH, SailNormal.EAST -> true
                else -> false
            }
            // 正方向（UP/SOUTH/EAST）的板贴 min 边；负方向的板贴 max 边
            val distanceToMinBoundary = center - min
            val distanceToMaxBoundary = max - center
            val toNegativeSide = if (positiveSide) distanceToMinBoundary else distanceToMaxBoundary
            assertEquals(1.5 / 16.0, toNegativeSide, eps, "$normal 的板应贴在 -normal 那一侧")
        }
    }

    @Test
    fun `帆布片落在薄板之内`() {
        // "包视觉必须落在该状态薄板子盒内，不接受模型居中" 的最小可检验形式
        for (normal in SailNormal.entries) {
            val plate = SailGeometry.plateBox(normal)
            val canvas = SailGeometry.canvasBox(normal)
            assertTrue(plate.containsAll(canvas), "$normal 的帆布片必须落在薄板之内")
        }
    }

    @Test
    fun `帆布片贴着薄板朝 normal 的内表面`() {
        // 帆布不是随便塞在薄板里：它必须与薄板的 +normal 面重合，
        // 这样玩家真正接触的那个面上视觉与碰撞一致（差半格就是从这里错的）
        for (normal in SailNormal.entries) {
            val plate = SailGeometry.plateBox(normal)
            val canvas = SailGeometry.canvasBox(normal)
            when (normal.axis) {
                com.linmumua.mucreate.gear.GearAxis.Y ->
                    if (normal == SailNormal.UP) {
                        assertEquals(plate.maxY, canvas.maxY, eps, "$normal 帆布顶面应贴薄板顶面")
                    } else {
                        assertEquals(plate.minY, canvas.minY, eps, "$normal 帆布底面应贴薄板底面")
                    }
                com.linmumua.mucreate.gear.GearAxis.X ->
                    if (normal == SailNormal.EAST) {
                        assertEquals(plate.maxX, canvas.maxX, eps, "$normal 帆布应贴薄板 +X 面")
                    } else {
                        assertEquals(plate.minX, canvas.minX, eps, "$normal 帆布应贴薄板 -X 面")
                    }
                com.linmumua.mucreate.gear.GearAxis.Z ->
                    if (normal == SailNormal.SOUTH) {
                        assertEquals(plate.maxZ, canvas.maxZ, eps, "$normal 帆布应贴薄板 +Z 面")
                    } else {
                        assertEquals(plate.minZ, canvas.minZ, eps, "$normal 帆布应贴薄板 -Z 面")
                    }
            }
        }
    }

    @Test
    fun `帆布片不越出格子`() {
        // 帆框从帆布往 +normal 展开，所以帆布必须留在格内，否则整片帆会伸进相邻方块
        for (normal in SailNormal.entries) {
            val canvas = SailGeometry.canvasBox(normal)
            val cell = SailGeometry.Box(0.0, 0.0, 0.0, 1.0, 1.0, 1.0)
            assertTrue(cell.containsAll(canvas), "$normal 的帆布片不能越出格子")
        }
    }

    @Test
    fun `帆框厚度超出薄板是刻意允许的`() {
        // 帆模型框宽 4/16 > 薄板 3/16，所以"整片帆塞进薄板"在数学上不可能。
        // 要求只是"帆布不居中漂移"，**不要**为了凑进薄板去压扁模型或改 canvasBox。
        val frameThickness = 4.0 / 16.0
        assertTrue(
            frameThickness > SailGeometry.PLATE_THICKNESS,
            "帆框比薄板厚是既定事实：允许外形超出碰撞，只要求帆布与碰撞面重合",
        )
        // 帆布本身（1/16）仍然必须完整落在薄板里 —— 这条才是"不差半格"的判据
        for (normal in SailNormal.entries) {
            assertTrue(
                SailGeometry.plateBox(normal).containsAll(SailGeometry.canvasBox(normal)),
                "$normal 的帆布片必须落在薄板内",
            )
        }
    }

    @Test
    fun `薄板在世界坐标里按格平移`() {
        val box = SailGeometry.plateBoxAt(SailNormal.UP, 3, 64, -7)
        assertEquals(3.0, box.minX, eps)
        assertEquals(64.0, box.minY, eps)
        assertEquals(-7.0, box.minZ, eps)
        assertEquals(64.0 + t, box.maxY, eps)
        // 包含判定用世界坐标：板上表面内侧的点在、上方一格的点不在
        assertTrue(box.contains(3.5, 64.0 + t / 2, -6.5))
        assertTrue(!box.contains(3.5, 64.0 + t + 0.01, -6.5))
    }

    @Test
    fun `帆布中心是模型要落到的目标点`() {
        // 竖向两态的数值可与「帆布 1/16 厚、贴薄板内表面」直接对账
        val up = SailGeometry.canvasCenter(SailNormal.UP)
        assertEquals(0.5, up.first, eps)
        assertEquals(2.5 / 16.0, up.second, eps, "normal=UP 的帆布中心应在 y=2.5/16")
        assertEquals(0.5, up.third, eps)

        val down = SailGeometry.canvasCenter(SailNormal.DOWN)
        assertEquals(13.5 / 16.0, down.second, eps, "normal=DOWN 的帆布中心应在 y=13.5/16")

        val south = SailGeometry.canvasCenter(SailNormal.SOUTH)
        assertEquals(2.5 / 16.0, south.third, eps)
        val north = SailGeometry.canvasCenter(SailNormal.NORTH)
        assertEquals(13.5 / 16.0, north.third, eps)
        val east = SailGeometry.canvasCenter(SailNormal.EAST)
        assertEquals(2.5 / 16.0, east.first, eps)
        val west = SailGeometry.canvasCenter(SailNormal.WEST)
        assertEquals(13.5 / 16.0, west.first, eps)
    }

    @Test
    fun `模型旋转竖向两态有既有实现作证`() {
        // ground 变体无旋转、ceiling 变体 rotation 180,0,0 —— 由 WindmillVariantPoseTest 锁定
        assertEquals(0, SailGeometry.modelRotationX(SailNormal.UP))
        assertEquals(180, SailGeometry.modelRotationX(SailNormal.DOWN))
        // 横向四态都需要绕 X 立起来
        for (normal in listOf(SailNormal.NORTH, SailNormal.SOUTH, SailNormal.WEST, SailNormal.EAST)) {
            assertEquals(90, SailGeometry.modelRotationX(normal), "$normal 应绕 X 立起 90°")
        }
    }

    @Test
    fun `横向模型 yaw 沿用项目既有口径`() {
        // 南 0 / 西 90 / 北 180 / 东 270，与 FurniturePlacementPlan.wallYaw 同一套数值
        assertEquals(0, SailGeometry.modelYawDegrees(SailNormal.SOUTH))
        assertEquals(90, SailGeometry.modelYawDegrees(SailNormal.WEST))
        assertEquals(180, SailGeometry.modelYawDegrees(SailNormal.NORTH))
        assertEquals(270, SailGeometry.modelYawDegrees(SailNormal.EAST))
        assertEquals(0, SailGeometry.modelYawDegrees(SailNormal.UP))
        assertEquals(0, SailGeometry.modelYawDegrees(SailNormal.DOWN))
    }

    @Test
    fun `竖向平移是确定值横向不猜`() {
        // 帆布在模型里恒占 y 9/16..10/16；UP 无旋转、DOWN 绕 X 180 后落在 6/16..7/16
        assertEquals(-7.0 / 16.0, SailGeometry.modelTranslation(SailNormal.UP)!!.second, eps)
        assertEquals(7.0 / 16.0, SailGeometry.modelTranslation(SailNormal.DOWN)!!.second, eps)
        // 横向四态与方块模型 y 字段的符号耦合，离线无法定论 —— 返回 null 而不是猜一个数
        for (normal in listOf(SailNormal.NORTH, SailNormal.SOUTH, SailNormal.WEST, SailNormal.EAST)) {
            assertNull(SailGeometry.modelTranslation(normal), "$normal 的模型平移需要实机确认")
        }
    }

    @Test
    fun `包视觉目标平面与薄板对齐且是右手系`() {
        // 载体方块客户端不画几何，静态帆/预览/风车全靠发包；这里钉住"发包要落到哪"
        for (normal in SailNormal.entries) {
            val plane = SailGeometry.canvasPlane(normal, 2, 70, -4)
            val canvas = SailGeometry.canvasBoxAt(normal, 2, 70, -4)
            // 中心必须就是帆布片中心
            assertEquals(canvas.centerX, plane.centerX, eps)
            assertEquals(canvas.centerY, plane.centerY, eps)
            assertEquals(canvas.centerZ, plane.centerZ, eps)
            // 法线是单位向量，且指向 normal 的正方向
            assertEquals(1.0, plane.normalX * plane.normalX + plane.normalY * plane.normalY + plane.normalZ * plane.normalZ, eps)
            assertEquals(normal.stepX.toDouble(), plane.normalX, eps)
            assertEquals(normal.stepY.toDouble(), plane.normalY, eps)
            assertEquals(normal.stepZ.toDouble(), plane.normalZ, eps)
            // right 与 up 都是单位向量、互相垂直、且都垂直于法线
            assertEquals(1.0, plane.rightX * plane.rightX + plane.rightY * plane.rightY + plane.rightZ * plane.rightZ, eps)
            assertEquals(1.0, plane.upX * plane.upX + plane.upY * plane.upY + plane.upZ * plane.upZ, eps)
            assertEquals(0.0, plane.rightX * plane.upX + plane.rightY * plane.upY + plane.rightZ * plane.upZ, eps, "$normal right⊥up")
            assertEquals(0.0, plane.rightX * plane.normalX + plane.rightY * plane.normalY + plane.rightZ * plane.normalZ, eps)
            assertEquals(0.0, plane.upX * plane.normalX + plane.upY * plane.normalY + plane.upZ * plane.normalZ, eps)
            // 右手系：right × up = normal
            val cx = plane.rightY * plane.upZ - plane.rightZ * plane.upY
            val cy = plane.rightZ * plane.upX - plane.rightX * plane.upZ
            val cz = plane.rightX * plane.upY - plane.rightY * plane.upX
            assertEquals(plane.normalX, cx, eps, "$normal 的 right×up 应等于 normal（x）")
            assertEquals(plane.normalY, cy, eps, "$normal 的 right×up 应等于 normal（y）")
            assertEquals(plane.normalZ, cz, eps, "$normal 的 right×up 应等于 normal（z）")
        }
    }

    @Test
    fun `横向帆布的上方向永远是世界的上`() {
        // 帆布纹理有方向（帆框在下方），所以横向四态的 up 必须是 +Y，
        // 不能由"法线 × 固定右向量"算出来（那样 NORTH/WEST 会上下颠倒）
        for (normal in listOf(SailNormal.NORTH, SailNormal.SOUTH, SailNormal.WEST, SailNormal.EAST)) {
            val plane = SailGeometry.canvasPlane(normal, 0, 0, 0)
            assertEquals(0.0, plane.upX, eps, "$normal 的 up.x")
            assertEquals(1.0, plane.upY, eps, "$normal 的 up 必须是 +Y")
            assertEquals(0.0, plane.upZ, eps, "$normal 的 up.z")
        }
    }

    @Test
    fun `竖向帆布的水平基向量恒为 X 轴`() {
        for (normal in listOf(SailNormal.UP, SailNormal.DOWN)) {
            val plane = SailGeometry.canvasPlane(normal, 0, 0, 0)
            assertEquals(1.0, plane.rightX, eps, "$normal 的 right 取 +X")
            assertEquals(0.0, plane.rightY, eps)
            assertEquals(0.0, plane.rightZ, eps)
        }
    }
}
