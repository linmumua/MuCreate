package com.linmumua.mucreate.machine.logistics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [ArmTargetBounds] 的 CE 路径解析、NONE context 换算与 Unknown 边界。
 *
 * 为什么必须测：机械臂选框「画在哪、多大」全部来自这里，而**算错不会抛异常**——
 * 模型路径解析错就拿到别人的几何、context 换算错就整体偏半格、Unknown 被当成满格
 * 就会画一个比实物大的框。三种都只能靠眼睛发现。
 *
 * 样本来源：
 * - **真实 CE 配置**（逐字摘录，注释给出出处）：`create:depot` 的 items/furniture 段、
 *   以及 depot 的模型 JSON；
 * - 构造形状只用于钉住**变换本身**（旋转/朝向），配置值仍取自真实文件。
 *
 * @author linmumua
 */
class ArmTargetBoundsTest {

    /** 真实文件：`craftengine/create/configuration/items/logistics_items.yml` 的 `create:depot` 段。 */
    private val itemsYaml = """
        items:
          create:depot:
            material: paper
            data:
              item_name: '<!i><#e8b464><lang:item.create.depot></#e8b464>'
            model:
              type: minecraft:model
              path: create:block/depot/block
            behavior:
              type: block_item
              block: create:depot
    """.trimIndent()

    /**
     * 真实文件：`configuration/items/kinetic.yml` 的 `create:andesite_ladder` 段（逐字摘录）。
     *
     * 这就是 `minecraft:select property=minecraft:display_context` 的真实形态：
     * `when: none` → 方块模型（世界几何），`fallback` → `create:item/...` 手持图标。
     */
    private val selectItemsYaml = """
        items:
          create:andesite_ladder:
            material: paper
            model:
              type: minecraft:select
              property: minecraft:display_context
              cases:
                - when: none
                  model:
                    type: minecraft:model
                    path: create:block/andesite_ladder
              fallback:
                type: minecraft:model
                path: create:item/andesite_ladder
    """.trimIndent()

    /** 真实文件：`configuration/furniture/generated.yml` 的 `create:depot` 段（去掉 hitboxes/loot）。 */
    private val furnitureYaml = """
        furniture:
          create:depot:
            settings:
              item: create:depot
              hit_times: 1
            variants:
              ground:
                loot_spawn_offset: 0,0.5,0
                elements:
                  - type: item_display
                    item: create:depot
                    display_transform: none
                    billboard: fixed
                    translation: 0.0,0.5,0.0
    """.trimIndent()

    /** 真实文件：`.../models/block/depot/block.json`（逐字摘录，见 ModelBoundsTest 的同一份）。 */
    private val depotModelJson = """
        {
            "parent": "block/block",
            "textures": {"1": "create:block/depot_side", "2": "create:block/depot_top"},
            "elements": [
                {"from": [0, 0, 0], "to": [16, 11, 16],
                 "rotation": {"angle": 0, "axis": "y", "origin": [0.5, 10.5, 0.5]}},
                {"from": [0.95, 11, 0.95], "to": [15.05, 13, 15.05],
                 "rotation": {"angle": 0, "axis": "y", "origin": [9, -2, 9]}}
            ]
        }
    """.trimIndent()

    private fun depotSource(extra: Map<String, String> = emptyMap()): ArmTargetBounds.Source =
        ArmTargetBounds.memorySource(
            mapOf(
                "configuration/items/logistics_items.yml" to itemsYaml,
                "configuration/furniture/generated.yml" to furnitureYaml,
                "resourcepack/assets/create/models/block/depot/block.json" to depotModelJson,
            ) + extra,
        )

    // ---------------------------------------------------------------- 端到端

