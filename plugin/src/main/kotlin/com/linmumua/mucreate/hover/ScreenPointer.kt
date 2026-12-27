package com.linmumua.mucreate.hover

import com.linmumua.mucreate.placement.AimQuadrant.Corner
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.util.Vector
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 斜位啮合指向箭头：把 [com.linmumua.mucreate.placement.AimQuadrant] 算出的「盘面角」
 * 翻译成一行 ActionBar（字体 `create:pointer`）。
 *
 * 本对象只做**纯计算 + 拼组件**：不读世界、不碰玩家、不发包，因此可以脱离服务器单测
 * （`ScreenPointerTest` 钉住了这里的每一条换算）。"什么时候该显示、什么时候该清掉"
 * 由 [ScreenPointerTicker] 负责，"这个角在盘面里的世界方向"由 [com.linmumua.mucreate.placement.AimQuadrant] 负责。
 *
 * ## 为什么不能直接用 [Corner] 选箭头
 * [Corner] 是**盘面平面内**的角（`(uSign, vSign)`，见 `AimQuadrant.planeAxes`），
 * 它跟屏幕上的"左上 / 右上 / 左下 / 右下"没有任何固定对应：同一个 [Corner.NORTH_EAST]
 * 在玩家绕到齿轮背后时会出现在屏幕的完全相反一侧。玩家看到的箭头必须指向**屏幕上**
 * 那一侧，所以这里把 [Corner] 对应的世界偏移向量投影到相机基向量上，再按投影符号选码位。
 *
 * ## 相机基向量（见 [screenBasis]）
 * - `forward` 取 Bukkit 的视线口径（与 `Location.getDirection()` 逐位一致，测试钉住）；
 * - `right = (−cos yaw, 0, −sin yaw)`：只用 yaw，因此玩家**垂直朝上/朝下看时也不会退化**
 *   （用 `forward × up` 求右向量在 pitch = ±90° 时是零向量）；
 * - `up = right × forward`。
 *
 * ## 水平位移与 `P = 2d` 校准（见 [component]）
 * ActionBar 的内容被客户端**整体居中**。设一行总宽 `W = P + A + S`
 * （`P` = 前缀 advance、`A` = 箭头字形 advance、`S` = 后缀 advance），
 * 内容左边界落在 `screenCenter − W/2`，于是箭头中心落在
 *
 * ```
 * screenCenter − W/2 + P + A/2 = screenCenter + (P − S)/2      // A 恰好抵消
 * ```
 *
 * 要让箭头中心停在 `screenCenter + d`，必须 `P − S = 2d`。
 * 本实现取 `S = 0`，因此**前缀 advance = 2d**（`d = 8` → 前缀 advance 16，即 `U+E10B`）。
 * 直接把前缀设成 `d` 只会让箭头偏移 `d/2` —— 这就是"前后空格相互抵消一半"的来历。
 * 后缀因此留空：任何非零 `S` 都要求 `P` 同步加上 `S` 才不破坏校准，纯粹缩短可达范围。
 *
 * ## ActionBar 是全服共享的单槽位
 * 每个玩家只有一个 ActionBar 显示槽，任何插件（含原版 `/title actionbar`）都能覆盖它。
 * 本功能的策略是**不抢占**：只在内容变化时发一次，之后每 `KEEP_ALIVE_TICKS` 才补一次
 * （见 [ActionBarGovernor]）。中间被别的插件顶掉时不去抢回来，最多 1 秒后由保活自动恢复。
 *
 * ## 两条通道（见 [Mode]）
 * 本组件原先只能发 ActionBar（箭头在屏幕底部）。现在默认走 [Mode.SHADER]：
 * 资源包里的 `assets/minecraft/shaders/core/rendertype_text.vsh` 会把**标记字形**
 * （`U+E004..U+E007`，`ascent = [MARKER_ASCENT]`）从屏幕外搬到十字准心周围，
 * 于是箭头真正画在准心旁边。服务端只发一个字符，不做任何坐标计算 ——
 * 因为资源包 core shader 拿不到自定义 uniform（见 docs/06 §0），`ascent` 是唯一能塞数字进去的通道。
 * 通道选择与回退条件收敛在 [effectiveMode]；[Mode.ACTIONBAR] 永远保留，
 * 玩家拒绝资源包时自动退回。
 *
 * ## 玩家未加载资源包时
 * `U+E000..U+E007` 与 `U+E100..U+E10D` 都由本插件托管的资源包提供；没加载时客户端会画成
 * 缺字方块（豆腐块）。服务端拿不到可靠信号（`PlayerResourcePackStatusEvent` 只覆盖服务端
 * 主动请求过的包，且玩家可中途换包），因此这里**接受并记录**这个降级：
 * ActionBar 通道整行只有 1 个字形 + 至多 2 个空格字符（见 [space] 的分量上限），
 * 最坏情况下玩家看到的是一行最多 3 个豆腐块，不会破坏其它 UI。
 * 反过来说，本插件的模型与字体包本来就是必装项，缺包时模型也一起失效了。
 * 着色器通道的降级不同：标记字形被推到屏幕外，缺包时玩家看到的是"什么都没有"，
 * 所以**服务端一旦确证包被拒绝，就退回 ActionBar**（见 [PackStatus.REJECTED]）。
 *
 * @author linmumua
 */
