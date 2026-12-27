package com.linmumua.mucreate.machine

import org.yaml.snakeyaml.Yaml
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 五台机械件载体迁移的**静态合同测试**：只读配置与纯函数，不需要服务端。
 *
 * ## 为什么这些断言值得存在
 *
 * 这批改造把 5 台的"新放置来源"从 CE 家具根换成了 CE 方块载体。换错的代价不是报错，
 * 而是**静默走形**：
 * - 载体若被做成非整格 / 多出碰撞元素，玩家会撞到与旧家具不同的形状（旧家具是 shulker
 *   `scale: 1.0`，即整格 (0,0,0)→(1,1,1)）；
 * - 物品若仍绑 `furniture_item`，新放置会**继续造 CE 家具根**，这次迁移等于没做；
 * - 旧家具定义若被删，**旧世界里的根将无法解析**（既看不见也拆不掉），而本批明确不做
 *   旧存量换根迁移，只能靠定义留着让旧根继续可用；
 * - 基座朝向若丢了 `snapYaw(playerYaw + 180)` 口径，机器会整体反装 90°/180°。
 *
 * 所以这里钉住四件事：id 白名单、基座参数、朝向口径、**配置三侧的一致形态**。
 *
 * ## 本测试覆盖不到的（如实标注，不谎报）
 *
 * - 包实体是否真的发出去（要跑服务端 + ProtocolLib）；
 * - 事件是否只在消费时取消（要真实右键）；这些由独立审查按代码行核对。
 *
 * @author linmumua
 */
class MachineCarrierContractTest {

    // ---------------------------------------------------------------- 纯函数

    @Test
    fun `本批恰好五台且不含漏斗等后续批次`() {
        assertEquals(
            setOf("basin", "blaze_burner", "chute", "depot", "mechanical_arm"),
            MachineCarrier.IDS,
            "本批只处理这 5 台；漏斗/储罐/绳索等属于后续批次，混进来会让排期说不清",
        )
        // 反向断言：这些是 A5 确认"仍是 furniture_item 且无原生方块"但**不在本批**的件
        for (other in listOf("andesite_funnel", "brass_funnel", "fluid_tank", "creative_fluid_tank", "rope", "chocolate", "creative_crate", "honey")) {
            assertFalse(MachineCarrier.isMachine(other), "$other 不应被本批认领")
        }
    }

    @Test
    fun `命名空间只认 create`() {
        assertEquals("basin", MachineCarrier.machineIdOf("create:basin"))
        assertEquals("basin", MachineCarrier.machineIdOf("basin"), "裸 id 也接受（内部调用常已剥命名空间）")
        assertEquals(null, MachineCarrier.machineIdOf("other:basin"), "别的插件的同名方块不该被接管")
        assertEquals(null, MachineCarrier.machineIdOf("create:andesite_funnel"), "非本批 id 必须返回 null")
        assertEquals(null, MachineCarrier.machineIdOf(null))
    }

    @Test
    fun `载体系方块 id 与家具同名`() {
        for (id in MachineCarrier.IDS) {
            assertEquals("create:$id", MachineCarrier.carrierId(id))
        }
    }

    @Test
    fun `基座参数逐台钉死`() {
        // 机械臂：只画底座板（整臂模型 Y −1.0→0.84，会显示成"不会转的机械臂"）
        val arm = assertNotNull(MachineCarrier.baseOf("mechanical_arm"))
        assertEquals("create:mechanical_arm_plate", arm.itemId)
        assertEquals(0.5, arm.translationY)
        assertEquals(null, arm.lightLevel, "机械臂不该锁亮度")

        // 燃烧室：展示 item 不是家具物品；姿态 0.53125；亮度锁 15
        val burner = assertNotNull(MachineCarrier.baseOf("blaze_burner"))
        assertEquals("create:blaze_campfire_display", burner.itemId)
        assertEquals(0.53125, burner.translationY, "笼子包围盒 minY = -0.5 像素 → (8 - (-0.5)) / 16")
        assertEquals(15, burner.lightLevel, "燃烧室是光源，不锁亮度夜里整台被压暗")

        // 其余三台：整格模型，translation 0.5
        for ((id, item) in listOf("basin" to "create:basin", "chute" to "create:chute", "depot" to "create:depot")) {
            val base = assertNotNull(MachineCarrier.baseOf(id))
            assertEquals(item, base.itemId)
            assertEquals(0.5, base.translationY)
            assertEquals(null, base.lightLevel)
        }
        assertEquals(null, MachineCarrier.baseOf("andesite_funnel"), "非本批不给基座参数")
    }

