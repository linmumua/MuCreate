package com.linmumua.mucreate.message

import com.linmumua.mucreate.resource.CeYaml
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import java.io.File

/**
 * 全插件玩家可见文案的**唯一出口**（可热重载）。
 *
 * ## 为什么要有这一层
 *
 * 此前每条功能各写一份加载器（`crank/CrankSnapText`、`gear/DrivetrainText`、`hover/HoverText`），
 * 三份代码几乎逐字重复，且都用 `by lazy` 做**一次性**读取 —— 服主改完数据目录 messages 下的
 * YAML 文件只能重启服务器才生效。改配色、改措辞属于高频调整，
 * 至少要能跟着 `/mucreate reload` 走。
 *
 * 现在：
 * - 一份加载器、一份缓存、一个 [reload]；三份旧类退化成**只保留公共 API 的门面**，
 *   调用方一行都不用改（`HoverText.get("line.rpm")` 之类照旧）。
 * - 键统一成 `章节.键` 的完全限定名（如 `crank.snap.success`、`hover.line.rpm`），
 *   章节名 = yml 里的顶层键，因此**服主现有的覆盖文件不用改一个字**。
 *
 * ## 取值顺序（与旧实现逐条一致，不擅自覆盖用户定制）
 *
 * 1. `plugins/MuCreate/messages/<文件>.yml` —— 服主可只写想改的那几条，
 *    没写到的键继续用内置值（不是"整个文件替换"）；
 * 2. jar 内 `messages/<文件>.yml` —— 随插件发布的默认值；
 * 3. 调用方给出的代码兜底（旧类的 `DEFAULTS`），保证任何情况下都不会把键名直接甩给玩家。
 *
 * ## 两种文本语法
 *
 * 老文案用 `§` 颜色码（`drivetrain.yml` 的放置提示等），新文案用 MiniMessage（`hover.yml`、
 * `arm.yml`）。[componentOf] 按内容自动选反序列化器：含 `§` 走 legacy，否则走 MiniMessage。
 * 这样**已经发到服主手里的旧覆盖文件不会被新实现改坏**，而新文案可以直接用语义色。
 *
 * 解析统一走 [CeYaml]（SnakeYAML SafeConstructor + 重复键拒绝 + code point 上限）：
 * 数据目录 messages 下的 YAML 文件是服主可编辑的，按不可信输入处理。
 *
 * @author linmumua
 */
object MuText {

    /**
     * 章节 → jar 内资源路径。
     *
     * 章节名必须是 yml 的顶层键：`crank.yml` 的 `crank:`、`hover.yml` 的 `hover:` …
     * 新增文案文件时在这里登记一行即可，加载、重载、诊断都自动包含它。
     */
    private val SECTIONS: Map<String, String> = linkedMapOf(
        "crank" to "messages/crank.yml",
        "drivetrain" to "messages/drivetrain.yml",
        "hover" to "messages/hover.yml",
        "arm" to "messages/arm.yml",
        "actionbar" to "messages/actionbar.yml",
        "placement" to "messages/placement.yml",
    )

    /** MiniMessage 实例：无状态、线程安全，建一次就够。 */
    private val MINI: MiniMessage = MiniMessage.miniMessage()

    /** `§` 颜色码反序列化器（兼容旧覆盖文件用）。 */
    private val LEGACY: LegacyComponentSerializer = LegacyComponentSerializer.legacySection()

    /** 数据目录（`plugins/MuCreate`）；null = 没有插件实例（单测环境），只用 jar 内置值。 */
    @Volatile
    private var dataDir: File? = null

    /** 当前生效的「完全限定键 → 文本」快照；整体替换而不是原地改，读侧无需加锁。 */
    @Volatile
    private var snapshot: Map<String, String> = emptyMap()

    /** 是否已经加载过一次；false 时第一次取值会顺手加载。 */
    @Volatile
    private var loaded = false

    /** 最近一次加载的诊断信息（哪个章节被覆盖、哪份文件解析失败）。 */
    @Volatile
    private var lastStats: Stats = Stats(0, emptyList(), emptyList())