object ScreenPointer {

    /** 字体命名空间：资源包里的 `assets/create/font/pointer.json`。 */
    const val FONT_NAMESPACE = "create"

    /** 字体路径（[Key] 的第二个参数）。 */
    const val FONT_PATH = "pointer"

    /**
     * HUD 字体 key = `create:pointer`。
     *
     * 必须挂在**组件**上（见 [component]），不能靠 `sendActionBar(String)`：
     * 那个重载用默认字体渲染，`U+E000` 在默认字体里不存在，结果是豆腐块。
     */
    val FONT_KEY: Key = Key.key(FONT_NAMESPACE, FONT_PATH)

    /**
     * 箭头中心相对屏幕中线的最大水平偏移（像素）。
     *
     * 取 32（= 2 个 16×16 字形宽）：再大就会离开"准星附近"这一心理范围，看起来像页面元素而不是
     * 指向提示；再小则四个象限在视觉上几乎重叠，失去"往哪边"的信息。
     */
    const val MAX_SHIFT_PIXELS = 32

    /** 前缀 advance 与目标像素位移的比值，见类注释里的 `P = 2d` 推导。 */
    const val PREFIX_FACTOR = 2

    /** 浮点比较容差（投影长度、正交性判断）。 */
    private const val EPSILON = 1e-9

    /**
     * 屏幕空间里的四个半象限 —— 也就是字体里的四个箭头码位。
     *
     * 码位来自 `create:pointer` 的两张位图：`pointer_up.png`（ascent 16，字形画在基线**上方**）
     * 提供 [UP_LEFT] / [UP_RIGHT]，`pointer_down.png`（ascent 0，画在基线**下方**）提供
     * [DOWN_LEFT] / [DOWN_RIGHT]。因此"上下"这一维由图**形本身**承担：
     * ActionBar 只有一行，没法靠换行表达上下。
     *
     * @param glyph 该朝向对应的字符
     */
    enum class Arrow(val glyph: Char) {
        /** ↖ `U+E000` */
        UP_LEFT('\uE000'),

        /** ↗ `U+E001` */
        UP_RIGHT('\uE001'),

        /** ↙ `U+E002` */
        DOWN_LEFT('\uE002'),

        /** ↘ `U+E003` */
        DOWN_RIGHT('\uE003'),
    }

    // ================================================================ 着色器通道

    /**
     * 显示通道。
     *
     * 两个通道画的是**同一个箭头**，区别只在"位置由谁决定"：
     *
     * - [ACTIONBAR]（默认、也是最安全的）：一行文本里用 space 字形的 advance 把箭头横向推到
     *   屏幕中线旁 `±32` 像素，纵向固定在 ActionBar 那一行。**纵向不可控**，这是它的硬限制 ——
     *   读者得把视线从准心移到屏幕底部才能看见提示。
     * - [SHADER]：资源包里的 `minecraft:core/rendertype_text.vsh` 把标记字形搬到准心周围，
     *   于是箭头就画在十字准心旁边。位置由 [MARKER_ASCENT] 编码 + 着色器解算，服务端只需
     *   发一个**字符**，不需要任何坐标（core shader 拿不到自定义 uniform，见 docs/06 §0）。
     *
     * 默认是 [SHADER]（见 [DEFAULT_MODE]），但**必须**保留 [ACTIONBAR] 作为回退：
     * 资源包被玩家拒绝时（[PackStatus.REJECTED]）标记字形会变成豆腐块并被搬到准心，
     * 那时只有 ActionBar 通道还是好看的。回退逻辑收敛在 [effectiveMode] 一处。
     */
    enum class Mode {
        /** 原行为：ActionBar + space 前缀定位。 */
        ACTIONBAR,

        /** 新行为：标记字形 + core shader 定位到准心。 */
        SHADER,
    }

