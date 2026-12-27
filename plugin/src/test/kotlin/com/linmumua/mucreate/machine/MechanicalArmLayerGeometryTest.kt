package com.linmumua.mucreate.machine

import com.linmumua.mucreate.machine.logistics.ModelBounds
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 动力臂「一套底座 + 一套关节」的**几何合同**：两层必须落在同一套世界 Y 上。
 *
 * ## 这条测试防的是什么（都是实机上只表现为"看着不对"的静默走形）
 *
 * 1. **底座板被抬高半格**。底座板由 [MachineBaseDisplay] 发包，锚点取
 *    [MachineCarrier.anchorLocation]（X/Z = 方块水平中心、Y = **格底面**），
 *    而 `translation.y` 是照 CE 家具配置逐字抄的。一旦锚点换成方块中心
 *    （曾经的写法），五台底座会整体抬高 0.5 格：动力臂的铜板从 `0..0.375` 抬到
 *    `0.5..0.875`，正好压进 [com.linmumua.mucreate.machine.logistics.ArmAnimator]
 *    的底座关节（Joint 1），表现为"铜板嵌在关节里、格底空半格"—— 没有任何异常日志。
 * 2. **底座板与关节重叠 / 错位**。铜板是原版 `block.json` 里唯一的 `Base` 元素
 *    （0..6px），关节层是 `base_part.json` 的 `Joint 1`（6..10px）。
 * 3. **整台臂被刚性旋转**。关节的取放动作来自 `ArmPoseMath`（底座 `baseAngle` +
 *    三段关节角），由 `ArmAnimator` 逐帧驱动；底座板的 yaw 只让铜板随放置朝向转。
 *
 * ## 为什么复用 [ModelBounds] 而不是自己读 from/to
 *
 * 本测试早先版本用 `jsonPrimitive.asInt` 读 `from[1]`，把 `blaze_burner` 的
 * **−0.5 像素**截断成 `0`，于是那条断言算出 `0.03125` 并误报"底座浮空"。
 * 真实模型的像素坐标**可以是小数、可以越界**（`funnel` 有 `-2` 与 `18.1`），
 * 还会带元素 `rotation` / 父链继承 —— 这些 [ModelBounds] 都已按资源包语义实现并有自己的
 * 单测（`ModelBoundsTest`）。这里只做"取真实包围盒 → 用已验证的世界算式落到格内"，
 * 不再另造一份解析。
 *
 * ## 口径来源（不是猜的）
 *
 * [ModelBounds.toWorldDisplayNone] 的 KDoc 记了两处**精确**交叉验证：`create:depot`
 * （translation `0,0.5,0`、模型 y∈[0,13]px → 底面恰为格底、顶面恰为 13/16，
 * 与 `DepotDisplayMath.SURFACE_Y` 逐位相同）与 `create:andesite_funnel`
 * （translation.y `0.8125`、最小 y `−5px` → 底面恰为格底）。
 *
 * @author linmumua
 */
class MechanicalArmLayerGeometryTest {

    private val modelsRoot: File = listOf(
        File("../craftengine/create/resourcepack/assets/create/models"),
        File("craftengine/create/resourcepack/assets/create/models"),
    ).first { it.isDirectory }

