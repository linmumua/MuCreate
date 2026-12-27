package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.resource.CeYaml
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 模型 JSON 的**纯几何层**：解析、父链合并、元素八角逐角旋转、像素空间包围盒、模型→世界变换。
 *
 * ## 为什么单独一层
 *
 * 机械臂要给「取放点」画真实大小的选框，就必须知道目标模型的**真实包围盒**。
 * 这件事全是纯函数，却有三个只能靠眼睛发现、且错了不会抛异常的地方：
 * 父链合并搞错 → 拿到的 `elements` 是父模型的（整格），选框凭空变大；
 * 旋转算错 → 斜面元素的框歪一格；
 * 单位换错 → 框整体偏半格或高一格。抽出来以后可在无服务端单测里逐条钉死。
 *
 * ## 解析只用 [CeYaml]（JSON 是 YAML 子集）
 *
 * 不引新依赖、不用裸 `Yaml()`：本包运行期 YAML 的唯一入口是 [CeYaml]，
 * 它已经关掉重复键、限制 alias 数与 code point 上限。这里额外加两道自己的闸门
 * （[MAX_INPUT_CHARS] / [MAX_DEPTH]），因为模型文件的嵌套结构比清单深。
 *
 * ## 父链语义（与 Minecraft 资源包一致，逐条钉死）
 *
 * | 字段 | 子模型有 | 子模型没有 |
 * |---|---|---|
 * | `elements` | **整体替换**父的（**不做逐元素合并**） | 继承父的 |
 * | `textures` | 按 key **逐个覆盖**父的 | 继承父的 |
 * | `display` | 按 context **逐个覆盖**父的 | 继承父的 |
 *
 * 注意 `"elements": []`（显式空表）属于「子模型有」——结果是**空**，
 * **不会**回落到父的 elements。把它当「没有」会让一个故意清空元素的子模型
 * 悄悄变回父模型的整格几何，这正是「未知就满格」的伪造来源。
 *
 * 父不存在不算失败：`minecraft:block/block` 这类**原版内置**模型不在本包内，
 * 读不到时记进 [Model.missingParent] 并继续用已有元素；只有最终**一个元素都没有**
 * 才算 [Failure.NO_ELEMENTS]。
 *
 * ## 单位与超格
 *
 * 全部计算在**模型像素空间**（名义 0..16）进行，**绝不夹取到 0..16**：
 * 本包真实存在越界元素 —— `funnel/item.json` 有 `from:[2,-2,12]`（负 Y）与
 * `to:[13.95,13.95,18.1]`（z=18.1>16）；`funnel/block_horizontal.json` 有
 * `from:[0.1,-1,12]`、`to:[16.05,16,18]`。夹取会让这些模型的框小一圈，
 * 正是「未知/越界就按整格伪造」的反面。
 *
 * @author linmumua
 */
object ModelBounds {

    /** 单份模型文本的字符上限（1 MiB，远超本包任何一份模型）。 */
    const val MAX_INPUT_CHARS: Int = 1 shl 20

    /** 父链最大深度（防止畸形链把栈/内存打爆）。 */
    const val MAX_DEPTH: Int = 16

    /** 单个模型合并后的元素上限。 */
    const val MAX_ELEMENTS: Int = 4096

    /** 一格的名义像素数。 */
    const val PIXELS_PER_BLOCK: Double = 16.0

    /** 三维点 / 向量（像素或格，由调用点决定）。 */
    data class Vec3(val x: Double, val y: Double, val z: Double)

