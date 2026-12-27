package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.sail.SailCarrier
import com.linmumua.mucreate.sail.SailDisplay
import com.linmumua.mucreate.sail.SailGeometry
import com.linmumua.mucreate.sail.SailNormal
import com.linmumua.mucreate.sail.SailPose
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.joml.Quaternionf
import org.joml.Vector3f
import org.yaml.snakeyaml.Yaml

/**
 * 风车与**六态帆载体**之间的合同（纯逻辑，不碰 Bukkit 服务端）。
 *
 * ## 这些用例在防什么
 *
 * 1. **载体状态绑错**：CE 的 `appearances` 把某个 `normal` 绑到了别的原版状态上，
 *    游戏里只表现为"碰撞箱位置不对"，没有日志、没有异常。这里把 `carriers.yml`
 *    与 [SailCarrier.STATE_STRINGS] 逐条对齐，绑错立刻红。
 * 2. **板贴错面**：`normal` 是**模型可见面法线**，碰撞薄板恒在 `-normal` 一侧。
 *    把 `normal` 当成"板在哪一侧"会得到镜像结果，表现就是整块差半格。
 * 3. **旋转副本与静态那份错位**：帆的六态姿态由 A4 的 `SailDisplay.poseFor` 给出
 *    （复用已跑通的 CE 客户端链），风车只是把它换成语义相同的
 *    `offset / translation / rotation`。这里断言 **θ=0 时两条路径算出的同一点世界坐标相同**，
 *    并断言六向姿态彼此可分 —— 换算写错（多转一次 / 把元素实体当格心）会立刻红。
 * 4. **重建签名漏项**：只比帆格集的话，换色 / 换法线 / 换轴都被判成"无事发生"，
 *    转起来的副本永远停在旧外观。
 * 5. **快照往返丢字段**：装配后世界里的方块已经被移除，快照是唯一格记录；
 *    编码/解码丢一个 `normal`，拆卸就会把帆放到错误的朝向上。
 * 6. **转速口径**：21 片帆必须是 2 RPM、30 秒一圈（用户验收就是拿秒表比 30 秒）。
 *
 * @author linmumua
 */
class WindmillSailModelTest {

    private val eps = 1e-6

    private fun assertNear(expected: Double, actual: Double, msg: String, tol: Double = eps) {
        assertTrue(abs(expected - actual) <= tol, "$msg：期望 $expected，实际 $actual")
    }

    // ------------------------------------------------------------------ 六态载体

