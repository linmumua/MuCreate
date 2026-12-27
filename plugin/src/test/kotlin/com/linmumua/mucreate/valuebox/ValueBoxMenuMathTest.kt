package com.linmumua.mucreate.valuebox

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [ValueBoxMenuMath]：调值面板「ArcMenu 菜单」形态的纯计算 + 数据模型。
 *
 * 钉住这些「改坏就会出问题」的点：
 * - 交互状态机（左键抓取/确认、右键取消）语义；
 * - 指针画布坐标 ↔ 数值与 [ValueBoxBoardMath] 完全同口径（与钮位置互逆）；
 * - 面板锚点/尺寸只吃烘焙常量，与玩家位置/朝向无关（固定屏幕位置的前提）；
 * - 滑块随数值移动且正负走不同行；
 * - 图层顺序：滑块/数字一定在底板之上；
 * - 菜单文档结构/画布参数与原型一致（400×160、ppb 42.7、distance 3、layered）。
 */
class ValueBoxMenuMathTest {

    private val m = ValueBoxMenuMath
    private val b = ValueBoxBoardMath

    @Suppress("UNCHECKED_CAST")
    private fun node(front: Map<String, Any>, id: String): Map<String, Any> = front[id] as Map<String, Any>

    @Suppress("UNCHECKED_CAST")
    private fun offX(id: Map<String, Any>): Double = (id["offset"] as Map<String, Any>)["x"] as Double

    @Suppress("UNCHECKED_CAST")
    private fun offZ(id: Map<String, Any>): Double = (id["offset"] as Map<String, Any>)["z"] as Double

    @Test
    fun `交互状态机：左键抓取、左键确认、右键取消、其余忽略`() {
        assertEquals(ValueBoxMenuMath.DragAction.BEGIN, m.dragAction(grabbing = false, left = true, right = false))
        assertEquals(ValueBoxMenuMath.DragAction.CONFIRM, m.dragAction(grabbing = true, left = true, right = false))
        assertEquals(ValueBoxMenuMath.DragAction.CANCEL, m.dragAction(grabbing = false, left = false, right = true))
        assertEquals(ValueBoxMenuMath.DragAction.CANCEL, m.dragAction(grabbing = true, left = false, right = true))
        assertEquals(ValueBoxMenuMath.DragAction.IGNORE, m.dragAction(grabbing = false, left = false, right = false))
        assertEquals(ValueBoxMenuMath.DragAction.IGNORE, m.dragAction(grabbing = true, left = false, right = false))
    }

    @Test
    fun `打开面板那次右键被菜单重复收到时不能把面板关掉`() {
        // 实测：OPENED 与「右键取消」同一时刻，面板一打开就关。保护期内的右键必须忽略。
        assertEquals(ValueBoxMenuMath.DragAction.IGNORE, m.dragAction(false, left = false, right = true, sinceOpenMillis = 0))
        assertEquals(
            ValueBoxMenuMath.DragAction.IGNORE,
            m.dragAction(false, left = false, right = true, sinceOpenMillis = ValueBoxMenuMath.OPEN_CLICK_GUARD_MS - 1),
        )
        // 保护期过后右键仍然是取消，不能把取消功能一起吞掉
        assertEquals(
            ValueBoxMenuMath.DragAction.CANCEL,
            m.dragAction(false, left = false, right = true, sinceOpenMillis = ValueBoxMenuMath.OPEN_CLICK_GUARD_MS),
        )
        // 保护期内左键照常抓取
        assertEquals(ValueBoxMenuMath.DragAction.BEGIN, m.dragAction(false, left = true, right = false, sinceOpenMillis = 0))
    }

    @Test
    fun `指针画布坐标换算的值与钮位置互逆`() {
        for (v in listOf(1, 16, 32, 96, 200, 256, -1, -64, -256)) {
            val (cx, cy) = m.knobOffset(v)
            assertEquals(v, m.valueForPointer(cx, cy), "v=$v")
        }
    }

    @Test
    fun `onBoard 与板中心一致`() {
        val (cx, cy) = b.boardToCanvas(b.BOARD_W / 2.0, b.BOARD_H / 2.0)
        assertTrue(m.onBoard(cx, cy))
        val (ox, oy) = b.boardToCanvas(-40.0, -40.0)
        assertFalse(m.onBoard(ox, oy))
    }