    /**
     * 模型 id（`create:` 命名空间）→ 真实像素包围盒；解析失败直接失败，不静默跳过。
     *
     * **文件文本必须原样交给生产 API，测试侧不做任何规整。**
     *
     * 本包的模型 JSON 是 Blockbench / `tools/gen_arm_parts.py` 产出的**TAB 缩进**文件，
     * 而 [ModelBounds] 走 `CeYaml.loadMap`（SnakeYAML，YAML 规范禁止 TAB 缩进）。
     * 这条链路在运行期是活跃的（`ArmPointBounds` 用它算取放点的模型框），所以
     * 「SnakeYAML 读不了 TAB 缩进的模型 JSON」是**生产缺陷**，必须由生产侧修
     * （`CeYaml.loadMap` / `ModelBounds` 支持真实 TAB JSON）。
     *
     * 因此这里刻意**不**做 `.replace("\t", "    ")` 之类的预处理：一旦在测试里规整，
     * 生产缺陷就会被测试掩盖，而玩家在实机上看到的是取放点框解析失败（无框/回退）。
     */
    private fun boxOf(modelPath: String): ModelBounds.Box {
        val id = modelPath.substringAfter(':')
        val file = File(modelsRoot, id + ".json")
        assertTrue(file.isFile, "模型文件不存在: $file")
        val parsed = ModelBounds.parseSingle(modelPath, file.readText(Charsets.UTF_8))
        assertIs<ModelBounds.Resolution.Ok>(
            parsed,
            "$modelPath 无法解析（真实模型是 TAB 缩进，生产侧 CeYaml/ModelBounds 必须支持它，" +
                "不得靠测试规整绕过）：$parsed",
        )
        return ModelBounds.boxOf(parsed.model) ?: error("$modelPath 没有任何元素")
    }

    /** 该底座模型在格内的**世界**包围盒（锚点 = 格底心，口径见 [ModelBounds.toWorldDisplayNone]）。 */
    private fun baseWorldBox(base: MachineCarrier.Base, modelPath: String, yaw: Double = 0.0): ModelBounds.Box {
        val px = boxOf(modelPath)
        return ModelBounds.toWorldDisplayNone(
            px = px,
            origin = ModelBounds.cellBottomCenter(0, 0, 0),
            translation = ModelBounds.Vec3(0.0, base.translationY, 0.0),
            yawDegrees = yaw,
        )
    }

    private fun modelOf(id: String): String = when (id) {
        MachineCarrier.BASIN -> "create:block/basin/block"
        MachineCarrier.BLAZE_BURNER -> "create:block/create_blaze_campfire"
        MachineCarrier.CHUTE -> "create:block/chute/block"
        MachineCarrier.DEPOT -> "create:block/depot/block"
        // 机械臂只画底座铜板（block.json 的唯一 Base 元素），关节另有五件
        MachineCarrier.MECHANICAL_ARM -> "create:block/mechanical_arm/block"
        else -> error("$id 没有登记的模型")
    }

    @Test
    fun `底座板锚点在格底面 模型底面正好落在 0`() {
        assertEquals(
            0.0, MachineCarrier.ANCHOR_Y,
            "底座展示实体的锚点 Y 必须是格底面：CE 家具元素原点在格底心，" +
                "改成方块中心会让五台底座整体抬高半格",
        )
        // 两处锚点实现必须逐字一致：这里的 [MachineCarrier.ANCHOR_Y] 与世界化的权威口径
        // [ModelBounds.cellBottomCenter] 是同一个量（Y = 格底，不带 +0.5）。
        // `anchorLocation` 需要真实 World，无服务端测试里改为逐字钉住常量本身。
        val anchor = ModelBounds.cellBottomCenter(3, 64, -7)
        assertEquals(64.0, anchor.y, 1e-12, "格底心的 Y 就是格底，不带 +0.5")
        assertEquals(3.5, anchor.x, 1e-12)
        assertEquals(-6.5, anchor.z, 1e-12)
        assertEquals(
            anchor.y - 64.0, MachineCarrier.ANCHOR_Y, 1e-12,
            "MachineCarrier.ANCHOR_Y 必须等于『格底心相对格底的 Y 偏移』= 0；" +
                "两者一旦分叉，底座视觉与 ModelBounds 的世界化就会各说各话",
        )

        for (id in MachineCarrier.IDS) {
            val base = MachineCarrier.baseOf(id) ?: error("$id 缺少基座参数")
            val world = baseWorldBox(base, modelOf(id))
            // 精确到 1e-9：五台都是**精确**落在格底（含 blaze_burner 的 -0.5px 模型底）。
            // 不放宽到"近似 0"：那会让真正浮空 1px 的改动悄悄通过。
            assertEquals(
                0.0, world.minY, 1e-9,
                "$id 的底座视觉底面落在 ${world.minY} 而不是格底（模型 ${modelOf(id)}, " +
                    "translation.y=${base.translationY}）：会整体浮空/陷地",
            )
        }
    }