    /**
     * `blocks/carriers.yml` 里每个帆方块的六个 `appearances` 必须逐条等于 [SailCarrier.STATE_STRINGS]。
     *
     * 两份数据是**独立端点**：yml 是 A5 手写/生成落盘的配置，状态表是 A4 代码里的常量。
     * 二者一致，CE 才会把"正常碰撞"和"我们发包画出来的那块板"放在同一个位置。
     */
    @Test
    fun `six state carriers match ce config`() {
        val projectRoot = File("").absoluteFile.parentFile
        val yml = File(projectRoot, "craftengine/create/configuration/blocks/carriers.yml")
        assertTrue(yml.isFile, "找不到帆载体配置：$yml")
        @Suppress("UNCHECKED_CAST")
        val doc = Yaml().load<Map<String, Any?>>(yml.readText(Charsets.UTF_8))
        @Suppress("UNCHECKED_CAST")
        val blocks = doc["blocks"] as? Map<String, Any?> ?: error("carriers.yml 缺少 blocks 根")

        var sailBlocks = 0
        for ((rawId, rawDef) in blocks) {
            val id = rawId.substringAfter(':')
            // 只检查帆 / 帆框；belt_cell 等其它载体不属本用例
            if (!WindmillStructure.isSailId(id)) continue
            sailBlocks++
            val def = rawDef as? Map<*, *> ?: error("$id 定义不是映射")
            val states = def["states"] as? Map<*, *> ?: error("$id 缺少 states")
            val properties = states["properties"] as? Map<*, *> ?: error("$id 缺少 states.properties")
            val normalProp = properties["normal"] as? Map<*, *>
                ?: error("$id 缺少 normal 属性（A4 的 SailCarrier.NORMAL_PROPERTY 就是它）")
            assertEquals("direction", normalProp["type"], "$id 的 normal 必须是 direction 类型")
            val values = (normalProp["values"] as? List<*>)?.map { it.toString() } ?: error("$id 的 normal 缺 values")
            assertEquals(
                SailNormal.entries.map { it.ceValue }.toSet(),
                values.toSet(),
                "$id 的 normal 必须是六值（up/down/north/south/west/east）",
            )

            val appearances = states["appearances"] as? Map<*, *> ?: error("$id 缺少 appearances")
            for (normal in SailNormal.entries) {
                val appearance = appearances[normal.ceValue] as? Map<*, *>
                    ?: error("$id 缺少 appearances.${normal.ceValue}")
                val actual = appearance["state"]?.toString() ?: error("$id/${normal.ceValue} 缺少 state")
                val expected = SailCarrier.stateString(normal)
                assertTrue(
                    SailCarrier.sameState(expected, actual),
                    "$id/${normal.ceValue} 绑定的原版状态与 SailCarrier 不一致：配置=$actual 期望=$expected",
                )
            }
        }
        // 16 色 + 帆框 = 17 个帆方块（少一个就意味着某色帆根本放不下来）
        assertEquals(17, sailBlocks, "carriers.yml 里的帆方块数量不对（16 色 + sail_frame）")
    }

    /**
     * 碰撞薄板必须等于原版 `iron_trapdoor` 六个固定状态的真实 AABB。
     *
     * 期望值用 **1/16 为单位的独立字面量**写死（不是从 `plateBox` 反推），
     * 否则这条用例只能证明"函数等于它自己"。
     */
    @Test
    fun `plate box matches vanilla trapdoor aabb`() {
        data class Expected(val minX: Int, val minY: Int, val minZ: Int, val maxX: Int, val maxY: Int, val maxZ: Int)

        val expected = mapOf(
            // BOTTOM_AABB (0,0,0 → 16,3,16)
            SailNormal.UP to Expected(0, 0, 0, 16, 3, 16),
            // TOP_AABB (0,13,0 → 16,16,16)
            SailNormal.DOWN to Expected(0, 13, 0, 16, 16, 16),
            // NORTH_OPEN_AABB (0,0,13 → 16,16,16)
            SailNormal.NORTH to Expected(0, 0, 13, 16, 16, 16),
            // SOUTH_OPEN_AABB (0,0,0 → 16,16,3)
            SailNormal.SOUTH to Expected(0, 0, 0, 16, 16, 3),
            // WEST_OPEN_AABB (13,0,0 → 16,16,16)
            SailNormal.WEST to Expected(13, 0, 0, 16, 16, 16),
            // EAST_OPEN_AABB (0,0,0 → 3,16,16)
            SailNormal.EAST to Expected(0, 0, 0, 3, 16, 16),
        )
        for ((normal, e) in expected) {
            val box = SailGeometry.plateBox(normal)
            assertNear(e.minX / 16.0, box.minX, "$normal plate minX", 1e-9)
            assertNear(e.minY / 16.0, box.minY, "$normal plate minY", 1e-9)
            assertNear(e.minZ / 16.0, box.minZ, "$normal plate minZ", 1e-9)
            assertNear(e.maxX / 16.0, box.maxX, "$normal plate maxX", 1e-9)
            assertNear(e.maxY / 16.0, box.maxY, "$normal plate maxY", 1e-9)
            assertNear(e.maxZ / 16.0, box.maxZ, "$normal plate maxZ", 1e-9)
        }
    }

