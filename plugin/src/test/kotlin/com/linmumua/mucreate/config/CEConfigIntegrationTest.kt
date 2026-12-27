package com.linmumua.mucreate.config

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.DisplayName
import java.nio.file.Path
import kotlin.io.path.*

/**
 * CE 配置集成测试：验证 items/blocks/furniture 的 YAML 配置自洽性
 *
 * 测试范围：
 * - 所有家具物品的模型路径存在
 * - ground 变体的 translation.y 让模型底面不低于地面
 * - wall/ceiling 变体配置正确（hand_crank）
 * - 关键家具（ochrum_pillar, hand_crank）的完整配置
 */
@DisplayName("CE 配置集成测试")
class CEConfigIntegrationTest {

    private val projectRoot = Path("").toAbsolutePath().parent
    private val configRoot = projectRoot.resolve("craftengine/create/configuration")
    private val assetsRoot = projectRoot.resolve("craftengine/create/resourcepack/assets/create")

    @Test
    @DisplayName("ochrum_pillar 配置完整且 translation 正确")
    fun testOchrumPillarConfig() {
        // 验证物品配置
        val itemsYaml = configRoot.resolve("items/generated.yml")
        assertTrue(itemsYaml.exists(), "items/generated.yml 应该存在")
        val itemsContent = itemsYaml.readText()
        assertTrue(itemsContent.contains("create:ochrum_pillar:"), "应该包含 ochrum_pillar 物品")
        assertTrue(itemsContent.contains("path: create:block/ochrum_pillar"), "应该引用正确模型路径")
        assertTrue(itemsContent.contains("furniture: create:ochrum_pillar"), "应该绑定家具")

        // 验证家具配置
        val furnitureYaml = configRoot.resolve("furniture/generated.yml")
        assertTrue(furnitureYaml.exists(), "furniture/generated.yml 应该存在")
        val furnitureContent = furnitureYaml.readText()
        
        // 提取 ochrum_pillar 的 translation 值
        val translationRegex = Regex("""create:ochrum_pillar:[\s\S]*?translation:\s*([\d.,-]+)""")
        val match = translationRegex.find(furnitureContent)
        assertNotNull(match, "应该找到 ochrum_pillar 的 translation")
        
        val translation = match!!.groupValues[1]
        val (tx, ty, tz) = translation.split(",").map { it.trim().toDouble() }
        
        // 验证 y 轴偏移（ochrum_pillar 是完整方块，底面应该在 y=0）
        // translation.y 应该让模型底面贴地：(minY-8)/16 + ty = 0
        // 对于完整方块 minY=0，所以 ty = 8/16 = 0.5
        assertEquals(0.5, ty, 0.01, "ochrum_pillar translation.y 应该是 0.5（让底面贴地）")

        // 验证模型文件存在
        val modelPath = assetsRoot.resolve("models/block/ochrum_pillar.json")
        assertTrue(modelPath.exists(), "ochrum_pillar 模型文件应该存在")
    }

    @Test
    @DisplayName("hand_crank 支持 ground/wall/ceiling 三种放置")
    fun testHandCrankVariants() {
        val yaml = configRoot.resolve("furniture/hand_crank.yml")
        assertTrue(yaml.exists(), "hand_crank.yml 应该存在")
        val content = yaml.readText()

        // 验证三种变体都存在
        assertTrue(content.contains("variants:"), "应该声明 variants")
        assertTrue(content.contains("ground:"), "应该有 ground 变体")
        assertTrue(content.contains("wall:"), "应该有 wall 变体")
        assertTrue(content.contains("ceiling:"), "应该有 ceiling 变体")

        // 曲柄整只都在转（模型 的 spin 骨骼里有轴、连接件、摇臂、握把），
        // CE 家具若再放 item_display 就是"一只不转 + 一只转"的重影 —— 家具只留碰撞箱。
        // 按行判断真实配置项（注释里会提到 item_display，不能整文件搜子串）
        assertTrue(content.lines().none { it.trim().startsWith("- type: item_display") },
            "hand_crank 家具不能再放 item_display（与 模型 重影）")

        // 原先断言在 CE 元素上的姿态（+Z 对接端：ground X+90 朝下、wall Y180 朝回墙面、ceiling X-90 朝上）
        // 现在由放置预览的回退姿态承担：没有元素可读时，预览用手持物品模型按这份姿态摆。
        // 姿态错了的后果与原来一样：预览里曲柄横躺、偏到格子一边，和放下去之后 模型 的曲柄对不上。
        val v = com.linmumua.mucreate.placement.FurnitureVisuals
        val ground = v.rotorElement("hand_crank", "ground")!!
        assertEquals(listOf(90f, 0f, 0f), listOf(ground.rx, ground.ry, ground.rz), "ground：对接端要朝下贴地")
        assertEquals(listOf(0f, 0.5f, 0f), listOf(ground.tx, ground.ty, ground.tz), "ground：模型中心在格心（原点在格底面）")
        val wall = v.rotorElement("hand_crank", "wall")!!
        assertEquals(listOf(0f, 180f, 0f), listOf(wall.rx, wall.ry, wall.rz), "wall：对接端要朝回墙面")
        assertEquals(listOf(0.0, 0.0, 0.5), listOf(wall.px, wall.py, wall.pz), "wall：模型中心推到格心（原点在墙面上）")
        val ceiling = v.rotorElement("hand_crank", "ceiling")!!
        assertEquals(listOf(-90f, 0f, 0f), listOf(ceiling.rx, ceiling.ry, ceiling.rz), "ceiling：对接端要朝上贴顶")
        assertEquals(listOf(0.0, -0.5, 0.0), listOf(ceiling.px, ceiling.py, ceiling.pz), "ceiling：模型中心在格心（原点在格顶面）")

        // 不允许再出现按包围盒算出来的偏心 translation（曲柄的轴在 x=8,y=8，偏移只会把轴挤偏）
        assertTrue(!content.contains("0.125,0.1875,-0.094"), "ground 不应再带偏心 translation")
    }

