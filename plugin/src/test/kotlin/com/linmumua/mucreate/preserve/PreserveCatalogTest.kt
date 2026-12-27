package com.linmumua.mucreate.preserve

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 保留家具目录（[PreserveCatalog]）对**真实配置**的解析结果。
 *
 * ## 这些用例保护什么
 *
 * 1. **数量与家族**：本轮共 84 件 = 旧 67 件（16 色 × 座椅/工具箱/邮箱 + 19 个桌布）+ 新增 17 件（14 窗 + 3 栅栏）。
 *    这个数字是"实际分类"的结果，不是"剩余家具全部涵盖"的声明 —— 用例同时断言
 *    目录里的**其它家具不会被误判**成保留家具，防止把 200+ 件家具当成已迁移。
 * 2. **逐族的元素偏移**：工具箱 `+0.0312`、邮箱 `+0.0312`、桌布 `+1.125`。写死"模型居中"
 *    会让这三族各偏 1/32 或整格，且只在实机上表现为"看着有点歪"。
 * 3. **命中框类型**：座椅类是 `shulker`（旧形态的真实碰撞），桌布只有 `interaction`
 *    （零碰撞）。这是"桌布必须零碰撞"这条用户决策的配置侧证据。
 * 4. **载体方块契约**：48 件在 `blocks/carriers.yml` 里必须都存在且是透明真实状态，
 *    桌布必须**不在**里面（它没有方块，零碰撞靠记录 + 射线）。
 *
 * ## 为什么直接读仓里的配置
 *
 * 目录解析的输入就是这些文件。用 fixture 字符串测只能证明"解析器认得我编的例子"，
 * 证明不了"真实配置被正确理解"。这里按 `CEConfigIntegrationTest` 的既有做法读真实文件。
 *
 * @author linmumua
 */
class PreserveCatalogTest {

    private val projectRoot: Path = Path("").toAbsolutePath().parent
    private val configRoot: Path = projectRoot.resolve("craftengine/create/configuration")

    private val legacyCarrierFile = configRoot.resolve("furniture/legacy_carrier_compat.yml")
    private val generatedFurnitureFile = configRoot.resolve("furniture/generated.yml")
    private val carriersFile = configRoot.resolve("blocks/carriers.yml")

    /** 16 个颜色后缀（与 CE 的 16 色一致）。 */
    private val colors = listOf(
        "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray",
        "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black",
    )

    private fun catalog(): PreserveCatalog.Catalog {
        assertTrue(legacyCarrierFile.exists(), "缺少 ${legacyCarrierFile}：座椅类旧定义必须保留才能迁移旧世界")
        assertTrue(generatedFurnitureFile.exists(), "缺少 ${generatedFurnitureFile}")
        return PreserveCatalog.parse(
            listOf(legacyCarrierFile.readText(), generatedFurnitureFile.readText()),
        )
    }

    @Test
    fun `保留家具共 84 件且逐族数量正确`() {
        val catalog = catalog()
        val byFamily = catalog.byFamily()
        assertEquals(16, byFamily[PreserveCatalog.Family.SEAT]!!.size, "座椅应为 16 色")
        assertEquals(16, byFamily[PreserveCatalog.Family.TOOLBOX]!!.size, "工具箱应为 16 色")
        assertEquals(16, byFamily[PreserveCatalog.Family.POSTBOX]!!.size, "邮箱应为 16 色")
        assertEquals(
            19,
            byFamily[PreserveCatalog.Family.TABLE_CLOTH]!!.size,
            "桌布应为 16 色 + andesite/brass/copper 三个材料色",
        )
        assertEquals(14, byFamily[PreserveCatalog.Family.WINDOW]!!.size, "窗户应为 14 件")
        assertEquals(3, byFamily[PreserveCatalog.Family.BARS]!!.size, "栅栏应为 3 件（不含 copycat_bars）")
        val covered = catalog.ids.count { PreserveCatalog.familyOf(it) != null }
        assertEquals(84, covered, "本轮保留家具共 84 件 = 67 + 14 窗 + 3 栅栏")
        // 桌布的三个材料色必须在册（否则会被漏掉只迁 64 件）
        for (material in listOf("andesite", "brass", "copper")) {
            assertTrue(
                catalog.contains("${material}_table_cloth"),
                "缺少 ${material}_table_cloth：材料色桌布不是 16 色的一部分，容易漏",
            )
        }
    }