    @Test
    fun `朝向口径与既有家具放置同源`() {
        // CE ground 变体：yaw = snapYaw(玩家 yaw + 180)，四向量化
        assertEquals(180f, MachineCarrier.groundYaw(0f))
        assertEquals(270f, MachineCarrier.groundYaw(90f))
        assertEquals(90f, MachineCarrier.groundYaw(-90f))
        assertEquals(0f, MachineCarrier.groundYaw(180f))
        // 结果必须落在 [0,360) 且是 90 的倍数
        for (raw in listOf(0f, 17f, 44f, 45f, 46f, 133f, 179f, 271f, 359f, -271f)) {
            val yaw = MachineCarrier.groundYaw(raw)
            assertTrue(yaw >= 0f && yaw < 360f, "yaw=$yaw 越界（raw=$raw）")
            assertEquals(0f, yaw % 90f, "yaw=$yaw 不是 90° 的倍数（raw=$raw）")
        }
    }

    @Test
    fun `朝向介质按父代理裁决分流`() {
        assertEquals(
            setOf("basin", "blaze_burner"),
            MachinePose.PDC_BACKED,
            "basin/blaze 的朝向走区块 PDC；depot/chute/arm 走 logistics.yml。改这张表等于改持久化位置",
        )
    }

    // ---------------------------------------------------------------- 配置三侧一致

    @Test
    fun `物品已切 block_item 且不再绑家具`() {
        for (id in MachineCarrier.IDS) {
            val section = itemSection(id)
            assertTrue(
                section.contains("type: block_item"),
                "create:$id 的物品必须是 block_item（否则新放置继续造 CE 家具根）",
            )
            assertTrue(
                section.contains("block: create:$id"),
                "create:$id 的物品必须绑定到同名载体方块",
            )
            assertFalse(
                section.contains("furniture_item"),
                "create:$id 不应再出现 furniture_item 行为",
            )
            assertFalse(
                Regex("""furniture:\s*create:${Regex.escape(id)}""").containsMatchIn(section),
                "create:$id 不应再绑定家具定义作为新放置来源",
            )
        }
    }