    @Test
    @DisplayName("家具 ground 变体的 translation 让底面不低于地面，且配置无悬空引用/重复身份")
    fun testAllFurnitureGroundAlignment() {
        val furnitureYaml = configRoot.resolve("furniture/generated.yml")
        assertTrue(furnitureYaml.exists(), "furniture/generated.yml 应该存在")

        val content = furnitureYaml.readText()

        // 提取所有 furniture ID 和对应的 translation
        val furnitureRegex = Regex("""(create:\w+):[\s\S]*?ground:[\s\S]*?translation:\s*([\d.,-]+)""")
        val matches = furnitureRegex.findAll(content).toList()

        assertTrue(matches.isNotEmpty(), "应该找到至少一个带 ground 变体的家具")

        var checkedCount = 0
        val outliers = mutableListOf<String>()
        for (match in matches) {
            val furnitureId = match.groupValues[1]
            val translation = match.groupValues[2]

            val parts = translation.split(",").map { it.trim() }
            if (parts.size != 3) continue

            val ty = parts[1].toDoubleOrNull() ?: continue
            checkedCount++

            // translation.y 应该 >= 0（让底面不低于地面）
            // 放宽上限到 1.5（因为像 table_cloth 这样的薄片模型会有更大偏移）
            if (ty < -0.01) {
                outliers.add("$furnitureId: y=$ty（过小）")
            }
            if (ty > 1.5) {
                outliers.add("$furnitureId: y=$ty（过大）")
            }
        }

        // 这里**不再用「家具数量 > 200」这类阈值**代表正确性：数量会随目录收口正常变化
        // （第 18 轮把 16 色风帆从家具改成真实方块，家具数从 274 降到 258），
        // 用阈值挡只会逼人把 200 改成 100 求一个假绿。真正要守的是几何不变量：
        assertTrue(checkedCount > 0, "应该至少检查到一个家具的 ground translation")
        assertTrue(outliers.isEmpty(), "发现异常偏移：${outliers.joinToString("; ")}")
        println("✓ 检查了 $checkedCount 个家具的 ground translation")
    }

    @Test
    @DisplayName("物品的 furniture/block 引用全部可解析，且同 id 不重复注册")
    fun testCatalogReferencesResolve() {
        // 收集所有配置文件里 items / furniture / blocks 三段各自定义的 id
        val files = configRoot.toFile().walkTopDown().filter { it.extension == "yml" }.toList()
        val defined = mutableMapOf<String, MutableSet<String>>(
            "items" to mutableSetOf(), "furniture" to mutableSetOf(), "blocks" to mutableSetOf()
        )
        val sectionHeader = Regex("""^(items|furniture|blocks):\s*$""")
        val entry = Regex("""^ {2}(create:\w+):\s*$""")

        for (f in files) {
            var section: String? = null
            for (line in f.readLines()) {
                sectionHeader.find(line)?.let { section = it.groupValues[1]; return@let }
                val m = entry.find(line)
                if (m != null && section != null) {
                    defined.getValue(section!!).add(m.groupValues[1])
                }
            }
        }

        // 1) 两阶段迁移不变量（A4 实测结论）：
        //    旧世界的帆是 CE **家具实体**。furniture 段一旦没有这些 id，CE 无法解析旧实体，
        //    迁移不可执行。因此阶段 1 必须**保留**这些家具定义（furniture/legacy_sail_compat.yml），
        //    且其 loot 必须指向现在的新方块物品 —— 拆旧帆掉新帆，才算无损。
        //    阶段 2 的撤销动作 = 删除那个兼容文件（由 A12 的 release 门禁在存量归零后执行）。
        //
        //    注意：这里**刻意不做「全局 furniture ∩ blocks 必须为空」**的断言。
        //    本包对 46 个传动件都保留了 furniture 定义，只为旧锚点能加载（见
        //    furniture/components.yml 的 DEPRECATED 说明）；本轮的帆沿用同一模式。
        val sailsAndCell = (listOf(
            "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink",
            "gray", "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black"
        ).map { "create:${it}_sail" } + "create:sail_frame")
        val notBlocks = sailsAndCell.filter { it !in defined.getValue("blocks") }
        assertTrue(notBlocks.isEmpty(), "帆/帆框必须先有方块形态（新放置目标）：$notBlocks")
        val notFurniture = sailsAndCell.filter { it !in defined.getValue("furniture") }
        assertTrue(notFurniture.isEmpty(),
            "帆/帆框的旧家具定义必须保留，否则 CE 解析不了旧实体、迁移不可执行：$notFurniture")

        // 兼容层的 loot 必须指向新物品（否则拆旧帆会掉旧东西或掉空，就不是无损迁移）
        val compat = configRoot.resolve("furniture/legacy_sail_compat.yml")
        assertTrue(compat.exists(), "furniture/legacy_sail_compat.yml 应该存在（阶段 1 兼容层）")
        val compatText = compat.readText()
        for (s in sailsAndCell) {
            assertTrue(compatText.contains("item: $s"),
                "兼容层 $s 的 loot/settings 必须指向 create 物品 id，保证拆旧掉新")
        }
        assertTrue(compatText.contains("阶段 2") || compatText.contains("撤销"),
            "兼容层必须写明撤销条件（阶段 2 删除本文件）")

        // 物品侧必须已经切到 block_item：否则新放置仍会走家具路径，兼容层就永久赖着不走
        val sailItems = configRoot.resolve("items/decoration.yml").readText() +
            configRoot.resolve("items/kinetic.yml").readText()
        for (s in sailsAndCell) {
            val short = s.substringAfter(':')
            assertTrue(!sailItems.contains("furniture: $s"),
                "$short 的物品不得再绑定 furniture_item（新放置必须是方块）")
            assertTrue(sailItems.contains("block: $s"),
                "$short 的物品必须绑定到对应方块")
        }

        // 2) 物品侧的 furniture: / block: 指引必须都能解析
        val dangling = mutableListOf<String>()
        val furnitureKey = Regex("""^\s+furniture:\s*(create:\w+)\s*$""")
        val blockKey = Regex("""^\s+block:\s*(create:\w+)\s*$""")
        for (f in files) {
            for (line in f.readLines()) {
                furnitureKey.find(line)?.let { m ->
                    val id = m.groupValues[1]
                    if (id !in defined.getValue("furniture")) dangling += "$id（家具缺失，见 ${f.name}）"
                }
                blockKey.find(line)?.let { m ->
                    val id = m.groupValues[1]
                    if (id !in defined.getValue("blocks")) dangling += "$id（方块缺失，见 ${f.name}）"
                }
            }
        }
        assertTrue(dangling.isEmpty(), "发现悬空引用：${dangling.joinToString("; ")}")
    }

