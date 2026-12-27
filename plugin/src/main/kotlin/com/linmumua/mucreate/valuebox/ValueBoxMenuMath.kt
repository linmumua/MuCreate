package com.linmumua.mucreate.valuebox

import kotlin.math.abs

/**
 * 调值面板「ArcMenu 菜单」形态的纯计算 + 数据模型。
 *
 * ## 为什么要从「托管应用 + spawnPrivate」改成「ArcMenu 菜单」
 *
 * 旧实现用 `ArcMenuApplicationContext.surface().toWorld(...)` 把 `TextDisplay` 摆到一块
 * **世界平面**上。那块平面是 ArcMenu 在开屏瞬间按 `Player.getEyeLocation()` 与
 * `Location.getDirection()`（含 yaw+pitch）临时生成的（反编译证据：`com.fentai.arcmenu.paper.B1.Y`
 * 调 `Player.getEyeLocation()` → `Location.getDirection()` → `Vector.getX/Y/Z` 生成 `ArcMenuSurface`；
 * `com.fentai.arcmenu.paper.Dd.L` 用这些值 new `ArcMenuSurface`）。随后旧 [ValueBoxPanel] 用
 * `surface.toWorld(x, y, depth)` 把 `TextDisplay` 摆到这块世界平面上（文档《画布、坐标与屏幕位置》：
 * `surface().toWorld(x,y,depth)` 是画布逻辑坐标→**世界坐标**转换）。因此面板屏幕落点会跟着
 * 「玩家站哪、朝哪、俯仰多少、离马达多远」变化 —— 正是用户反馈的漂移。
 *
 * 参照 UltimateShop 的 ArcMenu 适配：界面做成 **ArcMenu 菜单 YAML**，用
 * [com.fentai.arcmenu.api.ArcMenuMenus.register] 代码注册、`registerRegionHandler` 挂点击。
 * 菜单由 ArcMenu 按画布 / 屏幕平面渲染，配合 MOUSE 指针模式（视野固定），面板钉在固定屏幕位置，
 * 不再由插件按世界坐标自己摆。
 *
 * ## 拖动期不重建（修复背景闪烁）
 *
 * 菜单定义与具体数值无关、只注册一次；数值与滑块位置由会话 META（`{meta:...}`）在渲染 / `api.refresh`
 * 时解析。拖动改值只改 META 并原地 `api.refresh` 相关节点，**不再 `update(... refreshOpen = true)`**
 * 原地重建整份菜单，因此背景节点从打开到关闭保持不变、不闪。
 *
 * ## 本对象只做「画布布局 + 交互换算」的纯计算（不依赖 Bukkit / ArcMenu）
 *
 * 布局逐行移植已进服确认的原型生成器 `tools/gen_valuebox_menu.py` 的 `build()`，
 * 只是把整体缩放从 0.65 换成 0.65×0.8=0.52（用户要求「缩小到 0.8 倍」）。
 * 坐标三层与 [ValueBoxBoardMath] 完全同口径：板坐标 → 设计坐标 → 画布坐标。
 *
 * ## 为什么不用 board.png 整图
 *
 * ArcMenu 对 **>256px 宽的 image 会切块并错位**（文档《08 调值界面》踩坑记录）。底板 `board.png`
 * 宽 335px，直接当一个 image 节点会错位；所以沿用原型的做法：左框用已烘好的 `label_box.png` 九宫格、
 * 右框用 3 层 `rectangle` 描边、值条/刻度用 `slider_track.png` / `tick.png`（都 <256px）、
 * 数值钮用 `knob_left/mid/right.png` 三段。这样菜单渲染与确认过的原型逐像素一致。
 *
 * @author linmumua
 */
object ValueBoxMenuMath {

    private val B = ValueBoxBoardMath

    /** 注册到 ArcMenu 的局部菜单 id（animations 用同一 id 绑定）。 */
    const val LOCAL_ID = "valuebox"

    // ---------------------------------------------------------------- 反编译常量（同 gen_valuebox_menu.py）
    private const val OX = 36.0
    private const val OY = 52.0
    private const val LABELW = 12.0
    private const val BARW = 294.0
    private const val WINH = 22.0
    private const val CELLW = 1
    private const val INTERVAL = 32
    private const val MSIZE = 4
    private const val MCOUNT = 9
    private const val ROWS = 2
    private const val WINW = LABELW + 14 + BARW + 10        // 330
    private const val KNOB_PIECE_W = 24.0