    /**
     * 载体方块的**状态形态**：四台共用透明桶，机械臂用显式固定原版状态。
     *
     * ## 为什么机械臂不再是 `auto_state`
     *
     * `auto_state: {type, id}` 是"由 CE 从状态组里分配/复用一个原版状态"——同一组会被本包
     * 几十个自定义方块共用，**运行期具体落在哪个原版状态不由我们决定**。机械臂是整台机器
     * 唯一暴露在世界里、且旁边就是五个包实体关节的一格，因此改成**写死的原版状态串**：
     * `minecraft:cherry_leaves[distance=7,persistent=false,waterlogged=false]`（CE 以
     * 「同一状态串 = 可复算」为前提，重载前后不会漂到别的状态）。
     *
     * 其余四台（basin / blaze_burner / chute / depot）保持 `non_tintable_leaves/transparent`，
     * 与座椅等 67 件同一口径，不新增原版状态占用。
     *
     * ## 两种形态都必须满足的**不变量**（这才是保真关键）
     *
     * 1. `transparent: true` —— 客户端零几何，视觉全由包实体承担；
     * 2. 状态必须是**不可染色**的：`non_tintable_*` 组或固定的 `minecraft:*_leaves[...]` 串。
     *    换成 tintable 组/带 `waterlogged=true` 之类可变状态，方块外观会随生物群系/流体变；
     * 3. 不带 `properties` / `elements` / `hitboxes` —— 整格碰撞来自完整立方体状态本身，
     *    多元素就是两层模型；
     * 4. `settings.item` 是它自己（掉落身份），且不窒息/不挡视线/不剔除邻面。
     */
    @Test
    fun `载体方块存在且形态与整格碰撞保真`() {
        val root = yaml(File(configDir("blocks"), "carriers.yml"))
        @Suppress("UNCHECKED_CAST")
        val blocks = root["blocks"] as? Map<String, Map<String, Any?>> ?: error("carriers.yml 缺少 blocks 段")
        for (id in MachineCarrier.IDS) {
            val key = "create:$id"
            val def = blocks[key] ?: error("carriers.yml 缺少载体 $key（Kotlin 侧放置会被拒：CE 未注册）")
            @Suppress("UNCHECKED_CAST")
            val state = def["state"] as? Map<String, Any?> ?: error("$key 缺少 state")
            assertEquals(true, state["transparent"], "$key 必须 transparent（基座模型由包实体画，方块不能自带模型）")

            if (id == MachineCarrier.MECHANICAL_ARM) {
                // 机械臂：写死的原版状态串，且**不允许**再出现 auto_state
                // （两者同时存在会让人说不清运行期到底用哪一个）
                assertFalse(
                    state.containsKey("auto_state"),
                    "$key 不应再有 auto_state：机械臂用显式固定原版状态，混用会让运行期状态不可判定",
                )
                val fixed = state["state"] as? String
                    ?: error("$key 缺少显式固定状态 state（期望原版状态串字符串）")
                assertEquals(
                    "minecraft:cherry_leaves[distance=7,persistent=false,waterlogged=false]",
                    fixed,
                    "$key 的固定状态被改动了：改它等于换一个原版状态占用，" +
                        "必须同步核对「不与普通建筑可达状态冲突」以及整格碰撞形状（leaves 是完整立方体）",
                )
                // 不可染色 + 不可变：cherry_leaves 的 persistent=false 是固定值，
                // 不允许出现 waterlogged=true（那会让方块与流体交互后变形）
                assertFalse(
                    fixed.contains("waterlogged=true"),
                    "$key 的固定状态不能是 waterlogged=true（流体交互会改形）",
                )
            } else {
                // 其余四台：共用透明桶，不新增原版状态占用
                @Suppress("UNCHECKED_CAST")
                val auto = state["auto_state"] as? Map<String, Any?>
                    ?: error("$key 缺少 auto_state（四台共用 transparent 桶；机械臂才是固定状态）")
                assertEquals("non_tintable_leaves", auto["type"], "$key 的透明载体组应与座椅一致")
                assertEquals("transparent", auto["id"], "$key 必须复用 transparent 桶，不抢别的原版状态")
                assertFalse(
                    state.containsKey("state"),
                    "$key 不应同时写死 state：会与 auto_state 冲突，运行期哪个生效说不清",
                )
            }

            @Suppress("UNCHECKED_CAST")
            val settings = def["settings"] as? Map<String, Any?> ?: error("$key 缺少 settings")
            assertEquals(key, settings["item"], "$key 的掉落身份物品必须是它自己")
            assertEquals(false, settings["is_suffocating"], "$key 不该让玩家窒息")
            assertEquals(false, settings["is_view_blocking"], "$key 不该挡视线")
            assertEquals(false, settings["can_occlude"], "$key 不该剔除邻面")
            // 朝向不进方块状态：有 properties 就说明有人想用状态承载朝向，会逼出状态爆炸
            assertFalse(def.containsKey("properties"), "$key 不应有 properties（朝向由插件持久化）")

            // 保真关键：方块本体是完整立方体，等价于旧家具 shulker scale 1.0
            // （carriers.yml 用原版完整方块状态，故这里不需要也不允许额外的 hitbox/element 段）
            assertFalse(def.containsKey("hitboxes"), "$key 不应自带 hitboxes（碰撞由方块本身提供）")
            assertFalse(def.containsKey("elements"), "$key 不应自带 elements（否则等于两层模型）")
        }
    }

    @Test
    fun `旧家具定义仍在且命中框仍是整格 shulker`() {
        // 两阶段迁移的第一阶段：定义不删，旧世界的根才解析得出来（既看得见也拆得掉）。
        // 火烧点：blaze_burner 的家具定义在 blocks/blaze_burner.yml 的 furniture: 段里（不是 blocks: 段），
        // 只 glob furniture/*.yml 会漏它 —— 这正是之前统计成 273 的原因。
        for (id in MachineCarrier.IDS) {
            val section = furnitureSection(id)
            assertTrue(
                section.contains("type: shulker"),
                "create:$id 的旧家具命中框应是 shulker（载体搬迁的等价性依据）",
            )
            assertTrue(
                Regex("""scale:\s*1(\.0)?""").containsMatchIn(section),
                "create:$id 的旧家具命中框必须是 scale 1.0（整格 1×1×1），改小或改大都会让载体不等价",
            )
        }
    }

    // ---------------------------------------------------------------- 接线结构回归（防重复消费）

