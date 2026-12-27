package com.linmumua.mucreate.resource

/**
 * CE 声明的唯一所有权键。
 *
 * 为什么键是「段 + id」而不是裸 id：CE 的唯一性作用域是**注册表类型**，
 * 日志里的重复提示写成 `furniture.create:white_sail`。本包有意让 46 个传动件同时保留
 * `furniture` 与 `blocks` 两份同名 id（旧锚点要能加载），所以裸 id 去重会把这种
 * **合法双份**误判成重复、进而删掉正确的那一份。段名按 CE 的 `#` 后缀语法归一
 * （`items#tools` 与 `items` 是同一个注册表）。
 *
 * @param section 顶层段名；空串表示 id 直接挂在文件顶层
 * @param id 完整 id，含命名空间（`create:white_sail`）
 * @author linmumua
 */
data class CeDeclKey(val section: String, val id: String) {

    /** 与 CE 日志同形的展示串（`furniture.create:white_sail`）。 */
    val label: String get() = if (section.isEmpty()) id else "$section.$id"
}

/**
 * 参与仲裁的一份配置文件（内容取**仲裁前磁盘上的实际内容**）。
 *
 * @param rel 包内相对路径，`/` 分隔
 * @param text 文件内容
 * @param managed 是否本插件受管（jar 内声明过，或基线清单里有记录）。
 *   非受管 = 服主自己建的/改名的文件，仲裁**绝不修改**，只上报。
 */
data class CeOwnershipFile(val rel: String, val text: String, val managed: Boolean)

/**
 * 一条可安全执行的仲裁动作：从 [rel] 里移除这些重复声明（其余内容原样保留）。
 *
 * @param differences 键 → 该键在两侧定义里的具体差异（空列表 = 两侧逐字节相同）。
 *   非空的也会被移除，但**逐条写进 report.yml 并先备份**，服主可核对/回滚。
 */
data class CeOwnershipFix(
    val rel: String,
    val removed: List<CeDeclKey>,
    val differences: Map<CeDeclKey, List<String>> = emptyMap(),
)

/**
 * 一条**不可自动处理**的重复：只上报，不修改文件。
 *
 * @param rel 出现重复的非 owner 文件
 * @param keys 无法安全移除的键
 * @param reason 原因（写进日志与 report.yml）
 */
data class CeOwnershipManual(
    val rel: String,
    val keys: List<CeDeclKey>,
    val reason: String,
)

/**
 * 仲裁结果。
 *
 * @param fixes 需要执行的移除动作，已按文件合并
 * @param manual 需要服主裁决的重复（附原因；能算出去重候选时由释放层落候选文件）
 * @param problems 其它异常情形（jar 内自身重复、文件无法解析…），一律上报
 */
data class CeOwnershipPlan(
    val fixes: List<CeOwnershipFix> = emptyList(),
    val manual: List<CeOwnershipManual> = emptyList(),
    val problems: List<String> = emptyList(),
)

/**
 * 已执行的仲裁记录（写进 `report.yml`，便于服主核对备份）。
 *
 * @param rel 被改动的文件
 * @param removed 从该文件移除的重复声明
 * @param backedUp 改动前的原文是否已备份
 * @param differences 被移除键里「两侧定义不同」的那些，含具体字段差异
 */
data class CeIdReconciliation(
    val rel: String,
    val removed: List<CeDeclKey>,
    val backedUp: Boolean,
    val differences: Map<CeDeclKey, List<String>> = emptyMap(),
)