    // ---------------------------------------------------------------- 图层 z（layered 模式下只定遮挡顺序，位置由服务端补偿）

    const val Z_BACKDROP = -3.0
    /** 底板（黄铜框 / 槽底 / 值条 / 刻度）基色层，约 -1（框边到 -0.7）。 */
    const val Z_BOARD = -1.0
    /** 静态文字（⟳/⟲、标题、提示）。 */
    const val Z_STATIC = 2.0
    /** 数值钮图片。 */
    const val Z_KNOB = 1.0
    /** 钮上数字：比钮更靠前，永远盖在钮上。 */
    const val Z_NUMBER = 1.5

    /**
     * 全屏暗底覆盖用的画布像素尺寸（画布坐标单位，与节点 `width`/`height` 同口径）。
     *
     * ArcMenu 的菜单背景只是普通的 `rectangle` 节点（**没有**官方的 dim / overlay / canvas 背景选项，
     * 见反编译 `ArcMenuCanvas` 与 `menus` 目录里的 yml：所谓 `background` 也只是普通 rectangle）。所以「铺满整屏」
     * 只能用一个足够大的 rectangle。原版 `distance:3` 下约 320 画布单位即占满默认 FOV 屏宽，这里取
     * 900×620（≥ 画布 400×160，且远大于 320，可覆盖更高 FOV 与更宽分辨率）；超出屏幕的部分会被裁掉。
     * 该节点始终在最底层（z = [Z_BACKDROP]），不覆盖滑块 / 数字 / 指针。
     */
    const val BACKDROP_CANVAS_W = 900.0
    const val BACKDROP_CANVAS_H = 620.0

    // 颜色（ArcMenu 文本码：'&#' + RRGGBB）
    const val COLOR_NUMBER = "&#1A1208"
    const val COLOR_LABEL = "&#442000"
    const val COLOR_TITLE = "&#E7D9B0"
    const val COLOR_HINT = "&#7A6A50"

    const val TITLE_TEXT = "Speed"
    const val HINT_TEXT = "松开使用键确认"

    /** 左框 ⟳/⟲ 图标设计字号。原 14 过大，两行图标在 27 高的左框里会挤出框外；缩小到 10 后两行各自居中。 */
    const val LABEL_ICON_SIZE = 10.0

    /** 后端点击区域 id（整块面板一个区域：拖动开始 / 确认 / 取消都在这里收）。 */
    const val REGION_ID = "panel"

    // ---------------------------------------------------------------- 拖动期「不重建菜单」的滑块（会话 META 驱动的旋钮字形）