    /**
     * 轴对齐包围盒。
     *
     * 像素空间与世界空间共用这一个类型：两种空间的语义差别全部由产生它的函数承担
     * （见 [toWorldDisplayNone] / [toWorldBlock]），盒子本身不自带单位。
     */
    data class Box(
        val minX: Double, val minY: Double, val minZ: Double,
        val maxX: Double, val maxY: Double, val maxZ: Double,
    ) {
        val isEmpty: Boolean get() = minX > maxX || minY > maxY || minZ > maxZ

        fun union(o: Box): Box = Box(
            min(minX, o.minX), min(minY, o.minY), min(minZ, o.minZ),
            max(maxX, o.maxX), max(maxY, o.maxY), max(maxZ, o.maxZ),
        )

        /** 八个角点（顺序固定：先 min/max 的 X，再 Y，再 Z）。 */
        fun corners(): List<Vec3> = listOf(
            Vec3(minX, minY, minZ), Vec3(maxX, minY, minZ),
            Vec3(minX, maxY, minZ), Vec3(maxX, maxY, minZ),
            Vec3(minX, minY, maxZ), Vec3(maxX, minY, maxZ),
            Vec3(minX, maxY, maxZ), Vec3(maxX, maxY, maxZ),
        )

        companion object {
            /** 由点集取 AABB；空集返回 `null`。 */
            fun ofPoints(points: Collection<Vec3>): Box? {
                if (points.isEmpty()) return null
                var x0 = Double.POSITIVE_INFINITY
                var y0 = Double.POSITIVE_INFINITY
                var z0 = Double.POSITIVE_INFINITY
                var x1 = Double.NEGATIVE_INFINITY
                var y1 = Double.NEGATIVE_INFINITY
                var z1 = Double.NEGATIVE_INFINITY
                for (p in points) {
                    x0 = min(x0, p.x); y0 = min(y0, p.y); z0 = min(z0, p.z)
                    x1 = max(x1, p.x); y1 = max(y1, p.y); z1 = max(z1, p.z)
                }
                return Box(x0, y0, z0, x1, y1, z1)
            }
        }
    }

    /** 元素旋转轴。 */
    enum class Axis { X, Y, Z }

    /**
     * 元素自带的旋转。
     *
     * @param origin 旋转中心（像素，**模型坐标系**，不是格内坐标）
     * @param axis 旋转轴
     * @param angleDegrees 角度（度）。本包真实取值有 `-22.5`（`funnel/block_horizontal.json`）
     * @param rescale 是否在旋转后缩放回原跨度，见 [elementBox]
     */
    data class Rotation(
        val origin: Vec3,
        val axis: Axis,
        val angleDegrees: Double,
        val rescale: Boolean,
    )

    /**
     * 一个立方体元素。
     *
     * [from] / [to] **保持配置原样**，可能逐轴反向（本包真实存在：
     * `chute/block.json` 的 `from:[2.95,0,13.05]` / `to:[13.05,2,2.95]`，Z 轴反向）。
     * 取包围盒时按轴归一化，所以反向不会算错，但也不改写原值 —— 保留证据便于排查。
     */
    data class Element(val from: Vec3, val to: Vec3, val rotation: Rotation?)

    /** 模型 `display` 段里的一个变换（度 / 像素 / 倍数）。 */
    data class DisplayTransform(
        val rotation: Vec3 = Vec3(0.0, 0.0, 0.0),
        val translation: Vec3 = Vec3(0.0, 0.0, 0.0),
        val scale: Vec3 = Vec3(1.0, 1.0, 1.0),
    )

    /**
     * 合并父链后的模型。
     *
     * @param id 解析起点 id（`create:block/depot/block`）
     * @param elements 合并后的最终元素（父链里**最靠近子模型的那份显式 elements**）
     * @param parentChain 真正读到内容的 id，子在前、根在后（不含缺失的那一层）
     * @param missingParent 读不到的父 id（如原版内置 `block/block`）；没有则 `null`
     * @param explicitElements 最终 elements 是否来自某个模型**显式写出**的 `elements`
     * @param skippedElements 结构不合法被跳过的元素个数（>0 表示配置有脏数据，可观测）
     */
    data class Model(
        val id: String,
        val elements: List<Element>,
        val textures: Map<String, String>,
        val display: Map<String, DisplayTransform>,
        val parentChain: List<String>,
        val missingParent: String?,
        val explicitElements: Boolean,
        val skippedElements: Int,
    )

    /** 解析/合并失败的原因。 */
    enum class Failure {
        /** 起点模型本身读不到。 */
        NOT_FOUND,

        /** 文本读到了但解析不出映射（含非安全结构）。 */
        UNREADABLE,