/**
 * **每 ID 仅一个 owner** 的仲裁器。
 *
 * ## 为什么需要这一层（根因）
 * 资源释放是**逐文件**判定的（[CeManagedPlanner]），而 CE 的唯一性约束是
 * **跨文件的逐 ID** 约束。两者之间原先没有任何桥：只要有一个旧文件因为
 * 「用户可能改过」而被保守地保留下来（这是 [CeManagedFiles] 的既定契约，不能放弃），
 * 它里面那些**已经被搬到新文件**的 id 就会和新文件同时存在，CE 每次加载都报重复。
 *
 * 实测证据（第 18 轮实服）：`configuration/furniture/generated.yml` 磁盘内容与
 * 第 18 轮 P0 只读基线逐字节相同（sha256 `0c6ba0ed…`），基线清单里却没有它的记录
 * → 判成「旧基线未知」→ 保留 → 与 `legacy_sail_compat.yml` / `legacy_carrier_compat.yml`
 * 的 17 + 48 = 65 个 id 全部重复。文件级判定永远修不好这件事：它不知道别的文件里有什么。
 *
 * ## 仲裁口径（沿用本包既有真实合同，不新造方向）
 * owner 由 **jar 决定**：某个 id 在 jar 里由哪个文件声明，那个文件就是 owner。
 * 第 18 轮的迁移合同就是「`legacy_*_compat.yml` 拥有这 65 个旧家具身份，
 * `generated.yml` 不再声明它们」，因此从旧 `generated.yml` 里移除这 65 段
 * 正是完成这次迁移，而不是对抗它。
 *
 * ## 三分类（决定能不能动，而不是「看着像重复就删」）
 * 对每一对「owner 定义」与「非 owner 侧重复定义」：
 * - **逐字节相同** → 纯属搬迁残留，移除**无损**，直接执行；
 * - **命中「已证实的旧基线差异白名单」**（[SUPERSEDED]）→ 才允许移除。
 *   白名单是**逐 id、逐字段、逐旧值/新值**写死的，见下；
 * - **其它同键不同值**（含白名单 id 但取值不是那个旧值）→ **不擅自删**：
 *   服主完全可能只改了 scale / 交互值，那属于他的定义。保持原样、上报、
 *   并把「去重后的候选文件」放到 CE 扫描目录之外供裁决；
 * - **非 owner 侧多出 owner 没有的字段** → 同样不擅自丢，上报 + 候选。
 *
 * 为什么不能把「字段集合相同、只是值不同」整体当成旧基线：那是**泛化**。
 * 一个 `scale: 0.5` 与一个 `scale: 0.98` 在结构上无法区分「插件旧版本」和
 * 「服主手改」，只有已知的那一条历史改动（第 18 轮座椅碰撞盒 0.98 → 1.0，
 * 用户明确批准）可以证明。除此之外一律交给服主。
 *
 * ## 安全边界（缺一不可）
 * 1. **只改受管文件**。服主自建/改名的文件一律不动，只上报。
 * 2. **只删非 owner 侧的重复声明**，owner 侧永远不删。
 * 3. **owner 当前内容必须真的声明该 id**；否则删掉重复侧会让 id 彻底消失
 *    （旧世界家具直接加载失败），此时保留并上报。
 * 4. **只做块级手术**：按行移除 `  <id>:` 起的那一段，其余行（注释、其它 id、
 *    服主自定义条目、顺序、缩进）逐字节保留 —— 不做「解析成 Map 再 dump」，
 *    那会抹掉注释与排版。
 * 5. **改完必须自证**：重新解析结果，结构与「原文去掉这些键」完全相等才允许落盘，
 *    否则返回 null（拒绝改动）。
 * 6. **删空即拒**：若移除后整个文件不再声明任何东西，拒绝改动（不把配置掏空）。
 *
 * 纯逻辑：不碰 Bukkit、不读写文件，单测直接调用。
 *
 * @author linmumua
 */
object CeIdOwnership {

    /** 合法 id 形状：`命名空间:路径`。刻意拒绝 `data::item_name` 这类嵌套简写键。 */
    private val ID_PATTERN = Regex("^[^:\\s]+:[^:\\s]+$")

    /**
     * 顶层段名：`furniture:` / `furniture:  # 注释` / `items#tools:`。
     *
     * 键里**必须允许冒号**：`items#tools` 这类段名要整段取到，否则后续 id 会被算到错误的段下。
     */
    private val SECTION_LINE = Regex("^(\\S.*?):\\s*(#.*)?$")

    /**
     * 段内一条块声明：`  create:white_sail:`。
     *
     * 键里**必须允许冒号** —— id 本身就是 `命名空间:路径`，用 `[^:]*?` 会让所有 id 都匹配不上，
     * 于是「一条都删不掉」且自检必然不等（这正是第一版的 bug）。
     * 行内带值的行（`    item: create:white_sail`）靠 `:\s*(#.*)?$` 这一段排除：
     * 它要求冒号后**只有空白/注释直到行尾**，所以 `item: xxx` 这类键值行不会被当成块声明。
     */
    private val BLOCK_LINE = Regex("^\\s+(\\S.*?):\\s*(#.*)?$")