    // 背景为什么会闪：旧实现每改一次值都 `registration.update(menu, animations, refreshOpen = true)`，
    // 而 ArcMenu 文档对 refreshOpen=true 的定义是「正在显示该菜单的会话**原地重建**」——整份菜单（含底板、
    // 外框、刻度等背景节点）被销毁重生 → 客户端闪烁。反编译 3.4.2 也印证：update(...) 在 refreshOpen=true
    // 时才去碰正在显示的会话；且前端节点的 offset 是 double（`must be a finite number`）、visible 是 boolean
    // （`visible must be true or false`），都不接受占位符/条件，所以「直接绑定滑块坐标或显隐」在 3.4.2 里不可行。
    //
    // 唯一能在「不重建菜单」前提下改变画面的，是**节点文本 content 里的 `{meta:...}` 占位符**（配合
    // `api.refresh(player, 元素ID)` 原地刷新，保留实体）。反编译证据：
    // - 文档节点键表 `com.fentai.arcmenu.EW` 含 `content` / `font` / `source` / `visible` / `line-width` / `alignment`；
    // - 文本节点渲染 `com.fentai.arcmenu.paper.Dr.B` 组 `Component.text(<content>).font(Key.key(<font>))`，
    //   即 text 节点同时支持 `content` 与 `font`；
    // - 语言样例 `languages/en_US.yml` 里的文本内容 `'...×{math:floor({meta:input-c0-qty})}'`
    //   证明 **`{meta:...}` / `{math:...}` 会在文本 content 里被解析**；
    // - ArcMenu 把 images 目录图片索引成字体 `arcmenu:images` 的字形（generated/.../font/images.json：
    //   `/valuebox/knob.png` = U+E07E），运行时可用 `api.resources().image(path).getCharacter()` 取到该字形字符。
    //
    // 于是把滑块做成「预先摆好的离散位置 **text** 节点」：每个位置是一个固定 offset 的 text 节点，
    // `font` 固定 `arcmenu:images`，`content` = `{meta:mucreate_vb_s<槽位>}`，META 值 = 旋钮字形字符
    // （当前档位）或空串（其它档位，解析为空 → 不可见）。拖动时只改 META 再 `api.refresh` 那两个发生变化的
    // 槽位节点——菜单定义自始至终不变，背景节点保持原样、不再闪烁。数值也走 META（显示在标题行）。
    //
    // 关键：**所有 image 节点的 source 必须是固定的小写 PNG 虚拟路径**（ArcMenu 注册期按
    // `/[a-z0-9_./-]+\.(png|gif)` 校验，占位符 `{` 会被拒 → `frontend.<节点>.source: Must be a lowercase
    // PNG path ...`）。本对象因此不再有任何 image 节点带占位符（见 [KNOB_IMAGE_SOURCE] 与
    // [buildFrontend] 的背景图）；滑块改用 text 节点后与图片路径校验彻底无关。
    //
    // 由于前端只能「换字形字符」而无法「移动坐标」，滑块只能落在离散档位上（每个槽位代表一段数值）。
    // [CURSOR_STEP] 越小越顺滑、节点越多。之前每行 64 槽、共 128 个滑块节点，菜单节点总数逼近 170；
    // 每次打开都要重新注册 / 解析整份菜单，128 个 text 节点是「打开延迟大」的主因之一。
    // 本轮把步长调大到 8（每行 32 槽、共 64 个滑块节点，节点数几乎减半），档位仍足够顺滑。

    /** 滑块离散档位步长（每个槽位代表的数值跨度）。改小更顺滑、节点更多。 */
    const val CURSOR_STEP = 8

    /** 每行的滑块槽位数 = ceil(256 / CURSOR_STEP) = 32。 */
    val SLOTS_PER_ROW: Int = (ValueBoxBoardMath.MAX_VALUE + CURSOR_STEP - 1) / CURSOR_STEP

    /** 滑块槽位总数（正行 + 负行）= 64。 */
    val SLOT_COUNT: Int = SLOTS_PER_ROW * ValueBoxBoardMath.ROWS

    /**
     * 旋钮图片的**固定、合法**小写 PNG 虚拟路径。
     *
     * ArcMenu 注册期只接受这种固定路径（`/[a-z0-9_./-]+\.(png|gif)`），不接受占位符；
     * 运行时用 `api.resources().image(KNOB_IMAGE_SOURCE).getCharacter()` 取到它在 `arcmenu:images`
     * 字体里的字形字符，再写进会话 META 让 text 节点显示。
     */
    const val KNOB_IMAGE_SOURCE = "/valuebox/knob.png"

    /** 渲染旋钮字形所用的字体：ArcMenu 把 images 目录图片索引成该字体的字形。 */
    const val SLOT_FONT = "arcmenu:images"

    /** 非当前档位槽位的 META 值：空串 → 文本解析为空串 → 不可见。 */
    const val SLOT_BLANK = ""

    /** 数值（绝对值）显示的会话 META 键。 */
    const val META_NUM = "mucreate_vb_num"

    /** 第 [slot] 个滑块槽位字形字符的会话 META 键。 */
    fun slotMetaKey(slot: Int): String = "mucreate_vb_s$slot"

    /** 第 [slot] 个滑块槽位对应的前端图片节点 id。 */
    fun slotNodeId(slot: Int): String = "cursor-slot-$slot"

    /** 数值的绝对值（合法域 ±[1,256]，0 视为 1）。 */
    fun magnitude(value: Int): Int = abs(ValueBoxMath.clamp(value)).coerceIn(1, ValueBoxBoardMath.MAX_VALUE)

    /** 绝对值 → 档位桶下标（0..SLOTS_PER_ROW-1）。 */
    fun bucketOfMagnitude(mag: Int): Int =
        ((mag.coerceIn(1, ValueBoxBoardMath.MAX_VALUE) - 1) / CURSOR_STEP).coerceIn(0, SLOTS_PER_ROW - 1)