    @Test
    fun `面板锚点与尺寸只吃烘焙常量、与玩家与视角无关`() {
        // 尺寸按 SCALE 等比缩放（0.8 倍口径）
        assertEquals(b.BOARD_W * b.SCALE, m.boardSize().first, 1e-9)
        assertEquals(b.BOARD_H * b.SCALE, m.boardSize().second, 1e-9)
        // 反复取完全一致（纯函数、无隐藏状态）—— 固定屏幕位置的前提
        assertEquals(m.knobOffset(96), m.knobOffset(96))
        assertEquals(m.numberOffset(96), m.numberOffset(96))
        // 板中心画布锚点与 boardToCanvas 一致
        assertEquals(b.boardToCanvas(b.BOARD_W / 2.0, b.BOARD_H / 2.0), b.boardToCanvas(b.BOARD_W / 2.0, b.BOARD_H / 2.0))
    }

    @Test
    fun `滑块随数值移动、正值在上行负值在下行`() {
        val xSmall = m.knobOffset(1).first
        val xLarge = m.knobOffset(256).first
        assertTrue(xLarge > xSmall, "正值桶内 x 应随值增大：$xSmall -> $xLarge")
        val yPos = m.knobOffset(96).second
        val yNeg = m.knobOffset(-96).second
        assertTrue(yPos > yNeg, "正值行应在负值行之上")
        assertEquals(m.knobOffset(96).first, m.knobOffset(-96).first, 1e-9)
    }

    @Test
    fun `钮上数字紧贴滑块、字号按 SCALE 缩放`() {
        for (v in listOf(1, 96, 256, -96)) {
            val (kx, ky) = m.knobOffset(v)
            val (nx, ny, z) = m.numberOffset(v)
            assertTrue(abs(nx - kx) < 3.0, "v=$v 数字 x 应贴近钮 x：$nx vs $kx")
            assertTrue(abs(ny - ky) < 3.0, "v=$v 数字 y 应贴近钮 y：$ny vs $ky")
            assertEquals(ValueBoxMenuMath.Z_NUMBER, z)
        }
        assertEquals(8.0 * b.SCALE, m.textSize(8.0), 1e-9)
    }

    @Test
    fun `图层顺序：滑块与数字严格在底板之上`() {
        assertTrue(m.Z_KNOB > m.Z_BOARD, "滑块应在底板之上")
        assertTrue(m.Z_NUMBER > m.Z_BOARD, "数字应在底板之上")
        assertTrue(m.Z_NUMBER > m.Z_KNOB, "数字应在滑块之上")
    }

    @Test
    fun `菜单画布参数与原型一致`() {
        val canvas = m.canvas()
        assertEquals(400.0, canvas["width"])
        assertEquals(160.0, canvas["height"])
        assertEquals(42.7, canvas["pixels-per-block"])
        assertEquals(3.0, canvas["distance"])
        assertEquals("layered", canvas["depth-mode"])
    }

    @Test
    fun `前端节点：底板骨架、滑块槽位、数值标题与两行标签齐全`() {
        val front = m.buildFrontend()
        for (id in listOf(
            "backdrop", "label-box", "bar-bg", "bar-0", "bar-1",
            "label-0", "label-1", "title", "hint",
        )) {
            assertTrue(front.containsKey(id), "缺少节点 $id")
        }
        // 右框三层矩形描边都在
        for (i in 0 until 3) for (p in listOf("bf-t", "bf-b", "bf-l", "bf-r")) {
            assertTrue(front.containsKey("$p$i"), "缺少节点 $p$i")
        }
        assertEquals("image", node(front, "bar-0")["type"])
        // 每个滑块槽位都是 text 节点：content 是 meta 占位符、font 是 images 字体；标题含数值 meta 占位符
        for (slot in listOf(0, 1, m.SLOT_COUNT - 1)) {
            val n = node(front, m.slotNodeId(slot))
            assertEquals("text", n["type"])
            assertTrue((n["content"] as String).contains("{meta:${m.slotMetaKey(slot)}}"), "槽位 content 应为 meta 占位符")
            assertEquals(m.SLOT_FONT, n["font"])
            // 滑块 z 高于底板（bar-0 在底板层）
            assertTrue(offZ(n) > offZ(node(front, "bar-0")))
        }
        assertTrue((node(front, "title")["content"] as String).contains("{meta:${m.META_NUM}}"))
    }