    @Test
    @DisplayName("业务集合完整：4 类各 16 色家具在册，16 色帆与传送带载体是方块")
    fun testBusinessSets() {
        val files = configRoot.toFile().walkTopDown().filter { it.extension == "yml" }.toList()
        val furniture = mutableSetOf<String>()
        val blocks = mutableSetOf<String>()
        val sectionHeader = Regex("""^(items|furniture|blocks):\s*$""")
        val entry = Regex("""^ {2}(create:\w+):\s*$""")
        for (f in files) {
            var section: String? = null
            for (line in f.readLines()) {
                sectionHeader.find(line)?.let { section = it.groupValues[1]; return@let }
                val m = entry.find(line) ?: continue
                when (section) {
                    "furniture" -> furniture.add(m.groupValues[1])
                    "blocks" -> blocks.add(m.groupValues[1])
                }
            }
        }

        val colors = listOf(
            "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink",
            "gray", "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black"
        )
        // 真正的家具（保留项）：座椅 / 桌面 / 工具箱 / 邮箱各 16 色
        for (suffix in listOf("_seat", "_table_cloth", "_toolbox", "_postbox")) {
            val missing = colors.map { "create:$it$suffix" }.filter { it !in furniture }
            assertTrue(missing.isEmpty(), "家具集合不完整，缺：$missing")
        }

        // 已有机械功能件必须在册（不靠 GearType 枚举，靠配置真实存在）
        val machines = listOf(
            "create:cogwheel", "create:large_cogwheel", "create:shaft",
            "create:gearbox", "create:hand_crank", "create:millstone",
            "create:mechanical_press", "create:basin", "create:blaze_burner",
            "create:mechanical_arm", "create:depot", "create:chute"
        )
        val missingMachines = machines.filter { it !in furniture && it !in blocks }
        assertTrue(missingMachines.isEmpty(), "机械功能件缺失：$missingMachines")

        // 两阶段迁移：16 色帆与帆框现在**同时**存在两种形态
        //   blocks（新放置目标）+ furniture（旧实体兼容层，见 legacy_sail_compat.yml）
        val sails = colors.map { "create:${it}_sail" } + "create:sail_frame"
        for (s in sails) {
            assertTrue(s in blocks, "$s 必须有方块形态（六态透明载体）")
            assertTrue(s in furniture, "$s 的旧家具定义必须保留，否则旧实体无法解析、迁移不可执行")
        }
        assertTrue("create:belt_cell" in blocks, "create:belt_cell 应作为传送带碰撞载体存在")
        assertTrue("create:belt_cell" !in furniture, "belt_cell 是纯载体，不应有家具定义")

        // 座椅 / 工具箱 / 邮箱：新方块身份 + 旧家具两阶段兼容（48 条）
        val carriers = listOf("_seat", "_toolbox", "_postbox").flatMap { suffix ->
            colors.map { "create:$it$suffix" }
        }
        val noBlock = carriers.filter { it !in blocks }
        assertTrue(noBlock.isEmpty(), "座椅/工具箱/邮箱必须有透明整格方块身份：$noBlock")
        val noCompat = carriers.filter { it !in furniture }
        assertTrue(noCompat.isEmpty(),
            "座椅/工具箱/邮箱的旧家具定义必须保留，否则旧实体无法解析：$noCompat")

        // 桌布：**必须零碰撞，且不得配整格方块**
        val cloths = colors.map { "create:${it}_table_cloth" } +
            listOf("create:andesite_table_cloth", "create:brass_table_cloth", "create:copper_table_cloth")
        val clothBlocks = cloths.filter { it in blocks }
        assertTrue(clothBlocks.isEmpty(),
            "桌布必须零碰撞，不能配置成整格方块（应走插件射线托管）：$clothBlocks")
        val clothText = configRoot.resolve("furniture/generated.yml").readText() +
            configRoot.resolve("furniture/legacy_carrier_compat.yml").let {
                if (it.exists()) it.readText() else ""
            }
        for (c in cloths) {
            val seg = Regex(Regex.escape(c) + """:[\s\S]*?(?=\n {2}create:|\Z)""").find(clothText)?.value
            assertNotNull(seg, "$c 的家具定义应该存在")
            assertTrue(seg!!.contains("type: interaction"),
                "$c 的碰撞箱必须是 interaction（零硬碰撞），不得是 shulker")
            assertTrue(!seg.contains("type: shulker"), "$c 不得使用 shulker 硬碰撞")
        }
        assertTrue("create:vertical_gearbox" !in blocks,
            "vertical_gearbox 只是物品（同一 gearbox 方块的 X/Z 轴形态），不应单独注册方块")
    }

    @Test
    @DisplayName("碰撞载体配置：belt_cell 整格不透明碰撞关闭，帆六态绑定固定原版状态且透明")
    fun testCarrierBlocks() {
        val carriers = configRoot.resolve("blocks/carriers.yml")
        assertTrue(carriers.exists(), "blocks/carriers.yml 应该存在")
        val text = carriers.readText()

        // belt_cell：整格碰撞载体，四个「不该有副作用」的开关必须显式关掉
        val beltCell = Regex("""create:belt_cell:[\s\S]*?(?=\n {2}create:|\z)""").find(text)
        assertNotNull(beltCell, "应该存在 create:belt_cell")
        val bc = beltCell!!.value
        assertTrue(bc.contains("transparent: true"), "belt_cell 必须 transparent: true（模型置空、碰撞保留）")
        assertTrue(bc.contains("is_suffocating: false"), "belt_cell 不能窒息")
        assertTrue(bc.contains("is_view_blocking: false"), "belt_cell 不能挡视线")
        assertTrue(bc.contains("can_occlude: false"), "belt_cell 不能剔除邻面")
        assertTrue(bc.contains("is_redstone_conductor: false"), "belt_cell 不能传导红石")

        // 帆：六态 normal + 六条固定原版状态，逐条核对（AABB 就来自这些状态）
        val expected = mapOf(
            "up" to "minecraft:iron_trapdoor[facing=north,half=bottom,open=false,powered=true,waterlogged=false]",
            "down" to "minecraft:iron_trapdoor[facing=north,half=top,open=false,powered=true,waterlogged=false]",
            "north" to "minecraft:iron_trapdoor[facing=north,half=bottom,open=true,powered=false,waterlogged=false]",
            "south" to "minecraft:iron_trapdoor[facing=south,half=bottom,open=true,powered=false,waterlogged=false]",
            "west" to "minecraft:iron_trapdoor[facing=west,half=bottom,open=true,powered=false,waterlogged=false]",
            "east" to "minecraft:iron_trapdoor[facing=east,half=bottom,open=true,powered=false,waterlogged=false]"
        )
        val whiteSail = Regex("""create:white_sail:[\s\S]*?(?=\n {2}create:|\z)""").find(text)?.value
        assertNotNull(whiteSail, "应该存在 create:white_sail")
        for ((state, vanilla) in expected) {
            assertTrue(whiteSail!!.contains(vanilla),
                "白帆 $state 态必须绑定 $vanilla（真实薄板碰撞来自这里）")
        }
        assertTrue(whiteSail!!.contains("values:"), "帆的 normal 应该是限定取值的方向属性")
        // 六态外观必须全部透明，否则会和包显示叠出两套几何
        val sailAppearances = Regex("""state: 'minecraft:iron_trapdoor""").findAll(text).count()
        assertEquals(102, sailAppearances, "17 件载体（16 色帆 + 帆框）× 6 态 = 102 条固定原版状态绑定")
        // 只数真正生效的配置行（文件头注释里也会出现这个词，不能整文件数子串）
        // 帆类每个「外观」各占一行：belt_cell 1 行 + 17 件 × 6 态 = 103 行；
        // 另有 48 个座椅/工具箱/邮箱整格载体各 1 行，以及本批 5 台机械件载体各 1 行 → 合计 156。
        val transparentCount = text.lines().count { it.trim() == "transparent: true" }
        assertEquals(156, transparentCount,
            "透明外观行数应为 156（belt_cell 1 + 帆类 17×6 + 座椅类 48 + 机械件 5）")
    }