    /** 16 色载体（座椅 / 邮箱 / 工具箱共用同一套颜色名）。 */
    private val CARRIER_COLORS = listOf(
        "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink",
        "gray", "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black",
    )

    /** 一条「已证实的旧基线差异」：某 id 的某字段，旧值必须是 [oldValue]，新值必须是 [newValue]。 */
    private data class SupersededValue(val path: String, val oldValue: String, val newValue: String)

    /**
     * **已证实的旧基线差异白名单** —— 唯一允许「同键不同值」也自动移除的情形。
     *
     * 第 18 轮把 16 色座椅的碰撞盒从 `0.98` 提到 `1.0`，是**用户明确批准**的改动；
     * 实服那份旧 `generated.yml` 里留着的正是 `0.98`。这是唯一一条有据可查的
     * 「旧值 → 新值」，所以只有它被写死放行。
     *
     * 加新条目必须同样满足：能指出具体 id、具体字段、具体旧值与新值，并说明是谁批准的。
     * 不允许用「字段集合相同」这类结构性判断代替 —— 那等于把服主手改也一起删了。
     */
    private val SUPERSEDED: Map<CeDeclKey, SupersededValue> = buildMap {
        for (color in CARRIER_COLORS) {
            put(
                CeDeclKey("furniture", "create:${color}_seat"),
                SupersededValue("variants.ground.hitboxes[0].scale", oldValue = "0.98", newValue = "1.0"),
            )
        }
    }

    /**
     * 该重复是否命中白名单：**除白名单那一个字段外，两侧必须完全一致**，
     * 且旧值/新值必须分别等于白名单里写死的那两个值。
     *
     * 只要服主改过任何别的字段、或把 scale 改成 0.98 以外的值，这里就返回 false
     * → 转人工裁决，不删。
     */
    private fun matchesSuperseded(key: CeDeclKey, owner: Any?, loser: Any?): Boolean {
        val expected = SUPERSEDED[key] ?: return false
        if (changedLeafPaths(owner, loser) != listOf(expected.path)) return false
        val ownerValue = valueAt(owner, expected.path)?.toString() ?: return false
        val loserValue = valueAt(loser, expected.path)?.toString() ?: return false
        return ownerValue == expected.newValue && loserValue == expected.oldValue
    }

    /**
     * 清点一段 YAML 里声明的 (段, id)。解析失败返回 null（调用方据此只上报不改动）。
     *
     * 与 [CeConfigIds.collect] 的关系：那个是「文件声明过哪些裸 id」的差集清点，
     * 这里要的是**作用域正确**的键，两者不能互相替代，所以各自独立实现。
     */
    fun declarations(text: String): Set<CeDeclKey>? =
        CeYaml.loadMap(text)?.let { declarationsOf(it) }

    /** 键 → 该键在文件里的定义体（解析结果，用于两侧定义比对）。 */
    fun definitions(text: String): Map<CeDeclKey, Any?>? {
        val root = CeYaml.loadMap(text) ?: return null
        val out = LinkedHashMap<CeDeclKey, Any?>()
        for ((rawKey, value) in root) {
            val top = rawKey.trim()
            if (top.contains(':') && ID_PATTERN.matches(top)) out[CeDeclKey("", top)] = value
            val map = value as? Map<*, *> ?: continue
            val section = normalizeSection(top)
            for ((child, body) in map) {
                val id = child?.toString()?.trim() ?: continue
                if (!ID_PATTERN.matches(id)) continue
                out[CeDeclKey(section, id)] = body
            }
        }
        return out
    }

    private fun declarationsOf(root: Map<String, Any?>): Set<CeDeclKey> {
        val out = LinkedHashSet<CeDeclKey>()
        for ((rawKey, value) in root) {
            val top = rawKey.trim()
            // 顶层直接就是 id（个别配置没有段包裹）
            if (top.contains(':') && ID_PATTERN.matches(top)) out += CeDeclKey("", top)
            val map = value as? Map<*, *> ?: continue
            val section = normalizeSection(top)
            for (child in map.keys) {
                val id = child?.toString()?.trim() ?: continue
                if (!ID_PATTERN.matches(id)) continue
                out += CeDeclKey(section, id)
            }
        }
        return out
    }