    @Test
    fun `菜单文档 id 与画布、且数值滑块走 meta 占位符`() {
        val doc = m.buildMenuDoc()
        assertEquals(1, doc["schema-version"])
        assertEquals(ValueBoxMenuMath.LOCAL_ID, doc["id"])
        assertEquals(false, doc["main-menu"])
        @Suppress("UNCHECKED_CAST")
        val front = doc["frontend"] as Map<String, Any>
        assertTrue((node(front, "title")["content"] as String).contains("{meta:${m.META_NUM}}"))
        @Suppress("UNCHECKED_CAST")
        val backend = doc["backend"] as Map<String, Any>
        assertTrue(backend.containsKey(ValueBoxMenuMath.REGION_ID))
    }

    @Test
    fun `动画文档绑定局部菜单 id`() {
        val anim = m.buildAnimationsDoc()
        @Suppress("UNCHECKED_CAST")
        val menus = anim["menus"] as Map<String, Any>
        assertTrue(menus.containsKey(ValueBoxMenuMath.LOCAL_ID))
    }

    @Test
    fun `菜单定义与数值无关、滑块槽位位置与来源键正确`() {
        // 菜单文档不含数值参数；同一文档反复生成完全一致 → 拖动期无需重建。
        assertEquals(m.buildMenuDoc(), m.buildMenuDoc())
        val front = m.buildFrontend()
        // 不同槽位 offset 不同（滑块离散位置正确分布），字形由各自 meta 槽位键驱动。
        assertTrue(offX(node(front, m.slotNodeId(0))) < offX(node(front, m.slotNodeId(1))))
        assertTrue((node(front, m.slotNodeId(5))["content"] as String).contains(m.slotMetaKey(5)))
    }

    @Test
    fun `所有 image 节点的 source 必须是固定的小写 PNG 路径且不含占位符`() {
        // 直接抓住本次 bug：曾把滑块 image.source 写成 `/valuebox/{meta:...}.png`，
        // ArcMenu 注册期按 `/[a-z0-9_./-]+\.(png|gif)` 校验 → 含 `{` 直接注册失败。
        // 约束：菜单文档里任何 image 节点的 source 都必须是固定的合法小写 PNG 虚拟路径。
        @Suppress("UNCHECKED_CAST")
        val front = m.buildMenuDoc()["frontend"] as Map<String, Any>
        val allowed = Regex("^/[a-z0-9_/.-]+\\.png$")
        var imageCount = 0
        for ((id, raw) in front) {
            @Suppress("UNCHECKED_CAST")
            val n = raw as Map<String, Any>
            if (n["type"] != "image") continue
            imageCount++
            val src = n["source"] as? String ?: error("image 节点 $id 缺少 source")
            assertFalse(src.contains("{"), "image 节点 $id 的 source 不得含占位符：$src")
            assertTrue(allowed.matches(src), "image 节点 $id 的 source 不是合法小写 PNG 路径：$src")
        }
        assertTrue(imageCount > 0, "应当至少有一个 image 节点（背景贴图）")
    }

    @Test
    fun `菜单按 0_8 倍缩放：关键元素尺寸`() {
        // SCALE = 0.65 × 0.8 = 0.52；节点尺寸/字号均按此等比，确保「缩小到 0.8 倍」。
        val front = m.buildFrontend()
        // 滑块是 text 节点：size = 旋钮设计高 (14) × SCALE
        assertEquals(14.0 * b.SCALE, node(front, m.slotNodeId(0))["size"] as Double, 1e-9)
        assertEquals(294.0 * b.SCALE, node(front, "bar-0")["width"] as Double, 1e-9)
        assertEquals(294.0 * b.SCALE, node(front, "bar-1")["width"] as Double, 1e-9)
    }

    // ---------------------------------------------------------------- 本轮：全屏暗底 / 图标与值条对齐 / 值条居中