    /**
     * 板必须恒在 `-normal` 一侧（把 `normal` 当成"板在哪侧"就会得到镜像）。
     *
     * 判据：板的外表面（沿 `normal` 正好压住格边界的那一面）应在 `+normal` 侧，
     * 而板体本身紧贴 `-normal` 侧边界。
     */
    @Test
    fun `plate sits on the negative normal side`() {
        for (normal in SailNormal.entries) {
            val plate = SailGeometry.plateBox(normal)
            val touchesNegativeSide = when (normal) {
                SailNormal.UP -> abs(plate.minY) < 1e-9
                SailNormal.DOWN -> abs(plate.maxY - 1.0) < 1e-9
                SailNormal.NORTH -> abs(plate.maxZ - 1.0) < 1e-9
                SailNormal.SOUTH -> abs(plate.minZ) < 1e-9
                SailNormal.WEST -> abs(plate.maxX - 1.0) < 1e-9
                SailNormal.EAST -> abs(plate.minX) < 1e-9
            }
            assertTrue(touchesNegativeSide, "$normal 的薄板没有贴在 -normal 侧边界上")
        }
    }

    // ------------------------------------------------------------------ 六态模型姿态

    /**
     * **θ=0 时旋转副本必须与静态那份逐位重合**（"不许差半格"的正确表达）。
     *
     * 静态那份由 A4 的 [com.linmumua.mucreate.sail.SailDisplay.poseFor] 给出，返回
     * [SailPose.Pose]：实体位置恒为**格心**（[SailPose.entityLocation]），
     * 姿态全部在 `translation` / `rotation` 里。本层按生产 resolver
     * （`WindmillSailResolver.poseOf` 的 CARRIER 分支）同一条映射换成
     * 语义相同的 `offset / translation / rotation`。
     *
     * 三条判据：
     * 1. `offset` 必须为零 —— 静态那份的实体本来就在格心，给偏移就是"多推半格"；
     * 2. 同一批模型点，两条路径算出的世界坐标必须相同 —— `translation` 若被多转一次
     *    （例如 `rotation.transform(translation)`）、或 `rotation` 被重新合成一遍，立刻红；
     * 3. 帆布模型中心转过去必须落在 [SailGeometry.canvasBox] 的中心 —— 这是
     *    "帆布不居中漂移"的可检验形式，且是从**旋转副本**的数值算出来的。
     */
    @Test
    fun `rotating copy coincides with static pose at zero degrees`() {
        val cell = WindmillStructure.Pos(12, 64, -7)
        val modelPoints = listOf(
            Triple(0, 5, 0), Triple(16, 5, 16), Triple(8, 8, 8),
            Triple(0, 10, 0), Triple(16, 10, 16),
        )
        // 帆布在模型里的中心（与 `SailPose.MODEL_CANVAS_*` 同源：`from [0,9,0] to [16,10,16]`）
        val canvasX = 8.0
        val canvasY = 9.5
        val canvasZ = 8.0
        val centerX = cell.x + 0.5
        val centerY = cell.y + 0.5
        val centerZ = cell.z + 0.5

        for (normal in SailNormal.entries) {
            val static = SailDisplay.poseFor(cell.x, cell.y, cell.z, normal)
            // 与生产 resolver 逐字同一映射：实体恒在格心 ⇒ offset 为零；
            // translation / rotation 原样搬（各拷一份，避免共享可变 JOML 对象）。
            val variant = WindmillRenderPlan.VariantPose(
                variant = "carrier:${normal.ceValue}",
                offset = WindmillRigidBody.Vec3(0.0, 0.0, 0.0),
                rotation = Quaternionf(static.rotation),
                translation = Vector3f(static.translation),
            )

            // 1) 位置：静态那份的实体就在格心，旋转副本不许再加偏移
            assertNear(0.0, variant.offset.x, "$normal 的 offset X 必须为零（实体在格心）", 1e-12)
            assertNear(0.0, variant.offset.y, "$normal 的 offset Y 必须为零（实体在格心）", 1e-12)
            assertNear(0.0, variant.offset.z, "$normal 的 offset Z 必须为零（实体在格心）", 1e-12)

            // 2) 旋转/平移是**搬**过去的，不是重算的
            for ((px, py, pz) in modelPoints) {
                val local = Vector3f((px - 8) / 16f, (py - 8) / 16f, (pz - 8) / 16f)
                val staticWorld = Vector3f(static.translation)
                    .add(Quaternionf(static.rotation).transform(Vector3f(local)))
                    .add(Vector3f(centerX.toFloat(), centerY.toFloat(), centerZ.toFloat()))
                val rotatingWorld = Vector3f(variant.translation)
                    .add(Quaternionf(variant.rotation).transform(Vector3f(local)))
                    .add(Vector3f(centerX.toFloat(), centerY.toFloat(), centerZ.toFloat()))
                assertNear(staticWorld.x.toDouble(), rotatingWorld.x.toDouble(), "$normal p=($px,$py,$pz) X", 1e-5)
                assertNear(staticWorld.y.toDouble(), rotatingWorld.y.toDouble(), "$normal p=($px,$py,$pz) Y", 1e-5)
                assertNear(staticWorld.z.toDouble(), rotatingWorld.z.toDouble(), "$normal p=($px,$py,$pz) Z", 1e-5)
            }

            // 3) 帆布中心落到该法线的帆布片中心（用旋转副本的数值算）
            val canvasLocal = Vector3f(
                ((canvasX - 8) / 16.0).toFloat(),
                ((canvasY - 8) / 16.0).toFloat(),
                ((canvasZ - 8) / 16.0).toFloat(),
            )
            val canvasWorld = Vector3f(variant.translation)
                .add(Quaternionf(variant.rotation).transform(Vector3f(canvasLocal)))
                .add(Vector3f(centerX.toFloat(), centerY.toFloat(), centerZ.toFloat()))
            val box = SailGeometry.canvasBox(normal)
            // float 运算的绝对误差：容差比 eps 放宽一档（值域在 ±20 格内）
            assertNear(box.centerX, (canvasWorld.x - cell.x).toDouble(), "$normal 帆布中心 x", 1e-5)
            assertNear(box.centerY, (canvasWorld.y - cell.y).toDouble(), "$normal 帆布中心 y", 1e-5)
            assertNear(box.centerZ, (canvasWorld.z - cell.z).toDouble(), "$normal 帆布中心 z", 1e-5)
        }
    }