    /** `items#tools` → `items`（CE 的 `#` 只是同文件重复段的去重标识，解析时移除）。 */
    private fun normalizeSection(raw: String): String = raw.substringBefore('#').trim()

    /**
     * 制定仲裁方案。
     *
     * @param files 仲裁前磁盘上**实际存在**的配置文件（含退役残留与服主文件）
     * @param jarOwners jar 内「键 → 声明它的文件集合」（正常只有一个）
     */
    fun plan(files: List<CeOwnershipFile>, jarOwners: Map<CeDeclKey, Set<String>>): CeOwnershipPlan {
        val problems = ArrayList<String>()
        val definitions = LinkedHashMap<String, Map<CeDeclKey, Any?>>()
        val declared = LinkedHashMap<CeDeclKey, MutableList<String>>()
        for (file in files) {
            val defs = definitions(file.text)
            if (defs == null) {
                problems += "无法解析，跳过仲裁：${file.rel}"
                continue
            }
            definitions[file.rel] = defs
            for (key in defs.keys) declared.getOrPut(key) { ArrayList() }.add(file.rel)
        }

        val perFile = LinkedHashMap<String, MutableList<CeDeclKey>>()
        val diffs = LinkedHashMap<String, MutableMap<CeDeclKey, List<String>>>()
        val manual = ArrayList<CeOwnershipManual>()

        for ((key, rels) in declared) {
            if (rels.size <= 1) continue
            val owners = jarOwners[key]?.toList().orEmpty()
            if (owners.isEmpty()) {
                problems += "${key.label} 在 ${rels.size} 个文件里重复（${rels.sorted().joinToString()}），" +
                    "但 jar 内已无任何文件声明它 → 只上报，不自动删"
                continue
            }
            if (owners.size > 1) {
                problems += "${key.label} 在 jar 内自身重复（${owners.sorted().joinToString()}）→ 打包问题，只上报"
                continue
            }
            val owner = owners.single()
            if (owner !in rels) {
                // owner 这份没声明该 id（例如服主把 owner 文件改掉了）：删掉重复侧会让 id 消失
                problems += "${key.label} 的 owner $owner 当前内容未声明该 id，" +
                    "磁盘上仍由 ${rels.sorted().joinToString()} 提供 → 保留，只上报"
                continue
            }
            val ownerBody = definitions[owner]?.get(key)
            for (loser in rels) {
                if (loser == owner) continue
                val file = files.first { it.rel == loser }
                if (!file.managed) {
                    manual += CeOwnershipManual(
                        loser, listOf(key),
                        "${key.label} 在非受管文件 $loser 里重复；不修改服主文件",
                    )
                    continue
                }
                val loserBody = definitions[loser]?.get(key)
                val extra = extraPaths(loserBody, ownerBody)
                if (extra.isNotEmpty()) {
                    manual += CeOwnershipManual(
                        loser, listOf(key),
                        "${key.label} 的旧定义里含有 owner 没有的字段（${extra.take(3).joinToString()}）；" +
                            "可能是服主自定义，不擅自丢，保留待裁决",
                    )
                    continue
                }
                val changed = changedPaths(ownerBody, loserBody)
                if (changed.isNotEmpty() && !matchesSuperseded(key, ownerBody, loserBody)) {
                    // 同键不同值：结构上无法证明是插件旧基线（服主可能只改了取值），不删
                    manual += CeOwnershipManual(
                        loser, listOf(key),
                        "${key.label} 的旧定义与 owner 取值不同（${changed.take(3).joinToString()}）；" +
                            "同键不同值无法证明是插件旧基线，不擅自删，保留待裁决",
                    )
                    continue
                }
                perFile.getOrPut(loser) { ArrayList() } += key
                if (changed.isNotEmpty()) diffs.getOrPut(loser) { LinkedHashMap() }[key] = changed
            }
        }

        val fixes = perFile.map { (rel, keys) ->
            val body = diffs[rel]
            CeOwnershipFix(
                rel = rel,
                removed = keys.distinct().sortedWith(compareBy({ it.section }, { it.id })),
                differences = body?.toSortedMap(compareBy({ it.section }, { it.id })) ?: emptyMap(),
            )
        }.sortedBy { it.rel }
        return CeOwnershipPlan(fixes, manual.sortedWith(compareBy({ it.rel }, { it.keys.firstOrNull()?.label ?: "" })), problems.sorted())
    }

