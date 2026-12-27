package com.linmumua.mucreate.machine.logistics

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 传送带滚动档位表（[BeltMath.SCROLL_RUNGS]）与资源包的契约。
 *
 * ## 现在的视觉链（带体已改为纯包）
 *
 * 带体不再由 CE 家具渲染：插件每格渲染一个**分段物品**
 * `create:belt_segment_<部位>_<档位>`，档位由 [BeltMath.scrollState] 决定。
 * 两边一旦漂移，插件拿到的是不存在的物品 → **静默失败**（该格没有带面，
 * 看起来像「转速变化没反应」或「带子少了一截」）。所以这里按同一张表反查：
 * 1. 分段展示物品存在，且 `model.path` 指向**该档位**的模型
 *    （物品在、模型还指 `still` 时文件全在、带面却不滚，只有查引用才抓得到）；
 * 2. 分段模型（models/block/belt/segment/{part}_{state}.json）；
 * 3. 动画贴图 + .mcmeta（textures/block/belt_scroll/{p,n}{state}.png）；
 * 4. 中段真实碰撞载体 `create:belt_cell`（空模型 + 整格碰撞，见 `每个部位` 之后的用例）。
 *
 * **中间段必须单独覆盖**：早期版本只查了 p 方向的贴图帧时长，中间段的模型没有被逐项核对，
 * 导致「中间段滚动动画消失」没被抓到。下面 `中间段每个档位的模型都引用了对应的动画贴图`
 * 直接读模型 JSON 的 textures，确保模型真的指向该档位的贴图（而不是仍指向 still 的静态图）。
 *
 * @author linmumua
 */
class BeltScrollPackContractTest {

    private fun root(): File = listOf(File(".."), File(".")).first { File(it, "craftengine").isDirectory }

    /** 传送带分段展示物品（纯包视觉逐个引用它们，档位→模型这条链的唯一来源）。 */
    private fun itemsYml(): String =
        File(root(), "craftengine/create/configuration/items/belt_segments.yml").readText(Charsets.UTF_8)

    /** 碰撞载体方块定义（`create:belt_cell`）。 */
    private fun carriersYml(): String =
        File(root(), "craftengine/create/configuration/blocks/carriers.yml").readText(Charsets.UTF_8)

    /** 内部件物品（载体对应的隐藏物品；`settings.item` 指向不存在的 id 时 CE 会报缺失）。 */
    private fun logisticsItemsYml(): String =
        File(root(), "craftengine/create/configuration/items/logistics.yml").readText(Charsets.UTF_8)

    /** 截出 `blocks:` 里某个 id 的整段（到下一个同级 id 为止）。 */
    private fun blockSection(yml: String, id: String): String {
        val start = yml.indexOf("  $id:")
        if (start < 0) return ""
        val rest = yml.substring(start)
        val next = Regex("(?m)^  create:[A-Za-z0-9_]+:$").find(rest, 1)
        return if (next == null) rest else rest.substring(0, next.range.first)
    }

    /**
     * `belt_segment_<部位>_<档位>` → 模型路径。
     *
     * 只取每个物品的第一个 `path:`（物品定义里 model 段只有一个 path）。
     */
    private fun segmentItemModels(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var cur: String? = null
        for (line in itemsYml().lineSequence()) {
            val id = Regex("^  create:(belt_segment_[A-Za-z0-9_]+):$").find(line)
            if (id != null) { cur = id.groupValues[1]; continue }
            val path = Regex("^\\s+path: (\\S+)$").find(line)
            if (path != null && cur != null) { out[cur] = path.groupValues[1]; cur = null }
        }
        return out
    }

    private fun modelsDir() = File(root(), "craftengine/create/resourcepack/assets/create/models/block/belt/segment")

    private fun texturesDir() = File(root(), "craftengine/create/resourcepack/assets/create/textures/block/belt_scroll")

    private val parts = listOf("start", "middle", "end")