    @Test
    @DisplayName("桌布：无方块、无 furniture_item 新放置行为（右键只归插件托管）")
    fun testTableClothIsPluginHostedOnly() {
        val itemsText = configRoot.resolve("items/logistics_items.yml").readText()
        val colors = listOf(
            "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink",
            "gray", "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black"
        )
        val cloths = colors.map { "create:${it}_table_cloth" } +
            listOf("create:andesite_table_cloth", "create:brass_table_cloth", "create:copper_table_cloth")

        // 逐条取条目片段（从 `  create:<id>:` 到下一个同级条目）
        fun segment(text: String, id: String): String? =
            Regex(Regex.escape(id) + """:[\s\S]*?(?=\n {2}create:|\Z)""").find(text)?.value

        for (c in cloths) {
            val seg = segment(itemsText, c)
            assertNotNull(seg, "桌布物品 $c 应存在")
            // 1) 不得再有 furniture_item 新放置行为：否则右键仍由 CE 摆出带根的家具
            assertTrue(!seg!!.contains("type: furniture_item"),
                "$c 不得带 furniture_item（新放置必须只由 preserve 托管，不能再造 CE 家具根）")
            assertTrue(!seg.contains("furniture: $c"),
                "$c 不得再绑定同名家具定义")
            // 2) 也不得改成方块引用：桌布要求零碰撞，CE 无法表达"有方块但零 AABB"
            assertTrue(!seg.contains("type: block_item"),
                "$c 不得改成 block_item（零碰撞家具不能配方块）")
            assertTrue(!seg.contains("block: $c"), "$c 不得出现 block 引用")
            // 3) 但不能为了"去行为"把物品做没：外观/图标必须保留
            assertTrue(seg.contains("material:"), "$c 仍须是普通自定义物品（保留 material）")
            assertTrue(seg.contains("path: create:block/table_cloth/item"),
                "$c 必须保留原模型作为物品图标（外观不变）")
        }

        // 4) 旧家具定义必须保留（可信迁移兼容，不删旧存量身份）
        val furnText = configRoot.resolve("furniture/generated.yml").readText()
        for (c in cloths) {
            assertTrue(segment(furnText, c) != null,
                "$c 的旧家具定义必须保留，否则旧存量实体无法解析、迁移不可执行")
        }

        // 5) 桌布不得出现在载体方块里（零碰撞、无方块）
        val carriersText = configRoot.resolve("blocks/carriers.yml").readText()
        for (c in cloths) {
            assertTrue(segment(carriersText, c) == null, "$c 不得被配成方块载体")
        }

        // 6) 配方必须仍在（去行为不能顺手把合成路径删掉）
        val recipesText = configRoot.resolve("recipes/crafting.yml").readText()
        val withRecipe = cloths.count { recipesText.contains("result: { id: $it,") }
        assertTrue(withRecipe > 0, "桌布的合成配方应至少保留若干条（实际 $withRecipe）")
    }

    @Test
    @DisplayName("第二批 17 项零碰撞装饰：无 furniture_item、无方块、旧家具定义仍在，copycat_bars 不受影响")
    fun testWindowAndBarsArePluginHostedOnly() {
        val text = configRoot.resolve("items/decoration.yml").readText()
        val colors14 = listOf(
            "acacia", "bamboo", "birch", "cherry", "crimson", "dark_oak",
            "industrial_iron", "jungle", "mangrove", "oak", "ornate_iron",
            "spruce", "warped", "weathered_iron"
        )
        // 显式集合（不用后缀匹配：`*_bars` 里混着 copycat_bars，必须排除）
        val batch = colors14.map { "create:${it}_window" } +
            listOf("create:andesite_bars", "create:brass_bars", "create:copper_bars")
        assertEquals(17, batch.size, "本批必须是 14 窗 + 3 栏杆 = 17 项")

        fun segment(src: String, id: String): String? =
            Regex(Regex.escape(id) + """:[\s\S]*?(?=\n {2}create:|\Z)""").find(src)?.value

        for (id in batch) {
            val seg = segment(text, id)
            assertNotNull(seg, "$id 物品应存在")
            assertTrue(!seg!!.contains("type: furniture_item"),
                "$id 不得带 furniture_item（否则右键仍由 CE 造真实家具根）")
            assertTrue(!seg.contains("furniture: $id"), "$id 不得再绑定同名家具定义")
            assertTrue(!seg.contains("type: block_item"),
                "$id 必须零碰撞，不得改成方块物品")
            assertTrue(!seg.contains("block: $id"), "$id 不得出现 block 引用")
            assertTrue(seg.contains("material:"), "$id 仍须是普通自定义物品")
            assertTrue(seg.contains("path: create:block/"),
                "$id 必须保留原模型作为图标（外观不变）")
        }

        // 排除项必须保持原样：copycat_bars 仍走家具（它是复制外观工具件）
        val copy = segment(text, "create:copycat_bars")
        assertNotNull(copy, "copycat_bars 应存在")
        assertTrue(copy!!.contains("type: furniture_item"),
            "copycat_bars 必须保持 furniture_item（本轮明确排除，后缀匹配会误伤）")

        // 旧家具定义必须保留（旧世界存量仍需可解析，两阶段同样适用）
        val furnText = configRoot.resolve("furniture/generated.yml").readText()
        val missingFurn = batch.filter { segment(furnText, it) == null }
        assertTrue(missingFurn.isEmpty(),
            "这 17 条的旧家具定义必须保留在 generated.yml（删了 CE 解析不了旧实体）：$missingFurn")

        // 不得被配成方块载体（零碰撞不能变隐形地板）
        val carriersText = configRoot.resolve("blocks/carriers.yml").readText()
        val asBlock = batch.filter { segment(carriersText, it) != null }
        assertTrue(asBlock.isEmpty(), "零碰撞装饰不得配整格方块：$asBlock")
    }