    /**
     * 玩家是否加载了本插件托管的资源包 —— 用来决定**要不要退回** ActionBar。
     *
     * 为什么要三态而不是布尔：服务端只能从 [org.bukkit.event.player.PlayerResourcePackStatusEvent]
     * 得知"**我们自己发出去的**那个包"的结果。而本项目的资源包由 CraftEngine 托管下发，
     * 大多数情况下服务端**根本没有信号** —— 那就是 [UNKNOWN]。
     *
     * [UNKNOWN] 是按"可用"处理的，这一点是刻意的、也是必须的：
     * 若把 [UNKNOWN] 当成"不可用"，shader 通道在真实服务器上**永远不会生效**
     * （因为它永远等不到那个事件），功能等于没做。
     * 依据见下面 [UNKNOWN] 的说明 —— 资源包本来就是本插件的必装项。
     */
    enum class PackStatus {
        /**
         * 没收到过任何状态（包不是本插件发的 / 由 CE 下发 / 还没下完）。
         *
         * 按"可用"处理。理由：本插件的模型、字体、材质全部来自这一个资源包，
         * 缺包时齿轮模型本身就是一堆错误方块 —— 也就是说**缺包的服务器本来就不可用**，
         * 而不是"箭头少了一种画法"。用 [UNKNOWN] 去否掉 shader 只会惩罚正常服务器。
         */
        UNKNOWN,

        /** 明确收到 `SUCCESSFULLY_LOADED`。 */
        LOADED,

        /**
         * 明确被拒绝 / 下载失败 / 中途丢弃 —— 这才是**能确证**的"未加载"，必须回退。
         *
         * 这种状态下客户端里没有 `create:pointer` 字体，标记字形会画成豆腐块；
         * 而豆腐块会被着色器搬到准心，比 ActionBar 通道更难看 —— 所以退回。
         */
        REJECTED,
    }

    /**
     * 标记字形：与 [Arrow] 一一对应，但码位不同（`U+E004..U+E007`）。
     *
     * 为什么不复用 `U+E000..U+E003`：那四个的 `ascent` 是 16 / 0，用来做**普通**文本排版；
     * 标记字形需要 `ascent = [MARKER_ASCENT]`（一个约 −839 万的数），同一个码位不可能既是
     * 普通字形又是标记字形。所以另开四个码位、共享同一批 PNG。
     *
     * 四个方向**共享同一个 id = [MARKER_ID]**：最终位置完全由着色器决定，
     * id 只用来说明"这是哪个布局"；本项目只有一个布局，所以 id 恒 0，
     * 方向信息由**字形本身**（也就是选了哪个字符）承担。
     *
     * @param glyph 该朝向的标记字符
     */
    enum class Marker(val glyph: Char) {
        /** ↖ `U+E004` */
        UP_LEFT('\uE004'),

        /** ↗ `U+E005` */
        UP_RIGHT('\uE005'),

        /** ↙ `U+E006` */
        DOWN_LEFT('\uE006'),

        /** ↘ `U+E007` */
        DOWN_RIGHT('\uE007'),
    }

    /**
     * 标记字形的布局 id（写进 `ascent` 的高比特）。
     *
     * 着色器端 `int id = bit - (1 << 10)` 之后要求它等于 0 才处理，否则原样不动
     * （字形留在屏幕外 → 不可见）。将来要画多个箭头时，这里扩展成 1、2、3… 即可。
     */
    const val MARKER_ID = 0

    /**
     * 标记字形的 `ascent`，与 `assets/create/font/pointer.json` 里 `U+E004..U+E007`
     * 那两条 provider 的 `ascent` **必须完全相等**（[ScreenPointerTest] 钉住了这一点）。
     *
     * ## 核算过程（id = 0，y = 0）
     *
     * ```
     * ascent = −(((id + 1024) << HEIGHT_BIT) + ADD_OFFSET + y)
     *        = −(((0 + 1024) << 13) + 4095 + 0)
     *        = −(1024 × 8192 + 4095)
     *        = −(8388608 + 4095)
     *        = −8392703
     * ```
     *
     * 三段各自的作用：
     * - `id + 1024` = 1024 = `0b100_0000_0000`：bit10 置 1，它就是着色器的"魔数位"（护栏 2），
     *   低 10 位留给 id；
     * - `<< 13` 把这一坨搬到第 13 位以上，低 13 位全部让给"偏置 + 自由量"；
     * - `+ 4095` 是 13 位的中点，保证 `Position.y` 是**大正数**，`>>` 在 GLSL 里没有负数
     *   右移的歧义 —— 同时对上层还有第二个好处：这个数大到必然 `≥ ui.y`，
     *   于是"标记字形出生在屏幕外"（护栏 1）与"编码可解码"是同一个偏置带来的。
     *
     * ## 为什么必须落在 float32 能精确表示的范围里
     *
     * 客户端把顶点位置按 `float` 上传。`8392703 < 2^24`（16 777 216），所以每一位都精确；
     * 若 id 大到让 `(id + 1024) << 13 + 4095` 超过 2^24，低位会被舍入，
     * 解码出来的 id 就会漂移。本项目 id 恒 0，离上限还有一倍余量（上限约 id ≤ 1023，
     * 但 **id ≈ 1023 时 16 773 119 已贴着 2^24**，实际安全区间更窄，见 [MAX_SAFE_MARKER_ID]）。
     */
    const val MARKER_ASCENT: Int = -8392703