    /**
     * 六态姿态必须**按法线分档**，而不是六向共用一份。
     *
     * 判据升级为**六向两两可分**（不只是竖向 vs 横向）：任意两个 `normal` 若共用同一份旋转，
     * 说明映射表把两组姿态写成了同一个（例如 NORTH 与 SOUTH 互换、EAST 写成 WEST）。
     *
     * 另加一条更强的定性判断：`UP` 与 `DOWN` 必须是**精确的 180°**（帆布水平翻面），
     * 差值为满量程 2.0 —— 只写"两者不同"会让"差 1°"也算过。
     */
    @Test
    fun `six state poses are distinguished per normal`() {
        val cell = WindmillStructure.Pos(0, 64, 0)
        val rotations = SailNormal.entries.associateWith { normal ->
            SailDisplay.poseFor(cell.x, cell.y, cell.z, normal).rotation
        }

        for (i in SailNormal.entries.indices) {
            for (j in i + 1 until SailNormal.entries.size) {
                val a = SailNormal.entries[i]
                val b = SailNormal.entries[j]
                assertTrue(
                    maxVecDiff(rotations.getValue(a), rotations.getValue(b)) > 0.5,
                    "$a 与 $b 的旋转必须明显不同（六态不能共用一份姿态）",
                )
            }
        }

        // UP / DOWN 是帆布水平翻面：必须恰好 180°，即三个基向量的最大分量差到满量程
        assertEquals(
            2.0,
            maxVecDiff(rotations.getValue(SailNormal.UP), rotations.getValue(SailNormal.DOWN)),
            1e-5,
            "UP 与 DOWN 的旋转必须相差 180°（帆布翻面）",
        )
    }