        /** 文本或元素数超过闸门。 */
        TOO_LARGE,

        /** 父链超过 [MAX_DEPTH]。 */
        DEPTH,

        /** 父链成环。 */
        CYCLE,

        /** 合并后一个元素都没有（含显式 `elements: []`）。 */
        NO_ELEMENTS,
    }

    /** [resolve] 的结果。失败必须显式带原因，不返回「空模型」冒充成功。 */
    sealed interface Resolution {
        data class Ok(val model: Model) : Resolution
        data class Failed(val failure: Failure, val detail: String) : Resolution
    }

    // ---------------------------------------------------------------- 解析

    /**
     * 解析**单个**模型文件文本（不追父链）。
     *
     * @return 成功返回解析出的 [Model]；失败带原因，**不返回空模型冒充成功**
     */
    fun parseSingle(id: String, text: String): Resolution {
        if (text.length > MAX_INPUT_CHARS) {
            return Resolution.Failed(Failure.TOO_LARGE, "$id 文本 ${text.length} 字符超过上限 $MAX_INPUT_CHARS")
        }
        val map = loadModelMap(text)
            ?: return Resolution.Failed(Failure.UNREADABLE, "$id 不是可解析的映射（JSON/YAML）")
        val parsed = parseModelMap(map)
        return Resolution.Ok(
            Model(
                id = id,
                elements = parsed.elements,
                textures = parsed.textures,
                display = parsed.display,
                parentChain = listOf(id),
                missingParent = null,
                explicitElements = parsed.explicit,
                skippedElements = parsed.skipped,
            ),
        )
    }

    /**
     * 模型文本 → 映射。**所有读模型的路径都必须走这里**（[parseSingle] 与 [resolve]）。
     *
     * ## 为什么必须先把 TAB 换成空格（这是真实缺陷，不是洁癖）
     *
     * 本包的真实模型文件是 **TAB 缩进**的：`block/depot/block.json` 的字节是
     * `{ \n \t "credit" ...`（`od -c` 实测）。而 YAML **禁止用 TAB 做缩进**，
     * SnakeYAML 会直接抛
     * `ScannerException: ... found character '\t(TAB)' that cannot start any token`。
     *
     * 也就是说：只要照原样把文件内容交给 [CeYaml]，真实模型**一个都解析不出来**，
     * 四条目标全变 `UNREADABLE`。用空格写测试样本会把这个问题整个藏起来 ——
     * 所以回归测试必须用**真实 TAB 文本**。
     *
     * ## 规范化只动「字符串外」的 TAB，因此无损
     *
     * 逐字符扫描并跟踪是否处在 JSON 字符串内（含转义）：
     * - 字符串**外**的 TAB（只可能是缩进/分隔空白）→ 换成 [TAB_WIDTH] 个空格；
     * - 字符串**内**的 TAB → **原样保留**，所以 `create:block/depot_side` 这类
     *   路径/贴图引用绝不会被改写。
     *
     * 长度上限在**规范化之前**判断（[parseSingle] / [resolve] 各自先判），
     * 换空格会放大字符数，先判才不会让一个刚好超限的文件绕过闸门。
     */
    private fun loadModelMap(text: String): Map<String, Any?>? = CeYaml.loadMap(normalizeTabs(text))