    /**
     * 在 float32 精度下仍能精确编码的最大 id（保守值）。
     *
     * 依据：`((id + 1024) << 13) + 4095 + y` 必须 `< 2^24`。
     * 取 y 的上界 4096 → `(id + 1024) × 8192 < 16 773 120` → `id + 1024 < 2047.5` → `id ≤ 1022`。
     * 这里再留一档余量写 1021；本项目只用 0，这个常量存在的意义是**把推测写死成可检查的数**。
     */
    const val MAX_SAFE_MARKER_ID = 1021

    /** `ascent` 编码用的位移位数（与 `rendertype_text.vsh` 的 `HEIGHT_BIT` 一致）。 */
    const val HEIGHT_BIT = 13

    /** 魔数位在 id 段里的下标（与 `rendertype_text.vsh` 的 `MAX_BIT` 一致）。 */
    const val MAX_BIT = 10

    /** 低位的中心偏置（与 `rendertype_text.vsh` 的 `ADD_OFFSET` 一致）。 */
    const val ADD_OFFSET = 4095

    /**
     * 按方案公式算出某个布局 id 的 `ascent`。
     *
     * 只给测试与文档用（生产路径直接用 [MARKER_ASCENT] 常量，避免每次发包都算一遍）。
     * 公式与 `rendertype_text.vsh` / `pointer.json` 三处必须逐位一致，
     * [ScreenPointerTest] 用 `ascentOf(0) == MARKER_ASCENT` 与"解码回环"两条把契约钉住。
     *
     * @param id 布局 id（0..[MAX_SAFE_MARKER_ID]）
     * @param y 自由量（本项目恒 0；保留它是为了不改公式就能扩展）
     */
    fun ascentOf(id: Int, y: Int = 0): Int = -(((id + 1024) shl HEIGHT_BIT) + ADD_OFFSET + y)

    /**
     * 反解：给定 `Position.y`，还原出布局 id；不是标记字形时返回 null。
     *
     * 这是着色器那段判断的**Kotlin 镜像**（[ScreenPointerTest] 用它做回环验证）。
     * 与 GLSL 的差别只有一处：GLSL 里 `int(pos.y) >> 13` 对负数行为未定义，
     * 而编码的 `+ 4095` 偏置保证真实输入永远为正，所以这里不需要处理负数。
     *
     * @param positionY 顶点着色器看到的 `Position.y`
     */
    fun decodeMarkerId(positionY: Int): Int? {
        if (positionY < 0) return null
        val bit = positionY shr HEIGHT_BIT
        if (((bit shr MAX_BIT) and 1) != 1) return null
        return bit - (1 shl MAX_BIT)
    }

    /**
     * 由箭头朝向取标记字形。
     *
     * 与 [Arrow] 是两个独立的映射（码位不同），`when` 写全四个分支而不是靠 `ordinal` 取值：
     * 枚举顺序将来若调整，`ordinal` 会静默错位，而 `when` 会让编译器直接报错。
     */
    fun markerOf(arrow: Arrow): Marker = when (arrow) {
        Arrow.UP_LEFT -> Marker.UP_LEFT
        Arrow.UP_RIGHT -> Marker.UP_RIGHT
        Arrow.DOWN_LEFT -> Marker.DOWN_LEFT
        Arrow.DOWN_RIGHT -> Marker.DOWN_RIGHT
    }

    /**
     * 解析配置里的模式字符串。
     *
     * 四种输入的语义（每一类都有测试）：
     * - `"shader"`（大小写/空白容错）→ [Mode.SHADER]；
     * - `"actionbar"` → [Mode.ACTIONBAR]；
     * - **空 / 缺失** → [DEFAULT_MODE]（服主没表态，用产品默认）；
     * - **其它任何垃圾输入** → [Mode.ACTIONBAR]（配置写错时退回**最保守的旧行为**，
     *   而不是悄悄启用一个依赖资源包的新通道）。
     */
    fun parseMode(raw: String?): Mode {
        val text = raw?.trim()?.lowercase().orEmpty()
        return when {
            text == "shader" -> Mode.SHADER
            text == "actionbar" -> Mode.ACTIONBAR
            text.isEmpty() -> DEFAULT_MODE
            else -> Mode.ACTIONBAR
        }
    }

    /**
     * 这一 tick 实际该走哪个通道。
     *
     * 回退的**唯一**判据是"确认失败"（[PackStatus.REJECTED]）：
     * 只有服务端真的收到拒绝/失败事件时才退回 ActionBar，其余一律尊重 [preferred]。
     * 不把 [PackStatus.UNKNOWN] 当失败的理由见 [PackStatus.UNKNOWN] 的说明 ——
     * 否则这条通道在真实服务器上永远不会生效。
     *
     * 这是回退条件的唯一出口：调用方（[ScreenPointerTicker]）不自己判断，
     * 免得两个地方对"什么叫可用"给出不同答案。
     *
     * @param preferred 配置/运行期选定的模式
     * @param packStatus 该玩家的资源包状态
     */
    fun effectiveMode(preferred: Mode, packStatus: PackStatus): Mode =
        if (packStatus == PackStatus.REJECTED) Mode.ACTIONBAR else preferred

