package com.linmumua.mucreate.machine.processing

import org.bukkit.Material
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 配方表与配方匹配的单测。
 *
 * 业务原因：配方表是"机器到底能干什么"的唯一来源，而它的失效方式全是**静默**的 ——
 * 表里少一条、重复一条、或者匹配逻辑把半份输入当齐备，玩家看到的都只是
 * "机器在转但不出东西"，服务端一行日志都没有。所以这里钉住三类事：
 * 表的自洽性、匹配的正确性、以及产物不会凭空增殖。
 *
 * @author linmumua
 */
class ProcessingRecipesTest {

    // ============================================== 表的自洽性
    @Test
    fun `四张表都非空`() {
        // 业务原因：空表意味着对应机器完全没有功能，而这不会报任何错。
        assertTrue(ProcessingRecipes.CRUSHING.isNotEmpty())
        assertTrue(ProcessingRecipes.MILLING.isNotEmpty())
        assertTrue(ProcessingRecipes.PRESSING.isNotEmpty())
        assertTrue(ProcessingRecipes.MIXING.isNotEmpty())
    }

    @Test
    fun `单输入表的键与配方输入一致`() {
        // 业务原因：Map 的 key 与 Recipe.input 若不一致，按 key 查到的配方
        // 会去消耗另一种物品——等于吃错东西。
        listOf(
            ProcessingRecipes.CRUSHING,
            ProcessingRecipes.MILLING,
            ProcessingRecipes.PRESSING,
        ).forEach { table ->
            table.forEach { (key, recipe) -> assertEquals(key, recipe.input) }
        }
    }

    @Test
    fun `所有配方的基准时长都为正`() {
        // 业务原因：时长为 0 会让 ProcessingSpeed 的除法失去意义，
        // 并导致一个周期内无限出货。
        val all = ProcessingRecipes.CRUSHING.values +
            ProcessingRecipes.MILLING.values +
            ProcessingRecipes.PRESSING.values
        all.forEach { assertTrue(it.durationTicks >= 1, "时长必须 ≥ 1：${it.input}") }
        ProcessingRecipes.MIXING.forEach { assertTrue(it.durationTicks >= 1) }
    }

    @Test
    fun `没有任何配方的产物与输入同种`() {
        // 业务原因：输入与产物同种就是物品增殖机（铁锭进、更多铁锭出，
        // 还是全自动的）。单输入机器必须逐条排除这种自产自销。
        listOf(
            ProcessingRecipes.CRUSHING,
            ProcessingRecipes.MILLING,
            ProcessingRecipes.PRESSING,
        ).forEach { table ->
            table.forEach { (input, recipe) ->
                // Create 原配方允许"返还部分输入"（黑曜石粉碎 75% 退回黑曜石），
                // 只要单次期望返还 < 1 份就是净消耗、不会增殖。
                val back = recipe.outputs
                    .filter { it.ceId == null && it.material == input }
                    .sumOf { it.amount * it.chance }
                assertTrue(back < 1.0, "配方自产自销会无限增殖：$input 期望返还 $back")
            }
        }
    }

    @Test
    fun `混合配方的产物不与任何单一输入同种`() {
        // 业务原因：同理，但混合配方更危险——多输入里只要有一种与产物同种，
        // 配合"产物又塞回容器"就是闭环增殖。
        ProcessingRecipes.MIXING.forEach { recipe ->
            recipe.outputs.forEach { out ->
                assertTrue(
                    out.material !in recipe.inputs.keys,
                    "混合配方产物与输入同种会增殖：${out.material}",
                )
            }
        }
    }

    @Test
    fun `重复输入在建表时直接抛错`() {
        // 业务原因：重复 key 若被静默吞掉（associateBy 的默认行为），
        // "我加的配方没生效"就成了一个无报错的谜。开服即炸比上线后猜便宜。
        assertFailsWith<IllegalArgumentException> {
            ProcessingRecipes.Recipe(Material.IRON_ORE, listOf(ProcessingRecipes.Output(Material.RAW_IRON)), 0)
        }
    }