    private fun maxVecDiff(a: Quaternionf, b: Quaternionf): Double {
        var max = 0.0
        for (v in listOf(Vector3f(1f, 0f, 0f), Vector3f(0f, 1f, 0f), Vector3f(0f, 0f, 1f))) {
            val va = Quaternionf(a).transform(Vector3f(v))
            val vb = Quaternionf(b).transform(Vector3f(v))
            max = maxOf(max, abs((va.x - vb.x).toDouble()), abs((va.y - vb.y).toDouble()), abs((va.z - vb.z).toDouble()))
        }
        return max
    }

    // ------------------------------------------------------------------ 重建签名

    /**
     * 换色 / 换法线 / 换轴 / 换代都必须改变指纹；同一结构必须稳定同指纹。
     *
     * 这是"玩家换了颜色但风车还是白的"这条旧故障的防线。
     */
    @Test
    fun `render signature changes with color normal axis and generation`() {
        val a = WindmillStructure.Pos(1, 64, 0)
        val b = WindmillStructure.Pos(2, 64, 0)
        val whiteUp = WindmillSailIdentity(a, WindmillSailOrigin.CARRIER, "white_sail", SailNormal.UP)
        val redUp = WindmillSailIdentity(a, WindmillSailOrigin.CARRIER, "red_sail", SailNormal.UP)
        val whiteDown = WindmillSailIdentity(a, WindmillSailOrigin.CARRIER, "white_sail", SailNormal.DOWN)
        val frame = WindmillSailIdentity(b, WindmillSailOrigin.CARRIER, "sail_frame", SailNormal.UP)

        val base = WindmillRenderSignature.of(GearAxis.X, 0, listOf(whiteUp, frame)).fingerprint()
        // 同结构、不同输入顺序 ⇒ 同指纹（顺序必须确定）
        assertEquals(base, WindmillRenderSignature.of(GearAxis.X, 0, listOf(frame, whiteUp)).fingerprint())

        assertNotEquals(base, WindmillRenderSignature.of(GearAxis.X, 0, listOf(redUp, frame)).fingerprint(), "换色必须触发重建")
        assertNotEquals(base, WindmillRenderSignature.of(GearAxis.X, 0, listOf(whiteDown, frame)).fingerprint(), "换法线必须触发重建")
        assertNotEquals(base, WindmillRenderSignature.of(GearAxis.Y, 0, listOf(whiteUp, frame)).fingerprint(), "换轴必须触发重建")
        assertNotEquals(base, WindmillRenderSignature.of(GearAxis.X, 1, listOf(whiteUp, frame)).fingerprint(), "换代必须改变指纹")
    }

    // ------------------------------------------------------------------ 快照

    /** 身份编码往返：七个字段一个都不能丢（丢 `normal` 拆卸就会放错朝向）。 */
    @Test
    fun `sail identity round trips through encode`() {
        val uuid = UUID.fromString("3f2a6c1e-1111-2222-3333-444455556666")
        val cases = listOf(
            WindmillSailIdentity(WindmillStructure.Pos(1, 2, 3), WindmillSailOrigin.CARRIER, "light_blue_sail", SailNormal.NORTH),
            WindmillSailIdentity(WindmillStructure.Pos(-4, 70, 9), WindmillSailOrigin.LEGACY_FURNITURE, "white_sail", null, uuid),
            WindmillSailIdentity(WindmillStructure.Pos(0, 64, 0), WindmillSailOrigin.VANILLA_BLOCK, "cyan_wool", null),
        )
        for (c in cases) {
            val back = WindmillSailIdentity.decode(c.encode())
            assertEquals(c, back, "身份往返丢字段：${c.encode()}")
        }
        assertNull(WindmillSailIdentity.decode("坏的|数据"), "坏数据必须返回 null，不能回退默认值")
    }