    @Test
    @DisplayName("机械件 5 台：新载体方块 + 物品 block_item + 旧家具定义保留（同 id 双注册）")
    fun testMachineCarriers() {
        val ids = listOf(
            "create:basin", "create:blaze_burner", "create:chute",
            "create:depot", "create:mechanical_arm"
        )

        // 1) 载体方块必须存在，且是既有透明整格范式、无朝向属性
        val carriersText = configRoot.resolve("blocks/carriers.yml").readText()
        fun segment(src: String, id: String): String? =
            Regex(Regex.escape(id) + """:[\s\S]*?(?=\n {2}create:|\Z)""").find(src)?.value

        // 机械臂是唯一**不共用 transparent 桶**的一台（固定前态，见 carriers.yml 机械件段说明）。
        // 其余 4 台继续走 auto_state 共享桶。
        val autoBucketIds = listOf("create:basin", "create:blaze_burner", "create:chute", "create:depot")
        val fixedStateIds = listOf("create:mechanical_arm")

        for (id in ids) {
            val seg = segment(carriersText, id)
            assertNotNull(seg, "$id 必须有载体方块定义（Kotlin 侧用 CraftEngineBlocks.byId 探测）")
            assertTrue(seg!!.contains("transparent: true"), "$id 必须清空客户端模型（视觉由包显示承担）")
            // 四个副作用开关 + 活塞不可推
            for (need in listOf("is_suffocating: false", "is_view_blocking: false",
                                "can_occlude: false", "is_redstone_conductor: false",
                                "push_reaction: IMMOVEABLE")) {
                assertTrue(seg.contains(need), "$id 载体必须包含 $need")
            }
            // 不承载朝向：无 properties，避免状态爆炸
            assertTrue(!seg.contains("properties:"),
                "$id 载体不得声明 properties（朝向由插件侧持久化）")
            // loot 指向自身
            assertTrue(seg.contains("template: default:loot_table/self"),
                "$id 掉落应为 default:loot_table/self")
            assertTrue(seg.contains("item: $id"), "$id 的 settings.item 必须指向自身物品")
            // 不重复给光照（blaze_burner 亮度由包侧锁 15/15）
            assertTrue(!seg.contains("luminance:"), "$id 不应在配置里再加 luminance")
        }

        // 1a) 4 台仍占用共享透明桶（同一 type + 同一 id = 同一个原版状态，不新增占用）
        for (id in autoBucketIds) {
            val seg = segment(carriersText, id)!!
            assertTrue(seg.contains("type: non_tintable_leaves"),
                "$id 必须沿用 non_tintable_leaves 状态桶（不新增原版状态占用）")
            assertTrue(seg.contains("id: transparent"), "$id 必须与既有载体共用 transparent 桶")
        }

        // 1b) 机械臂改用**明确固定完整 state**，且不得再出现在 auto 桶里。
        //     为什么：auto 桶按 cacheId 共享同一状态；若臂也占用同一个状态，CE 会把该候选标记 used，
        //     共享桶在 processPendingAllocations 第二轮被迫重分配并改写缓存（已由 26.8.2 反编译核实）。
        //     固定态选一个「缓存未占用、且是 mappings 里的前态」的原版状态：前态本就被重定向、
        //     客户端见不到，借它挂空模型不损失真实渲染。
        for (id in fixedStateIds) {
            val seg = segment(carriersText, id)!!
            // 用「键行」而不是裸子串：注释里会解释为什么不走 auto_state，裸子串会误判
            assertTrue(!Regex("(?m)^\\s*auto_state\\s*:").containsMatchIn(seg),
                "$id 不得再用 auto_state（否则会抢占共享桶的候选状态）")
            val fixed = Regex("""state: '(minecraft:[^']+)'""").find(seg)?.groupValues?.get(1)
            assertNotNull(fixed, "$id 必须写死一个具体的原版方块状态串")
            assertEquals("minecraft:cherry_leaves[distance=7,persistent=false,waterlogged=false]", fixed,
                "$id 的固定状态必须与已核实（缓存未占用 + mappings 末位前态）的那一个一致")
            // 必须是完整立方体碰撞的树叶族，且非染色、不涉水
            assertTrue(fixed!!.startsWith("minecraft:cherry_leaves["), "$id 固定态应取非染色树叶")
            assertTrue(fixed.contains("waterlogged=false"), "$id 固定态不得是含水状态")
            assertTrue(fixed.contains("persistent=false"), "$id 固定态必须是 mappings 的前态（非 target）")
        }

        // 2) 物品绑定必须是 block_item，且 material/data/model 保留
        val itemFiles = listOf(
            "items/processing.yml", "items/blaze_burner.yml",
            "items/logistics_items.yml", "items/misc.yml"
        ).map { configRoot.resolve(it) }
        val itemText = itemFiles.joinToString("\n") { it.readText() }
        for (id in ids) {
            val seg = segment(itemText, id)
            assertNotNull(seg, "$id 物品定义应存在")
            assertTrue(seg!!.contains("type: block_item"), "$id 物品必须改为 block_item")
            assertTrue(seg.contains("block: $id"), "$id 物品必须绑定同名方块")
            assertTrue(!seg.contains("type: furniture_item"), "$id 不得再是 furniture_item")
            assertTrue(!seg.contains("furniture: $id"), "$id 不得再绑定家具定义")
            for (need in listOf("material:", "item_name:", "model:")) {
                assertTrue(seg.contains(need), "$id 必须保留 $need（外观/数据不改）")
            }
        }

        // 3) 旧家具定义必须原样保留（两阶段：删了旧 CE 根解析不了）
        val generatedText = configRoot.resolve("furniture/generated.yml").readText()
        for (id in listOf("create:basin", "create:chute", "create:depot", "create:mechanical_arm")) {
            assertTrue(segment(generatedText, id) != null,
                "$id 的旧家具定义必须原地保留在 furniture/generated.yml")
        }
        // blaze_burner 的家具定义在 blocks/blaze_burner.yml，且顶层键是 furniture（不是 blocks）
        val bbText = configRoot.resolve("blocks/blaze_burner.yml").readText()
        assertTrue(bbText.lines().any { it.trim() == "furniture:" },
            "blocks/blaze_burner.yml 的顶层键应为 furniture（文件目录≠资源类型）")
        assertTrue(segment(bbText, "create:blaze_burner") != null,
            "create:blaze_burner 的旧家具定义必须原地保留")
    }

    @Test
    @DisplayName("关键模型文件存在")
    fun testCriticalModelsExist() {
        // 只验证确实存在的模型文件
        val modelsDir = assetsRoot.resolve("models/block")
        assertTrue(modelsDir.exists(), "models/block 目录应该存在")
        
        val modelFiles = modelsDir.toFile().listFiles()
        assertNotNull(modelFiles, "应该能列出模型文件")
        assertTrue(modelFiles!!.isNotEmpty(), "models/block 应该包含模型文件")
        
        // 验证至少有齿轮和轴相关的模型
        val fileNames = modelFiles.map { it.name }
        val hasCogwheel = fileNames.any { it.contains("cogwheel") }
        val hasShaft = fileNames.any { it.contains("shaft") }
        
        assertTrue(hasCogwheel, "应该包含 cogwheel 相关模型")
        assertTrue(hasShaft, "应该包含 shaft 相关模型")
    }

    @Test
    @DisplayName("验证配置文件 YAML 格式正确")
    fun testYamlSyntax() {
        val yamlFiles = listOf(
            "items/generated.yml",
            "items/components.yml",
            "items/decoration.yml",
            "items/logistics.yml",
            "furniture/generated.yml",
            "furniture/components.yml",
            "furniture/hand_crank.yml",
            "blocks/generated.yml",
            "blocks/components.yml",
            "blocks/carriers.yml",
            "categories.yml",
            "categories_generated.yml",
            "recipes/crafting.yml"
        )

        for (yamlPath in yamlFiles) {
            val file = configRoot.resolve(yamlPath)
            assertTrue(file.exists(), "$yamlPath 应该存在")
            
            // 简单验证：文件不为空且包含基本结构
            val content = file.readText()
            assertTrue(content.isNotBlank(), "$yamlPath 不应该为空")
            
            // 验证缩进一致性（YAML 对缩进敏感）
            val lines = content.lines()
            val indentedLines = lines.filter { it.isNotBlank() && it.startsWith(" ") }
            assertTrue(indentedLines.isNotEmpty(), "$yamlPath 应该有缩进内容")
        }
    }