    /**
     * 产品默认通道：[Mode.ACTIONBAR]（**保守默认**）。
     *
     * 为什么不默认开着色器：着色器通道要覆盖 `minecraft:core/rendertype_text` ——
     * 那是**全游戏共用**的文本着色器（聊天、告示牌、名牌、物品数量、其它插件全走它）。
     * 一旦编译不通过或与当前客户端版本的原版入参不一致，症状是**全服文字一起消失**，
     * 而不是"只有箭头不显示"。这个代价与"箭头出现在哪"完全不成比例，所以不设为默认。
     *
     * 想启用：`-Dmucreate.pointer.mode=shader`（或运行期 [setMode]）。
     * 启用后请先按 [com.linmumua.mucreate.hover] 包的说明做一次实机验证
     * （进服先看聊天与 F3 文字是否正常，正常才说明 shader 编译通过）。
     *
     * **声明顺序有意义**：[mode] 的初始化器会经 [parseMode] 读它，所以它必须写在这里
     * （[mode] 之前）。放到 [mode] 后面会让对象初始化时读到默认值 null
     * —— Kotlin 不会报错，只会在第一次读 `mode` 时抛 NPE。
     */
    val DEFAULT_MODE: Mode = Mode.ACTIONBAR

    /**
     * 当前模式，默认 [DEFAULT_MODE]（= ActionBar，保守默认）。
     *
     * 冷启动时读系统属性 `-Dmucreate.pointer.mode=shader` 可以启用着色器通道；
     * 之后可由 [setMode] 在运行期切换（配置热重载 / 调试命令接进来即可，
     * 本对象不依赖 Bukkit，因此这一层能脱离服务器单测）。
     */
    @Volatile
    var mode: Mode = parseMode(System.getProperty(MODE_PROPERTY))
        private set

    /** 切换模式；调用方负责在切换后让 [ActionBarGovernor] 失效一次（见 [ActionBarGovernor.forget]）。 */
    fun setMode(next: Mode) {
        mode = next
    }

    /** 系统属性名：`-Dmucreate.pointer.mode=actionbar` 可在启动时强制走旧通道。 */
    const val MODE_PROPERTY = "mucreate.pointer.mode"

    /**
     * 相机基向量：屏幕右 + 屏幕上（都是单位向量，且互相垂直）。
     *
     * @param right 屏幕右方向（世界坐标；y 分量恒为 0）
     * @param up 屏幕上方向（世界坐标）
     */
    data class ScreenBasis(val right: Vector, val up: Vector)

    /**
     * 一次"该显示什么"的完整结果 —— 也是节流状态机的比较键。
     *
     * 用 data class 而非可变对象：[ActionBarGovernor] 靠**值相等**判断"内容没变、不用发"，
     * 所以参与渲染的每一项都必须在里面（瞄准的齿轮坐标、盘面角、投影后的箭头朝向、像素位移）。
     * 少了任何一项都会让"变了却不重发"变成必然的 bug（例如同一颗齿轮换了个角，箭头不动）。
     *
     * @param world 世界名（与 `AimQuadrant` / 锚点表同口径，避免持有 World 引用）
     * @param gearX / gearY / gearZ 被瞄准齿轮的方块坐标
     * @param corner 命中点在**盘面内**的角（[Corner]）；只用于状态比较与诊断，不直接决定码位
     * @param arrow 投影到屏幕后的朝向（决定码位）
     * @param pixels 箭头中心相对屏幕中线的水平像素偏移（向右为正）
     */
    data class Hud(
        val world: String,
        val gearX: Int,
        val gearY: Int,
        val gearZ: Int,
        val corner: Corner,
        val arrow: Arrow,
        val pixels: Int,
    )

    /**
     * 由 yaw / pitch 构造相机基向量。
     *
     * 参数口径与 `Location.getYaw()` / `getPitch()` 完全一致（pitch +90 = 俯视、−90 = 仰视）：
     * `forward` 与 `Location.getDirection()` 逐位相等，`ScreenPointerTest` 用真实 [org.bukkit.Location]
     * 对拍过，所以这里不会因为符号约定不同而把箭头左右/上下画反。
     *
     * @param yaw 玩家 yaw（度）
     * @param pitch 玩家 pitch（度）
     */
    fun screenBasis(yaw: Float, pitch: Float): ScreenBasis {
        val yawRad = Math.toRadians(yaw.toDouble())
        val pitchRad = Math.toRadians(pitch.toDouble())
        // 与 Bukkit Location#getDirection 同式（见测试）：(-sinYaw*cosPitch, -sinPitch, cosYaw*cosPitch)
        val forward = Vector(
            -sin(yawRad) * cos(pitchRad),
            -sin(pitchRad),
            cos(yawRad) * cos(pitchRad),
        )
        // 只用 yaw 求右向量：垂直朝上/朝下看时 forward×up 会退化成零向量，而这条路永远非零
        val right = Vector(-cos(yawRad), 0.0, -sin(yawRad))
        val up = right.clone().crossProduct(forward)
        return ScreenBasis(right, up)
    }