    /**
     * 从 [text] 里块级移除 [keys] 这些声明，其余字节原样保留。
     *
     * @return 移除后的新文本；无法**安全**移除（解析失败、定位不到、自检不等、
     *   或会把文件掏空）时返回 null —— 宁可不动也不猜。
     */
    fun strip(text: String, keys: Set<CeDeclKey>): String? {
        if (keys.isEmpty()) return null
        val originalMap = CeYaml.loadMap(text) ?: return null
        val wanted = keys.filter { it in declarationsOf(originalMap) }.toSet()
        if (wanted.isEmpty()) return null

        val lines = splitKeepingEol(text)
        val offsets = IntArray(lines.size + 1)
        for (i in lines.indices) offsets[i + 1] = offsets[i] + lines[i].length

        val removals = ArrayList<IntRange>()
        var section: String? = null
        for ((index, line) in lines.withIndex()) {
            val body = line.trimEnd('\n', '\r')
            if (body.isBlank()) continue
            if (body.trimStart().startsWith("#")) continue
            val indent = indentOf(body)
            if (indent == 0) {
                section = SECTION_LINE.find(body)?.groupValues?.get(1)?.trim()
                continue
            }
            val id = BLOCK_LINE.find(body)?.groupValues?.get(1)?.trim() ?: continue
            if (!ID_PATTERN.matches(id)) continue
            if (CeDeclKey(section ?: "", id) !in wanted) continue
            removals += index..blockEnd(lines, index, indent)
        }
        if (removals.isEmpty()) return null

        val out = StringBuilder(text.length)
        var cursor = 0 // 已输出到的行号
        for (range in removals.sortedBy { it.first }) {
            if (range.first < cursor) continue // 嵌套命中：外层块已整段移除
            out.append(text, offsets[cursor], offsets[range.first])
            cursor = range.last + 1
        }
        out.append(text, offsets[cursor], text.length)
        val stripped = out.toString()

        // 自证：结构与「原文去掉这些键」完全相等，且没有被掏空
        val expected = removeKeys(originalMap, wanted) ?: return null
        val actual = CeYaml.loadMap(stripped) ?: return null
        if (actual != expected) return null
        return stripped
    }

    // --- 定义比对 ---------------------------------------------------------

    /** 只出现在 [loser] 里的**叶子**字段路径（说明 loser 多带了 owner 没有的信息）。 */
    private fun extraPaths(loser: Any?, owner: Any?): List<String> {
        val loserPaths = pathSet(loser)
        val ownerPaths = pathSet(owner)
        return leaves(loserPaths - ownerPaths)
    }

    /** 两侧都有、但取值不同的**叶子**字段路径（不含渲染后的值，供白名单精确比对）。 */
    private fun changedLeafPaths(owner: Any?, loser: Any?): List<String> {
        val common = pathSet(owner) intersect pathSet(loser)
        return leaves(common).filter { valueAt(owner, it) != valueAt(loser, it) }
    }

    /** 两侧都有、但取值不同的**叶子**字段路径（含具体旧值 → 新值）。 */
    private fun changedPaths(owner: Any?, loser: Any?): List<String> {
        val out = ArrayList<String>()
        for (path in changedLeafPaths(owner, loser)) {
            out += "$path: ${valueAt(loser, path)} → ${valueAt(owner, path)}"
        }
        // 列表长度不同也要说清楚（叶子路径只覆盖两边都有的下标）
        if (owner is List<*> && loser is List<*> && owner.size != loser.size) {
            out += "(size): ${loser.size} → ${owner.size}"
        }
        return out
    }

    /**
     * 只保留叶子路径。
     *
     * 为什么必须收窄：`pathSet` 会把每个中间节点也列出来，于是「座椅碰撞盒 0.98 → 1.0」
     * 这一处改动会被报成 `variants` / `variants.ground` / `variants.ground.hitboxes` /
     * `…hitboxes[0]` / `…hitboxes[0].scale` 五行。report.yml 要给人看，
     * 必须精确到真正变了的那个字段，而不是把整棵子树抄一遍。
     */
    private fun leaves(paths: Collection<String>): List<String> =
        paths.filter { path ->
            paths.none { other -> other != path && (other.startsWith("$path.") || other.startsWith("$path[")) }
        }.sorted()