    /** 一个槽位桶代表的数值绝对值（取桶中心，保证落在桶内）。 */
    fun bucketRepresentativeMagnitude(bucket: Int): Int =
        (bucket.coerceIn(0, SLOTS_PER_ROW - 1) * CURSOR_STEP + CURSOR_STEP / 2 + 1)
            .coerceIn(1, ValueBoxBoardMath.MAX_VALUE)

    /**
     * 带符号数值 → 槽位下标（0..SLOT_COUNT-1）。正行 = 0..SLOTS_PER_ROW-1，负行 = SLOTS_PER_ROW..。
     * 纯函数：同一档位内的不同数值映射到同一槽位（这也是「同档位拖动不换图」的依据）。
     */
    fun slotIndexOf(value: Int): Int {
        val v = ValueBoxMath.clamp(value)
        val row = ValueBoxBoardMath.rowOf(v)                 // 0 正行 / 1 负行
        return row * SLOTS_PER_ROW + bucketOfMagnitude(abs(v))
    }

    /** 槽位下标 → 该槽位代表的带符号数值（用于算图片节点位置）。 */
    fun slotValue(slot: Int): Int {
        val row = slot / SLOTS_PER_ROW
        val bucket = slot % SLOTS_PER_ROW
        val m = bucketRepresentativeMagnitude(bucket)
        return if (row == 0) m else -m
    }

    /** 槽位下标 → 该槽位旋钮字形中心的画布坐标。 */
    fun slotOffset(slot: Int): Pair<Double, Double> = knobOffset(slotValue(slot))

    /**
     * 打开时的初始槽位 META 值表：当前档位槽位 = 旋钮字形字符 [activeGlyph]，其余 = [SLOT_BLANK]（空串）。
     * 纯函数，便于单测。字形字符由调用方运行时从 `api.resources().image([KNOB_IMAGE_SOURCE])` 取得。
     */
    fun initialSlotMetaValues(activeGlyph: String, value: Int): Map<Int, String> {
        val active = slotIndexOf(value)
        return (0 until SLOT_COUNT).associateWith { if (it == active) activeGlyph else SLOT_BLANK }
    }

    /**
     * 一次「拖动改值」的刷新计划（纯数据）。**关键不变量：拖动永不重建菜单**（[requiresMenuRebuild] 恒为 false）。
     *
     * @param numberText 需要显示的绝对值文本（写入 [META_NUM]）
     * @param slotToShow 需要切换成旋钮字形（当前档位）的槽位（null = 档位未变，不动槽位）
     * @param slotToHide 需要切换成空串（不可见）的旧槽位（null = 档位未变）
     */
    data class DragPlan(
        val numberText: String,
        val slotToShow: Int?,
        val slotToHide: Int?,
        val requiresMenuRebuild: Boolean,
    )

    /**
     * 纯函数：根据「旧值 → 新值」得出拖动刷新计划。
     * - 同一档位（[slotIndexOf] 相同）：只改数值文本，槽位图片不动；
     * - 跨档位：显示新槽位、隐藏旧槽位，并改数值文本；
     * - **任何情况下 [DragPlan.requiresMenuRebuild] 都为 false**——这就是「拖动只产生 binding/meta 更新、
     *   不产生菜单重建」的可测断言。
     */
    fun dragPlan(oldValue: Int, newValue: Int): DragPlan {
        val oldSlot = slotIndexOf(oldValue)
        val newSlot = slotIndexOf(newValue)
        val num = magnitude(newValue).toString()
        return if (oldSlot == newSlot) {
            DragPlan(num, slotToShow = null, slotToHide = null, requiresMenuRebuild = false)
        } else {
            DragPlan(num, slotToShow = newSlot, slotToHide = oldSlot, requiresMenuRebuild = false)
        }
    }

    // ---------------------------------------------------------------- 交互换算（拖动）

    /** 一次点击的处置：左键开始抓取 / 左键确认 / 右键取消 / 其它忽略。 */
    enum class DragAction { BEGIN, CONFIRM, CANCEL, IGNORE }

    /**
     * 打开后多长时间内忽略右键（毫秒）。
     *
     * 打开面板用的那次右键会被刚打开的菜单再收到一次（实测日志：OPENED 与「右键取消」同一时刻），
     * 不忽略的话面板一打开就被这次右键当成取消关掉。
     */
    const val OPEN_CLICK_GUARD_MS = 300L

