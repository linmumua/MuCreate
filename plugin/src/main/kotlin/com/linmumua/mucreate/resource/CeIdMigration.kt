package com.linmumua.mucreate.resource

import java.io.File

/**
 * 一条 CE 标识（物品 / 方块 / 家具 / 分类 / 图片）的变更记录。
 *
 * @param domain 领域简称（`belt` / `windmill` / `sail` / `catalog` / `preview` …），
 *   只用于归属与排查，不参与运行时匹配
 * @param oldId 完整 id，含命名空间（`create:andesite_casing`）
 * @param newId 后继 id；`null` 表示退役（没有后继）
 */
data class CeIdChange(
    val domain: String,
    val oldId: String,
    val newId: String?,
    val note: String = "",
) {
    val retired: Boolean get() = newId == null
}

/**
 * 各领域把「最终 ID 变更 / 退役清单」交给资源层的接入签名。
 *
 * 为什么需要这个契约：删配置项本身是 A5 的写入工作，但**存量世界的迁移**
 * （箱子里的物品、已放置的方块、锚点记录里的旧 id）必须由各领域自己决定
 * 旧 id 映射到哪个新 id。资源层只负责汇总与上报，不猜、不改世界数据、
 * 更不靠删除服务器目录里的配置文件来「强制补文件」。
 *
 * 使用方式（P3/P6 接线时）：
 * ```kotlin
 * CeIdChanges.register(object : CeIdChangeSource {
 *     override val domain = "belt"
 *     override fun changes() = listOf(
 *         CeIdChange("belt", "create:belt_old", "create:belt"),
 *         CeIdChange("belt", "create:belt_legacy_item", null, "无后继，退回材料"),
 *     )
 * })
 * ```
 *
 * 注册是幂等的（同 domain 覆盖旧对象）；清单在每次汇总时重新取，
 * 因此可以在配置重载后返回新的列表，不需要重新注册。
 */
interface CeIdChangeSource {

    val domain: String

    fun changes(): List<CeIdChange>
}

/**
 * ID 变更清单登记表。线程安全，可在插件启动、reload 或领域初始化时注册。
 */
object CeIdChanges {

    private val lock = Any()

    private val sources = LinkedHashMap<String, CeIdChangeSource>()

    fun register(source: CeIdChangeSource) {
        synchronized(lock) { sources[source.domain] = source }
    }

    fun unregister(domain: String): Boolean = synchronized(lock) { sources.remove(domain) != null }

    fun domains(): List<String> = synchronized(lock) { sources.keys.sorted() }

    fun clear() {
        synchronized(lock) { sources.clear() }
    }

    /**
     * 合并后的清单，按 `(domain, oldId)` 排序；同一 `oldId` 重复登记时保留首次登记，
     * 冲突由 [conflicts] 单独上报（不静默择一）。
     */
    fun merged(): List<CeIdChange> {
        val snapshot = synchronized(lock) { sources.values.toList() }
        val byOldId = LinkedHashMap<String, CeIdChange>()
        for (source in snapshot) {
            for (change in source.changes()) {
                if (!byOldId.containsKey(change.oldId)) byOldId[change.oldId] = change
            }
        }
        return byOldId.values.sortedWith(compareBy({ it.domain }, { it.oldId }))
    }

    /** 同一 `oldId` 被不同领域、或映射到不同后继时的问题条目；空列表表示清单自洽。 */
    fun conflicts(): List<String> {
        val snapshot = synchronized(lock) { sources.values.toList() }
        val seen = LinkedHashMap<String, CeIdChange>()
        val out = ArrayList<String>()
        for (source in snapshot) {
            for (change in source.changes()) {
                val existing = seen[change.oldId]
                if (existing == null) {
                    seen[change.oldId] = change
                    continue
                }
                if (existing.domain == change.domain && existing.newId == change.newId) continue
                out += "同一 oldId ${change.oldId} 被 ${existing.domain}（→${existing.newId ?: "退役"}）" +
                    "与 ${change.domain}（→${change.newId ?: "退役"}）重复登记"
            }
        }
        return out
    }
}

/**
 * CE 配置里「声明了哪些 id」的清点器。
 *
 * 用途：删项迁移必须知道**旧版本到底声明过哪些 id**。jar 里只有新版本配置，
 * 旧版本清单没有留档，所以只能用服主磁盘上那份（未被插件覆盖过的）配置当代理证据，
 * 再与 jar 内配置做差集，得到「磁盘上还有、新版本已经不声明」的 id 列表。
 *
 * 这只是一份**推断**：服主自己删掉的条目也会出现在差集里，因此它必须与
 * [CeIdChangeSource] 给出的权威映射一起使用，不能单独作为删除世界的依据。
 *
 * CE 配置的写法是「一个顶层段（`items` / `blocks` / `furniture` / `categories` /
 * `images` / `recipes` / `lang` …）下面挂 `命名空间:id`」；这里不绑定具体段名，
 * 只看「顶层段的值是映射，映射的键含 `:`」，因此加新段也不需要改代码。
 *
 * @author linmumua
 */
object CeConfigIds {

    /** 从一段 YAML 文本里清点声明过的 id。解析失败返回空集（不抛异常）。 */
    fun collect(yamlText: String): Set<String> {
        val root = CeYaml.loadMap(yamlText) ?: return emptySet()
        val ids = LinkedHashSet<String>()
        for ((topKey, section) in root) {
            // 顶层直接就是 id（个别配置没有段包裹）也算
            if (topKey.contains(':')) ids += topKey
            val map = section as? Map<*, *> ?: continue
            for (key in map.keys) {
                val id = key?.toString() ?: continue
                if (id.contains(':')) ids += id
            }
        }
        return ids
    }

    fun collectFromFile(file: File): Set<String> {
        if (!file.isFile) return emptySet()
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return emptySet()
        return collect(text)
    }

    /** 磁盘上有、新版本已不声明的 id。 */
    fun removedFrom(diskIds: Set<String>, jarIds: Set<String>): Set<String> =
        diskIds.filterNot { it in jarIds }.toSortedSet()
}

/**
 * 迁移勘察结果：权威清单（各领域登记）+ 推断差集（磁盘配置 vs jar 配置）+ 清单冲突。
 */
data class CeIdMigrationReport(
    val changes: List<CeIdChange>,
    val removedFromDisk: Map<String, Set<String>>,
    val conflicts: List<String>,
) {

    val isEmpty: Boolean
        get() = changes.isEmpty() && removedFromDisk.isEmpty() && conflicts.isEmpty()

    fun render(): String = buildString {
        append("ID 变更登记 ${changes.size} 条（领域：")
        append(if (changes.isEmpty()) "无" else changes.map { it.domain }.distinct().joinToString(" / "))
        append("）")
        val retired = changes.count { it.retired }
        if (retired > 0) append("，其中退役 $retired 条")
        append('\n')
        if (removedFromDisk.isNotEmpty()) {
            append("磁盘配置里仍有、新版本不再声明的 id（推断，需领域清单确认）：\n")
            for ((rel, ids) in removedFromDisk.toSortedMap()) {
                append("  ").append(rel).append("：").append(ids.joinToString(" "))
                append('\n')
            }
        }
        if (conflicts.isNotEmpty()) {
            append("清单冲突：\n")
            for (line in conflicts) append("  ").append(line).append('\n')
        }
    }
}