    @Test
    fun `目录里的其它家具不会被误认成保留家具`() {
        val catalog = catalog()
        // 这些 id 真实存在于家具配置里，但本轮**不迁移**：必须返回 null
        for (other in listOf("cuckoo_clock", "mysterious_cuckoo_clock", "basin", "andesite_tunnel")) {
            if (!catalog.contains(other)) continue
            assertNull(
                PreserveCatalog.familyOf(other),
                "$other 不是保留家具，不能被当成已迁移对象（本轮不涵盖全部剩余家具）",
            )
            assertNull(PreserveCatalog.carrierBlockId(other), "$other 不该有保留家具载体方块")
        }
        // 反过来：目录规模远大于 67，说明我们只认其中一小撮
        assertTrue(
            catalog.size > 67,
            "目录应包含配置里的全部家具（当前 ${catalog.size} 件），保留家具只是其中 84 件",
        )
    }

    @Test
    fun `逐族元素偏移与命中框类型与真实配置一致`() {
        val catalog = catalog()
        // 期望值逐字出自配置：座椅 0/0.5/0、工具箱 0/0.5/0.0312、邮箱 0.0312/0.5/0、桌布 0/1.125/0
        val expectations = mapOf(
            "black_seat" to Triple(0.0, 0.5, 0.0),
            "black_toolbox" to Triple(0.0, 0.5, 0.0312),
            "black_postbox" to Triple(0.0312, 0.5, 0.0),
            "black_table_cloth" to Triple(0.0, 1.125, 0.0),
        )
        for ((id, expected) in expectations) {
            val entry = catalog.entry(id)
            assertNotNull(entry, "目录缺少 $id")
            val variant = entry.ground
            assertNotNull(variant, "$id 应有 ground 变体")
            val element = variant.elements.singleOrNull()
            assertNotNull(element, "$id 的 ground 变体应只有一个展示元素")
            assertEquals("item_display", element.type, "$id 元素类型")
            assertEquals("none", element.displayTransform, "$id 必须用 display_transform: none")
            assertEquals("fixed", element.billboard, "$id 必须用 billboard: fixed")
            assertEquals(expected.first, element.translation.x, 1.0e-9, "$id translation.x")
            assertEquals(expected.second, element.translation.y, 1.0e-9, "$id translation.y")
            assertEquals(expected.third, element.translation.z, 1.0e-9, "$id translation.z")
            // 本批次没有 scale / rotation：解析层不得凭空塞默认以外的值
            assertEquals(1.0, element.scale.x, 1.0e-9, "$id 没有配置 scale 时按 1")
            assertNull(element.rotation, "$id 本批次没有 rotation")
            // position（实体在格内的偏移）本批次全部缺省 → 必须是 0，不能被当成"漏解析"
            assertEquals(0.0, element.position.x, 1.0e-9, "$id position.x 缺省为 0")
            assertEquals(0.0, element.position.y, 1.0e-9, "$id position.y 缺省为 0")
            assertEquals(0.0, element.position.z, 1.0e-9, "$id position.z 缺省为 0")

            val hitbox = variant.hitboxes.singleOrNull()
            assertNotNull(hitbox, "$id 应只有一个命中框")
            if (PreserveCatalog.familyOf(id)!!.zeroCollision) {
                assertEquals("interaction", hitbox.type, "桌布只有点击框，没有 AABB")
                assertEquals(1.0, hitbox.width!!, 1.0e-9, "$id 点击框宽")
                assertEquals(1.0, hitbox.height!!, 1.0e-9, "$id 点击框高")
            } else {
                assertEquals("shulker", hitbox.type, "座椅类旧形态的真实碰撞是 shulker")
                // 用户裁决：原 0.98 座椅统一到 1.0 整格（A5 的兼容层已改）
                assertEquals(1.0, hitbox.scale!!, 1.0e-9, "$id 碰撞应为整格 1.0（原 0.98 已按裁决上调）")
            }
        }
    }