    /**
     * 纯函数：根据「是否正在抓取 + 按了哪个键 + 距打开多久」决定这次点击做什么。
     * 左键第一下「抓取」→ 移动指针改值 → 左键第二下「确认」；右键取消（打开后 [OPEN_CLICK_GUARD_MS] 内的右键忽略）。
     */
    fun dragAction(
        grabbing: Boolean,
        left: Boolean,
        right: Boolean,
        sinceOpenMillis: Long = Long.MAX_VALUE,
    ): DragAction = when {
        right && sinceOpenMillis < OPEN_CLICK_GUARD_MS -> DragAction.IGNORE
        right -> DragAction.CANCEL
        left && !grabbing -> DragAction.BEGIN
        left && grabbing -> DragAction.CONFIRM
        else -> DragAction.IGNORE
    }

    /** 指针是否落在底板上（含余量）。 */
    fun onBoard(canvasX: Double, canvasY: Double): Boolean = B.onBoard(canvasX, canvasY)

    /** 指针画布坐标 → 带符号数值（复刻原版：先挑最近行，再挑最近值）。 */
    fun valueForPointer(canvasX: Double, canvasY: Double): Int = B.valueAtCanvas(canvasX, canvasY)

    // ---------------------------------------------------------------- 几何（设计坐标 → 画布坐标）

    /** 设计矩形中心 → 画布 x。 */
    private fun cx(l: Double, w: Double): Double = (l + w / 2.0 - B.CANVAS_W / 2.0) * B.SCALE
    /** 设计矩形中心 → 画布 y。 */
    private fun cy(t: Double, h: Double): Double = (B.CANVAS_H / 2.0 - (t + h / 2.0)) * B.SCALE

    /** 滑块钮中心的设计 x（含符号只影响行，不影响 x 的 magnitude）。 */
    fun cursorBx(value: Int): Double = B.BOARD_LEFT + B.knobX(abs(ValueBoxMath.clamp(value)))

    /** 滑块钮中心的设计 y（正值行在上=设计 y 小）。 */
    fun cursorKy(value: Int): Double = OY + 5.5 + B.rowOf(value) * 11.0

    /** 滑块钮图片中心画布坐标（= 三段钮 mid 段中心）。 */
    fun knobOffset(value: Int): Pair<Double, Double> = Pair(cx(cursorBx(value) - KNOB_PIECE_W / 2.0, KNOB_PIECE_W), cy(cursorKy(value) - 7.0, 14.0))

    /** 底板整体（左框 + 右框）的外接尺寸（画布单位），用于测试/对齐。 */
    fun boardSize(): Pair<Double, Double> = Pair(B.BOARD_W * B.SCALE, B.BOARD_H * B.SCALE)

    /** 钮上数字节点的画布 offset（相对钮中心右移 1.2、上移 4，复刻原型实测）。 */
    fun numberOffset(value: Int): Triple<Double, Double, Double> {
        val bx = cursorBx(value) + 1.2
        val ky = cursorKy(value) - 4.0
        return Triple((bx - B.CANVAS_W / 2.0) * B.SCALE, textNodeY(ky, 8.0, cjk = false), Z_NUMBER)
    }

    /** 设计字号 → 菜单节点 `size`（画布单位）。 */
    fun textSize(designSize: Double): Double = designSize * B.SCALE

    /** ArcMenu 文本节点 offset.y：`offset.y ≈ 文字底边`，需按 `k·字号` 下移修正（原型同口径）。 */
    private fun textNodeY(designCy: Double, designSize: Double, cjk: Boolean): Double {
        val k = if (cjk) 0.5125 else 0.59
        return (B.CANVAS_H / 2.0 - (designCy + k * designSize)) * B.SCALE
    }

    // ---------------------------------------------------------------- 版式几何（设计坐标，纯数据，便于单测钉住）

    /** 设计坐标里的一个矩形（左上原点、y 向下）。 */
    data class DesignRect(val l: Double, val t: Double, val w: Double, val h: Double) {
        val centerX: Double get() = l + w / 2.0
        val centerY: Double get() = t + h / 2.0
        val right: Double get() = l + w
        val bottom: Double get() = t + h
    }

