package com.linmumua.mucreate.resource

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/**
 * 本包运行期 YAML 的唯一入口：只用 SnakeYAML，不用 `YamlConfiguration`。
 *
 * 为什么不用 `YamlConfiguration`：它会把读到的结构重新解释成 Bukkit 的
 * MemorySection/ConfigurationSection，读回来的键顺序、空值、`#` 注释语义都不可控；
 * 这里要的只是「安全地把一段 YAML 读成 Map」和「稳定地把 Map 写成 YAML」。
 *
 * 读取安全（对服主可编辑的文件一律按不可信输入处理）：
 * - 拒绝重复键：重复键会让「后写的赢」，静默吞掉一条配置；
 * - 限制 alias 数量：避免 billion laughs 式展开；
 * - 限制 code point 上限：避免超大文件打爆启动期内存；
 * - 只用 [SafeConstructor]：不构造任意对象图，`!!javax.script...` 之类标签直接失败。
 *
 * 注意：嵌套深度限制（`LoaderOptions#setNestingDepthLimit`）只有 SnakeYAML 2.0+ 才有，
 * 而本插件不 shade 也不 pin SnakeYAML 版本（跟着服务端走，避免与其它插件冲突），
 * 所以这里不依赖它；深度风险由 code point 上限兜住，且本包只读结构极浅的清单/配置。
 *
 * @author linmumua
 */
object CeYaml {

    /** 单份 YAML 的 code point 上限（8M 字符，远超本项目任何一份配置）。 */
    private const val MAX_CODE_POINTS = 8 * 1024 * 1024

    /** 单份 YAML 的 alias 上限。 */
    private const val MAX_ALIASES = 32

    private fun loader(): Yaml {
        val options = LoaderOptions()
        options.isAllowDuplicateKeys = false
        options.maxAliasesForCollections = MAX_ALIASES
        options.codePointLimit = MAX_CODE_POINTS
        return Yaml(SafeConstructor(options))
    }

    private fun dumper(): Yaml {
        val options = DumperOptions()
        // block 风格 + 2 空格缩进 + 不折行：长相对路径被折断反而更难读、也更难 diff
        options.defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
        options.indent = 2
        options.width = 4096
        return Yaml(options)
    }

    /**
     * 读成 `Map<String, Any?>`；顶层不是映射（或解析失败）返回 null。
     *
     * 键统一转成 String：CE 配置里出现过 `1.20` 这种被解析成数字的键，
     * 直接当 id 用会变成 `1.2`，所以这里一律按原文取字符串形式。
     */
    fun loadMap(text: String): Map<String, Any?>? {
        val loaded: Any? = runCatching { loader().load<Any>(text) }.getOrNull() ?: return null
        val raw = loaded as? Map<*, *> ?: return null
        val out = LinkedHashMap<String, Any?>(raw.size)
        for ((key, value) in raw) {
            val name = key?.toString() ?: continue
            out[name] = value
        }
        return out
    }

    /** 稳定写出：键顺序即入参 `LinkedHashMap` 的顺序。 */
    fun dump(map: Map<String, Any?>): String = dumper().dump(map)
}