    /**
     * 「有传动轴」的部位：两端（原版 `hasPulley()` 为真）+ 中段插了传动杆的格子。
     *
     * 中段传动杆是本项目 `LogisticsListener.placeMiddleShaft` 另外插的真实 `create:shaft` 方块，
     * 原版 `BeltBlockEntity.hasPulley()` 是 `PART != MIDDLE`（原版中段没有包环）。用户要求
     * 「中间的传动轴也要套和两边一样的」，所以按「有轴的中段格」单独出一族 `middle_shaft`，
     * 而不是把包环烘进所有 `middle` 变体（那样整条带每格都长包环）。
     */
    private val shaftParts = listOf("start", "middle_shaft", "end")

    /** 全部需要出「档位矩阵」的部位：三部位 + 有轴中段族。 */
    private val allParts = parts + "middle_shaft"

    /**
     * 每个「部位 × 档位」都必须有分段展示物品，并且**指向该档位的模型**。
     *
     * 为什么这是核心断言（传送带视觉已改成纯包）：带体不再是 CE 家具，插件每格渲染的是
     * `create:belt_segment_<部位>_<档位>` 这个物品。物品存在但模型仍指向 `still` 的静态图时，
     * 文件全在、物品也全在，带面却**不滚** —— 正是只查「文件存在」抓不到的失效形态。
     */
    @Test
    fun `每个部位每个档位的展示物品都指向该档位模型`() {
        val models = segmentItemModels()
        val wrong = mutableListOf<String>()
        for (part in allParts) {
            val stillItem = BeltMath.segmentItemId(part, "still")
            val stillWant = "create:block/belt/segment/${part}_still"
            if (models[stillItem] != stillWant) wrong += "$stillItem → ${models[stillItem] ?: "缺失"}（应为 $stillWant）"
            for (rung in BeltMath.SCROLL_RUNGS) {
                for (dir in listOf("p", "n")) {
                    val state = "$dir${rung.suffix}"
                    val item = BeltMath.segmentItemId(part, state)
                    val want = "create:block/belt/segment/${part}_$state"
                    if (models[item] != want) wrong += "$item → ${models[item] ?: "缺失"}（应为 $want）"
                }
            }
        }
        assertEquals(emptyList(), wrong, "分段展示物品与模型不匹配（先跑 python tools/gen_belt_scroll.py）")
    }

    @Test
    fun `每个滚动档位都有分段模型与动画贴图`() {
        val models = modelsDir()
        val textures = texturesDir()
        assertTrue(models.isDirectory, "分段模型目录不存在：${models.absolutePath}")
        assertTrue(textures.isDirectory, "滚动贴图目录不存在：${textures.absolutePath}")
        val missing = mutableListOf<String>()
        for (part in allParts) {
            for (rung in BeltMath.SCROLL_RUNGS) {
                for (dir in listOf("p", "n")) {
                    val state = "$dir${rung.suffix}"
                    if (!File(models, "${part}_$state.json").isFile) missing += "models:${part}_$state"
                    if (!File(textures, "$state.png").isFile) missing += "png:$state"
                    if (!File(textures, "$state.png.mcmeta").isFile) missing += "mcmeta:$state"
                }
            }
        }
        assertEquals(emptyList(), missing, "资源缺失（先跑 python tools/gen_belt_scroll.py）")
    }

    @Test
    fun `动画帧数与帧时长与档位表一致`() {
        // 帧数 = 16/step（平移 step 像素走完一圈），帧时长 = frameTicks：
        // 任何一边写错，实机带面速度就会与 itemSpeed 不同步。
        // **p 与 n 两个方向都查**：只查 p 会漏掉反向贴图写错的情况。
        for (rung in BeltMath.SCROLL_RUNGS) {
            for (dir in listOf("p", "n")) {
                val state = "$dir${rung.suffix}"
                val mcmeta = File(texturesDir(), "$state.png.mcmeta").readText(Charsets.UTF_8)
                assertTrue(
                    mcmeta.contains("\"frametime\": ${rung.frameTicks}"),
                    "$state 的 frametime 应为 ${rung.frameTicks}：$mcmeta",
                )
                val png = File(texturesDir(), "$state.png")
                val (w, h) = pngSize(png)
                assertEquals(16, w, "贴图宽度应为 16：${png.name}")
                assertEquals(16 * rung.frames, h, "贴图高度应为 16×帧数(${rung.frames})：${png.name}")
            }
        }
    }