    /** 左框（标签列）设计矩形。与右框**上下对齐**（同一 fy/fh），两枚 ⟳/⟲ 才能与右侧两条值条同高且都在框内。 */
    fun leftFrameDesignRect(): DesignRect = DesignRect(OX - 7, OY - 3, LABELW + 14, WINH + 5)

    /** 右框（值条区）设计矩形（最外层描边）。 */
    fun rightFrameDesignRect(): DesignRect = DesignRect(OX + LABELW + 14, OY - 3, BARW + 8, WINH + 5)

    /** 第 [r] 行值条（slider_track）设计矩形。 */
    fun trackRowDesignRect(r: Int): DesignRect {
        val rowY = OY + r.coerceIn(0, ROWS - 1) * 11
        return DesignRect(OX + LABELW + 18, rowY + 1, BARW, 8.0)
    }

    /** 两行值条的整体外接矩形（用于「两行居中于右框」的判定）。 */
    fun trackBoundsDesignRect(): DesignRect {
        val r0 = trackRowDesignRect(0)
        val r1 = trackRowDesignRect(ROWS - 1)
        return DesignRect(r0.l, r0.t, r0.w, r1.bottom - r0.t)
    }

    /** 第 [r] 行 ⟳/⟲ 图标的视觉中心（设计坐标）。取值条行中心，保证与值条同高、且在左框内居中。 */
    fun labelVisualCenter(r: Int): Pair<Double, Double> {
        val track = trackRowDesignRect(r)
        val left = leftFrameDesignRect()
        return Pair(left.centerX, track.centerY)
    }

    /** 设计矩形中心 → 画布坐标（供测试断言「值条中心与右框中心偏差」）。 */
    fun canvasCenter(rect: DesignRect): Pair<Double, Double> = Pair(cx(rect.l, rect.w), cy(rect.t, rect.h))

    // ---------------------------------------------------------------- 菜单文档模型（纯 Map，便于单测）

    /**
     * 全屏半透明暗底节点：一个足够大的 `rectangle`，居中于画布、置于最底层（z = [Z_BACKDROP]）。
     *
     * ArcMenu 无官方 dim/overlay，只能用大矩形；尺寸取 [BACKDROP_CANVAS_W]×[BACKDROP_CANVAS_H]（≥ 画布）。
     * **单独成节点、z 恒最小**，拖动期不重建（menuYaml 缓存，见 ValueBoxPanel），不会盖住滑块/数字/指针。
     */
    fun backdropNode(): Map<String, Any> = linkedMapOf(
        "type" to "rectangle",
        "width" to BACKDROP_CANVAS_W,
        "height" to BACKDROP_CANVAS_H,
        "color" to "#0E0B08",
        "offset" to offset(0.0, 0.0, Z_BACKDROP),
        "opacity" to 200,
    )

    private fun offset(x: Double, y: Double, z: Double): Map<String, Any> = linkedMapOf("x" to x, "y" to y, "z" to z)

    /**
     * 矩形节点。ArcMenu 已知「`rectangle` 顶部少 ~10% 高度」，故高度按 `h/0.9` 补回，
     * 并且**以设计中心对齐**（offset.y 取 `cy(t, h)` 而非「底边不动」的老写法）。
     *
     * 为什么改成中心对齐：黄铜外框、槽底都是 rectangle，而值条 / 刻度是 image；老写法「底边不动」
     * 把 rectangle 的中心按 `(hs-h)/2` 顶高，导致外框 / 槽底整体比 image 值条偏高、值条看起来不在外框正中。
     * 改成中心对齐后，同一设计中心的所有元素（矩形与图片）在画布上中心一致，值条正好落在外框正中。
     */
    private fun rectNode(l: Double, t: Double, w: Double, h: Double, color: String, z: Double, opacity: Int = -1): Map<String, Any> {
        val hs = h / 0.9 // ArcMenu rectangle 顶部少 ~10%，高度补回
        val node = linkedMapOf<String, Any>(
            "type" to "rectangle",
            "width" to w * B.SCALE,
            "height" to hs * B.SCALE,
            "color" to color,
            // 中心对齐：offset.y = 设计中心 cy(t, h)（hs 高的矩形以该点为中心，上下各多出一半的补偿量）
            "offset" to offset(cx(l, w), cy(t, h), z),
        )
        if (opacity >= 0) node["opacity"] = opacity
        return node
    }