    private fun pathSet(value: Any?, prefix: String = ""): Set<String> {
        val out = LinkedHashSet<String>()
        when (value) {
            is Map<*, *> -> for ((k, v) in value) {
                val path = if (prefix.isEmpty()) k.toString() else "$prefix.${k}"
                out += path
                out += pathSet(v, path)
            }
            is List<*> -> for ((i, v) in value.withIndex()) {
                val path = if (prefix.isEmpty()) "[$i]" else "$prefix[$i]"
                out += path
                out += pathSet(v, path)
            }
            else -> Unit
        }
        return out
    }

    private fun valueAt(value: Any?, path: String): Any? {
        var current: Any? = value
        for (segment in splitPath(path)) {
            current = when {
                segment.startsWith("[") -> (current as? List<*>)?.getOrNull(segment.trim('[', ']').toIntOrNull() ?: -1)
                else -> (current as? Map<*, *>)?.entries?.firstOrNull { it.key?.toString() == segment }?.value
            } ?: return null
        }
        return current
    }

    /** `elements[0].translation` → `["elements", "[0]", "translation"]`。 */
    private fun splitPath(path: String): List<String> {
        val out = ArrayList<String>()
        val current = StringBuilder()
        for (ch in path) {
            when (ch) {
                '.' -> if (current.isNotEmpty()) {
                    out += current.toString()
                    current.clear()
                }
                '[' -> {
                    if (current.isNotEmpty()) {
                        out += current.toString()
                        current.clear()
                    }
                    current.append('[')
                }
                ']' -> {
                    current.append(']')
                    out += current.toString()
                    current.clear()
                }
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) out += current.toString()
        return out
    }

    /**
     * 按「原文结构减去这些键」构造期望值。
     *
     * 某段被删空时该段在 YAML 里等价于 `null`（只剩 `furniture:` 一行），
     * 因此期望值也置 null；整份文件全空则返回 null（拒绝把配置掏空）。
     */
    private fun removeKeys(root: Map<String, Any?>, keys: Set<CeDeclKey>): Map<String, Any?>? {
        val out = LinkedHashMap<String, Any?>(root)
        for ((rawTop, value) in root) {
            val top = rawTop.trim()
            if (CeDeclKey("", top) in keys) {
                out.remove(rawTop)
                continue
            }
            val map = value as? Map<*, *> ?: continue
            val ids = keys.filter { it.section == normalizeSection(top) }.map { it.id }
            if (ids.isEmpty()) continue
            val rest = LinkedHashMap<Any?, Any?>(map)
            var removed = false
            for (id in ids) {
                val key = rest.keys.firstOrNull { it?.toString()?.trim() == id } ?: continue
                rest.remove(key)
                removed = true
            }
            if (!removed) continue
            out[rawTop] = if (rest.isEmpty()) null else rest
        }
        return if (out.values.none { it != null }) null else out
    }

    /**
     * 从 [start] 起、块结束处的最后一行。
     *
     * 规则：吃掉所有更深缩进的行，**并吃掉块后面的分隔空行**。
     * 为什么连空行一起删：本项目配置的排版是「条目 + 一个空行」的节奏
     * （`furniture/generated.yml` 200 条 / 201 个空行）。只删块不删空行，
     * 文件里会多出孤立的空行 —— 内容就不再与 jar 逐字节一致，于是这个文件
     * 永远停在「与 jar 不一致」的冲突态，升不上去。空行不承载语义，删掉不会丢信息。
     */
    private fun blockEnd(lines: List<String>, start: Int, indent: Int): Int {
        var last = start
        var i = start + 1
        while (i < lines.size) {
            val body = lines[i].trimEnd('\n', '\r')
            if (body.isBlank()) {
                last = i
                i++
                continue
            }
            if (indentOf(body) <= indent) break
            last = i
            i++
        }
        return last
    }

    private fun indentOf(body: String): Int = body.length - body.trimStart(' ').length

    private fun splitKeepingEol(text: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        for (i in text.indices) {
            if (text[i] == '\n') {
                out += text.substring(start, i + 1)
                start = i + 1
            }
        }
        if (start < text.length) out += text.substring(start)
        return out
    }
}