    /**
     * 中间段是用户报「动画消失」的那一段，必须逐个档位确认模型真的引用了该档位的动画贴图。
     * 只查文件存在不够：模型里 textures 仍指向 `create:block/belt`（静态图）时文件全在、
     * 变体也全在，但带面就是不滚 —— 这正是只查存在性抓不到的失效形态。
     */
    @Test
    fun `中间段每个档位的模型都引用了对应的动画贴图`() {
        val models = modelsDir()
        val wrong = mutableListOf<String>()
        for (rung in BeltMath.SCROLL_RUNGS) {
            for (dir in listOf("p", "n")) {
                val state = "$dir${rung.suffix}"
                val f = File(models, "middle_$state.json")
                if (!f.isFile) { wrong += "缺模型 middle_$state"; continue }
                val json = f.readText(Charsets.UTF_8)
                val want = "create:block/belt_scroll/$state"
                if (!json.contains(want)) wrong += "middle_$state 未引用 $want"
            }
        }
        // still 变体必须指向静态贴图（不能误指向某个滚动档）
        val still = File(models, "middle_still.json").readText(Charsets.UTF_8)
        if (!still.contains("create:block/belt")) wrong += "middle_still 未引用静态贴图"
        assertEquals(emptyList(), wrong, "中间段模型贴图引用不对（先跑 python tools/gen_belt_scroll.py）")
    }

    /**
     * 传送带中段的**真实碰撞载体**必须是「客户端空模型 + 原版整格碰撞」，且不能是 shulker。
     *
     * 为什么这条取代了原来的「每个家具变体都有 interaction hitbox」：
     * 带体已经不走 CE 家具，碰撞改由 `create:belt_cell` 这个透明方块提供。
     * `interaction` 只挡建造、不参与物理（用户报的「脚底下陷」就是拿它当碰撞的结果），
     * `shulker` 又会把「真正的实体」塞进格子、挡住自己的变体切换并让客户端/服务端碰撞不一致。
     *
     * 断言的是**资源包契约**：插件侧 [BeltCollision] 只会 `place` 这个 id，
     * 资源包一旦把它改成可见模型、可窒息、可传红石或被活塞推动，实机表现就会和
     * 「一格透明但有完整碰撞的传送带」不符，而插件这边完全看不出来。
     */
    @Test
    fun `belt_cell 载体是空模型加整格碰撞且不是 shulker`() {
        val carrierId = BeltMath.CARRIER_BLOCK_ID
        // 与插件侧常量同源：资源包改了 id 而插件没改，实机就是「载体放不出来、格子没碰撞」
        assertEquals("belt_cell", carrierId, "插件侧载体 id 变了；资源包与 BeltCollision 必须同时改")
        val section = blockSection(carriersYml(), "create:$carrierId")
        assertTrue(
            section.isNotEmpty(),
            "carriers.yml 里没有 create:belt_cell —— 传送带中段就没有真实 1×1×1 碰撞（脚底下陷）",
        )
        // 碰撞来自原版完整立方体状态，模型由 transparent 清空
        assertTrue(section.contains("type: non_tintable_leaves"), "载体必须复用完整立方体的原版状态桶：$section")
        assertTrue(section.contains("transparent: true"), "载体必须清空客户端模型（否则格子上会多一块可见方块）")
        // 不窒息 / 不挡视线 / 不剔除邻面 / 不传红石：载体只是碰撞，不该有别的方块语义
        assertFalse(section.contains("is_suffocating: true"), "载体不该让玩家窒息")
        assertFalse(section.contains("is_view_blocking: true"), "载体不该挡视线")
        assertFalse(section.contains("can_occlude: true"), "载体不该剔除邻面（会吃掉传送带旁的模型面）")
        assertFalse(section.contains("is_redstone_conductor: true"), "载体不该把红石信号传过去")
        // 活塞不许搬走载体（搬走就等于凭空少一格碰撞）。BLOCK 是 IMMOVEABLE 的旧名，两者等价。
        assertTrue(
            section.contains("push_reaction: IMMOVEABLE") || section.contains("push_reaction: BLOCK"),
            "载体必须不可被活塞推动（push_reaction 应为 IMMOVEABLE/BLOCK）：$section",
        )
        assertFalse(section.contains("type: shulker"), "不得用 shulker 当碰撞（会挡住自己的变体切换）")
        // settings.item 指向的 id 必须真的存在，否则 CE 报缺失、载体放不出来
        assertTrue(
            logisticsItemsYml().contains("  create:$carrierId:"),
            "items/logistics.yml 里没有 create:belt_cell（settings.item 指向不存在的 id 时 CE 会报缺失）",
        )
    }

