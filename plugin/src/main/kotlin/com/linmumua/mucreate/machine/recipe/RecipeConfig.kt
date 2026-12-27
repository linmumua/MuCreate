package com.linmumua.mucreate.machine.recipe

import com.linmumua.mucreate.machine.processing.ProcessingRecipes
import com.linmumua.mucreate.machine.processing.ProcessingRecipes.MixingRecipe
import com.linmumua.mucreate.machine.processing.ProcessingRecipes.Output
import com.linmumua.mucreate.machine.processing.ProcessingRecipes.Recipe
import org.bukkit.Material
import org.bukkit.plugin.Plugin
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.File

/**
 * 加工配方的 YAML 覆盖层（`plugins/MuCreate/recipes/processing.yml`）。
 *
 * 代码内常量表（[ProcessingRecipes]）仍是唯一保底来源；这里的条目按输入覆盖 / 追加，
 * 查询时 YAML 优先、查不到再回落常量表。写错的条目只跳过该条并记警告，不影响其它配方。
 *
 * 只用 SnakeYAML（SafeConstructor）解析；[parse] 是纯函数，便于单测。
 *
 * @author linmumua
 */
object RecipeConfig {

    const val RESOURCE = "recipes/processing.yml"

    /** 解析结果。 */
    data class Tables(
        val crushing: Map<Material, Recipe> = emptyMap(),
        val milling: Map<Material, Recipe> = emptyMap(),
        val pressing: Map<Material, Recipe> = emptyMap(),
        val mixing: List<MixingRecipe> = emptyList(),
        /** 工作盆配方（搅拌器 / 压机在盆上方时使用），排在内置 [com.linmumua.mucreate.machine.basin.BasinRecipes.RECIPES] 之后。 */
        val basin: List<com.linmumua.mucreate.machine.basin.BasinRecipes.Recipe> = emptyList(),
        val errors: List<String> = emptyList(),
    )

    /** 内置盆配方 + YAML 盆配方（内置优先）。 */
    fun basinRecipes(): List<com.linmumua.mucreate.machine.basin.BasinRecipes.Recipe> =
        com.linmumua.mucreate.machine.basin.BasinRecipes.RECIPES + tables.basin

    @Volatile
    var tables: Tables = Tables()
        private set

    fun crushing(material: Material): Recipe? = tables.crushing[material]
    fun milling(material: Material): Recipe? = tables.milling[material]
    fun pressing(material: Material): Recipe? = tables.pressing[material]

    /** YAML 搅拌配方优先（按书写顺序），再回落常量表。 */
    fun mixing(available: Map<Material, Int>): MixingRecipe? =
        tables.mixing.firstOrNull { r -> r.inputs.all { (m, n) -> (available[m] ?: 0) >= n } }
            ?: ProcessingRecipes.mixing(available)

    /** 释放默认文件（已存在不覆盖）并加载。 */
    fun load(plugin: Plugin) {
        val file = File(plugin.dataFolder, RESOURCE)
        if (!file.exists()) runCatching { plugin.saveResource(RESOURCE, false) }
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
            ?: plugin.getResource(RESOURCE)?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: ""
        val parsed = parse(text)
        tables = parsed
        parsed.errors.forEach { plugin.logger.warning("[recipes] $it") }
        plugin.logger.info(
            "[recipes] 已加载 YAML 配方：粉碎 ${parsed.crushing.size}、研磨 ${parsed.milling.size}、" +
                "压制 ${parsed.pressing.size}、搅拌 ${parsed.mixing.size}",
        )
    }

    fun clear() {
        tables = Tables()
    }

    // ---------------------------------------------------------------- 纯解析

    fun parse(text: String): Tables {
        if (text.isBlank()) return Tables()
        val errors = ArrayList<String>()
        val root = runCatching { Yaml(SafeConstructor(LoaderOptions())).load<Any?>(text) }
            .onFailure { errors += "YAML 语法错误：${it.message}" }
            .getOrNull() as? Map<*, *> ?: return Tables(errors = errors)
        return Tables(
            crushing = single(root["crushing"], "crushing", errors),
            milling = single(root["milling"], "milling", errors),
            pressing = single(root["pressing"], "pressing", errors),
            mixing = mixing(root["mixing"], errors),
            basin = basin(root["basin"], errors),
            errors = errors,
        )
    }

    private fun single(node: Any?, section: String, errors: MutableList<String>): Map<Material, Recipe> {
        val map = node as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<Material, Recipe>()
        for ((k, v) in map) {
            val input = material(k?.toString())
            if (input == null) {
                errors += "$section.$k：未知物品"
                continue
            }
            val body = v as? Map<*, *>
            val recipe = runCatching {
                Recipe(input, outputs(body?.get("outputs")), duration(body?.get("duration")))
            }.onFailure { errors += "$section.$k：${it.message}" }.getOrNull() ?: continue
            out[input] = recipe
        }
        return out
    }