    // ---------------------------------------------------------------- 生命周期

    /**
     * 接上数据目录并立即加载一次（`onEnable` 调用）。
     *
     * 只**读** `plugins/MuCreate/messages/`，绝不写、绝不覆盖：服主没建这个目录时
     * 全部走 jar 内置值，与旧实现一致。
     */
    fun install(folder: File?) {
        dataDir = folder
        reload()
    }

    /**
     * 重新读取全部文案文件。
     *
     * 这是「改完文案 → `/mucreate reload` → 立刻生效」的唯一实现：旧实现用 `by lazy`
     * 缓存了整张表，且缓存挂在各个功能类上，没有任何入口能把它清掉。
     *
     * 失败不会留下半成品：单份文件读不出来只会让那一份回落（错误进 [Stats.problems]），
     * 其余章节照常生效。
     */
    fun reload(): Stats = reloadFrom(dataDir)

    /**
     * 用指定数据目录重载（`null` = 只用 jar 内置值）。
     *
     * 单独抽出来是为了让「重载真的生效」能被单测钉住：测试给一个临时目录写入覆盖文件，
     * 调用本方法后取值必须随之改变，不需要起服务端。
     */
    fun reloadFrom(folder: File?): Stats {
        dataDir = folder
        val problems = ArrayList<String>()
        val merged = HashMap<String, String>(256)
        val overridden = ArrayList<String>(SECTIONS.size)

        for ((section, path) in SECTIONS) {
            val bundled = readBundled(path, section, problems)
            val override = readOverride(folder, path, section, problems)
            if (override.isNotEmpty()) overridden += section
            for ((key, text) in bundled) merged["$section.$key"] = text
            // 覆盖只作用在**服主显式写到**的键上：整份文件替换会让少写一条就丢一条默认值
            for ((key, text) in override) merged["$section.$key"] = text
        }

        snapshot = merged
        loaded = true
        return Stats(merged.size, overridden, problems).also { lastStats = it }
    }

    /** 最近一次加载的诊断快照。 */
    fun stats(): Stats = lastStats

    // ---------------------------------------------------------------- 取值

    /** 取一条文案；键不存在时返回**键名本身**（旧实现的口径，便于一眼看出漏了哪条）。 */
    fun line(qualified: String, vararg placeholders: Pair<String, String>): String =
        lineOr(qualified, qualified, *placeholders)

    /**
     * 取一条文案并替换 `{name}` 占位符；键不存在时用 [fallback]。
     *
     * 占位符统一用 `{name}` 而不是 `String.format` 的 `%1$s`：旧文案里 `§` 颜色码与 `%`
     * 混在一起时，格式化异常会直接把玩家提示变成异常堆栈。官方 Create 的
     * `%1$s` 口径在 `arm.yml` 里已被改写成 `{target}`（取值相同，风险更低）。
     */
    fun lineOr(
        qualified: String,
        fallback: String,
        vararg placeholders: Pair<String, String>,
    ): String {
        var text = lookup(qualified) ?: fallback
        for ((name, value) in placeholders) text = text.replace("{$name}", value)
        return text
    }

    /** 这条键是否真的存在（内置或覆盖）。诊断用。 */
    fun has(qualified: String): Boolean = lookup(qualified) != null

    /** 把一条已经取出的文本渲染成组件：含 `§` 走 legacy，否则走 MiniMessage。 */
    fun componentOf(template: String): Component =
        if (template.indexOf(LEGACY_MARKER) >= 0) LEGACY.deserialize(template) else MINI.deserialize(template)

    /** [line] + [componentOf] 的合体：玩家可见文案的直接渲染入口。 */
    fun component(qualified: String, vararg placeholders: Pair<String, String>): Component =
        componentOf(line(qualified, *placeholders))

    /** 把整段文本按 [componentOf] 的口径渲染（模板来自调用方而不是 messages 文件时用）。 */
    fun render(template: String, vararg placeholders: Pair<String, String>): Component {
        var text = template
        for ((name, value) in placeholders) text = text.replace("{$name}", value)
        return componentOf(text)
    }