    /**
     * 原木包环必须真的在「有轴」的模型里，且**朝向正确：轴垂直于带走向**。
     *
     * 这几条几何断言是本轮修 bug 的核心，写清为什么是这个口径：
     * * 带模型的带环在 **YZ 平面**内 —— 顶面 y 11..13、底面 y 3..5、两端半圆包边在 z≈0 与 z≈16，
     *   两条带面都铺满 x 1..15 / z 0..16，带宽沿 X 共 14px。环绕着的辊子轴必然垂直于带环平面，
     *   即沿 **X**。上一版把轴转到了 +Z（顺着带）：原木变成一根顺着带躺的圆木、4 块板像门框
     *   立在带中间，16px 的轴还从 z=0/16 穿出并与带端包边互相穿插 —— 就是用户报的
     *   「两头两个传动件重叠错位」。
     * * 所以：**沿轴（X）必须是 12px：2..14**（比 14px 带宽每边窄 1px，原木端面从带两侧露出），
     *   而**截面（y 与 z）必须包住传动杆的 6..10**（包环是套在轴外面的）。
     *   错朝向时沿 X 只有 8px（4..12）、沿 Z 反而变成 12px，两个方向都能抓到。
     * * `Axis` 元素**不能再烘进来**：带两端格本来就有真实的 `create:shaft` 方块提供那根轴
     *   （`LogisticsListener.placeMiddleShaft`：「两端格本来就是轴格」），再烘一根就是同一格
     *   两根互相垂直的轴，正是「两个传动件重叠错位」的另一半成因。
     * * `middle` 本身（没插传动杆的格子）不该有包环；有轴的是 `middle_shaft` 族。
     */
    @Test
    fun `有轴的分段模型烘入了原木包环且朝向垂直于带走向`() {
        val models = modelsDir()
        for (part in shaftParts) {
            val json = File(models, "${part}_still.json").readText(Charsets.UTF_8)
            assertTrue("\"Pulley\"" in json, "${part}_still 模型里没有原木包环（Pulley 元素）")
            val (ylo, yhi) = elementYRange(json, "Pulley")
            val (zlo, zhi) = elementZRange(json, "Pulley")
            val (xlo, xhi) = elementXRange(json, "Pulley")
            assertTrue(yhi <= 12.0 + 1e-6, "${part} 原木包环顶面 $yhi 应 ≤ 12（低于带面 13/16）")
            assertTrue(ylo >= 4.0 - 1e-6, "${part} 原木包环底面 $ylo 应 ≥ 4（不穿到带下）")
            // 包环是套在传动杆外面的：截面（y/z）必须包住轴的 6..10
            assertTrue(
                ylo <= 6.0 && yhi >= 10.0 && zlo <= 6.0 && zhi >= 10.0,
                "${part} 原木包环截面 y $ylo..$yhi / z $zlo..$zhi 没有包住传动杆(6..10)",
            )
            // 沿轴必须是 X 方向 12px（2..14）：这条专抓「轴转到顺着带」的回归
            assertTrue(
                xlo <= 2.0 + 1e-6 && xhi >= 14.0 - 1e-6,
                "${part} 原木包环沿 X 应为 2..14（沿轴 12px、垂直于带走向），实际 x $xlo..$xhi",
            )
            assertTrue(
                zhi - zlo <= 8.0 + 1e-6,
                "${part} 原木包环沿 Z 只有 8px 才是横截面（4..12），实际 z $zlo..$zhi —— 沿 Z 12px 说明轴顺着带躺了",
            )
            assertTrue(
                "\"name\": \"Axis\"" !in json,
                "${part}_still 仍烘了 Axis 元素：两端格本来就有真实 create:shaft 方块，再烘一根就是两根互相垂直的轴",
            )
        }
        // 没插传动杆的中段格子不该有包环
        val middle = File(models, "middle_still.json").readText(Charsets.UTF_8)
        assertTrue("\"Pulley\"" !in middle, "middle_still 不应含原木包环（只有插了传动杆的 middle_shaft 才有）")
    }