    private fun imageNode(source: String, l: Double, t: Double, w: Double, h: Double, z: Double): Map<String, Any> =
        linkedMapOf(
            "type" to "image", "source" to source,
            "width" to w * B.SCALE, "height" to h * B.SCALE,
            "offset" to offset(cx(l, w), cy(t, h), z),
        )

    private fun textNode(content: String, designCx: Double, designCy: Double, designSize: Double, z: Double, cjk: Boolean, update: Int = 0): Map<String, Any> {
        val node = linkedMapOf<String, Any>(
            "type" to "text",
            "content" to content,
            "size" to designSize * B.SCALE,
            "alignment" to "center",
            "line-width" to 400,
            "offset" to offset((designCx - B.CANVAS_W / 2.0) * B.SCALE, textNodeY(designCy, designSize, cjk), z),
        )
        if (update > 0) node["update"] = update
        return node
    }

    /**
     * 滑块槽位 **text** 节点：`content` = `{meta:<槽位键>}`（渲染时解析成旋钮字形字符或空串），
     * `font` 固定 [SLOT_FONT]（旋钮字形所在字体），居中。
     *
     * offset 直接给**画布坐标**：位图字形 ascent=4、height=8（竖直中心即基线），故 offset.y 取槽位中心即可。
     * `size` = 字形渲染高度（画布单位，= 旋钮设计高 × [ValueBoxBoardMath.SCALE]）；进服按截图微调。
     */
    private fun slotTextNode(content: String, canvasX: Double, canvasY: Double, z: Double): Map<String, Any> =
        linkedMapOf(
            "type" to "text",
            "content" to content,
            "font" to SLOT_FONT,
            "size" to ValueBoxBoardMath.KNOB_H * B.SCALE,
            "alignment" to "center",
            "line-width" to 400,
            "offset" to offset(canvasX, canvasY, z),
        )

    /**
     * 前端节点表：底板（左框/右框/槽底/值条/刻度）、⟳/⟲、标题（含数值占位符）、提示，
     * 以及一组离散的滑块 **text** 节点（`content`/META 驱动，显示旋钮字形或空）。
     *
     * **菜单定义与具体数值无关**：数值与滑块字形都由 `{meta:...}` 占位符在渲染 / `api.refresh` 时解析，
     * 因此整份菜单在一次会话里只注册一次、打开到关闭始终不变（拖动时不重建 → 背景不闪）。
     */
    fun buildFrontend(): Map<String, Any> {
        val front = LinkedHashMap<String, Any>()

        // 全屏半透明暗底（最底层、铺满整屏；不是面板大小）
        front["backdrop"] = backdropNode()
        // 左框（label 列）：label_box.png 九宫格（已烘好、无接缝）；与右框上下对齐
        val left = leftFrameDesignRect()
        front["label-box"] = imageNode("/valuebox/label_box.png", left.l, left.t, left.w, left.h, -1.0)
        // 右框：3 层 rectangle 描边（>256px 大图会错位，故不用整图）
        val rf = rightFrameDesignRect()
        val fx = rf.l
        val fy = rf.t
        val fw = rf.w
        val fh = rf.h
        val cols = listOf("#704630", "#F4C86A", "#CB9E59")
        for (i in 0 until 3) {
            val baseZ = -0.8 + i * 0.05
            val c = cols[i]
            // 同一层四条边给微差 z：四角处上下边与左右边必然相交，若同 z 在 layered 模式会深度并列 → 角上闪烁。
            front["bf-t$i"] = rectNode(fx + i, fy + i, fw - 2 * i, 1.0, c, baseZ)
            front["bf-b$i"] = rectNode(fx + i, fy + fh - 1 - i, fw - 2 * i, 1.0, c, baseZ + 0.004)
            front["bf-l$i"] = rectNode(fx + i, fy + i, 1.0, fh - 2 * i, c, baseZ + 0.008)
            front["bf-r$i"] = rectNode(fx + fw - 1 - i, fy + i, 1.0, fh - 2 * i, c, baseZ + 0.012)
        }
        // 槽底（右框内容区，矩形中心对齐）
        front["bar-bg"] = rectNode(OX + LABELW + 17, OY, BARW + 2, WINH - 1, "#0E0000", -1.5)
        // 两行：值条 + 9 刻度 + ⟳/⟲
        for (r in 0 until ROWS) {
            val rowY = OY + r * 11
            val tr = trackRowDesignRect(r)
            front["bar-$r"] = imageNode("/valuebox/slider_track.png", tr.l, tr.t, tr.w, tr.h, -1.0)
            for (k in 0 until MCOUNT) {
                val mx = OX + LABELW + 18 + k * (MSIZE + INTERVAL * CELLW)
                front["tick-$r-$k"] = imageNode("/valuebox/tick.png", mx, rowY + 1, 7.0, 8.0, -0.5)
            }
            val arrow = if (r == 0) "\u27F3" else "\u27F2"
            // 图标中心 = 值条行中心，且落在左框内（左框已与右框对齐）
            val (lx, ly) = labelVisualCenter(r)
            front["label-$r"] = textNode(COLOR_LABEL + arrow, lx, ly, LABEL_ICON_SIZE, Z_STATIC, cjk = false)
        }
        // 标题 + 提示
        val centerX = (OX - 7 + OX + LABELW + 14 + BARW + 8) / 2.0
        // 标题行顺带显示当前数值（固定位置读取会话 META；数值不再是跟随滑块移动的独立节点）
        front["title"] = textNode(COLOR_TITLE + TITLE_TEXT + "  " + COLOR_TITLE + "{meta:$META_NUM}", centerX, OY - 14, 10.0, Z_STATIC, cjk = false)
        front["hint"] = textNode(COLOR_HINT + HINT_TEXT, centerX, OY + WINH + 9, 6.0, Z_STATIC, cjk = true)

        // 离散滑块 text 节点：每个档位一个固定 offset 的 text，content 由会话 META 决定（字形字符 / 空串）。
        // 拖动时只切换两个节点的 META 并 api.refresh，绝不重建菜单，背景保持不闪。
        for (slot in 0 until SLOT_COUNT) {
            val (sx, sy) = slotOffset(slot)
            front[slotNodeId(slot)] = slotTextNode("{meta:${slotMetaKey(slot)}}", sx, sy, Z_KNOB)
        }

        return front
    }