    @Test
    fun `全部 84 件都只有 ground 一个变体`() {
        val catalog = catalog()
        val families = catalog.ids.filter { PreserveCatalog.familyOf(it) != null }

        // 84 = 旧 67 + 本轮新增 17。两组**分别点名**，而不是只钉一个总数：
        // 总数对上但里面漏一件、或多一件被算两遍，都是静默错迁移。
        // 旧 67：16 色 × 座椅/工具箱/邮箱（48）+ 19 个桌布（16 色 + andesite/brass/copper 三材料色）。
        // 新增 17：14 窗 + 3 栅栏（本轮零碰撞装饰）。
        val legacy = linkedMapOf<String, PreserveCatalog.Family>()
        for ((suffix, family) in listOf(
            "seat" to PreserveCatalog.Family.SEAT,
            "toolbox" to PreserveCatalog.Family.TOOLBOX,
            "postbox" to PreserveCatalog.Family.POSTBOX,
        )) {
            for (color in colors) legacy["${color}_$suffix"] = family
        }
        for (color in colors) legacy["${color}_table_cloth"] = PreserveCatalog.Family.TABLE_CLOTH
        for (material in listOf("andesite", "brass", "copper")) {
            legacy["${material}_table_cloth"] = PreserveCatalog.Family.TABLE_CLOTH
        }

        val added = linkedMapOf<String, PreserveCatalog.Family>()
        for (id in windows) added[id] = PreserveCatalog.Family.WINDOW
        for (id in bars) added[id] = PreserveCatalog.Family.BARS

        assertEquals(67, legacy.size, "旧集合应恰好 67 件（48 件载体 + 19 个桌布）")
        assertEquals(17, added.size, "本轮新增应恰好 17 件（14 窗 + 3 栅栏）")
        val overlap = legacy.keys intersect added.keys
        assertTrue(overlap.isEmpty(), "旧 67 与新增 17 不得重叠，否则同一件会被算两遍：$overlap")
        val expected = legacy + added
        assertEquals(84, expected.size, "两组并集应恰好 84 件")
        assertEquals(84, families.size, "保留家具共 84 件")
        assertEquals(
            expected.keys,
            families.toSet(),
            "保留家具必须恰好是这两组之并：多出来 = 被误判成保留家具，少了 = 漏项",
        )

        for ((id, family) in expected) {
            assertEquals(family, PreserveCatalog.familyOf(id), "$id 的家族归属")
            val entry = catalog.entry(id)!!
            assertEquals(
                setOf("ground"),
                entry.variants.keys,
                "$id 只有 ground：迁移时读到别的变体必须失败而不是默认成 ground",
            )
            assertNotNull(entry.settingsItem, "$id 必须有 settings.item（拆卸掉落身份）")
            assertEquals(
                "create:$id",
                entry.settingsItem,
                "$id 的掉落身份必须是自己（掉载体方块/其它物品都会让家具拼不回来）",
            )
        }
    }

    @Test
    fun `载体方块只覆盖座椅类 48 件且全部是透明真实状态`() {
        assertTrue(carriersFile.exists(), "缺少 ${carriersFile}")
        val root = com.linmumua.mucreate.resource.CeYaml.loadMap(carriersFile.readText())
        val blocks = root?.get("blocks") as? Map<*, *>
        assertNotNull(blocks, "carriers.yml 应有 blocks 段")
        val blockIds = blocks.keys.mapNotNull { it?.toString()?.substringAfter(':') }.toSet()

        val catalog = catalog()
        for (family in listOf(
            PreserveCatalog.Family.SEAT,
            PreserveCatalog.Family.TOOLBOX,
            PreserveCatalog.Family.POSTBOX,
        )) {
            for (color in colors) {
                val id = "${color}_${family.suffix}"
                assertTrue(blockIds.contains(id), "$id 必须有载体方块（否则新放置没有整格碰撞）")
                val body = blocks.entries
                    .firstOrNull { it.key?.toString() == "create:$id" }?.value as? Map<*, *>
                assertNotNull(body, "$id 载体方块定义应可解析")
                val state = body["state"] as? Map<*, *>
                assertNotNull(state, "$id 载体必须有 state 段")
                assertEquals(true, state["transparent"], "$id 载体必须 state.transparent: true")
                val autoState = state["auto_state"] as? Map<*, *>
                assertNotNull(autoState, "$id 载体必须有 auto_state")
                assertEquals("transparent", autoState["id"], "$id 载体绑定透明真实状态（整格碰撞由它提供）")
            }
        }
        // 桌布必须**没有**方块：它零碰撞，给它方块就是用户禁止的"整格碰撞偷换"
        for (catalogId in catalog.ids) {
            if (PreserveCatalog.familyOf(catalogId) != PreserveCatalog.Family.TABLE_CLOTH) continue
            assertTrue(
                !blockIds.contains(catalogId),
                "$catalogId 是零碰撞桌布，不得有载体方块",
            )
            assertNull(PreserveCatalog.carrierBlockId(catalogId), "$catalogId 不该有载体方块 id")
        }
    }