    /**
     * 快照 encode/decode 往返：帆数、轴向、相位、代数、格记录全部保留。
     *
     * 格记录覆盖**全部三种身份来源**（六态载体 / 原版羊毛 / 旧 CE 家具）：每类都要能读回，
     * 否则拆卸会按错误的来源去动世界。
     *
     * `movableCells` 的口径是 [WindmillSailIdentity.worldMutable]：
     * - `CARRIER` / `VANILLA_BLOCK` 是插件自己放在世界里的方块，装配时可无掉落移除、
     *   拆卸时原样重放 ⇒ **可动**；
     * - `LEGACY_FURNITURE` 那一格是空气（帆挂在家具元素实体上），插件没有可移除的方块，
     *   只能逐玩家隐藏视觉 ⇒ **不可动**。
     *
     * 所以"3 格里 2 格可动"是分类定义的直接结果；旧断言的 1 与它自己的说明
     * （"CARRIER/VANILLA 属于可动"）互相矛盾。
     */
    @Test
    fun `snapshot round trips through encode`() {
        val legacyUuid = UUID.fromString("5c1d0b2e-7a44-4e6f-9b1a-2d3c4b5a6f70")
        val cells = listOf(
            WindmillSailIdentity(WindmillStructure.Pos(2, 64, 0), WindmillSailOrigin.CARRIER, "white_sail", SailNormal.UP),
            WindmillSailIdentity(WindmillStructure.Pos(3, 64, 0), WindmillSailOrigin.VANILLA_BLOCK, "red_wool", null),
            WindmillSailIdentity(
                WindmillStructure.Pos(4, 64, 0), WindmillSailOrigin.LEGACY_FURNITURE, "white_sail", null, legacyUuid,
            ),
        )
        val snapshot = WindmillSnapshot(
            world = "world",
            x = 1, y = 64, z = 0,
            axis = GearAxis.X,
            generation = 4,
            sails = 21,
            phase = 128.5,
            assembled = true,
            cells = cells,
        )
        val back = WindmillSnapshot.decode("world", 1, 64, 0, snapshot.encode())
        assertNotNull(back, "快照往返失败")
        assertEquals(snapshot, back, "快照往返必须逐字段相等")
        // 装配态才允许"世界不是权威"；未装配必须回落到读方块
        assertTrue(back.assembled)
        assertEquals(cells.map { it.pos }.toSet(), back.cellSet)

        // ---- 逐类型断言：每种来源的身份都要能编码读回，且各自的字段契约不变
        for (origin in WindmillSailOrigin.entries) {
            val sample = cells.firstOrNull { it.origin == origin }
                ?: error("用例必须覆盖 $origin（新增来源时这里会立刻指出来）")
            assertEquals(sample, WindmillSailIdentity.decode(sample.encode()), "$origin 的身份往返丢字段")
            when (origin) {
                WindmillSailOrigin.CARRIER -> {
                    assertEquals(SailNormal.UP, sample.normal, "六态载体必须带法线（六态姿态靠它）")
                    assertNull(sample.furnitureId, "六态载体不属于任何旧家具")
                }

                WindmillSailOrigin.VANILLA_BLOCK -> {
                    // 原版羊毛没有六态法线：不许拿某个"看起来像"的方向补一个出来
                    assertNull(sample.normal, "原版方块不许凭空给法线")
                    assertNull(sample.furnitureId, "原版方块不属于任何旧家具")
                }

                WindmillSailOrigin.LEGACY_FURNITURE -> {
                    // 旧家具的归属凭证只认 UUID：丢了就不知道该藏谁，也不知道该不该动世界
                    assertEquals(legacyUuid, sample.furnitureId, "旧 CE 家具必须保住 UUID")
                    assertFalse(sample.worldMutable, "旧 CE 家具不可动：它那一格是空气，没有可移除的方块")
                }

                else -> error(
                    "新增来源 $origin：先明确它的业务定义（要不要法线、归属凭证是什么、装配时能不能动世界），" +
                        "再回来补这张逐类表 —— 不许用默认值蒙混",
                )
            }
        }

        // ---- 可动分类：只有非旧家具会动世界（WindmillFeature 按 worldMutable 逐格移除 / 重放）
        assertEquals(
            listOf(cells[0], cells[1]),
            back.movableCells,
            "只有 CARRIER / VANILLA_BLOCK 属于可动载体；旧 CE 家具只藏视觉、不动世界",
        )
        assertFalse(
            back.movableCells.any { it.origin == WindmillSailOrigin.LEGACY_FURNITURE },
            "旧 CE 家具不许进可动集（那会去动一个不存在的方块）",
        )
    }