    /** 把 JSON 字符串**外**的 TAB 换成空格；字符串内的 TAB 原样保留。 */
    private fun normalizeTabs(text: String): String {
        if (!text.contains('\t')) return text
        val out = StringBuilder(text.length + 64)
        var inString = false
        var escaped = false
        for (ch in text) {
            if (inString) {
                out.append(ch)
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> { inString = true; out.append(ch) }
                '\t' -> out.append(TAB_WIDTH)
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    /** 一个 TAB 换成几个空格。只影响缩进宽度，不影响结构。 */
    private const val TAB_WIDTH = "    "

    /**
     * 解析并**合并父链**。
     *
     * @param id 起点模型 id（含命名空间或裸路径；命名空间解析由调用方的 [read] 负责）
     * @param read 读一份模型文本；读不到返回 `null`（**不抛异常**，缺失父不算失败）
     */
    fun resolve(id: String, read: (String) -> String?): Resolution {
        val chain = ArrayList<Pair<String, Map<String, Any?>>>(4)
        val visited = HashSet<String>()
        var current: String? = id
        var missingParent: String? = null
        while (current != null) {
            if (!visited.add(current)) {
                return Resolution.Failed(Failure.CYCLE, "父链成环：${chain.joinToString(" → ") { it.first }} → $current")
            }
            if (chain.size > MAX_DEPTH) {
                return Resolution.Failed(Failure.DEPTH, "父链深度超过 $MAX_DEPTH：$current")
            }
            val text = read(current)
            if (text == null) {
                // 缺失的父不是失败：原版内置模型（block/block）不在本包内
                missingParent = current
                break
            }
            if (text.length > MAX_INPUT_CHARS) {
                return Resolution.Failed(Failure.TOO_LARGE, "$current 文本 ${text.length} 字符超过上限 $MAX_INPUT_CHARS")
            }
            val map = loadModelMap(text)
                ?: return Resolution.Failed(Failure.UNREADABLE, "$current 不是可解析的映射（JSON/YAML）")
            chain += current to map
            current = (map["parent"] as? String)?.takeIf { it.isNotBlank() }
        }

        if (chain.isEmpty()) return Resolution.Failed(Failure.NOT_FOUND, "$id 读不到任何内容")

        // 从根到子合并：后合并的覆盖先合并的
        var elements: List<Element>? = null
        var explicit = false
        var skipped = 0
        val textures = LinkedHashMap<String, String>()
        val display = LinkedHashMap<String, DisplayTransform>()
        for ((_, map) in chain.asReversed()) {
            textures.putAll(parseTextures(map["textures"]))
            display.putAll(parseDisplay(map["display"]))
            // containsKey 而不是 isNotEmpty：显式空表要**清空**父的元素，不能回落
            if (map.containsKey("elements")) {
                val parsed = parseElements(map["elements"])
                elements = parsed.elements
                skipped += parsed.skipped
                explicit = true
            }
        }

        val finalElements = elements ?: emptyList()
        if (finalElements.isEmpty()) {
            return Resolution.Failed(
                Failure.NO_ELEMENTS,
                "$id 合并父链后没有任何 elements（显式空表=$explicit，父链=${chain.joinToString(" → ") { it.first }}）",
            )
        }
        if (finalElements.size > MAX_ELEMENTS) {
            return Resolution.Failed(Failure.TOO_LARGE, "$id 元素数 ${finalElements.size} 超过上限 $MAX_ELEMENTS")
        }
        return Resolution.Ok(
            Model(
                id = id,
                elements = finalElements,
                textures = textures,
                display = display,
                parentChain = chain.map { it.first },
                missingParent = missingParent,
                explicitElements = explicit,
                skippedElements = skipped,
            ),
        )
    }

    // ---------------------------------------------------------------- 包围盒

    /**
     * 单个元素的像素空间 AABB（**已应用 rotation，不做 0..16 夹取**）。
     *
     * 旋转按**八角逐个变换**再取 AABB：只转 min/max 两个角在任意角度下都会算小，
     * 而本包存在真实斜角元素（`funnel/block_horizontal.json` 的 `angle:-22.5 axis:x`）。
     *
     * ### rescale
     *
     * `rescale: true` 的语义是「旋转后缩回原来的跨度」，否则斜放的薄板会沿对角线
     * 捅出比原尺寸大得多的包围盒。这里对**非旋转轴**把（相对旋转中心的）区间线性
     * 缩放到未旋转时的跨度，旋转轴本身不动 —— 与 Minecraft 资源包该字段的用途一致。
     *
     * ⚠️ 与 [Rotation] 的符号约定同一条免责：本包**当前没有任何模型写 `rescale`**
     * （全包 grep 无命中），所以这条分支当前不被真实配置走到；实现与单测在此，
     * 将来出现真实用例时仍需回客户端核对一次。
     */
    fun elementBox(element: Element): Box {
        val x0 = min(element.from.x, element.to.x)
        val y0 = min(element.from.y, element.to.y)
        val z0 = min(element.from.z, element.to.z)
        val x1 = max(element.from.x, element.to.x)
        val y1 = max(element.from.y, element.to.y)
        val z1 = max(element.from.z, element.to.z)

        val rotation = element.rotation
        if (rotation == null || rotation.angleDegrees == 0.0) {
            return Box(x0, y0, z0, x1, y1, z1)
        }
        val straight = Box(x0, y0, z0, x1, y1, z1)
        val rotated = Box.ofPoints(straight.corners().map { rotateAbout(it, rotation) }) ?: straight
        if (!rotation.rescale) return rotated
        return rescaleTo(rotated, rotation, x1 - x0, y1 - y0, z1 - z0)
    }

    /** 整模型的像素空间 AABB；没有元素返回 `null`。 */
    fun boxOf(model: Model): Box? = boxOfElements(model.elements)

    /** 按元素表取像素空间 AABB；空表返回 `null`。 */
    fun boxOfElements(elements: Collection<Element>): Box? {
        var acc: Box? = null
        for (element in elements) {
            val box = elementBox(element)
            acc = acc?.union(box) ?: box
        }
        return acc
    }

    // ---------------------------------------------------------------- 模型 → 世界

    /**
     * **`ItemDisplayTransform.NONE` 路径**：像素 AABB → 格的局部 AABB。
     *
     * ## 为什么是 `px/16 − 0.5` 再翻 X/Z
     *
     * CE 家具的展示元素统一是 `display_transform: none`（本包 235 处全为 none），
     * 也就是 `ItemTransform.NO_TRANSFORM`。客户端的完整式子是
     * ```
     * point = entityPos + translation + R_yaw · R_y(180°) · scale · (px/16 − 0.5)
     * ```
     * 两处细节都不能省：
     * - `− 0.5`：NONE 渲染前客户端会把模型居中，像素 8 落在实体原点；
     * - `R_y(180°)`：`DisplayRenderer$ItemDisplayRenderer.submitInner` 对**任何**
     *   ItemDisplay 都无条件 `rotate(Axis.YP, π)`。它在最靠近顶点处发生，所以是右乘。
     *
     * 同一条口径已在本项目里用于机械臂五部件与 `SpinLayerDisplay`，见
     * [ArmPoseMath.displayTransform] 的推导。
     *
     * ## 用两个真实模型交叉验证过（不是猜的）
     *
     * 以「实体原点 = 格的**底心** `(x+0.5, y, z+0.5)`」代入：
     * - `create:depot`：家具 `translation: 0,0.5,0`，模型 y ∈ [0,13] px
     *   → 底面 = 格底 **+0**、顶面 = 格底 **+13/16**，与 [BeltMath.SURFACE_Y] /
     *   `DepotDisplayMath.SURFACE_Y` 逐位相同；
     * - `create:andesite_funnel`：家具 `translation: 0,0.8125,-0.3156`，模型最小 y = **−5** px
     *   → 底面 = 格底 **+0**（`−5/16 − 0.5 + 0.8125` 精确为 0）。
     *
     * 两处都是**精确**相等（不是近似），所以 `−0.5`、`R_y(180°)`、底心原点三者同时被钉住。
     *
     * @param px 模型像素空间 AABB（允许越界，越界会如实反映到结果里）
     * @param translation 家具元素自己的 `translation`（格），在 yaw 的**内层**，会被一起旋转
     * @param scale 家具元素自己的 `scale`（本包全为 1）
     * @param yawDegrees 放置朝向，本项目口径：南 0 / 西 90 / 北 180 / 东 270（俯视顺时针）
     * @param origin 格的底心 `(x+0.5, y, z+0.5)`
     * @param elementRotation 家具元素自己的 `rotation`（逐轴度，如 `-90,0,0`）。本包真实存在，
     *        例如 `create:adjustable_chain_gearshift_casing`；不套它会让那类目标的框整体立起来错位。
     *        顺序 `Rx·Ry·Rz`，与 [PreserveGeometry.rotationOf] 同一口径。
     */
    fun toWorldDisplayNone(
        px: Box,
        origin: Vec3,
        translation: Vec3 = Vec3(0.0, 0.0, 0.0),
        yawDegrees: Double = 0.0,
        scale: Double = 1.0,
        elementRotation: Vec3 = Vec3(0.0, 0.0, 0.0),
    ): Box {
        val points = px.corners().map { corner ->
            // 1) 像素 → 格，并做 NONE context 的居中
            var x = (corner.x / PIXELS_PER_BLOCK - 0.5) * scale
            var y = (corner.y / PIXELS_PER_BLOCK - 0.5) * scale
            var z = (corner.z / PIXELS_PER_BLOCK - 0.5) * scale
            // 2) 客户端对 ItemDisplay 无条件的 R_y(180°)：x → −x、z → −z
            x = -x
            z = -z
            // 3) 元素自身旋转（在 translation 与 yaw 的内层）
            val own = rotateXyz(Vec3(x, y, z), elementRotation)
            x = own.x
            y = own.y
            z = own.z
            // 4) 家具元素 translation 在 yaw 内层
            x += translation.x
            y += translation.y
            z += translation.z
            // 5) 放置朝向
            val rotated = rotateY(Vec3(x, y, z), -yawDegrees)
            Vec3(origin.x + rotated.x, origin.y + rotated.y, origin.z + rotated.z)
        }
        return Box.ofPoints(points) ?: Box(origin.x, origin.y, origin.z, origin.x, origin.y, origin.z)
    }

    /** 元素的 `position`（实体在格内的偏移）按 yaw 旋转后叠加到格底心，得到实体原点。 */
    fun displayOrigin(cellX: Int, cellY: Int, cellZ: Int, position: Vec3, yawDegrees: Double): Vec3 {
        val base = cellBottomCenter(cellX, cellY, cellZ)
        if (position.x == 0.0 && position.y == 0.0 && position.z == 0.0) return base
        val rotated = rotateY(position, -yawDegrees)
        return Vec3(base.x + rotated.x, base.y + rotated.y, base.z + rotated.z)
    }

    /**
     * **方块模型路径**：像素 AABB → 世界 AABB。
     *
     * 真方块模型（CE block / 原版方块）没有 ItemDisplay 的居中与翻转：
     * 像素 `0..16` 直接映射到格的 `0..1`，原点在**格最小角**。
     *
     * 目前本包 depot/chute/funnel/belt 都走 [toWorldDisplayNone]（它们是
     * `carriers.yml` 里的透明载体方块 + furniture 的 item_display），
     * 这条分支给「真方块模型」目标（含将来接入的原版方块）留的出口。
     */
    fun toWorldBlock(px: Box, origin: Vec3, yawDegrees: Double = 0.0): Box {
        val points = px.corners().map { corner ->
            val rotated = rotateY(
                Vec3(corner.x / PIXELS_PER_BLOCK, corner.y / PIXELS_PER_BLOCK, corner.z / PIXELS_PER_BLOCK),
                -yawDegrees,
            )
            Vec3(origin.x + rotated.x, origin.y + rotated.y, origin.z + rotated.z)
        }
        return Box.ofPoints(points) ?: Box(origin.x, origin.y, origin.z, origin.x, origin.y, origin.z)
    }

    /** 格的底心：`(x+0.5, y, z+0.5)`。CE 家具实体与 NONE 居中的原点口径。 */
    fun cellBottomCenter(x: Int, y: Int, z: Int): Vec3 =
        Vec3(x + 0.5, y.toDouble(), z + 0.5)

    /**
     * 取某个 `display_context` 的 display 变换；**缺失返回 `null`**（= identity）。
     *
     * 为什么必须区分「缺失」和「identity」：CE 家具元素的 `display_transform: none`
     * 走 `ItemTransform.NO_TRANSFORM`，而**本包真实模型的 `display` 段里都没有 `none` 键**
     * （实测 `depot/block.json`、`chute/block.json` 的 display 为空；
     * `funnel/item.json` 只有 gui/ground/fixed/head/三/第一人称）。
     * 所以 `none` 恒为 identity —— 这正是 [toWorldDisplayNone] 只用
     * 「`px/16 − 0.5` + 客户端 `R_y(180°)`」而不叠任何 display 平移/缩放的依据。
     *
     * 调用方拿到非 `null` 时必须自己决定怎么处理：本项目的口径是
     * **不猜组合顺序**，遇到真实存在的 `display.none` 就明确报未知（见 `ArmTargetBounds`）。
     */
    fun displayOf(model: Model, context: String): DisplayTransform? = model.display[context]

    /** 这个 display 变换是否是 identity（逐项比较，容差 0）。 */
    fun isIdentity(transform: DisplayTransform): Boolean =
        transform.rotation == Vec3(0.0, 0.0, 0.0) &&
            transform.translation == Vec3(0.0, 0.0, 0.0) &&
            transform.scale == Vec3(1.0, 1.0, 1.0)

    // ---------------------------------------------------------------- 内部

    /** 绕任意轴旋转（右手系，正角为正向看轴的逆时针）。 */
    private fun rotateAbout(p: Vec3, rotation: Rotation): Vec3 {
        val o = rotation.origin
        val dx = p.x - o.x
        val dy = p.y - o.y
        val dz = p.z - o.z
        val a = Math.toRadians(rotation.angleDegrees)
        val c = cos(a)
        val s = sin(a)
        val rx: Double
        val ry: Double
        val rz: Double
        when (rotation.axis) {
            Axis.X -> { rx = dx; ry = dy * c - dz * s; rz = dy * s + dz * c }
            Axis.Y -> { rx = dx * c + dz * s; ry = dy; rz = -dx * s + dz * c }
            Axis.Z -> { rx = dx * c - dy * s; ry = dx * s + dy * c; rz = dz }
        }
        return Vec3(o.x + rx, o.y + ry, o.z + rz)
    }

    /** 绕 Y 轴旋转（右手系）。 */
    private fun rotateY(p: Vec3, degrees: Double): Vec3 {
        if (degrees == 0.0) return p
        val a = Math.toRadians(degrees)
        val c = cos(a)
        val s = sin(a)
        return Vec3(p.x * c + p.z * s, p.y, -p.x * s + p.z * c)
    }

    /**
     * 逐轴角度 → 旋转，顺序 `Rx · Ry · Rz`，**不做符号取反**。
     *
     * 与 [PreserveGeometry.rotationOf] 同一口径（那里也是 `Rx·Ry·Rz`、不取反）。
     * 家具元素 `rotation` 是「模型自身怎么摆」，与放置朝向 yaw（俯视顺时针）不是一件事。
     */
    private fun rotateXyz(p: Vec3, degrees: Vec3): Vec3 {
        if (degrees.x == 0.0 && degrees.y == 0.0 && degrees.z == 0.0) return p
        var v = p
        if (degrees.x != 0.0) {
            val a = Math.toRadians(degrees.x)
            val c = cos(a)
            val s = sin(a)
            v = Vec3(v.x, v.y * c - v.z * s, v.y * s + v.z * c)
        }
        if (degrees.y != 0.0) {
            val a = Math.toRadians(degrees.y)
            val c = cos(a)
            val s = sin(a)
            v = Vec3(v.x * c + v.z * s, v.y, -v.x * s + v.z * c)
        }
        if (degrees.z != 0.0) {
            val a = Math.toRadians(degrees.z)
            val c = cos(a)
            val s = sin(a)
            v = Vec3(v.x * c - v.y * s, v.x * s + v.y * c, v.z)
        }
        return v
    }

    /** 把旋转后的盒子在**非旋转轴**上缩回原跨度（`rescale: true`）。 */
    private fun rescaleTo(box: Box, rotation: Rotation, ex: Double, ey: Double, ez: Double): Box {
        val o = rotation.origin
        fun fit(lo: Double, hi: Double, origin: Double, target: Double): Pair<Double, Double> {
            val current = hi - lo
            if (abs(current) < 1.0e-9 || target <= 0.0) return lo to hi
            val factor = target / current
            return (origin + (lo - origin) * factor) to (origin + (hi - origin) * factor)
        }
        var minX = box.minX
        var maxX = box.maxX
        var minY = box.minY
        var maxY = box.maxY
        var minZ = box.minZ
        var maxZ = box.maxZ
        if (rotation.axis != Axis.X) {
            val (lo, hi) = fit(minX, maxX, o.x, ex); minX = lo; maxX = hi
        }
        if (rotation.axis != Axis.Y) {
            val (lo, hi) = fit(minY, maxY, o.y, ey); minY = lo; maxY = hi
        }
        if (rotation.axis != Axis.Z) {
            val (lo, hi) = fit(minZ, maxZ, o.z, ez); minZ = lo; maxZ = hi
        }
        return Box(minX, minY, minZ, maxX, maxY, maxZ)
    }

    private class ParsedElements(val elements: List<Element>, val skipped: Int)

    private class ParsedModel(
        val elements: List<Element>,
        val textures: Map<String, String>,
        val display: Map<String, DisplayTransform>,
        val explicit: Boolean,
        val skipped: Int,
    )

    private fun parseModelMap(map: Map<String, Any?>): ParsedModel {
        val elements = parseElements(map["elements"])
        val textures = parseTextures(map["textures"])
        val display = parseDisplay(map["display"])
        return ParsedModel(elements.elements, textures, display, map.containsKey("elements"), elements.skipped)
    }

    private fun parseElements(raw: Any?): ParsedElements {
        val list = raw as? List<*> ?: return ParsedElements(emptyList(), 0)
        val out = ArrayList<Element>(list.size)
        var skipped = 0
        for (item in list) {
            val entry = item as? Map<*, *>
            if (entry == null) { skipped++; continue }
            val from = vec3Of(entry["from"])
            val to = vec3Of(entry["to"])
            if (from == null || to == null) { skipped++; continue }
            out += Element(from, to, rotationOf(entry["rotation"]))
        }
        return ParsedElements(out, skipped)
    }

    private fun parseTextures(raw: Any?): Map<String, String> {
        val map = raw as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<String, String>(map.size)
        for ((key, value) in map) {
            val name = key?.toString() ?: continue
            val text = value?.toString() ?: continue
            out[name] = text
        }
        return out
    }

    private fun parseDisplay(raw: Any?): Map<String, DisplayTransform> {
        val map = raw as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<String, DisplayTransform>(map.size)
        for ((key, value) in map) {
            val name = key?.toString() ?: continue
            val entry = value as? Map<*, *> ?: continue
            out[name] = DisplayTransform(
                rotation = vec3Of(entry["rotation"]) ?: Vec3(0.0, 0.0, 0.0),
                translation = vec3Of(entry["translation"]) ?: Vec3(0.0, 0.0, 0.0),
                scale = vec3Of(entry["scale"]) ?: Vec3(1.0, 1.0, 1.0),
            )
        }
        return out
    }

    private fun rotationOf(raw: Any?): Rotation? {
        val entry = raw as? Map<*, *> ?: return null
        val origin = vec3Of(entry["origin"]) ?: return null
        val axis = when (entry["axis"]?.toString()?.lowercase()) {
            "x" -> Axis.X
            "y" -> Axis.Y
            "z" -> Axis.Z
            else -> return null
        }
        val angle = numberOf(entry["angle"]) ?: 0.0
        return Rotation(origin, axis, angle, entry["rescale"] == true)
    }

    private fun vec3Of(raw: Any?): Vec3? {
        val list = raw as? List<*> ?: return null
        if (list.size < 3) return null
        val x = numberOf(list[0]) ?: return null
        val y = numberOf(list[1]) ?: return null
        val z = numberOf(list[2]) ?: return null
        return Vec3(x, y, z)
    }

    /** JSON/YAML 数字统一取 Double；字符串数字也接受（CE 配置里出现过 `"1.20"`）。 */
    private fun numberOf(raw: Any?): Double? = when (raw) {
        is Number -> raw.toDouble()
        is String -> raw.trim().toDoubleOrNull()
        else -> null
    }
}