    @Test
    @DisplayName("验证 lang 键完整性")
    fun testLangKeys() {
        val langYaml = configRoot.resolve("lang_generated.yml")
        assertTrue(langYaml.exists(), "lang_generated.yml 应该存在")
        
        val content = langYaml.readText()
        
        // 验证文件不为空且包含 YAML 结构
        assertTrue(content.isNotBlank(), "lang_generated.yml 不应该为空")
        
        // 验证是否包含 item.create. 或 block.create. 这样的键
        // （实际生成的内容可能为空或只有注释）
        val hasLangKeys = content.contains("item.create.") || content.contains("block.create.") || content.startsWith("#")
        assertTrue(hasLangKeys, "lang_generated.yml 应该包含 lang 键或生成注释")
    }

    // ------------------------------------------------------------------ 第十九轮：取放点边框资源

    private val armmodeModels = assetsRoot.resolve("models/block/armmode")
    private val armmodeTextures = assetsRoot.resolve("textures/block")

    /**
     * 取放点边框模型：**一个 0..16 的满立方体，六面齐全**。
     *
     * 为什么这么死板：展示侧（ArmPointFeature）固定 `display_transform: NONE`，
     * 再用 `Transformation.scale = 目标 AABB 尺寸` 把 16px 立方体拉成真实大小。
     * 只有「满立方体 + 整张图铺满每个面」才能保证缩放后边框等宽、四角不破；
     * 薄片会在竖直方向被压没，12 根细棒会被缩放加粗并在转角露缝。
     * 六面必须**全部显式**给出（含 up/down）：缺面时客户端 culling 会把边框吃掉。
     */
    @Test
    @DisplayName("取放点边框模型：单盒 0..16 满立方体 + 六面齐全")
    fun testArmPointFrameModel() {
        for (name in listOf("point_input", "point_output")) {
            val f = armmodeModels.resolve("$name.json")
            assertTrue(f.exists(), "$name.json 应该存在（CE 物品 create:armmode_$name 的模型）")
            // 真解析 JSON（JSON 是 YAML 子集，统一走 SnakeYAML），不再用字符串正则断言几何
            val model = parseJsonObject(f.readText(), "$name.json")

            // 只有一个元素（不是 12 条细棒，也不是薄片）
            val elements = model["elements"] as? List<*>
            assertNotNull(elements, "$name 必须有 elements")
            assertEquals(1, elements!!.size, "$name 必须只有一个 element（单盒边框，禁止 12 条细棒）")
            val element = elements[0] as Map<*, *>

            // 从 0,0,0 到 16,16,16 —— 满立方体，边长恰好 1 格
            assertEquals(listOf(0.0, 0.0, 0.0), doubles(element["from"]), "$name 的 from 必须是 0,0,0")
            assertEquals(listOf(16.0, 16.0, 16.0), doubles(element["to"]), "$name 的 to 必须是 16,16,16（满立方体）")

            // 六面齐全（缺 up/down 会让 culling 吃掉上下边框），且都指向 #0、UV 铺满整张图
            val faces = element["faces"] as? Map<*, *>
            assertNotNull(faces, "$name 必须有 faces")
            assertEquals(
                setOf("north", "east", "south", "west", "up", "down"),
                faces!!.keys.map { it.toString() }.toSet(),
                "$name 必须显式给出六面（缺面会被 culling 剔除）",
            )
            for ((face, raw) in faces) {
                val def = raw as Map<*, *>
                assertEquals("#0", def["texture"], "$name 的 $face 面应使用 #0 纹理")
                // uv 0..16 = **整张**贴图铺满这个面（原版 uv 空间恒为 0..16，与像素分辨率无关）。
                // 只有铺满，64×64 里那圈 1 texel 才会落在盒子的棱边上；一旦放大 UV，
                // 1 texel 就会被拉粗成一条宽带，边框不再是 1px。
                assertEquals(
                    listOf(0.0, 0.0, 16.0, 16.0), doubles(def["uv"]),
                    "$name 的 $face 面 UV 必须是 0,0,16,16（整张图铺满每个面，不许放大）",
                )
            }
            // 透明贴图不该开 AO / 着色，否则边框会发灰
            assertEquals(false, model["ambientocclusion"], "$name 必须关闭 ambientocclusion")
            assertEquals(false, element["shade"], "$name 必须关闭 shade（避免边框被压暗）")
        }
    }

    /**
     * 取放点边框的**资源引用链**端到端：CE 物品 YAML → 模型路径 → 模型 JSON → 贴图路径 → PNG 实体。
     *
     * 为什么必须查这条链：r19 的教训就是「贴图和模型各自都对，但没人验证过它们真的被物品接上」。
     * 只断言 PNG 像素（[testArmPointFrameTextures]）或只断言模型 JSON（[testArmPointFrameModel]）
     * 都会在「物品指向了别的模型」或「模型引用了不存在的贴图」时假绿 —— 实机上就是没有框。
     *
     * 这条用例逐跳解析真实文件，任何一跳断开都直接失败：
     * `configuration/items/components.yml` → `model.path` → `models/<path>.json`
     * → `textures["0"]` → `textures/<path>.png`（并核对尺寸/外圈）。
     */
    @Test
    @DisplayName("取放点边框资源引用链：物品 YAML → 模型 → 贴图 全部接通")
    fun testArmPointFrameResourceChain() {
        val itemsYaml = configRoot.resolve("items/components.yml")
        assertTrue(itemsYaml.exists(), "items/components.yml 应该存在")
        val items = parseYamlMap(itemsYaml.readText())["items"] as? Map<*, *>
        assertNotNull(items, "components.yml 必须有 items 段")

        // 角色 → (CE 物品 id, 模型文件名, 贴图文件名, 颜色)
        val cases = listOf(
            FrameChain("armmode_point_input", "point_input", "armmode_point_input", 0x7F, 0xCD, 0xE0),
            FrameChain("armmode_point_output", "point_output", "armmode_point_output", 0xDD, 0xD9, 0xA6),
        )
        for (c in cases) {
            val item = items!!["create:${c.item}"] as? Map<*, *>
            assertNotNull(item, "components.yml 必须定义 create:${c.item}（边框物品）")

            // 第 1 跳：物品 → 模型路径
            val model = item!!["model"] as? Map<*, *>
            assertNotNull(model, "create:${c.item} 必须有 model")
            assertEquals("minecraft:model", model!!["type"], "create:${c.item} 的 model.type 必须是 minecraft:model")
            assertEquals(
                "create:block/armmode/${c.model}",
                model["path"],
                "create:${c.item} 的 model.path 必须指向 create:block/armmode/${c.model}",
            )

            // 第 2 跳：模型路径 → 真实模型文件
            val modelPath = (model["path"] as String).removePrefix("create:")
            val modelFile = assetsRoot.resolve("models/$modelPath.json")
            assertTrue(modelFile.exists(), "模型文件应该存在：models/$modelPath.json")
            val parsed = parseJsonObject(modelFile.readText(), "$modelPath.json")

            // 第 3 跳：模型 → 贴图 id
            val textures = parsed["textures"] as? Map<*, *>
            assertNotNull(textures, "$modelPath.json 必须有 textures")
            val texId = textures!!["0"] as? String
            assertEquals(
                "create:block/${c.texture}", texId,
                "$modelPath.json 的 #0 纹理必须指向 create:block/${c.texture}",
            )

            // 第 4 跳：贴图 id → 真实 PNG，且像素仍满足「64×64 / 外圈 1 texel」
            val texPath = texId!!.removePrefix("create:")
            val png = assetsRoot.resolve("textures/$texPath.png")
            assertTrue(png.exists(), "贴图文件应该存在：textures/$texPath.png")
            val img = javax.imageio.ImageIO.read(png.toFile())
            assertNotNull(img, "$texPath.png 必须能解码")
            assertEquals(64, img.width, "$texPath.png 宽度必须严格 64")
            assertEquals(64, img.height, "$texPath.png 高度必须严格 64")
            assertEquals(255, (img.getRGB(0, 0) ushr 24) and 0xFF, "$texPath.png 左上角必须不透明（外圈）")
            assertEquals(0, (img.getRGB(32, 32) ushr 24) and 0xFF, "$texPath.png 中心必须完全透明")
            assertEquals(
                (c.r shl 16) or (c.g shl 8) or c.b or (255 shl 24),
                img.getRGB(0, 0),
                "$texPath.png 外圈颜色必须是 #%02X%02X%02X".format(c.r, c.g, c.b),
            )
        }
    }