    /**
     * 盘面内的斜位偏移在**屏幕**上落在哪个半象限。
     *
     * 输入是 [com.linmumua.mucreate.placement.AimQuadrant.Hint.offset]（相对被瞄准齿轮的
     * 轴对齐斜向偏移，形如 `(0, ±1, ±1)`），把它投影到屏幕右/上后取符号即可。
     *
     * 并列规则（投影恰好为 0，即"目标正对视线方向"）：该分量按**正**处理（`>= 0`）。
     * 这条并列只可能在玩家正对着目标斜位看时出现，此时水平位移也必然接近 0，
     * 箭头就落在中线附近，选哪一侧都不影响可读性 —— 但必须是**确定**的，否则
     * 细微的视角抖动会让码位在两个字形之间反复跳。
     *
     * @param offset 斜位偏移（世界坐标的轴对齐偏移）
     * @param basis 相机基向量（[screenBasis]）
     */
    fun arrowFor(offset: Triple<Int, Int, Int>, basis: ScreenBasis): Arrow {
        val dir = vectorOf(offset)
        val horizontal = dir.dot(basis.right)
        val vertical = dir.dot(basis.up)
        return when {
            vertical >= 0.0 && horizontal >= 0.0 -> Arrow.UP_RIGHT
            vertical >= 0.0 -> Arrow.UP_LEFT
            horizontal >= 0.0 -> Arrow.DOWN_RIGHT
            else -> Arrow.DOWN_LEFT
        }
    }

    /**
     * 斜位偏移在屏幕上的**水平**像素位移（相对屏幕中线，向右为正）。
     *
     * 取单位化后的投影分量（∈ [−1, 1]）乘以 [MAX_SHIFT_PIXELS]：
     * 斜位偏移长度恒为 √2（每一个都是两根轴的 ±1），单位化后"正对着看 → 0、侧对着看 → ±1"，
     * 于是箭头在屏幕上的横向位置与"目标偏在视线哪一侧、偏多少"线性对应。
     *
     * 只取投影的**符号与比例**、不取世界距离：ActionBar 在屏幕最下方，与准星的垂直距离
     * 是固定的，唯一有意义的量就是横向位置。
     *
     * @param offset 斜位偏移（[com.linmumua.mucreate.placement.AimQuadrant.Hint.offset]）
     * @param basis 相机基向量（[screenBasis]）
     * @return `−MAX_SHIFT_PIXELS..MAX_SHIFT_PIXELS` 之间的像素位移
     */
    fun horizontalOffset(offset: Triple<Int, Int, Int>, basis: ScreenBasis): Int {
        val dir = vectorOf(offset)
        val length = dir.length()
        if (length < EPSILON) return 0
        // basis.right 是单位向量 → 归一化后的点积天然落在 [−1, 1]，不需要再夹取
        return ((dir.dot(basis.right) / length) * MAX_SHIFT_PIXELS).roundToInt()
    }

    /**
     * 组装一次显示的完整内容。
     *
     * @param world 世界名
     * @param x / y / z 被瞄准齿轮的方块坐标
     * @param corner 命中点在盘面内的角
     * @param offset 该角对应的斜位偏移（[com.linmumua.mucreate.placement.AimQuadrant.Hint.offset]）
     * @param yaw / pitch 玩家视角（[screenBasis] 的入参）
     */
    fun hud(
        world: String,
        x: Int,
        y: Int,
        z: Int,
        corner: Corner,
        offset: Triple<Int, Int, Int>,
        yaw: Float,
        pitch: Float,
    ): Hud {
        val basis = screenBasis(yaw, pitch)
        return Hud(
            world = world,
            gearX = x,
            gearY = y,
            gearZ = z,
            corner = corner,
            arrow = arrowFor(offset, basis),
            pixels = horizontalOffset(offset, basis),
        )
    }