    /** 后端：整块面板一个点击区域（拖动开始 / 确认 / 取消都在这里收）。 */
    fun buildBackend(): Map<String, Any> {
        val l = OX - 13
        val t = OY - 22
        val w = WINW + 18
        val h = WINH + 48
        val region = linkedMapOf<String, Any>(
            "x" to cx(l, w), "y" to cy(t, h), "width" to w * B.SCALE, "height" to h * B.SCALE,
        )
        return linkedMapOf(REGION_ID to region)
    }

    /** 画布段：与原型 / 进服确认过的参数一致（400×160、ppb 42.7、distance 3、layered）。 */
    fun canvas(): Map<String, Any> = linkedMapOf(
        "width" to B.CANVAS_W,
        "height" to B.CANVAS_H,
        "pixels-per-block" to B.PIXELS_PER_BLOCK,
        "distance" to B.DISTANCE,
        "depth-mode" to "layered",
    )

    /** 完整菜单文档（纯数据）。定义与具体数值无关。 */
    fun buildMenuDoc(): Map<String, Any> = linkedMapOf(
        "schema-version" to 1,
        "id" to LOCAL_ID,
        "permission" to "",
        "main-menu" to false,
        "canvas" to canvas(),
        "frontend" to buildFrontend(),
        "backend" to buildBackend(),
    )

    /** 动画文档（最小可用：绑定局部 id、无轨道、一个轻量过渡）。 */
    fun buildAnimationsDoc(): Map<String, Any> {
        val enter = linkedMapOf("duration" to 1, "easing" to "linear", "offset" to offset(0.0, 0.0, 0.0), "scale" to linkedMapOf("x" to 1.0, "y" to 1.0))
        val exit = linkedMapOf("duration" to 1, "easing" to "linear", "offset" to offset(0.0, 0.0, 0.0), "scale" to linkedMapOf("x" to 1.0, "y" to 1.0))
        val transitions = linkedMapOf<String, Any>("vb" to linkedMapOf("enter" to enter, "exit" to exit))
        val menus = linkedMapOf<String, Any>(LOCAL_ID to linkedMapOf("tracks" to emptyList<String>(), "transition" to "vb"))
        return linkedMapOf(
            "schema-version" to 1,
            "transitions" to transitions,
            "tracks" to emptyMap<String, Any>(),
            "menus" to menus,
        )
    }
}