    // ---------------------------------------------------------------- 内部

    /** `§` 颜色码前缀（用字符而不是字符串，避免 `indexOf("§")` 的编码歧义）。 */
    private const val LEGACY_MARKER = '\u00A7'

    private fun lookup(qualified: String): String? {
        if (!loaded) ensureLoaded()
        return snapshot[qualified]
    }

    private fun ensureLoaded() {
        synchronized(this) {
            if (loaded) return
            reloadFrom(dataDir)
        }
    }

    /** 读 jar 内置资源。读不到不算错：单测环境或裁剪发布时用调用方兜底。 */
    private fun readBundled(path: String, section: String, problems: MutableList<String>): Map<String, String> {
        val text = runCatching {
            MuText::class.java.classLoader.getResourceAsStream(path)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
        }.getOrNull() ?: return emptyMap()
        return parse(text, section, "jar:$path", problems)
    }

    /** 读数据目录覆盖文件。文件不存在是**常态**（绝大多数服主不改文案），不算错误。 */
    private fun readOverride(
        folder: File?,
        path: String,
        section: String,
        problems: MutableList<String>,
    ): Map<String, String> {
        val base = folder ?: return emptyMap()
        val file = runCatching { File(base, path) }.getOrNull() ?: return emptyMap()
        if (!file.isFile) return emptyMap()
        val text = runCatching { file.bufferedReader(Charsets.UTF_8).use { it.readText() } }.getOrElse { error ->
            problems += "$path: ${error.message}"
            return emptyMap()
        }
        return parse(text, section, file.path, problems)
    }

    /**
     * 解析一份文案文件。
     *
     * 只认顶层键为 [section] 的那一棵子树，子树下的嵌套层级一律展平为点分键：
     * `drivetrain: { name: { cogwheel: 小齿轮 } }` → `name.cogwheel`；
     * 而 `crank: { snap.success: … }` 这种本来就写成点分的地方保持不变。
     * 两种写法都能被服主用，且旧覆盖文件不需要迁移。
     *
     * 坏文件（语法错 / 顶层不是映射 / 缺这一段）只让本段回落，不会打断其它章节。
     */
    private fun parse(
        text: String,
        section: String,
        origin: String,
        problems: MutableList<String>,
    ): Map<String, String> {
        val root = CeYaml.loadMap(text)
        if (root == null) {
            problems += "$origin: 不是合法的 YAML 映射"
            return emptyMap()
        }
        val tree = root[section] ?: return emptyMap()
        if (tree !is Map<*, *>) {
            problems += "$origin: 顶层键 $section 不是映射"
            return emptyMap()
        }
        val out = HashMap<String, String>(tree.size * 4)
        flatten("", tree, out)
        return out
    }

    /** 递归展平；数字/布尔也收（`goggles.item` 之类可能有版本写成非字符串）。 */
    private fun flatten(prefix: String, node: Map<*, *>, out: MutableMap<String, String>) {
        for ((rawKey, rawValue) in node) {
            val name = rawKey?.toString() ?: continue
            val key = if (prefix.isEmpty()) name else "$prefix.$name"
            when (rawValue) {
                is Map<*, *> -> flatten(key, rawValue, out)
                is String -> out[key] = rawValue
                is Number, is Boolean -> out[key] = rawValue.toString()
                else -> Unit
            }
        }
    }

    /**
     * 一次加载的结果。
     *
     * @param keys 生效的键总数
     * @param overridden 被数据目录覆盖的章节（服主改过的文件）
     * @param problems 解析问题（只影响对应那一份文件）
     */
    data class Stats(
        val keys: Int,
        val overridden: List<String>,
        val problems: List<String>,
    ) {
        /** 一行诊断文本（`/mucreate reload` 与控制台用）。 */
        fun summary(): String = buildString {
            append("消息层 $keys 条")
            append(if (overridden.isEmpty()) "（全部使用插件内置值）" else "（服主覆盖：${overridden.joinToString("/")}）")
            if (problems.isNotEmpty()) append("，解析问题 ${problems.size} 条")
        }
    }
}