    /**
     * 两态选点 ↔ 边框资源颜色的**端到端**一致性：预选/已选/取消 都落到同一张表。
     *
     * 这条用例把三处本来分散的约定钉在一起，任何一处漂移都会失败：
     * 1. 状态机 `ArmPointSelection`：未选 → 右键 TAKE → 右键 DEPOSIT → 右键回 TAKE（不取消），
     *    左键 [ArmPointSelection.remove] 才取消；
     * 2. 展示映射 `ArmPointMath.itemOf`：TAKE → `armmode_point_input`，DEPOSIT → `armmode_point_output`；
     * 3. 真实资源：该物品的模型 → 贴图 PNG 的**外圈像素颜色**（#7FCDE0 / #DDD9A6）。
     *
     * 只断言 1 或只断言 3 都曾「各自为真、合起来不对」：列表里是输出点、框还是蓝的。
     */
    @Test
    @DisplayName("两态选点与边框资源颜色端到端一致（预选/已选/取消）")
    fun testArmPointRoleColorEndToEnd() {
        val world = "world"
        val pos = com.linmumua.mucreate.machine.logistics.BPos(world, 4, 64, -7)

        // 期望颜色表：角色 → (CE 物品, 贴图外圈 RGB)
        val expected: Map<com.linmumua.mucreate.machine.logistics.ArmPointSelection.Role, Pair<String, Int>> =
            mapOf(
                com.linmumua.mucreate.machine.logistics.ArmPointSelection.Role.TAKE to
                    ("armmode_point_input" to 0x7FCDE0),
                com.linmumua.mucreate.machine.logistics.ArmPointSelection.Role.DEPOSIT to
                    ("armmode_point_output" to 0xDDD9A6),
            )

        // 未选 → 第一次右键必须是 TAKE（预选立刻淡蓝），不是「先不显示」
        var state = com.linmumua.mucreate.machine.logistics.ArmPointSelection.State()
        assertTrue(state.isEmpty, "初始会话必须为空（未选）")
        state = com.linmumua.mucreate.machine.logistics.ArmPointSelection.click(state, pos, tick = 1L)
        assertEquals(
            com.linmumua.mucreate.machine.logistics.ArmPointSelection.Role.TAKE,
            state.roleOf(pos),
            "第一次右键必须立刻是输入点 TAKE（预选即淡蓝）",
        )

        // 逐态核对：状态 → 展示 ref → 物品 → 真实贴图外圈颜色
        fun assertColorOf(role: com.linmumua.mucreate.machine.logistics.ArmPointSelection.Role) {
            val (itemId, rgb) = expected.getValue(role)
            // 状态机 → 展示映射
            val refs = com.linmumua.mucreate.machine.logistics.ArmPointSelection.refsOf(state.picks)
            assertEquals(1, refs.size, "此时应恰好有一个待选点")
            assertEquals(
                itemId,
                com.linmumua.mucreate.machine.logistics.ArmPointMath.itemOf(refs[0].input),
                "角色 $role 必须换成物品 $itemId",
            )
            // 物品 → 模型 → 贴图（复用资源引用链断言的同一条路径）
            val png = assetsRoot.resolve("textures/block/$itemId.png")
            assertTrue(png.exists(), "$itemId.png 应该存在")
            val img = javax.imageio.ImageIO.read(png.toFile())
            assertNotNull(img, "$itemId.png 必须能解码")
            val corner = img.getRGB(0, 0)
            assertEquals(
                rgb,
                corner and 0xFFFFFF,
                "$itemId 的外圈颜色必须是 #%06X（角色 $role 的官方模式色）".format(rgb),
            )
            assertEquals(255, (corner ushr 24) and 0xFF, "$itemId 外圈必须完全不透明")
            assertEquals(0, (img.getRGB(32, 32) ushr 24) and 0xFF, "$itemId 中心必须完全透明")
        }

        assertColorOf(com.linmumua.mucreate.machine.logistics.ArmPointSelection.Role.TAKE)

        // 第二次右键 → DEPOSIT（已选淡黄）
        state = com.linmumua.mucreate.machine.logistics.ArmPointSelection.click(state, pos, tick = 3L)
        assertEquals(
            com.linmumua.mucreate.machine.logistics.ArmPointSelection.Role.DEPOSIT,
            state.roleOf(pos),
            "第二次右键必须切到输出点 DEPOSIT（已选淡黄）",
        )
        assertColorOf(com.linmumua.mucreate.machine.logistics.ArmPointSelection.Role.DEPOSIT)

        // 第三次右键 → 回到 TAKE（**不是取消**）
        state = com.linmumua.mucreate.machine.logistics.ArmPointSelection.click(state, pos, tick = 5L)
        assertEquals(
            com.linmumua.mucreate.machine.logistics.ArmPointSelection.Role.TAKE,
            state.roleOf(pos),
            "第三次右键必须回到输入点 TAKE，右键永不自带取消",
        )

        // 左键 → 取消：会话里该格消失，refsOf 不再产生任何框（框随之淡出）
        state = com.linmumua.mucreate.machine.logistics.ArmPointSelection.remove(state, pos)
        assertTrue(state.isEmpty, "左键删除后待选点必须清空")
        assertTrue(
            com.linmumua.mucreate.machine.logistics.ArmPointSelection.refsOf(state.picks).isEmpty(),
            "取消后不得再产生任何展示 ref（否则会留一片没有状态的框）",
        )
    }