    private fun mixing(node: Any?, errors: MutableList<String>): List<MixingRecipe> {
        val list = node as? List<*> ?: return emptyList()
        return list.mapIndexedNotNull { i, raw ->
            val body = raw as? Map<*, *> ?: return@mapIndexedNotNull null
            runCatching {
                val inputs = (body["inputs"] as? Map<*, *>).orEmpty().entries.associate { (k, v) ->
                    (material(k?.toString()) ?: error("未知原料 $k")) to ((v as? Number)?.toInt() ?: 1)
                }
                MixingRecipe(inputs, outputs(body["outputs"]), duration(body["duration"]))
            }.onFailure { errors += "mixing[$i]：${it.message}" }.getOrNull()
        }
    }

    /**
     * 盆配方：`kind`（mixing / compacting）、`ingredients`（物品 id → 个数，或候选列表 `[a, b]` → 个数）、
     * `outputs`（item / amount）、可选 `heat`（none / heated / superheated）、`duration`。
     */
    private fun basin(node: Any?, errors: MutableList<String>): List<com.linmumua.mucreate.machine.basin.BasinRecipes.Recipe> {
        val list = node as? List<*> ?: return emptyList()
        return list.mapIndexedNotNull { i, raw ->
            val body = raw as? Map<*, *> ?: return@mapIndexedNotNull null
            runCatching {
                val kind = when (body["kind"]?.toString()?.lowercase()) {
                    "mixing" -> com.linmumua.mucreate.machine.basin.BasinRecipes.Kind.MIXING
                    "compacting" -> com.linmumua.mucreate.machine.basin.BasinRecipes.Kind.COMPACTING
                    else -> error("kind 必须是 mixing / compacting")
                }
                val ingredients = ArrayList<com.linmumua.mucreate.machine.basin.BasinRecipes.Ingredient>()
                val ing = body["ingredients"] as? Map<*, *> ?: error("缺少 ingredients")
                for ((k, v) in ing) {
                    val count = (v as? Number)?.toInt() ?: 1
                    require(count >= 1) { "原料个数必须 ≥ 1：$k" }
                    val options = k.toString().split('|').map { itemId(it) }
                    repeat(count) { ingredients += com.linmumua.mucreate.machine.basin.BasinRecipes.Ingredient(options) }
                }
                require(ingredients.isNotEmpty()) { "ingredients 不能为空" }
                val outs = (body["outputs"] as? List<*> ?: error("缺少 outputs")).map { o ->
                    val m = o as? Map<*, *> ?: error("产物格式错误：$o")
                    com.linmumua.mucreate.machine.basin.BasinRecipes.Output(
                        itemId(m["item"]?.toString() ?: error("产物缺少 item")),
                        (m["amount"] as? Number)?.toInt() ?: 1,
                    )
                }
                require(outs.isNotEmpty()) { "outputs 不能为空" }
                val heat = when (body["heat"]?.toString()?.lowercase()) {
                    null, "none" -> com.linmumua.mucreate.machine.heat.HeatCondition.NONE
                    "heated" -> com.linmumua.mucreate.machine.heat.HeatCondition.HEATED
                    "superheated" -> com.linmumua.mucreate.machine.heat.HeatCondition.SUPERHEATED
                    else -> error("heat 必须是 none / heated / superheated")
                }
                com.linmumua.mucreate.machine.basin.BasinRecipes.Recipe(
                    "yaml:basin/$i", kind, ingredients, outs, heat, duration(body["duration"]),
                )
            }.onFailure { errors += "basin[$i]：${it.message}" }.getOrNull()
        }
    }

    /** 盆配方物品 id：`create:x` 原样保留；原版物品规范成 `minecraft:x`。 */
    private fun itemId(raw: String): String {
        val id = raw.trim()
        if (id.startsWith("create:")) return id
        val m = material(id) ?: error("未知物品 $id")
        // 不走 m.key：避免依赖注册表；原版 Material 名小写即其物品 id
        return "minecraft:" + m.name.lowercase()
    }

    private fun outputs(node: Any?): List<Output> {
        val list = node as? List<*> ?: error("缺少 outputs")
        return list.map { raw ->
            val m = raw as? Map<*, *> ?: error("产物格式错误：$raw")
            val id = m["item"]?.toString() ?: error("产物缺少 item")
            val amount = (m["amount"] as? Number)?.toInt() ?: 1
            val chance = (m["chance"] as? Number)?.toDouble() ?: 1.0
            if (id.startsWith("create:")) Output.ce(id.removePrefix("create:"), amount, chance)
            else Output(material(id) ?: error("未知产物 $id"), amount, chance)
        }
    }

    private fun duration(node: Any?): Int = (node as? Number)?.toInt() ?: 100

    /** `IRON_INGOT` / `iron_ingot` / `minecraft:iron_ingot` 均可；必须是物品。 */
    private fun material(id: String?): Material? {
        if (id.isNullOrBlank()) return null
        return Material.matchMaterial(id.trim())?.takeIf { isItem(it) }
    }

    /**
     * "是不是物品"的判定。运行期用 `Material.isItem`；单测环境没有 Paper 注册表
     * （`isItem` 会触发 `Registry` 初始化失败），由测试替换成不依赖注册表的判定。
     */
    @Volatile
    internal var isItem: (Material) -> Boolean = { it.isItem }
}