    /**
     * 从模型 JSON 里取**所有**同名元素的 (from, to) 盒（用正则，避免为一个断言引入 JSON 依赖）。
     *
     * 为什么必须收集全部：原木环由 **4 块木板**拼成（左右各一块 + 上下各一块），
     * 只取第一个匹配的话 x 跨度只有 4..8，而整个环实际是 4..12。
     */
    private fun elementBoxes(json: String, name: String): List<Pair<List<Double>, List<Double>>> {
        val re = Regex(
            "\"name\"\\s*:\\s*\"$name\"[\\s\\S]{0,200}?\"from\"\\s*:\\s*\\[\\s*([-0-9.]+)\\s*,\\s*([-0-9.]+)\\s*,\\s*([-0-9.]+)\\s*\\][\\s\\S]{0,80}?\"to\"\\s*:\\s*\\[\\s*([-0-9.]+)\\s*,\\s*([-0-9.]+)\\s*,\\s*([-0-9.]+)\\s*\\]",
        )
        return re.findAll(json).map { m ->
            listOf(m.groupValues[1], m.groupValues[2], m.groupValues[3]).map(String::toDouble) to
                listOf(m.groupValues[4], m.groupValues[5], m.groupValues[6]).map(String::toDouble)
        }.toList()
    }

    /**
     * 所有同名元素在第 [axis] 轴（0=x 1=y 2=z）上的**并集**跨度。
     *
     * 并集才是这几条几何断言要的语义：「整圈包环包住传动杆」看的是 4 块板合起来的外接范围，
     * 「包环不高于带面 / 不穿到带下」看的也是整圈的上下边界。
     */
    private fun elementAxisRange(json: String, name: String, axis: Int): Pair<Double, Double> {
        val boxes = elementBoxes(json, name)
        check(boxes.isNotEmpty()) { "模型里找不到元素 $name" }
        val lo = boxes.minOf { b -> if (b.first[axis] < b.second[axis]) b.first[axis] else b.second[axis] }
        val hi = boxes.maxOf { b -> if (b.first[axis] > b.second[axis]) b.first[axis] else b.second[axis] }
        return lo to hi
    }

    private fun elementYRange(json: String, name: String): Pair<Double, Double> = elementAxisRange(json, name, 1)

    private fun elementXRange(json: String, name: String): Pair<Double, Double> = elementAxisRange(json, name, 0)

    private fun elementZRange(json: String, name: String): Pair<Double, Double> = elementAxisRange(json, name, 2)

    /** PNG 的 IHDR 宽高。 */
    private fun pngSize(f: File): Pair<Int, Int> {
        val bytes = f.readBytes()
        fun int(at: Int) = ((bytes[at].toInt() and 0xFF) shl 24) or ((bytes[at + 1].toInt() and 0xFF) shl 16) or
            ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)
        return int(16) to int(20)
    }
}