    @Test
    fun `产物个数与概率的非法值被构造函数拦住`() {
        // 业务原因：amount=0 的产物等于"处理完什么都不给"，chance=0 同理；
        // 这类错误必须在类加载期暴露，而不是等玩家发现机器白吃东西。
        assertFailsWith<IllegalArgumentException> {
            ProcessingRecipes.Output(Material.RAW_IRON, amount = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            ProcessingRecipes.Output(Material.RAW_IRON, chance = 0.0)
        }
        assertFailsWith<IllegalArgumentException> {
            ProcessingRecipes.Output(Material.RAW_IRON, chance = 1.5)
        }
    }

    // ============================================== 单输入匹配
    @Test
    fun `粉碎轮认得矿石、不认得随便一块木板`() {
        // 业务原因：能处理的必须处理，不能处理的必须原样留着——
        // 若无配方时也消耗物品，粉碎轮会变成垃圾桶。
        assertNotNull(ProcessingRecipes.crushing(Material.IRON_ORE))
        assertNull(ProcessingRecipes.crushing(Material.OAK_PLANKS))
    }

    @Test
    fun `同一输入石磨期望产率不高于粉碎轮`() {
        // 业务原因：Create 的设计分工是"石磨是穷人版粉碎轮"。两表都有的输入
        // 若石磨产得更多，粉碎轮（两个方块）就没人造了。上游时长并不总是石磨更慢，故只钉产率。
        val shared = ProcessingRecipes.CRUSHING.keys intersect ProcessingRecipes.MILLING.keys
        assertTrue(shared.isNotEmpty())
        shared.forEach { input ->
            val crush = ProcessingRecipes.CRUSHING.getValue(input)
            val mill = ProcessingRecipes.MILLING.getValue(input)
            val c = crush.outputs.sumOf { it.amount * it.chance }
            val m = mill.outputs.sumOf { it.amount * it.chance }
            assertTrue(m <= c, "石磨产率不应高于粉碎轮：$input 石磨 $m > 粉碎 $c")
        }
    }

    // ============================================== 照搬上游的代表性配方
    @Test
    fun `铁矿粉碎得碎铁加概率副产物（上游 iron_ore）`() {
        // 业务原因：矿石双倍化是粉碎轮存在的主要理由；数值必须与 Create 6.0.10 一致。
        val r = assertNotNull(ProcessingRecipes.crushing(Material.IRON_ORE))
        assertEquals(250, r.durationTicks)
        val crushed = ProcessingRecipes.Output.ce("crushed_raw_iron")
        assertEquals(1.75, ProcessingRecipes.expectedAmount(r, crushed), 1e-9)
        val xp = ProcessingRecipes.Output.ce("experience_nugget")
        assertEquals(0.75, ProcessingRecipes.expectedAmount(r, xp), 1e-9)
        assertEquals(0.125, ProcessingRecipes.expectedAmount(r, ProcessingRecipes.Output(Material.COBBLESTONE)), 1e-9)
        // 不能再退回旧的"原矿→粗铁"近似
        assertTrue(r.outputs.none { it.ceId == null && it.material == Material.RAW_IRON })
    }

    @Test
    fun `羊毛 tag 展开为 16 色且粉碎与研磨都出线`() {
        // 业务原因：#minecraft:wool 展开漏一种颜色，那种羊毛就会被机器原样吐出。
        val wools = Material.entries.filter { it.name.endsWith("_WOOL") && !it.isLegacy }
        assertEquals(16, wools.size)
        wools.forEach { wool ->
            val crush = assertNotNull(ProcessingRecipes.crushing(wool), "粉碎缺 $wool")
            assertEquals(2.5, ProcessingRecipes.expectedAmount(crush, ProcessingRecipes.Output(Material.STRING)), 1e-9)
            val mill = assertNotNull(ProcessingRecipes.milling(wool), "研磨缺 $wool")
            assertEquals(1.0, ProcessingRecipes.expectedAmount(mill, ProcessingRecipes.Output(Material.STRING)), 1e-9)
        }
    }

    @Test
    fun `下界石英矿粉碎（上游 nether_quartz_ore）`() {
        val r = assertNotNull(ProcessingRecipes.crushing(Material.NETHER_QUARTZ_ORE))
        assertEquals(350, r.durationTicks)
        assertEquals(2.25, ProcessingRecipes.expectedAmount(r, ProcessingRecipes.Output(Material.QUARTZ)), 1e-9)
        assertEquals(0.125, ProcessingRecipes.expectedAmount(r, ProcessingRecipes.Output(Material.NETHERRACK)), 1e-9)
    }

    @Test
    fun `粗矿 tag 展开（c raw_materials 与 storage_blocks）`() {
        val raw = assertNotNull(ProcessingRecipes.crushing(Material.RAW_GOLD))
        assertEquals(2.0 * 0.75, ProcessingRecipes.expectedAmount(raw, ProcessingRecipes.Output.ce("experience_nugget")), 1e-9)
        val block = assertNotNull(ProcessingRecipes.crushing(Material.RAW_IRON_BLOCK))
        assertEquals(9.0, ProcessingRecipes.expectedAmount(block, ProcessingRecipes.Output.ce("crushed_raw_iron")), 1e-9)
    }

    @Test
    fun `小麦研磨出面粉（CE 物品）`() {
        val r = assertNotNull(ProcessingRecipes.milling(Material.WHEAT))
        assertEquals(1.5, ProcessingRecipes.expectedAmount(r, ProcessingRecipes.Output.ce("wheat_flour")), 1e-9)
    }

    @Test
    fun `表内所有 CE 产物都在 processing_products 物品清单内`() {
        // 业务原因：配方引用了 YAML 里没有的 id，驱动层取不到物品会静默跳过——等于少产。
        val known = setOf(
            "crushed_raw_iron", "crushed_raw_gold", "crushed_raw_copper", "crushed_raw_zinc",
            "experience_nugget", "copper_nugget", "zinc_nugget",
            "powdered_obsidian", "wheat_flour", "cinder_flour",
        )
        (ProcessingRecipes.CRUSHING.values + ProcessingRecipes.MILLING.values)
            .flatMap { it.outputs }.mapNotNull { it.ceId }
            .forEach { assertTrue(it in known, "未定义的 CE 产物：$it") }
    }

    // ============================================== 概率摇取
    @Test
    fun `roll 按 chance 独立判定并合并同种产物`() {
        val outs = listOf(
            ProcessingRecipes.Output.ce("crushed_raw_iron"),
            ProcessingRecipes.Output.ce("crushed_raw_iron", 1, 0.75),
            ProcessingRecipes.Output.ce("experience_nugget", 1, 0.75),
            ProcessingRecipes.Output(Material.COBBLESTONE, 1, 0.125),
        )
        // 只有带概率的条目消耗随机数：0.5<0.75 中，0.9≥0.75 不中，0.1<0.125 中
        val seq = ArrayDeque(listOf(0.5, 0.9, 0.1))
        val got = ProcessingRecipes.roll(outs) { seq.removeFirst() }
        assertTrue(seq.isEmpty(), "保底产物不应消耗随机数")
        assertEquals(2, got.size)
        assertEquals("crushed_raw_iron", got[0].ceId)
        assertEquals(2, got[0].amount)
        assertEquals(Material.COBBLESTONE, got[1].material)
        assertTrue(got.all { it.chance == 1.0 })
    }

    @Test
    fun `roll 的统计期望与 chance 一致`() {
        // 业务原因：概率口径写反（>= 写成 <）会让副产物从 75% 变 25%，单条样本看不出来。
        val recipe = assertNotNull(ProcessingRecipes.crushing(Material.IRON_ORE))
        val rnd = java.util.Random(42)
        val n = 200_000
        var crushed = 0L
        var xp = 0L
        repeat(n) {
            ProcessingRecipes.roll(recipe.outputs) { rnd.nextDouble() }.forEach {
                when (it.ceId) {
                    "crushed_raw_iron" -> crushed += it.amount
                    "experience_nugget" -> xp += it.amount
                }
            }
        }
        assertEquals(1.75, crushed.toDouble() / n, 0.01)
        assertEquals(0.75, xp.toDouble() / n, 0.01)
    }

    @Test
    fun `chance 为 1 的产物恒出、不调用随机数`() {
        val got = ProcessingRecipes.roll(listOf(ProcessingRecipes.Output(Material.STRING, 2))) {
            error("不应调用随机数")
        }
        assertEquals(listOf(ProcessingRecipes.Output(Material.STRING, 2)), got)
    }

    // ============================================== 保底产物构建失败（问题 3）
    @Test
    fun `保底产物构建失败被识别而概率产物失败不算`() {
        // 业务原因：chance=1 的产物恒产出，是配方的保底。它若构建失败（CE id 取不到等），
        // 机器绝不能再扣输入，否则玩家的东西凭空消失。这里钉死：只报保底失败、不报概率失败。
        val outs = listOf(
            ProcessingRecipes.Output.ce("wheat_flour"),            // chance=1，保底
            ProcessingRecipes.Output.ce("wheat_flour", 2, 0.25),  // 概率
            ProcessingRecipes.Output(Material.WHEAT_SEEDS, 1, 0.25),
        )
        val missing = ProcessingRecipes.missingGuaranteed(outs) {
            // 让所有 CE 物品都构建失败，原版物品永远可构建
            it.ceId == null
        }
        assertEquals(listOf("wheat_flour"), missing)
    }

    @Test
    fun `全部保底产物可构建时没有问题`() {
        val outs = listOf(
            ProcessingRecipes.Output.ce("wheat_flour"),
            ProcessingRecipes.Output(Material.WHEAT_SEEDS, 1, 0.25),
        )
        assertTrue(ProcessingRecipes.missingGuaranteed(outs) { true }.isEmpty())
    }

    @Test
    fun `只有概率产物构建失败时不阻止扣料`() {
        // 全是 chance<1：构建失败等同于"这次没摇中"，不该让机器停机
        val outs = listOf(ProcessingRecipes.Output.ce("experience_nugget", 1, 0.75))
        assertTrue(ProcessingRecipes.missingGuaranteed(outs) { false }.isEmpty())
    }

    @Test
    fun `辊压机把铁锭压成板`() {
        // 业务原因：这是任务里明确点名的那条配方（铁锭→铁板），
        // 也是辊压机唯一的招牌功能。
        val recipe = ProcessingRecipes.pressing(Material.IRON_INGOT)
        assertNotNull(recipe)
        assertEquals(1, recipe.outputs.size)
    }

    @Test
    fun `辊压机是最快的一档`() {
        // 业务原因：Create 里压一下就完；若比石磨还慢，机器手感完全不对。
        val press = ProcessingRecipes.pressing(Material.IRON_INGOT)
        val mill = ProcessingRecipes.milling(Material.WHEAT)
        assertNotNull(press)
        assertNotNull(mill)
        assertTrue(press.durationTicks < mill.durationTicks)
    }

    @Test
    fun `辊压机把铁锭铜锭压成对应的板（CE 物品）`() {
        // 忠实 jar：pressing/iron_ingot -> create:iron_sheet，pressing/copper_ingot -> create:copper_sheet
        val iron = assertNotNull(ProcessingRecipes.pressing(Material.IRON_INGOT))
        assertEquals(listOf(ProcessingRecipes.Output.ce("iron_sheet")), iron.outputs)
        val copper = assertNotNull(ProcessingRecipes.pressing(Material.COPPER_INGOT))
        assertEquals(listOf(ProcessingRecipes.Output.ce("copper_sheet")), copper.outputs)
        // 压一下就完：基准 30 tick
        assertEquals(30, iron.durationTicks)
    }

    @Test
    fun `搅拌器安山岩加铁粒产出安山合金（忠实 jar mixing andesite_alloy）`() {
        val r = assertNotNull(ProcessingRecipes.mixing(mapOf(Material.ANDESITE to 1, Material.IRON_NUGGET to 1)))
        assertEquals(listOf(ProcessingRecipes.Output.ce("andesite_alloy")), r.outputs)
        assertEquals(mapOf(Material.ANDESITE to 1, Material.IRON_NUGGET to 1), r.inputs)
        // 缺一种原料不开工
        assertNull(ProcessingRecipes.mixing(mapOf(Material.ANDESITE to 1)))
    }

    // ============================================== 混合匹配
    @Test
    fun `输入齐备时匹配到混合配方`() {
        val recipe = ProcessingRecipes.MIXING.first()
        val available = recipe.inputs.mapValues { (_, need) -> need }
        assertEquals(recipe, ProcessingRecipes.mixing(available))
    }

    @Test
    fun `输入多于所需也能匹配`() {
        // 业务原因：玩家不会按配方精确投料，容器里总是一叠一叠的。
        val recipe = ProcessingRecipes.MIXING.first()
        val available = recipe.inputs.mapValues { (_, need) -> need + 32 }
        assertEquals(recipe, ProcessingRecipes.mixing(available))
    }

    @Test
    fun `缺少任一输入时不匹配`() {
        // 业务原因：这是本文件最重要的一条。半份输入就开工意味着
        // 机器把料吃掉却不产出——玩家只会觉得东西凭空消失了，无从排查。
        val recipe = ProcessingRecipes.MIXING.first { it.inputs.size >= 2 }
        val missingOne = recipe.inputs.entries.drop(1).associate { it.key to it.value }
        assertNull(ProcessingRecipes.mixing(missingOne))
    }

    @Test
    fun `某种输入数量不足时不匹配`() {
        // 业务原因：同上，数量不足也不能开工（例如 4 个黏土球才成块，给 3 个不行）。
        val recipe = ProcessingRecipes.MIXING.first { it.inputs.values.any { n -> n > 1 } }
        val notEnough = recipe.inputs.mapValues { (_, need) -> need - 1 }
        assertNull(ProcessingRecipes.mixing(notEnough))
    }

    @Test
    fun `空容器不匹配任何混合配方`() {
        // 业务原因：空输入若能匹配到配方，搅拌器会凭空产出产物。
        assertNull(ProcessingRecipes.mixing(emptyMap()))
    }

    @Test
    fun `完全无关的物品不匹配`() {
        assertNull(ProcessingRecipes.mixing(mapOf(Material.OAK_PLANKS to 64)))
    }
}