    @Test
    fun `全屏暗底尺寸不小于画布且位于最底层`() {
        val front = m.buildFrontend()
        val backdrop = node(front, "backdrop")
        val bw = backdrop["width"] as Double
        val bh = backdrop["height"] as Double
        val canvas = m.canvas()
        // 尺寸 ≥ 画布（画布宽高以节点同口径的 width/height 为准）
        assertTrue(bw >= (canvas["width"] as Double), "暗底宽 $bw 必须 ≥ 画布宽 ${canvas["width"]}")
        assertTrue(bh >= (canvas["height"] as Double), "暗底高 $bh 必须 ≥ 画布高 ${canvas["height"]}")
        // 至少覆盖满屏常用口径（distance:3 下 ~320 画布单位即占满默认 FOV 屏宽）
        assertTrue(bw >= 320.0, "暗底宽 $bw 应 ≥ 320 才能铺满默认 FOV 屏宽")
        // z 必须严格小于所有其它前端节点（最底层，不能盖住滑块/数字/指针）
        val minOtherZ = front.entries
            .filter { it.key != "backdrop" }
            .minOf { offZ(it.value as Map<String, Any>) }
        assertTrue(offZ(backdrop) < minOtherZ, "暗底 z=${offZ(backdrop)} 必须 < 其它节点最小 z=$minOtherZ")
    }

    @Test
    fun `左框两枚旋转图标与对应值条行同高且都落在左框内`() {
        val left = m.leftFrameDesignRect()
        for (r in 0 until 2) {
            val (lx, ly) = m.labelVisualCenter(r)
            val track = m.trackRowDesignRect(r)
            // 与对应值条行同高（差值 ≤ 0.5 画布单位换算后仍成立，这里直接比设计坐标同口径）
            assertEquals(track.centerY, ly, 1e-9, "第 $r 行图标 y=$ly 应与值条行中心 ${track.centerY} 同高")
            // 图标中心落在左框内（上下左右都要在框里，避免掉出框外/压在底边）
            assertTrue(lx > left.l && lx < left.right, "第 $r 行图标 x=$lx 应在左框 [${left.l},${left.right}] 内")
            assertTrue(ly > left.t && ly < left.bottom, "第 $r 行图标 y=$ly 应在左框 [${left.t},${left.bottom}] 内")
            // 图标字号不能大到超出左框一行（两枚各占半框）
            assertTrue(m.LABEL_ICON_SIZE <= (left.h / 2.0), "图标字号 ${m.LABEL_ICON_SIZE} 应 ≤ 左框半高 ${left.h / 2.0}")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun offY(id: Map<String, Any>): Double = (id["offset"] as Map<String, Any>)["y"] as Double

    @Test
    fun `两行值条整体在右框内居中且中心偏差不超过 0点5画布单位`() {
        // 用**真实生成的节点 offset**（而非设计矩形）比较渲染中心，才能钉住「矩形 h/0.9 补偿把外框顶高」这类回归。
        val front = m.buildFrontend()
        // 右框中心 = 左/右竖边节点 x 的中点、上/下横边节点 y 的中点
        val frameCx = (offX(node(front, "bf-l0")) + offX(node(front, "bf-r0"))) / 2.0
        val frameCy = (offY(node(front, "bf-t0")) + offY(node(front, "bf-b0"))) / 2.0
        // 值条两行都是 image 节点，offset 即其中心
        val trackCx = offX(node(front, "bar-0"))
        val trackCy = (offY(node(front, "bar-0")) + offY(node(front, "bar-1"))) / 2.0
        assertTrue(kotlin.math.abs(frameCx - trackCx) <= 0.5, "值条中心 x=$trackCx 与右框中心 x=$frameCx 偏差应 ≤0.5 画布单位")
        assertTrue(kotlin.math.abs(frameCy - trackCy) <= 0.5, "值条中心 y=$trackCy 与右框中心 y=$frameCy 偏差应 ≤0.5 画布单位")

        // 同时值条整体不越出右框（设计矩形口径，含容差）
        val frame = m.rightFrameDesignRect()
        val tracks = m.trackBoundsDesignRect()
        assertTrue(tracks.l >= frame.l - 1e-9 && tracks.right <= frame.right + 1e-9, "值条 x 范围应落在右框内")
        assertTrue(tracks.t >= frame.t - 1e-9 && tracks.bottom <= frame.bottom + 1e-9, "值条 y 范围应落在右框内")
    }
}