    @Test
    fun `家族判定只看后缀不认前缀`() {
        assertEquals(PreserveCatalog.Family.SEAT, PreserveCatalog.familyOf("create:light_blue_seat"))
        assertEquals(PreserveCatalog.Family.TABLE_CLOTH, PreserveCatalog.familyOf("create:andesite_table_cloth"))
        assertEquals(PreserveCatalog.Family.TOOLBOX, PreserveCatalog.familyOf("black_toolbox"))
        assertNull(PreserveCatalog.familyOf("create:cuckoo_clock"))
        assertNull(PreserveCatalog.familyOf("create:seats"))
        assertEquals("create:black_seat", PreserveCatalog.carrierBlockId("create:black_seat"))
        assertNull(PreserveCatalog.carrierBlockId("create:black_table_cloth"))
    }

    @Test
    fun `跨文件重复定义保留先出现的那份并记账`() {
        // 真实场景：同一 id 同时留在 generated.yml 与某份兼容层里 → 先出现的生效，冲突要留痕。
        // 单文件内部重复键会被 SnakeYAML 拒绝（allowDuplicateKeys=false），所以只能跨文本发生。
        val first = """
            furniture:
              create:x_seat:
                settings:
                  item: create:x_seat
                variants:
                  ground:
                    elements:
                      - type: item_display
                        item: create:x_seat
                        translation: 0,0.5,0
                    hitboxes:
                      - type: shulker
                        position: 0,0,0
                        scale: 1.0
        """.trimIndent()
        val second = """
            furniture:
              create:x_seat:
                settings:
                  item: create:x_seat
                variants:
                  ground:
                    elements:
                      - type: item_display
                        item: create:x_seat
                        translation: 9,9,9
                    hitboxes: []
        """.trimIndent()
        val catalog = PreserveCatalog.parse(listOf(first, second))
        assertEquals(listOf("x_seat"), PreserveCatalog.lastConflicts, "重复定义必须被记录")
        val element = catalog.entry("x_seat")!!.ground!!.elements.single()
        assertEquals(0.5, element.translation.y, 1.0e-9, "保留先出现的那份，不被后者静默覆盖")
    }

    @Test
    fun `三元组解析接受逗号串 单值与列表三种写法`() {
        assertEquals(PreserveCatalog.Vec3(0.0, 0.5, 0.0), PreserveCatalog.vec3Of("0,0.5,0"))
        assertEquals(PreserveCatalog.Vec3(0.98, 0.98, 0.98), PreserveCatalog.vec3Of(0.98))
        assertEquals(PreserveCatalog.Vec3(1.0, 2.0, 3.0), PreserveCatalog.vec3Of(listOf(1.0, 2.0, 3.0)))
        assertNull(PreserveCatalog.vec3Of("abc"), "解析不出来必须返回 null，不塞默认值")
        assertNull(PreserveCatalog.vec3Of(null))
    }

    // ── 第二批：17 个零碰撞装饰（14 窗 + 3 栅栏） ──────────────────────

    /** 本轮新增的 14 个窗户 id（真实配置里 `*_window` 恰好只有这 14 个）。 */
    private val windows = listOf(
        "acacia_window", "bamboo_window", "birch_window", "cherry_window", "crimson_window",
        "dark_oak_window", "industrial_iron_window", "jungle_window", "mangrove_window",
        "oak_window", "ornate_iron_window", "spruce_window", "warped_window", "weathered_iron_window",
    )

    /** 本轮新增的 3 个栅栏 id（**不含** `copycat_bars`）。 */
    private val bars = listOf("andesite_bars", "brass_bars", "copper_bars")

    @Test
    fun `17 个零碰撞装饰逐项与真实配置一致`() {
        val catalog = catalog()
        for (id in windows + bars) {
            val entry = catalog.entry(id)
            assertNotNull(entry, "目录缺少 $id（是否漏在 SOURCE_FILES 之外？）")
            val variant = entry.ground
            assertNotNull(variant, "$id 应有 ground 变体")
            assertEquals(setOf("ground"), entry.variants.keys, "$id 应只有 ground 一个变体")
            val element = variant.elements.singleOrNull()
            assertNotNull(element, "$id 应只有一个展示元素")
            assertEquals("item_display", element.type, "$id 元素类型")
            assertEquals("none", element.displayTransform, "$id 必须 display_transform: none")
            assertEquals("fixed", element.billboard, "$id 必须 billboard: fixed")
            // 模型身份就是自己：掉落/渲染都用自身物品
            assertEquals("create:$id", element.item, "$id 的展示物品必须是自身")
            assertEquals("create:$id", entry.settingsItem, "$id 的掉落身份必须是自身")

            // 窗口 translation 0,0.5,0；栅栏 translation 0,0.5,-0.0312（实测值，逐族不同）
            val expectedTy = 0.5
            val expectedTz = if (id in bars) -0.0312 else 0.0
            assertEquals(0.0, element.translation.x, 1.0e-9, "$id translation.x")
            assertEquals(expectedTy, element.translation.y, 1.0e-9, "$id translation.y")
            assertEquals(expectedTz, element.translation.z, 1.0e-9, "$id translation.z")
            // 本批次没有 scale / rotation / position
            assertEquals(1.0, element.scale.x, 1.0e-9, "$id 未配置 scale 时按 1")
            assertNull(element.rotation, "$id 本批次没有 rotation")
            assertEquals(0.0, element.position.y, 1.0e-9, "$id 未配置 position")

            // 零碰撞：唯一命中框是 1×1 的 interaction
            val hitbox = variant.hitboxes.singleOrNull()
            assertNotNull(hitbox, "$id 应只有一个命中框")
            assertEquals("interaction", hitbox.type, "$id 只有点击框，没有 AABB（零碰撞）")
            assertEquals(1.0, hitbox.width!!, 1.0e-9, "$id 点击框宽")
            assertEquals(1.0, hitbox.height!!, 1.0e-9, "$id 点击框高")
            assertNull(hitbox.scale, "$id 不应有 shulker scale")
        }
    }