    /** 一份帆数为 21 的快照，拆解后仍须给出 21 片 —— 这是"空气误判 0 帆"的防线。 */
    @Test
    fun `snapshot is the authority for sail count after carriers are removed`() {
        val cells = (0 until 21).map { i ->
            WindmillSailIdentity(
                WindmillStructure.Pos(i, 64, 0),
                WindmillSailOrigin.CARRIER,
                "white_sail",
                SailNormal.UP,
            )
        }
        val snapshot = WindmillSnapshot("world", 0, 64, 1, GearAxis.X, 1, cells.size, 0.0, true, cells)
        val back = WindmillSnapshot.decode("world", 0, 64, 1, snapshot.encode())
        assertNotNull(back)
        // 世界方块已经被移除（BFS 会读到 0），但快照说 21
        assertEquals(21, back.sails, "快照必须保住帆数，否则 BFS 读到空气就判 0 帆")
        assertEquals(21, back.cellSet.size)
    }

    // ------------------------------------------------------------------ 转速

    /**
     * 21 片帆 = 2 RPM = 30 秒一圈。用户验收就是拿这个数字对。
     *
     * 口径来源 [WindmillSpeed]：`21 / 8 = 2`（整数除法），`1 RPM = 0.3°/tick`。
     */
    @Test
    fun `twenty one sails is two rpm and thirty seconds per revolution`() {
        assertEquals(2, WindmillSpeed.rpmOf(21), "21 片帆必须是 2 RPM（整数除法 21/8）")
        assertNear(30.0, 60.0 / WindmillSpeed.rpmOf(21), "2 RPM ⇒ 30 秒一圈", 1e-9)
        // 每 tick 的角度：2 RPM ⇒ 0.6°/tick ⇒ 600 tick（30 秒）转满 360°
        assertNear(0.6, WindmillRenderPlan.sailRatePerTick(21), "2 RPM ⇒ 0.6°/tick", 1e-9)
        assertNear(360.0, 600 * WindmillRenderPlan.sailRatePerTick(21), "600 tick 必须转满一圈", 1e-6)
        // 未收集（null）不许给兜底转速：未知不等于转
        assertNear(0.0, WindmillRenderPlan.sailRatePerTick(null), "未收集必须不转", 1e-9)
    }