    /**
     * 把 [hud] 渲染成对应通道的一行内容。
     *
     * 默认参数刻意是 [Mode.ACTIONBAR] 而不是 [mode]：调用方不显式表态时就该走**最安全的通道**
     * （单测、将来别处的复用都因此不会被一个全局可变状态影响）。生产路径由
     * [ScreenPointerTicker] 传入它算出的 [effectiveMode]。
     *
     * @param hud 要显示的内容（[hud] 构造）
     * @param mode 显示通道
     */
    fun component(hud: Hud, mode: Mode = Mode.ACTIONBAR): Component = when (mode) {
        Mode.ACTIONBAR -> actionBarComponent(hud)
        Mode.SHADER -> markerComponent(hud)
    }

    /**
     * ActionBar 通道的内容：`<space 前缀><箭头字形>`。
     *
     * 结构极简，整体挂 `create:pointer` 字体与白色。
     *
     * 为什么整体包在**一个** [Component.text] 里而不是 append 多段：这一行只有一种字体、
     * 一种颜色，单段省掉父子样式继承的推理成本，宽度计算也最直观（前缀 advance 全部来自
     * [space] 的字符）。样式必须挂在组件上 —— `sendActionBar(String)` 走默认字体，
     * `U+E000` 在默认字体里不存在，玩家看到的就是豆腐块。
     *
     * 为什么是白色：位图字体的字形本身是白的，白色 = 不做任何色调偏移，
     * 16×16 的像素箭头在任何 GUI 缩放下都是原始像素，最清晰。
     */
    private fun actionBarComponent(hud: Hud): Component =
        Component.text(space(hud.pixels * PREFIX_FACTOR) + hud.arrow.glyph)
            .font(FONT_KEY)
            .color(NamedTextColor.WHITE)

    /**
     * 着色器通道的内容：**只有一个**标记字形，没有任何 space。
     *
     * 为什么不能带 space：ActionBar 是整体居中的，夹杂任何字符都会把整行宽度改掉，
     * 而着色器把 x 归一化成"减半个屏幕宽"，它默认这一行是**居中且只有一个字形**
     * （此时字形四边形的中心恰好落在屏幕中线上）。带一个 space 就会让箭头横向偏出
     * `space/2` 像素 —— 位置漂移是静默的，只有肉眼能发现。
     *
     * 纵向位置也**不再**由这里决定：`ascent = [MARKER_ASCENT]` 把字形送到屏幕外的
     * `y ≥ ui.y`，再由着色器搬到准心。因此 ActionBar 那一行在屏幕上剩下的只有一个
     * 覆盖消息底衬（原版行为，见交付报告里的实机验证项）。
     */
    private fun markerComponent(hud: Hud): Component =
        Component.text(markerOf(hud.arrow).glyph.toString())
            .font(FONT_KEY)
            .color(NamedTextColor.WHITE)

    /**
     * 把像素位移精确编码成 space 字体的字符序列（每个字符的 advance 见 [advanceOf]）。
     *
     * 为什么需要它：字体里的空格码位只有 ±1/2/4/8/16/32/64 这 7 档，任意整数位移都必须
     * 用它们的和拼出来。这里用**从大到小的贪心**（二进制面额，必然精确）：
     * `13 → 8+4+1`、`−13 → −8−4−1`、`64 → 单个 U+E10D`。
     * 贪心在 1..64 面额上是精确的，而且使用的字符数最少（本功能里 ≤ 2 个）。
     *
     * @param advance 目标 advance（可正可负，0 返回空串）
     */
    fun space(advance: Int): String {
        if (advance == 0) return ""
        val table = if (advance > 0) POSITIVE else NEGATIVE
        val sb = StringBuilder()
        var left = advance
        var magnitude = LARGEST_STEP
        while (left != 0) {
            when {
                left >= magnitude -> {
                    sb.append(table.getValue(magnitude))
                    left -= magnitude
                }

                left <= -magnitude -> {
                    sb.append(table.getValue(magnitude))
                    left += magnitude
                }
                // 这一档放不下：降一档继续（最小 1，所以循环必然终止）
                else -> magnitude /= 2
            }
        }
        return sb.toString()
    }

    /**
     * 反查一个 space 字符的 advance（不是 space 字符返回 null）。
     *
     * 单测用它验证"前缀 advance 恰好等于 `2 × pixels`"（即 `P = 2d` 校准），
     * 也方便排查"箭头位置不对"时到底是校准错了还是码位写错了。
     */
    fun advanceOf(ch: Char): Int? = ADVANCE_OF[ch]

    // ---------------------------------------------------------------- 内部工具

    private fun vectorOf(offset: Triple<Int, Int, Int>): Vector =
        Vector(offset.first.toDouble(), offset.second.toDouble(), offset.third.toDouble())

    /** 贪心面额上限（字体里最大的正/负 space 都是 64）。 */
    private const val LARGEST_STEP = 64

    /** 正位移的码位表：码位 → advance，与 `create:pointer` 的 space provider 逐项对应。 */
    private val POSITIVE: Map<Int, Char> = mapOf(
        64 to '\uE10D',
        32 to '\uE10C',
        16 to '\uE10B',
        8 to '\uE10A',
        4 to '\uE109',
        2 to '\uE108',
        1 to '\uE107',
    )

