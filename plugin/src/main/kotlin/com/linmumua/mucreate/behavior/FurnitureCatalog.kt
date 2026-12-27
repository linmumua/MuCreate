package com.linmumua.mucreate.behavior

import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.Plugin
import java.util.logging.Logger

/**
 * 运行期的 CE 家具清单：id 集合 + 中文名。
 *
 * 数据来源是**打进插件 jar 的 CE 配置本身**（构建期 `bundleCePack` 把
 * `craftengine/create` 整个拷进资源，见 `build.gradle.kts`），所以：
 * - 不需要额外生成清单文件，也就不存在「清单与真配置不一致」的陈旧问题；
 * - 清单缺失时只降级（装饰行为认领 0 个 id、中文名回退成 id），不抛异常、不阻塞启用。
 *
 * 为什么不去问 CraftEngine：CE 的家具注册表在 `CraftEngine` 插件内部，
 * 读取它要依赖其非稳定 API；而配置文件是双方共用的**唯一事实来源**，更稳。
 *
 * @author linmumua
 */
class FurnitureCatalog private constructor(
    /** 全部 CE 家具 id（不带命名空间）。 */
    val ids: Set<String>,
    /** id → 中文名（来自 CE 的 zh_cn 语言文件）。 */
    private val names: Map<String, String>,
) {

    /** 取中文名；没有就返回 null，由调用方决定怎么显示（不要自己造名字）。 */
    fun nameOf(id: String): String? = names[id]

    companion object {

        /** 家具定义分散在三处：生成物 + 手写家具 + 手写组件。 */
        private val FURNITURE_FILES = listOf(
            "craftengine/create/configuration/furniture/generated.yml",
            "craftengine/create/configuration/furniture/furniture.yml",
            "craftengine/create/configuration/furniture/components.yml",
        )

        /** 语言文件：手写的放前面，冲突手写优先（与 CE 的加载顺序一致）。 */
        private val LANG_FILES = listOf(
            "craftengine/create/configuration/lang.yml",
            "craftengine/create/configuration/lang_generated.yml",
        )

        /** 空清单：读不到资源时的降级结果。 */
        val EMPTY = FurnitureCatalog(emptySet(), emptyMap())

        /** 从插件 jar 的资源里加载；任一文件缺失只记日志，不影响其它文件。 */
        fun load(plugin: Plugin, logger: Logger): FurnitureCatalog {
            val furniture = FURNITURE_FILES.mapNotNull { path ->
                readResource(plugin, path) ?: run {
                    logger.warning("[behavior] CE 家具清单缺失：$path")
                    null
                }
            }
            val lang = LANG_FILES.mapNotNull { readResource(plugin, it) }
            if (furniture.isEmpty()) {
                logger.warning("[behavior] 未能读到任何 CE 家具定义，装饰行为将不认领任何方块")
                return EMPTY
            }
            return parse(furniture, lang)
        }

        /**
         * 从 YAML 文本构造清单（纯函数，单测直接喂字符串，不依赖服务端）。
         *
         * @param furnitureTexts 家具 YAML 文本，取根下的 `furniture:` 段键名
         * @param langTexts 语言 YAML 文本，取 `lang.zh_cn` 段
         */
        fun parse(furnitureTexts: List<String>, langTexts: List<String> = emptyList()): FurnitureCatalog {
            val ids = LinkedHashSet<String>()
            for (text in furnitureTexts) {
                val section = sectionOf(text, "furniture") ?: continue
                section.getKeys(false).forEach { key ->
                    val id = key.trim().substringAfter(':')
                    if (id.isNotEmpty()) ids += id
                }
            }

            val names = HashMap<String, String>()
            for (text in langTexts) {
                val config = runCatching { YamlConfiguration().also { it.loadFromString(text) } }.getOrNull()
                    ?: continue
                // 语言键本身带点（item.create.cogwheel），Bukkit 的 YAML 会把点键展开成层级，
                // 所以只能按「完整路径」读：先取所有深路径，再按 lang.zh_cn. 前缀筛。
                for (path in config.getKeys(true)) {
                    if (!path.startsWith(LANG_PREFIX)) continue
                    val name = config.getString(path)?.trim()
                    if (name.isNullOrEmpty()) continue
                    // 手写在前面：putIfAbsent 保证「手写优先于生成物」
                    names.putIfAbsent(idOfLangKey(path.removePrefix(LANG_PREFIX)), name)
                }
            }
            return FurnitureCatalog(ids, names)
        }

        /** 语言段前缀：`lang.zh_cn.` 之后才是具体键。 */
        private const val LANG_PREFIX = "lang.zh_cn."

        /** 语言键有三种写法：`item.create.<id>` / `block.create.<id>` / `create:<id>`。 */
        private fun idOfLangKey(key: String): String {
            val trimmed = key.trim()
            for (prefix in listOf("item.create.", "block.create.")) {
                if (trimmed.startsWith(prefix)) return trimmed.removePrefix(prefix)
            }
            return trimmed.substringAfter(':')
        }

        private fun sectionOf(text: String, path: String): org.bukkit.configuration.ConfigurationSection? =
            runCatching {
                YamlConfiguration().also { it.loadFromString(text) }.getConfigurationSection(path)
            }.getOrNull()

        private fun readResource(plugin: Plugin, path: String): String? = runCatching {
            plugin.getResource(path)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        }.getOrNull()
    }
}