    @Test
    fun `换回方块中心锚点会让五台整体抬高半格`() {
        // 反向断言：把锚点改成方块中心（历史 bug）时，五台底面**都不是 0**，
        // 且恰好高出 0.5。这条保证上一个测试真的能失败，而不是恒真。
        for (id in MachineCarrier.IDS) {
            val base = MachineCarrier.baseOf(id) ?: error("$id 缺少基座参数")
            val px = boxOf(modelOf(id))
            val wrong = ModelBounds.toWorldDisplayNone(
                px = px,
                origin = ModelBounds.Vec3(0.5, 0.5, 0.5),
                translation = ModelBounds.Vec3(0.0, base.translationY, 0.0),
            )
            assertTrue(
                abs(wrong.minY - 0.5) < 1e-9,
                "$id 用方块中心锚点时应恰好抬高 0.5（实得 ${wrong.minY}）：" +
                    "这正是『底座嵌进关节、格底空半格』的成因",
            )
        }
    }

    @Test
    fun `动力臂底座板严格低于底座关节 不重叠`() {
        val plate = MachineCarrier.baseOf(MachineCarrier.MECHANICAL_ARM) ?: error("机械臂缺少基座参数")
        val plateWorld = baseWorldBox(plate, "create:block/mechanical_arm/block")
        val plateTop = plateWorld.maxY

        val jointPx = boxOf("create:block/mechanical_arm/base_part")
        // 关节层锚点是**方块中心**（ArmAnimator 把五个部件都放在方块中心），
        // 底座步骤的 translation.y = 0.25（ArmPoseMath.baseStep）——按同一条世界算式换算。
        val jointWorld = ModelBounds.toWorldDisplayNone(
            px = jointPx,
            origin = ModelBounds.Vec3(0.5, 0.5, 0.5),
            translation = ModelBounds.Vec3(0.0, 0.25, 0.0),
        )

        assertTrue(
            plateTop < jointWorld.minY,
            "底座板顶($plateTop) 必须低于底座关节底(${jointWorld.minY})：否则铜板会嵌进关节，" +
                "实机表现就是『底座压在臂身上、格底空半格』",
        )
        assertEquals(
            0.375, plateTop, 1e-9,
            "底座板是 16×6×16 的铜板，顶面必须在 0.375；改动会觉得整台臂的底座变厚/变薄",
        )
        // 原版两块之间本来就有一段可见的颈（0.375 → 0.625），不要为了"合缝"把关节往下拉：
        // 那会把整条关节链（ORIGIN_Y = 0.875 的肩点）一起带偏。
        assertEquals(
            0.625, jointWorld.minY, 1e-9,
            "底座关节的底部必须留在 0.625（原版 partial 经 base 平移 0.25 后的落点）；" +
                "把它下移会连带改变肩点 ORIGIN_Y 与取放可达范围",
        )
    }

    @Test
    fun `包层底座只能是铜板 不能退回整臂模型`() {
        val base = MachineCarrier.baseOf(MachineCarrier.MECHANICAL_ARM) ?: error("机械臂缺少基座参数")
        assertEquals(
            "create:mechanical_arm_plate", base.itemId,
            "包层底座必须承载 create:mechanical_arm_plate（原版 block.json 的 Base 元素）；" +
                "若改成 create:mechanical_arm，物品模型是整台臂 item.json，" +
                "会再画一台静止整臂盖住 ArmAnimator 的五个关节",
        )
        // 铜板的世界高度是 0..0.375：一个 6px 厚的整格板。若指到整臂模型，这个高度会变成
        // 远超一格（item.json 的 Y 到 0.84375 之上），第一个测试也会随之失败。
        val plate = baseWorldBox(base, "create:block/mechanical_arm/block")
        assertEquals(0.375, plate.maxY - plate.minY, 1e-9, "铜板厚度必须是 6/16 格")
        assertFalse(
            plate.minY < -1e-9,
            "铜板不能低于格底：${plate.minY}",
        )
    }
}