    /** 负位移的码位表（ActionBar 整体居中，向左推必须真的减少总宽）。 */
    private val NEGATIVE: Map<Int, Char> = mapOf(
        64 to '\uE100',
        32 to '\uE101',
        16 to '\uE102',
        8 to '\uE103',
        4 to '\uE104',
        2 to '\uE105',
        1 to '\uE106',
    )

    /** 码位 → advance（正负合并），[advanceOf] 用。 */
    private val ADVANCE_OF: Map<Char, Int> = buildMap {
        POSITIVE.forEach { (magnitude, glyph) -> put(glyph, magnitude) }
        NEGATIVE.forEach { (magnitude, glyph) -> put(glyph, -magnitude) }
    }
}

/**
 * 每个玩家的 ActionBar 发送节流状态机 —— 纯逻辑，不碰 Bukkit，可直接单测。
 *
 * 为什么需要它（而不是"每 tick 发一次"）：ActionBar 是**全服共享的单槽位**，
 * 每 tick 覆盖会把别的插件的提示（换挡提示、进度条、Compass 之类）全部挤掉，
 * 是典型的"我这一个功能刷屏"。这里的原则是**只在内容变化时说话**，
 * 之后靠低频保活把"当前状态"续上。
 *
 * 由此产生的三条规则（每一条都有对应的测试）：
 * 1. 内容与上一份不同 → 立刻发；
 * 2. 内容相同且距上次发送不足 [KEEP_ALIVE_TICKS] → 什么都不发（这一条是"不刷屏"的全部机制）；
 * 3. 内容从"有"变成"没有" → 只发一次空 ActionBar 清除，之后继续保持沉默。
 *
 * 为什么保活是必要的：原版客户端的 ActionBar 每次收到消息会把显示计时重置为 60 tick，
 * 到点自动淡出。[KEEP_ALIVE_TICKS] 取 20 远小于 60，所以即使某一次保活因为区域线程忙
 * 而迟到、或中间被别的插件顶掉一两次，下一次也仍在滞留期内，画面不会闪断。
 *
 * 线程：实例由 [ScreenPointerTicker] 按玩家持有，只在**该玩家所在区域线程**上被调用，
 * 因此内部不需要同步。
 *
 * @param keepAliveTicks 相同内容的最长沉默时间（tick）
 */
class ActionBarGovernor(private val keepAliveTicks: Long = KEEP_ALIVE_TICKS) {

    /** 当前**已经发到屏幕上**的内容；null 表示屏幕上没有我们的东西。 */
    private var shown: ScreenPointer.Hud? = null

    /** 上一次真正发送时的 tick（保活计时的起点）。 */
    private var shownAtTick: Long = 0L

    /**
     * 本 tick 该对 ActionBar 做什么。
     *
     * @param next 这一 tick 算出的内容；null 表示"现在不该显示"
     * @param tick 单调递增的 tick 计数（由调用方提供，便于单测）
     */
    fun step(next: ScreenPointer.Hud?, tick: Long): Step {
        if (next == null) {
            // 屏幕上已经是空的：不发任何东西（否则就是每 tick 一次空包）
            if (shown == null) return Step.Idle
            shown = null
            shownAtTick = tick
            return Step.Send(null)
        }
        if (next != shown) {
            shown = next
            shownAtTick = tick
            return Step.Send(next)
        }
        // 内容没变：只有到保活时刻才再发一次
        if (tick - shownAtTick < keepAliveTicks) return Step.Idle
        shownAtTick = tick
        return Step.Send(next)
    }

    /**
     * 忘掉"屏幕上有什么"，但**不**发清除包。
     *
     * 用于换世界 / 死亡：客户端那边这一行已经随场景重建消失了，再补一个空包纯属噪音。
     * 效果是下一次内容与上次相同时也会重新发一次（`shown` 已为 null）。
     */
    fun forget() {
        shown = null
        shownAtTick = 0L
    }

    /** 一次决策的结果。 */
    sealed interface Step {
        /** 什么都不发（内容没变、也没到保活时刻）。 */
        data object Idle : Step

        /**
         * 发一份内容。
         *
         * @param hud 要显示的内容；null 表示发空 ActionBar 清除
         */
        data class Send(val hud: ScreenPointer.Hud?) : Step
    }

    companion object {
        /**
         * 相同内容的保活间隔（tick）。
         *
         * 20 tick = 1 秒，是原版 ActionBar 60 tick 显示时长的 1/3：即便一次保活被区域线程
         * 延迟或中间被别的插件覆盖，也还有两次机会在淡出前续上，同时把发包频率压到 1 Hz。
         */
        const val KEEP_ALIVE_TICKS = 20L
    }
}