    /** 边框资源引用链的一条用例数据。 */
    private data class FrameChain(
        val item: String,
        val model: String,
        val texture: String,
        val r: Int,
        val g: Int,
        val b: Int,
    )

    /** 用 SnakeYAML 解析 JSON 对象（JSON 是 YAML 的子集，项目运行期 YAML 只走 SnakeYAML）。 */
    private fun parseJsonObject(text: String, what: String): Map<*, *> {
        val loaded = org.yaml.snakeyaml.Yaml().load<Any?>(text)
        assertNotNull(loaded, "$what 必须能解析")
        assertTrue(loaded is Map<*, *>, "$what 的根必须是对象")
        return loaded as Map<*, *>
    }

    private fun parseYamlMap(text: String): Map<*, *> {
        val loaded = org.yaml.snakeyaml.Yaml().load<Any?>(text)
        assertNotNull(loaded, "YAML 必须能解析")
        assertTrue(loaded is Map<*, *>, "YAML 根必须是对象")
        return loaded as Map<*, *>
    }

    /** 把 YAML/JSON 解析出的数字列表统一成 Double 列表（避免 Int/Long/Double 混比）。 */
    private fun doubles(raw: Any?): List<Double> {
        val list = raw as? List<*>
        assertNotNull(list, "期望一个数组，实际是 $raw")
        return list!!.map { (it as Number).toDouble() }
    }

    /**
     * 取放点边框贴图：**严格 64×64 RGBA**，只有最外 1px 环不透明（252 像素），其余 alpha=0。
     *
     * 252 = 2*64 + 2*62（上下两整行 + 左右两整列去掉已计的四角）。
     * 颜色取原版 Create 模式色：输入 TAKE #7FCDE0、输出 DEPOSIT #DDD9A6。
     * 用户明确禁止：16×16、内圈第二道、2px 描边、发光厚度。
     */
    @Test
    @DisplayName("取放点边框贴图：64×64 / 仅外圈 1px=252px / 原版 TAKE-DEPOSIT 两色")
    fun testArmPointFrameTextures() {
        val expected = mapOf(
            "armmode_point_input" to Triple(0x7F, 0xCD, 0xE0),   // TAKE / 输入
            "armmode_point_output" to Triple(0xDD, 0xD9, 0xA6),  // DEPOSIT / 输出
        )
        for ((name, rgb) in expected) {
            val f = armmodeTextures.resolve("$name.png")
            assertTrue(f.exists(), "$name.png 应该存在（CE 模型贴图）")
            val img = javax.imageio.ImageIO.read(f.toFile())
            assertNotNull(img, "$name.png 必须能解码")
            assertEquals(64, img.width, "$name 宽度必须严格 64")
            assertEquals(64, img.height, "$name 高度必须严格 64")

            val ring = HashSet<Pair<Int, Int>>()
            for (x in 0 until 64) { ring.add(x to 0); ring.add(x to 63) }
            for (y in 0 until 64) { ring.add(0 to y); ring.add(63 to y) }

            val opaque = ArrayList<Pair<Int, Int>>()
            for (y in 0 until 64) {
                for (x in 0 until 64) {
                    val argb = img.getRGB(x, y)
                    if ((argb ushr 24) and 0xFF != 0) opaque.add(x to y)
                }
            }
            // 恰好 252 个不透明像素，且集合等于外圈
            assertEquals(252, opaque.size, "$name 不透明像素必须恰好 252（外圈 1px）")
            assertEquals(ring, opaque.toSet(), "$name 不透明像素必须恰好构成最外 1px 环")

            // 每个不透明像素：不透明 255 + 精确颜色
            for ((x, y) in opaque) {
                val argb = img.getRGB(x, y)
                assertEquals(255, (argb ushr 24) and 0xFF, "$name ($x,$y) 外圈必须全不透明")
                assertEquals(rgb.first, (argb ushr 16) and 0xFF, "$name ($x,$y) 红通道")
                assertEquals(rgb.second, (argb ushr 8) and 0xFF, "$name ($x,$y) 绿通道")
                assertEquals(rgb.third, argb and 0xFF, "$name ($x,$y) 蓝通道")
            }

            // 内部一律 alpha=0（不允许内圈/2px/发光厚度）
            for (y in 1 until 63) {
                for (x in 1 until 63) {
                    assertEquals(0, (img.getRGB(x, y) ushr 24) and 0xFF,
                        "$name ($x,$y) 内部必须完全透明（禁止内圈/2px 描边）")
                }
            }
        }
    }

    /**
     * 17 类风帆（16 色 + 帆框）**共用同一组六个固定铁活板门状态**，不得新增第七态。
     *
     * 为什么必须完全一致：CE 的 `model_conflict` 只在「同一原版状态被绑了两个不同模型」时报；
     * 本组外观全部无模型，故共享不产生冲突。若某一件多出一个状态，就会多占一个玩家可触及的
     * 原版状态，且碰撞 AABB 会与其它 16 件不一致。用户已明确：六向薄板、不压成单态、不删 legacy。
     */
    @Test
    @DisplayName("17 类风帆共用同一组六个固定 iron_trapdoor 状态（不新增第七态）")
    fun testSailSixStateMappingShared() {
        val text = configRoot.resolve("blocks/carriers.yml").readText()
        val colors = listOf(
            "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink",
            "gray", "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black"
        )
        val sails = colors.map { "create:${it}_sail" } + "create:sail_frame"
        assertEquals(17, sails.size, "应为 16 色帆 + 帆框 = 17 类")

        fun segment(id: String): String? =
            Regex(Regex.escape(id) + """:[\s\S]*?(?=\n {2}create:|\Z)""").find(text)?.value

        val tuples = LinkedHashSet<List<String>>()
        for (id in sails) {
            val seg = segment(id)
            assertNotNull(seg, "$id 必须有载体定义")
            assertTrue(!seg!!.contains("auto_state"), "$id 不得用 auto_state（应为固定六态）")
            val states = Regex("""state: '(minecraft:[^']+)'""").findAll(seg).map { it.groupValues[1] }.toList()
            assertEquals(6, states.size, "$id 必须恰好 6 个固定状态（六向薄板）")
            assertEquals(6, Regex("""transparent: true""").findAll(seg).count(),
                "$id 的 6 个外观都必须 transparent: true")
            for (s in states) {
                assertTrue(s.startsWith("minecraft:iron_trapdoor["), "$id 的状态必须绑定 iron_trapdoor：$s")
            }
            tuples.add(states)
        }
        assertEquals(1, tuples.size,
            "17 类帆必须共用同一组六个状态；出现多组即说明新增了第七态/不同状态")
        // 六个状态本身互不相同（否则会有一态缺失）
        assertEquals(6, tuples.first().toSet().size, "六个状态必须互不相同")
    }
}