    @Test
    fun `17 个装饰都是零碰撞家族且没有载体方块`() {
        for (id in windows) {
            assertEquals(PreserveCatalog.Family.WINDOW, PreserveCatalog.familyOf(id), "$id 应判为窗")
            assertTrue(PreserveCatalog.Family.WINDOW.zeroCollision, "窗必须零碰撞")
        }
        for (id in bars) {
            assertEquals(PreserveCatalog.Family.BARS, PreserveCatalog.familyOf(id), "$id 应判为栅栏")
            assertTrue(PreserveCatalog.Family.BARS.zeroCollision, "栅栏必须零碰撞")
        }
        // 零碰撞 ⇒ 一律没有载体方块（世界里不放方块）
        for (id in windows + bars) {
            assertNull(
                PreserveCatalog.carrierBlockId(id),
                "$id 是零碰撞装饰，不得有载体方块（放方块=用户禁止的整格碰撞偷换）",
            )
        }
    }

    @Test
    fun `copycat_bars 必须被排除且后缀匹配不得抢机械件`() {
        // copycat_bars 真实存在（items/decoration.yml 里是 furniture_item），但它是复制外观工具，
        // 本轮明确排除。若 familyOf 用 `_bars` 后缀匹配，这里会失败。
        assertTrue(
            "copycat_bars" in PreserveCatalog.EXCLUDED_IDS,
            "copycat_bars 必须在排除集合里（有相似后缀但不是装饰家具）",
        )
        assertNull(PreserveCatalog.familyOf("copycat_bars"), "copycat_bars 不得被当成栅栏装饰")
        assertNull(PreserveCatalog.carrierBlockId("copycat_bars"), "copycat_bars 不得有载体方块")

        // 其它 copycat 工具件同样不得被任何家族吞掉
        for (other in listOf("copycat_base", "copycat_panel", "copycat_step")) {
            assertNull(PreserveCatalog.familyOf(other), "$other 是复制工具件，不得被划进家具")
        }
    }

    @Test
    fun `显式白名单恰好 17 项且不含排除项`() {
        assertEquals(17, PreserveCatalog.EXPLICIT_ZERO_COLLISION.size, "白名单应恰好 17 件")
        assertEquals(windows.toSet() + bars.toSet(), PreserveCatalog.EXPLICIT_ZERO_COLLISION.keys.toSet())
        assertTrue(
            "copycat_bars" !in PreserveCatalog.EXPLICIT_ZERO_COLLISION,
            "白名单不得包含 copycat_bars",
        )
        // 白名单里的每个 id 都必须真的在配置里存在（防止写了不存在的 id 造成假绿）
        val catalog = catalog()
        for (id in PreserveCatalog.EXPLICIT_ZERO_COLLISION.keys) {
            assertTrue(catalog.contains(id), "白名单里的 $id 在真实配置里不存在")
        }
    }

    @Test
    fun `17 个装饰在 carriers-yml 里没有任何方块定义`() {
        val root = com.linmumua.mucreate.resource.CeYaml.loadMap(carriersFile.readText())
        val blocks = root?.get("blocks") as? Map<*, *>
        assertNotNull(blocks, "carriers.yml 应有 blocks 段")
        val blockIds = blocks.keys.mapNotNull { it?.toString()?.substringAfter(':') }.toSet()
        for (id in windows + bars) {
            assertTrue(!blockIds.contains(id), "$id 不得在 carriers.yml 里有方块（零碰撞装饰无方块）")
        }
    }
}