    /**
     * 机械臂选点只能有**唯一入口**作用于载体格。
     *
     * ## 这条为什么必须钉住
     *
     * `selectArmPoint` 是**两态循环**（未选 → TAKE 淡蓝输入 → DEPOSIT 淡黄输出 → TAKE …，
     * **永不自动取消**；取消/删除只由左键完成，依据官方 `ArmInteractionPointHandler` /
     * `ArmInteractionPoint`，本地 6.0.10 jar 已核）。同一个右键若被两条链各调一次，
     * 结果等于"点了没反应"，而且**不能靠监听器注册顺序掩盖** —— 顺序会随装配顺序、热重载、
     * 插件重载而变。所以结构上必须保证：载体格只由 `CustomBlockInteractEvent` 处理，
     * 通用 `PlayerInteractEvent` 那条链对载体格直接放手。
     *
     * 断言的是**源码结构**（本仓既有测试也这样读源码，例如 `CEConfigIntegrationTest`），
     * 因为这件事的正确性是"调用图"级别的，纯函数测不出来。
     */
    @Test
    fun `通用右键链不得在载体格上选点`() {
        val src = source("machine/logistics/LogisticsListener.kt")

        // 1) 载体格必须早退：`MachineCarrier.isCarrierAt(block)` 之后紧跟 return
        assertTrue(
            Regex("""if \(MachineCarrier\.isCarrierAt\(block\)\) return""").containsMatchIn(src),
            "通用 onBlockInteract 必须先判断载体格并放手，否则与 CustomBlock 链重复选点（循环会被点两次，点一下跳到黄）",
        )

        // 2) selectArmPoint 的**调用点**数量固定为 4，且每个都有各自互斥的入口判据：
        //    ① onBlockInteract（通用右键）—— 已用 `isCarrierAt(block)` 排除本批 5 台；
        //    ② onBeltBlockInteract（传送带载体格）—— 只在 `LogisticsStore.beltAt(pos) != null`
        //       且 `BeltCollision.isCarrierAt` 时进入，与机械件载体格不相交；
        //    ③ onFurnitureInteract（旧 CE 家具）；
        //    ④ onMachineBlockInteract（新载体方块）。
        //    多一个调用点，几乎等于又造了一条能对同一格生效的重复消费路径。
        // 先剔除函数定义本身，再数调用点
        val code = stripComments(src).replace("fun selectArmPoint(", "")
        val calls = Regex("""selectArmPoint\(""").findAll(code).count()
        assertEquals(
            4, calls,
            "selectArmPoint 应有 4 个互斥调用点（通用-非载体 / 传送带载体 / 旧家具 / 新载体方块）",
        )
    }

    /**
     * 本批新增的 `CustomBlockInteractEvent` 监听必须尊重取消。
     *
     * 依据（实读 CE 反编译）：`CustomBlockInteractEvent` 是标准 `Cancellable`，
     * `ItemEventListener` 在 `new` 之后立即 `fireAndCheckCancel`，**构造器不预取消**。
     * 所以 `ignoreCancelled = true` 不会漏业务，只会让"领地/保护插件已否决"的点击不再被处理。
     */
    @Test
    fun `新载体方块右键尊重取消`() {
        val src = source("machine/logistics/LogisticsListener.kt")
        val handler = handlerBlock(src, "fun onMachineBlockInteract(")
        assertTrue(
            handler.contains("ignoreCancelled = true"),
            "onMachineBlockInteract 必须 ignoreCancelled = true（尊重保护插件的取消）",
        )
        assertTrue(
            handler.contains("if (event.isCancelled) return"),
            "onMachineBlockInteract 需要显式 isCancelled 自查（与 ignoreCancelled 双保险）",
        )

        val basin = source("machine/basin/BasinMachines.kt")
        val basinHandler = handlerBlock(basin, "fun onBlockInteract(event: CustomBlockInteractEvent)")
        assertTrue(basinHandler.contains("ignoreCancelled = true"), "盆/燃烧室载体右键必须尊重取消")
        assertTrue(basinHandler.contains("if (event.isCancelled) return"), "盆/燃烧室载体右键需要显式自查")

        val burner = source("machine/heat/BlazeBurnerDisplay.kt")
        val burnerHandler = handlerBlock(burner, "fun onBlockInteract(event: CustomBlockInteractEvent)")
        assertTrue(
            burnerHandler.contains("ignoreCancelled = true"),
            "燃烧室展示层右键必须尊重取消（旧实现用 false 绕过取消，已纠正）",
        )
        // 投料后的刷新必须由消费方显式发起，否则改了取消语义后小烈焰人不会再更新
        assertTrue(
            basin.contains("BlazeBurnerDisplay.refresh("),
            "BasinMachines 投料成功后必须显式刷新小烈焰人（不能依赖取消后仍收到事件）",
        )
    }

    // ---------------------------------------------------------------- 工具