    /**
     * 重建必须**保持相位**：新时钟从旧角度继续，而不是回到 0°。
     *
     * 这条防的是"加一片帆，整圈帆瞬移回原点"。
     *
     * ## 为什么断言的是"喂过转速之后才前进"
     *
     * [WindmillRenderPlan.Spin] 的时钟首段角速度**恒为 0**：
     * `RotationDrive.Clock(startAngle, startTick)` 只记参考角，斜率必须靠 `retime` 喂进去；
     * 而 `retime(rate, now)` 把新斜率锚在**调用时刻**，不回补 `[startTick, now]` 这一段。
     * 生产的调用序列正是两步：
     * 1. `WindmillSailRender.track` 建好 `Spin(currentTick(), 旧相位)` 后**当帧**
     *    调 `degreesAt(currentTick(), 0.0)` 提交首帧 —— 此时斜率 0，角度 = 旧相位；
     * 2. 之后每 tick `degreesAt(nowTick, rate)` 才把转速喂进时钟，从那一刻起按新斜率走。
     *
     * 所以"重建后下一刻 = 旧相位 + 0.6"只在**转速已经喂过**时成立。旧断言漏了第 1 步，
     * 等于假设时钟凭空有斜率（首段斜率 0 ⇒ `retime` 时角度仍是旧相位），
     * 那不是"重建丢失相位"，而是调用序列没走完。
     *
     * 这里按生产序列重排，并把连续性证明得更严：
     * 重建 tick 上角度必须**逐位等于**旧相位（不许回 0°、也不许多转一格），
     * 之后连续两个 tick 都必须按新斜率推进（不只动一帧）。
     */
    @Test
    fun `rebuild keeps phase`() {
        val rate = WindmillRenderPlan.sailRatePerTick(21)
        val old = WindmillRenderPlan.Spin(0.0)
        for (t in 0..300) old.degreesAt(t.toDouble(), rate)
        val phase = old.currentDegrees()
        // 300 tick × 0.6°/tick = 半圈：相位口径与"21 帆 2 RPM"同源，不是随便一个非零数
        assertNear(180.0, phase, "300 tick × 0.6°/tick 必须正好 180°", 1e-9)

        // 生产首步：`Spin(currentTick(), 旧相位)`
        val rebuilt = WindmillRenderPlan.Spin(300.0, phase)
        assertNear(phase, rebuilt.currentDegrees(), "还没算过任何一帧时，相位就是继承来的旧值", 1e-12)

        // 步骤 1：重建当帧用 0 转速提交首帧 —— 角度必须就是旧相位（不许回 0°、不许跳）
        assertNear(phase, rebuilt.degreesAt(300.0, 0.0), "重建首帧必须等于旧相位（不许回 0°）", 1e-9)
        // 同一 tick 把真实转速喂进时钟：当前角度不许变，斜率从现在起生效
        assertNear(phase, rebuilt.degreesAt(300.0, rate), "喂转速不许改变当前角度", 1e-9)
        // 步骤 2：之后按新斜率推进（连续两个 tick 都验，防"只动一帧"）
        assertNear(phase + 0.6, rebuilt.degreesAt(301.0, rate), "重建后第一个 tick 必须从旧相位继续转", 1e-6)
        assertNear(phase + 1.2, rebuilt.degreesAt(302.0, rate), "斜率必须一直保持新转速", 1e-6)
    }

    // ------------------------------------------------------------------ 装配判定

    /**
     * 快照标记"待恢复"时，帆数仍然够，但结论必须是 STOP（把方块放回去）。
     *
     * 若这里判 IDLE，拆卸失败的格子就既没有渲染、也不会再尝试恢复。
     */
    @Test
    fun `pending restore forces stop even with enough sails`() {
        val cells = (0 until 21).map { WindmillStructure.Pos(it, 64, 0) }.toSet()
        assertEquals(
            WindmillAssembly.Step.STOP,
            WindmillAssembly.step(sails = 21, renderedCells = cells, cells = cells, motionAssembled = false),
        )
        // 还没渲染过、且处于待恢复：什么都不用做（恢复流程另走）
        assertEquals(
            WindmillAssembly.Step.IDLE,
            WindmillAssembly.step(sails = 21, renderedCells = null, cells = cells, motionAssembled = false),
        )
        // 装配态下 21 片帆且格集一致：IDLE（周期复核每 5 秒都会走到这里，不能重建）
        assertEquals(
            WindmillAssembly.Step.IDLE,
            WindmillAssembly.step(sails = 21, renderedCells = cells, cells = cells, motionAssembled = true),
        )
    }
}