    @Test
    fun `depot 端到端：CE 配置 → 模型 → 真实世界包围盒`() {
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target(ceId = "create:depot", x = 10, y = 64, z = 20),
            depotSource(),
        )
        assertIs<ArmTargetBounds.Result.Known>(result, "depot 应当能算出真实包围盒：$result")
        assertEquals("create:block/depot/block", result.modelPath, "modelPath 必须回传给调用方核对")
        val world = result.world
        // 底面贴格底、顶面 13/16：与 BeltMath.SURFACE_Y 逐位相同（真实模型的直接结果）
        assertEquals(64.0, world.minY, 1e-9)
        assertEquals(64.0 + 13.0 / 16.0, world.maxY, 1e-9)
        // XZ 正好一格
        assertEquals(10.0, world.minX, 1e-9)
        assertEquals(11.0, world.maxX, 1e-9)
        assertEquals(20.0, world.minZ, 1e-9)
        assertEquals(21.0, world.maxZ, 1e-9)
        // 像素空间原始盒必须回传（未夹 0..16）
        assertEquals(13.0, result.pixels.maxY, 1e-9)
    }

    @Test
    fun `Known world 是绝对坐标：换格子就整体平移，不是相对量`() {
        val a = ArmTargetBounds.of(ArmTargetBounds.Target("create:depot", 0, 0, 0), depotSource())
        val b = ArmTargetBounds.of(ArmTargetBounds.Target("create:depot", 5, 70, -3), depotSource())
        assertIs<ArmTargetBounds.Result.Known>(a)
        assertIs<ArmTargetBounds.Result.Known>(b)
        assertEquals(5.0, b.world.minX - a.world.minX, 1e-9)
        assertEquals(70.0, b.world.minY - a.world.minY, 1e-9)
        assertEquals(-3.0, b.world.minZ - a.world.minZ, 1e-9)
        // 尺寸不随位置变化
        assertEquals(a.world.maxY - a.world.minY, b.world.maxY - b.world.minY, 1e-9)
    }

    @Test
    fun `yaw 90 后包围盒仍是良定义的一格`() {
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("create:depot", 10, 64, 20, yawDegrees = 90f),
            depotSource(),
        )
        assertIs<ArmTargetBounds.Result.Known>(result, "$result")
        assertEquals(10.0, result.world.minX, 1e-9)
        assertEquals(11.0, result.world.maxX, 1e-9)
        assertEquals(20.0, result.world.minZ, 1e-9)
        assertEquals(21.0, result.world.maxZ, 1e-9)
        assertEquals(64.0, result.world.minY, 1e-9, "朝向不该改变高度")
    }

    @Test
    fun `真实 TAB 缩进模型走完整解析链也能算出世界 AABB`() {
        // 真实模型文件是 TAB 缩进的（od -c 实测）。这条走的是 carrier 报的那条生产路径：
        // CE 配置 → 模型文件 → parseSingle/resolve → 世界 AABB。
        val tabModel = "{\n" +
            "\t\"parent\": \"block/block\",\n" +
            "\t\"textures\": {\"1\": \"create:block/depot_side\"},\n" +
            "\t\"elements\": [\n" +
            "\t\t{\"from\": [0, 0, 0], \"to\": [16, 11, 16]},\n" +
            "\t\t{\"from\": [0.95, 11, 0.95], \"to\": [15.05, 13, 15.05]}\n" +
            "\t]\n" +
            "}\n"
        assertTrue(tabModel.contains('\t'), "样本必须是真 TAB")
        val src = ArmTargetBounds.memorySource(
            mapOf(
                "configuration/items/logistics_items.yml" to itemsYaml,
                "configuration/furniture/generated.yml" to furnitureYaml,
                "resourcepack/assets/create/models/block/depot/block.json" to tabModel,
            ),
        )
        val result = ArmTargetBounds.of(ArmTargetBounds.Target("create:depot", 10, 64, 20), src)
        assertIs<ArmTargetBounds.Result.Known>(result, "TAB 缩进的真实模型必须能算出几何：$result")
        assertEquals(64.0, result.world.minY, 1e-9)
        assertEquals(64.0 + 13.0 / 16.0, result.world.maxY, 1e-9)
        assertEquals(10.0, result.world.minX, 1e-9)
        assertEquals(11.0, result.world.maxX, 1e-9)
    }

    // ---------------------------------------------------------------- 真实家具旋转/位置

    @Test
    fun `家具元素的 rotation 与 position 被真正消费`() {
        // 真实配置形态：create:adjustable_chain_gearshift_casing 有 rotation: -90,0,0 与 position: 0,0,0.5
        val furnitureWithRotation = """
            furniture:
              create:slab:
                settings:
                  item: create:slab
                variants:
                  ground:
                    elements:
                      - type: item_display
                        item: create:slab
                        display_transform: none
                        billboard: fixed
                        rotation: -90,0,0
                        position: 0,0,0.5
                        translation: 0,0.5,0
        """.trimIndent()
        val furnitureFlat = """
            furniture:
              create:slab:
                settings:
                  item: create:slab
                variants:
                  ground:
                    elements:
                      - type: item_display
                        item: create:slab
                        display_transform: none
                        billboard: fixed
                        translation: 0,0.5,0
        """.trimIndent()
        // 构造一块「扁平」模型（16 × 4 × 16 px），只为让 rotation 的效果可观测
        val slabModel = """
            {"parent": "block/block",
             "elements": [{"from": [0, 0, 0], "to": [16, 4, 16]}]}
        """.trimIndent()
        val items = """
            items:
              create:slab:
                model:
                  type: minecraft:model
                  path: create:block/slab
        """.trimIndent()
        val modelPath = "resourcepack/assets/create/models/block/slab.json"

        fun height(furniture: String): Double {
            val src = ArmTargetBounds.memorySource(
                mapOf(
                    "configuration/items/i.yml" to items,
                    "configuration/furniture/f.yml" to furniture,
                    modelPath to slabModel,
                ),
            )
            val result = ArmTargetBounds.of(ArmTargetBounds.Target("create:slab", 0, 64, 0), src)
            assertIs<ArmTargetBounds.Result.Known>(result, "$result")
            return result.world.maxY - result.world.minY
        }

        val flat = height(furnitureFlat)
        val rotated = height(furnitureWithRotation)
        // 未旋转：4 px 厚 = 0.25 格；绕 X 轴 −90° 后立起来：16 px = 1.0 格
        assertEquals(0.25, flat, 1e-9, "扁平板的高度应为 4/16")
        assertEquals(1.0, rotated, 1e-9, "绕 X 轴 −90° 后应立起来变成 16/16")
    }

    // ---------------------------------------------------------------- Unknown 边界

    @Test
    fun `原版桶报 NO_MODEL_PATH 而不是冒充已支持`() {
        // 桶是普通 JSON 方块模型，但本包没收录 minecraft:block/barrel；
        // 「没有资源」与「渲染方式不支持」是两件事，不能混报
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("minecraft:barrel", 0, 64, 0, render = ArmTargetBounds.Render.BLOCK_MODEL),
            depotSource(),
        )
        assertIs<ArmTargetBounds.Result.Unknown>(result, "桶当前无资源，必须报未知：$result")
        assertEquals(ArmTargetBounds.Reason.NO_MODEL_PATH, result.reason)
        assertTrue(result.detail.contains("minecraft:barrel"), "detail 必须含 ceId")
    }

    @Test
    fun `配置里有 path 但模型文件缺失报 MODEL_MISSING`() {
        val src = ArmTargetBounds.memorySource(
            mapOf(
                "configuration/items/i.yml" to itemsYaml,
                "configuration/furniture/generated.yml" to furnitureYaml,
                // 故意不给 models/block/depot/block.json
            ),
        )
        val result = ArmTargetBounds.of(ArmTargetBounds.Target("create:depot", 0, 64, 0), src)
        assertIs<ArmTargetBounds.Result.Unknown>(result, "$result")
        assertEquals(ArmTargetBounds.Reason.MODEL_MISSING, result.reason)
        assertTrue(result.detail.contains("create:block/depot/block"), "detail 必须含模型路径")
    }

    @Test
    fun `模型 elements 为空报 NO_ELEMENTS`() {
        val src = depotSource(
            mapOf(
                "resourcepack/assets/create/models/block/depot/block.json" to
                    """{"parent": "block/block", "elements": []}""",
            ),
        )
        val result = ArmTargetBounds.of(ArmTargetBounds.Target("create:depot", 0, 64, 0), src)
        assertIs<ArmTargetBounds.Result.Unknown>(result, "$result")
        assertEquals(ArmTargetBounds.Reason.NO_ELEMENTS, result.reason)
    }

    @Test
    fun `没有 CE 配置的 id 报 NO_MODEL_PATH`() {
        val result = ArmTargetBounds.of(ArmTargetBounds.Target("create:not_a_thing", 0, 64, 0), depotSource())
        assertIs<ArmTargetBounds.Result.Unknown>(result, "$result")
        assertEquals(ArmTargetBounds.Reason.NO_MODEL_PATH, result.reason)
        assertTrue(result.detail.contains("create:not_a_thing"), "detail 必须含 ceId")
    }

    @Test
    fun `空 ceId 报 NO_MODEL_PATH`() {
        val result = ArmTargetBounds.of(ArmTargetBounds.Target("   ", 0, 64, 0), depotSource())
        assertIs<ArmTargetBounds.Result.Unknown>(result, "$result")
        assertEquals(ArmTargetBounds.Reason.NO_MODEL_PATH, result.reason)
    }

    @Test
    fun `父链成环报 CYCLE`() {
        val src = ArmTargetBounds.memorySource(
            mapOf(
                "configuration/items/i.yml" to """
                    items:
                      create:loop:
                        model:
                          path: create:block/loop
                """.trimIndent(),
                "resourcepack/assets/create/models/block/loop.json" to
                    """{"parent": "create:block/loop", "elements": [{"from": [0,0,0], "to": [1,1,1]}]}""",
            ),
        )
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("create:loop", 0, 64, 0, render = ArmTargetBounds.Render.BLOCK_MODEL),
            src,
        )
        assertIs<ArmTargetBounds.Result.Unknown>(result, "$result")
        assertEquals(ArmTargetBounds.Reason.CYCLE, result.reason)
    }

    @Test
    fun `超体积模型报 TOO_LARGE`() {
        val huge = "a".repeat(ModelBounds.MAX_INPUT_CHARS + 1)
        val src = ArmTargetBounds.memorySource(
            mapOf(
                "configuration/items/i.yml" to """
                    items:
                      create:huge:
                        model:
                          path: create:block/huge
                """.trimIndent(),
                "resourcepack/assets/create/models/block/huge.json" to huge,
            ),
        )
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("create:huge", 0, 64, 0, render = ArmTargetBounds.Render.BLOCK_MODEL),
            src,
        )
        assertIs<ArmTargetBounds.Result.Unknown>(result, "$result")
        assertEquals(ArmTargetBounds.Reason.TOO_LARGE, result.reason)
    }

    @Test
    fun `非 fixed 公告板报 VIEW_DEPENDENT，不给随镜头变的框`() {
        val furniture = """
            furniture:
              create:bill:
                settings:
                  item: create:bill
                variants:
                  ground:
                    elements:
                      - type: item_display
                        item: create:bill
                        display_transform: none
                        billboard: center
                        translation: 0,0.5,0
        """.trimIndent()
        val src = ArmTargetBounds.memorySource(
            mapOf(
                "configuration/items/i.yml" to """
                    items:
                      create:bill:
                        model:
                          path: create:block/bill
                """.trimIndent(),
                "configuration/furniture/f.yml" to furniture,
                "resourcepack/assets/create/models/block/bill.json" to
                    """{"elements": [{"from": [0,0,0], "to": [16,16,16]}]}""",
            ),
        )
        val result = ArmTargetBounds.of(ArmTargetBounds.Target("create:bill", 0, 64, 0), src)
        assertIs<ArmTargetBounds.Result.Unknown>(result, "$result")
        assertEquals(ArmTargetBounds.Reason.VIEW_DEPENDENT, result.reason)
    }

    // ---------------------------------------------------------------- 全局来源与缓存

    @Test
    fun `未安装来源报 SOURCE_UNAVAILABLE`() {
        ArmTargetBounds.install(null)
        val result = ArmTargetBounds.of(ArmTargetBounds.Target("create:depot", 0, 64, 0))
        assertIs<ArmTargetBounds.Result.Unknown>(result, "$result")
        assertEquals(ArmTargetBounds.Reason.SOURCE_UNAVAILABLE, result.reason)
    }

    @Test
    fun `install 换来源后旧索引不会残留`() {
        ArmTargetBounds.install(depotSource())
        assertIs<ArmTargetBounds.Result.Known>(
            ArmTargetBounds.of(ArmTargetBounds.Target("create:depot", 0, 64, 0)),
            "装好来源后应能算出来",
        )
        // 换成一份完全没有 depot 的来源：必须立刻失效，不能复用上一个来源的索引
        ArmTargetBounds.install(ArmTargetBounds.memorySource(emptyMap()))
        val after = ArmTargetBounds.of(ArmTargetBounds.Target("create:depot", 0, 64, 0))
        assertIs<ArmTargetBounds.Result.Unknown>(after, "换来源后不该还能解析 depot：$after")
        assertEquals(ArmTargetBounds.Reason.NO_MODEL_PATH, after.reason)
        ArmTargetBounds.install(null)
    }

    @Test
    fun `clearCache 后重新解析结果一致`() {
        val src = depotSource()
        val first = ArmTargetBounds.of(ArmTargetBounds.Target("create:depot", 3, 64, 7), src)
        ArmTargetBounds.clearCache()
        val second = ArmTargetBounds.of(ArmTargetBounds.Target("create:depot", 3, 64, 7), src)
        assertIs<ArmTargetBounds.Result.Known>(first)
        assertIs<ArmTargetBounds.Result.Known>(second)
        assertEquals(first.world, second.world, "缓存不该影响结果")
    }

    @Test
    fun `variant 显式指定时用指定变体，未给则回落 ground`() {
        val furniture = """
            furniture:
              create:two:
                settings:
                  item: create:two
                variants:
                  ground:
                    elements:
                      - type: item_display
                        item: create:two
                        display_transform: none
                        billboard: fixed
                        translation: 0,0.5,0
                  vertical:
                    elements:
                      - type: item_display
                        item: create:two
                        display_transform: none
                        billboard: fixed
                        translation: 0,0.25,0
        """.trimIndent()
        val src = ArmTargetBounds.memorySource(
            mapOf(
                "configuration/items/i.yml" to """
                    items:
                      create:two:
                        model:
                          path: create:block/two
                """.trimIndent(),
                "configuration/furniture/f.yml" to furniture,
                "resourcepack/assets/create/models/block/two.json" to
                    """{"elements": [{"from": [0,0,0], "to": [16,16,16]}]}""",
            ),
        )
        val ground = ArmTargetBounds.of(ArmTargetBounds.Target("create:two", 0, 64, 0), src)
        val vertical = ArmTargetBounds.of(
            ArmTargetBounds.Target("create:two", 0, 64, 0, variant = "vertical"),
            src,
        )
        assertIs<ArmTargetBounds.Result.Known>(ground)
        assertIs<ArmTargetBounds.Result.Known>(vertical)
        // ground 的 translation 是 0.5、vertical 是 0.25，底面必然不同
        assertEquals(64.0, ground.world.minY, 1e-9)
        assertEquals(64.0 - 0.25, vertical.world.minY, 1e-9, "显式变体的 translation 必须生效")
    }

    @Test
    fun `原版箱子给真实渲染几何：14 宽、锁扣凸到 z16`() {
        // 证据：官方客户端 ChestModel.createSingleBodyLayer()
        //   bottom addBox(1,0,1,14,10,14) / lid addBox(1,0,0,14,5,14)@(0,9,1)
        //   lock  addBox(7,-2,14,2,4,1)@(0,9,1) → 并集 x1..15 y0..14 z1..16
        // 注意：这是**渲染模型**并集，不是 ChestBlock.SHAPE(1,0,1,15,14,15) 的碰撞口径
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("minecraft:chest", 3, 64, 5),
            depotSource(),
        )
        assertIs<ArmTargetBounds.Result.Known>(result, "箱子应当给出真实渲染几何：$result")
        val w = result.world
        // 锁扣从箱体前脸凸出 1px，所以 z 上界是格底 + 16/16 = 整格边界
        assertEquals(3.0 + 1.0 / 16.0, w.minX, 1e-9)
        assertEquals(3.0 + 15.0 / 16.0, w.maxX, 1e-9)
        assertEquals(64.0, w.minY, 1e-9, "底面贴格底")
        assertEquals(64.0 + 14.0 / 16.0, w.maxY, 1e-9, "高 14px")
        assertEquals(5.0 + 1.0 / 16.0, w.minZ, 1e-9)
        assertEquals(5.0 + 16.0 / 16.0, w.maxZ, 1e-9, "锁扣凸到 z=16，不是碰撞盒的 15")
        // 与碰撞口径的差别必须真的存在，否则说明拿错了来源
        assertTrue(w.maxZ - w.minZ > 14.0 / 16.0, "渲染并集在 Z 上比 14px 碰撞盒宽")
    }

    @Test
    fun `箱子四个朝向绕格中心旋转，锁扣始终凸出在该朝向正面`() {
        // 真实矩阵：rotationAround(Y, -facing.toYRot(), 0.5, 0, 0.5)，绕格中心、不是 item NONE 的 R_y180。
        // 闭合 union 未旋转 = x1..15 y0..14 z1..16（像素），逐向结果（像素）：
        //   SOUTH(0)   x1..15 y0..14 z1..16   → 锁扣在 +Z 前脸
        //   WEST(90)   x0..15 y0..14 z1..15   → 锁扣在 -X 前脸
        //   NORTH(180) x1..15 y0..14 z0..15   → 锁扣在 -Z 前脸
        //   EAST(270)  x1..16 y0..14 z1..15   → 锁扣在 +X 前脸
        data class Expect(val xMin: Double, val xMax: Double, val zMin: Double, val zMax: Double)
        val table = mapOf(
            0f to Expect(1.0, 15.0, 1.0, 16.0),
            90f to Expect(0.0, 15.0, 1.0, 15.0),
            180f to Expect(1.0, 15.0, 0.0, 15.0),
            270f to Expect(1.0, 16.0, 1.0, 15.0),
        )
        for ((yaw, e) in table) {
            val r = ArmTargetBounds.of(
                ArmTargetBounds.Target("minecraft:chest", 0, 64, 0, yawDegrees = yaw),
                depotSource(),
            )
            assertIs<ArmTargetBounds.Result.Known>(r, "yaw=$yaw 应可算：$r")
            assertEquals(e.xMin / 16.0, r.world.minX, 1e-9, "yaw=$yaw 的 x 下界")
            assertEquals(e.xMax / 16.0, r.world.maxX, 1e-9, "yaw=$yaw 的 x 上界")
            assertEquals(e.zMin / 16.0, r.world.minZ, 1e-9, "yaw=$yaw 的 z 下界")
            assertEquals(e.zMax / 16.0, r.world.maxZ, 1e-9, "yaw=$yaw 的 z 上界")
            // 高度与朝向无关
            assertEquals(64.0, r.world.minY, 1e-9, "yaw=$yaw 底面贴格底")
            assertEquals(64.0 + 14.0 / 16.0, r.world.maxY, 1e-9, "yaw=$yaw 高恒 14px")
            // 绕格中心转，AABB 必须仍在格内（不会像绕角转那样甩出去）
            assertTrue(r.world.minX >= -1.0e-9 && r.world.maxX <= 1.0 + 1e-9, "yaw=$yaw 的 X 必须在本格内")
            assertTrue(r.world.minZ >= -1.0e-9 && r.world.maxZ <= 1.0 + 1e-9, "yaw=$yaw 的 Z 必须在本格内")
        }
    }

    @Test
    fun `箱子策略是闭合静态几何，modelPath 里写明不跟踪开盖`() {
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("minecraft:chest", 0, 64, 0),
            depotSource(),
        )
        assertIs<ArmTargetBounds.Result.Known>(result)
        assertTrue(result.modelPath.contains("ChestModel"), "要标明几何来自 ChestModel：${result.modelPath}")
        assertTrue(result.modelPath.contains("闭合"), "要标明是闭合静态几何：${result.modelPath}")
    }

    @Test
    fun `双箱报 DOUBLE_CHEST，不拿单箱几何硬套`() {
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("minecraft:chest", 0, 64, 0, chestDouble = true),
            depotSource(),
        )
        assertIs<ArmTargetBounds.Result.Unknown>(result, "双箱必须 Unknown：$result")
        assertEquals(ArmTargetBounds.Reason.DOUBLE_CHEST, result.reason)
        assertTrue(result.detail.contains("TYPE"), "detail 要说明拿不到 ChestBlock.TYPE")
    }

    @Test
    fun `未核出 cuboid 的实体渲染方块仍是 SPECIAL_RENDERER`() {
        // 末影箱/潜影盒/旗帜：同样是实体渲染，但本模块没有核实过它们的 cuboid
        for (id in listOf("minecraft:ender_chest", "minecraft:shulker_box")) {
            val result = ArmTargetBounds.of(ArmTargetBounds.Target(id, 0, 64, 0), depotSource())
            assertIs<ArmTargetBounds.Result.Unknown>(result, "$id 应保持 Unknown：$result")
            assertEquals(ArmTargetBounds.Reason.SPECIAL_RENDERER, result.reason, "$id 的原因")
            assertTrue(result.detail.contains(id), "detail 必须含 ceId")
        }
    }

    @Test
    fun `原版桶无需特例：只要模型资源在，就走通用 JSON 解析`() {
        // 已核实 barrel.json → cube_bottom_top → cube，elements 是整格 0..16。
        // 也就是说桶不需要任何硬编码几何，只要 Source 能读到原版模型即可。
        val src = ArmTargetBounds.memorySource(
            mapOf(
                "resourcepack/assets/minecraft/models/block/barrel.json" to """
                    {"parent": "minecraft:block/cube_bottom_top",
                     "textures": {"bottom": "minecraft:block/barrel_bottom",
                                  "side": "minecraft:block/barrel_side",
                                  "top": "minecraft:block/barrel_top"}}
                """.trimIndent(),
                "resourcepack/assets/minecraft/models/block/cube_bottom_top.json" to
                    """{"parent": "block/cube"}""",
                "resourcepack/assets/minecraft/models/block/cube.json" to
                    """{"parent": "block/block",
                        "elements": [{"from": [0,0,0], "to": [16,16,16]}]}""",
            ),
        )
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("minecraft:barrel", 2, 64, 7, render = ArmTargetBounds.Render.BLOCK_MODEL),
            src,
        )
        assertIs<ArmTargetBounds.Result.Known>(result, "桶有资源时应走通用解析：$result")
        assertEquals("minecraft:block/barrel", result.modelPath)
        // 整格立方体：方块模型路径不做 NONE 居中
        assertEquals(2.0, result.world.minX, 1e-9)
        assertEquals(3.0, result.world.maxX, 1e-9)
        assertEquals(64.0, result.world.minY, 1e-9)
        assertEquals(65.0, result.world.maxY, 1e-9)
        assertEquals(7.0, result.world.minZ, 1e-9)
        assertEquals(8.0, result.world.maxZ, 1e-9)
    }

    // ---------------------------------------------------------------- display_context 分流

    @Test
    fun `select 的 when none 分支被选中，而不是 fallback 手持图标`() {
        // 真实形态（configuration/items/kinetic.yml 的 create:andesite_ladder）：
        // when: none → 方块模型；fallback → create:item/... 手持图标
        val src = ArmTargetBounds.memorySource(
            mapOf(
                "configuration/items/kinetic.yml" to selectItemsYaml,
                "resourcepack/assets/create/models/block/andesite_ladder.json" to
                    """{"elements": [{"from": [0,0,0], "to": [16,16,16]}]}""",
                // 手持图标故意也给一份：选错就会解析到它，尺寸/存在性都能区分
                "resourcepack/assets/create/models/item/andesite_ladder.json" to
                    """{"elements": [{"from": [4,4,4], "to": [12,12,12]}]}""",
            ),
        )
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("create:andesite_ladder", 0, 64, 0, render = ArmTargetBounds.Render.BLOCK_MODEL),
            src,
        )
        assertIs<ArmTargetBounds.Result.Known>(result, "none 分支应命中：$result")
        assertEquals("create:block/andesite_ladder", result.modelPath, "必须走 when: none 的方块模型")
        // 方块模型路径：整格 0..16 → 一格；如果错取手持图标会变成 0.5 格
        assertEquals(1.0, result.world.maxX - result.world.minX, 1e-9)
        assertEquals(1.0, result.world.maxY - result.world.minY, 1e-9)
    }

    @Test
    fun `select 只有 fallback 时报 HANDHELD_ONLY，不拿手持图标当世界几何`() {
        val items = """
            items:
              create:only_hand:
                model:
                  type: minecraft:select
                  property: minecraft:display_context
                  cases:
                    - when: gui
                      model:
                        type: minecraft:model
                        path: create:item/only_hand
                  fallback:
                    type: minecraft:model
                    path: create:item/only_hand
        """.trimIndent()
        val src = ArmTargetBounds.memorySource(
            mapOf(
                "configuration/items/i.yml" to items,
                "resourcepack/assets/create/models/item/only_hand.json" to
                    """{"elements": [{"from": [4,4,4], "to": [12,12,12]}]}""",
            ),
        )
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("create:only_hand", 0, 64, 0, render = ArmTargetBounds.Render.BLOCK_MODEL),
            src,
        )
        assertIs<ArmTargetBounds.Result.Unknown>(result, "只有 fallback 必须报未知：$result")
        assertEquals(ArmTargetBounds.Reason.HANDHELD_ONLY, result.reason)
        assertTrue(result.detail.contains("create:only_hand"), "detail 必须含 ceId")
        assertTrue(result.detail.contains("手持图标"), "detail 要说清是手持图标，便于排查")
    }

    @Test
    fun `select 的 when 支持字符串列表`() {
        val items = """
            items:
              create:multi:
                model:
                  type: minecraft:select
                  property: minecraft:display_context
                  cases:
                    - when: [gui, none]
                      model:
                        type: minecraft:model
                        path: create:block/multi
                  fallback:
                    type: minecraft:model
                    path: create:item/multi
        """.trimIndent()
        val src = ArmTargetBounds.memorySource(
            mapOf(
                "configuration/items/i.yml" to items,
                "resourcepack/assets/create/models/block/multi.json" to
                    """{"elements": [{"from": [0,0,0], "to": [16,8,16]}]}""",
            ),
        )
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("create:multi", 0, 64, 0, render = ArmTargetBounds.Render.BLOCK_MODEL),
            src,
        )
        assertIs<ArmTargetBounds.Result.Known>(result, "$result")
        assertEquals("create:block/multi", result.modelPath)
    }

    @Test
    fun `不认识的 item_model 类型报 UNSUPPORTED_MODEL_TYPE`() {
        val items = """
            items:
              create:composite:
                model:
                  type: minecraft:composite
                  models:
                    - type: minecraft:model
                      path: create:block/composite
        """.trimIndent()
        val src = ArmTargetBounds.memorySource(mapOf("configuration/items/i.yml" to items))
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("create:composite", 0, 64, 0, render = ArmTargetBounds.Render.BLOCK_MODEL),
            src,
        )
        assertIs<ArmTargetBounds.Result.Unknown>(result, "$result")
        assertEquals(ArmTargetBounds.Reason.UNSUPPORTED_MODEL_TYPE, result.reason)
        assertTrue(result.detail.contains("minecraft:composite"), "detail 要带出不认识的类型")
    }

    @Test
    fun `非 identity 的 display none 报 UNVERIFIED_DISPLAY_TRANSFORM，不猜组合顺序`() {
        val src = ArmTargetBounds.memorySource(
            mapOf(
                "configuration/items/i.yml" to """
                    items:
                      create:shifted:
                        model:
                          path: create:block/shifted
                """.trimIndent(),
                "resourcepack/assets/create/models/block/shifted.json" to """
                    {"elements": [{"from": [0,0,0], "to": [16,16,16]}],
                     "display": {"none": {"translation": [0, 4, 0], "scale": [0.5, 0.5, 0.5]}}}
                """.trimIndent(),
            ),
        )
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("create:shifted", 0, 64, 0, render = ArmTargetBounds.Render.BLOCK_MODEL),
            src,
        )
        assertIs<ArmTargetBounds.Result.Unknown>(result, "非 identity 的 display.none 不能猜：$result")
        assertEquals(ArmTargetBounds.Reason.UNVERIFIED_DISPLAY_TRANSFORM, result.reason)
    }

    @Test
    fun `identity 的 display none 正常通过`() {
        val src = ArmTargetBounds.memorySource(
            mapOf(
                "configuration/items/i.yml" to """
                    items:
                      create:plain:
                        model:
                          path: create:block/plain
                """.trimIndent(),
                "resourcepack/assets/create/models/block/plain.json" to """
                    {"elements": [{"from": [0,0,0], "to": [16,16,16]}],
                     "display": {"none": {"rotation": [0,0,0], "translation": [0,0,0], "scale": [1,1,1]}}}
                """.trimIndent(),
            ),
        )
        val result = ArmTargetBounds.of(
            ArmTargetBounds.Target("create:plain", 0, 64, 0, render = ArmTargetBounds.Render.BLOCK_MODEL),
            src,
        )
        assertIs<ArmTargetBounds.Result.Known>(result, "$result")
    }
}