    /** 读主源码树里的一个文件（测试工作目录可能是 `plugin/` 或仓库根，两处都试）。 */
    private fun source(relative: String): String = listOf(
        File("../src/main/kotlin/com/linmumua/mucreate/$relative"),
        File("src/main/kotlin/com/linmumua/mucreate/$relative"),
        File("plugin/src/main/kotlin/com/linmumua/mucreate/$relative"),
    ).firstOrNull { it.isFile }?.readText(Charsets.UTF_8)
        ?: error("找不到源码 $relative")

    /** 去掉行注释与块注释（KDoc 里提到方法名会污染"调用点"计数）。 */
    private fun stripComments(src: String): String =
        src.replace(Regex("""/\*[\s\S]*?\*/"""), "")
            .lineSequence()
            .joinToString("\n") { line -> line.substringBefore("//") }

    /**
     * 取「某个 handler 的注解 + 方法体」这一段文本。
     *
     * 起点回退到 `fun` 之前最近的 `@EventHandler`（注解在方法**前面**，否则断言
     * `ignoreCancelled = true` 时会被截在区间外）；终点是下一个 `@EventHandler`。
     * 只用于结构断言（注解 + 首行自查），不做语义解析 —— 与本仓既有测试的口径一致。
     */
    private fun handlerBlock(src: String, marker: String): String {
        val funIndex = src.indexOf(marker)
        if (funIndex < 0) error("源码里找不到 $marker")
        val annotationIndex = src.lastIndexOf("@EventHandler", funIndex)
        val start = if (annotationIndex >= 0) annotationIndex else funIndex
        val rest = src.substring(start)
        val end = rest.indexOf("@EventHandler", startIndex = 1).let { hit ->
            if (hit > 0) hit else rest.length
        }
        return rest.substring(0, end)
    }

    private fun configDir(kind: String) = listOf(
        File("../craftengine/create/configuration/$kind"),
        File("craftengine/create/configuration/$kind"),
    ).first { it.isDirectory }

    @Suppress("UNCHECKED_CAST")
    private fun yaml(file: File): Map<String, Any?> =
        Yaml().load<Map<String, Any?>>(file.readText(Charsets.UTF_8)) ?: error("${file.name} 解析为空")

    /** 物品段原文（`items:` 下 `create:<id>:` 到下一个同级键）。 */
    private fun itemSection(id: String): String {
        val dir = configDir("items")
        val files = dir.listFiles { f -> f.name.endsWith(".yml") }?.sortedBy { it.name }.orEmpty()
        for (f in files) {
            val text = f.readText(Charsets.UTF_8)
            val section = sectionOf(text, "items", "create:$id")
            if (section != null) return section
        }
        error("items 里找不到 create:$id")
    }

    /** 家具段原文（`furniture:` 下 `create:<id>:`）；同时扫 `furniture/` 与 `blocks/`（后者藏了燃烧室）。 */
    private fun furnitureSection(id: String): String {
        val dirs = listOf("furniture", "blocks").map { configDir(it) }
        for (dir in dirs) {
            val files = dir.listFiles { f -> f.name.endsWith(".yml") }?.sortedBy { it.name }.orEmpty()
            for (f in files) {
                val section = sectionOf(f.readText(Charsets.UTF_8), "furniture", "create:$id")
                if (section != null) return section
            }
        }
        error("furniture 段里找不到 create:$id（旧定义必须保留，否则旧根解析失败）")
    }

    /**
     * 取「顶层段 [parent] 下键 [key]」的原文块。
     *
     * 缩进按 YAML 约定：顶层段 0 缩进，键 2 缩进，块内容到下一个 2 缩进键或文件结束。
     */
    private fun sectionOf(text: String, parent: String, key: String): String? {
        val lines = text.lines()
        var inParent = false
        var start = -1
        for ((i, line) in lines.withIndex()) {
            if (line.isNotEmpty() && !line.startsWith(" ") && !line.startsWith("#")) {
                inParent = line.trimEnd().trimEnd(':').trim() == parent && line.trimEnd().endsWith(":")
                if (!inParent) {
                    if (start >= 0) return lines.subList(start, i).joinToString("\n")
                }
                continue
            }
            if (!inParent) continue
            if (line.startsWith("  $key:") && !line.startsWith("   ")) {
                start = i
                continue
            }
            if (start >= 0 && line.startsWith("  ") && !line.startsWith("   ") && !line.startsWith("  #")) {
                return lines.subList(start, i).joinToString("\n")
            }
        }
        return if (start >= 0) lines.subList(start, lines.size).joinToString("\n") else null
    }
}
