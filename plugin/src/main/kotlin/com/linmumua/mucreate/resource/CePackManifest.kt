package com.linmumua.mucreate.resource

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** 单个受管文件的基线记录。 */
data class CeManifestEntry(
    /** 上一次由本插件写入磁盘的内容哈希（对插件自身会改写的文件是**归一化后**的哈希）。 */
    val sha256: String,
    /** 该文件已从 jar 移除（退役），磁盘上可能还有残留；不删、只上报。 */
    val retired: Boolean = false,
)

/**
 * 受管文件基线清单。
 *
 * 存在 `plugins/CraftEngine/resources/create/.create_pack_manifest.yml`：
 * 点号开头，与既有的 `.create_pack_version` 同处包根，CE 只读 `pack.yml` /
 * `configuration/` / `resourcepack/`，不会把它当成包内容。
 *
 * 为什么不放在插件数据目录：清单描述的是**那一份资源目录**的内容基线。
 * 跟着包目录走，复制/还原包目录时基线一起走，不会出现「清单说没改、实际是另一台服的目录」；
 * 包目录被删掉时基线一起消失，于是按首次安装重放，这也是正确行为。
 *
 * @author linmumua
 */
data class CePackManifest(
    /** 写出这份清单时的插件版本，仅用于排查，不参与判定。 */
    val pluginVersion: String,
    val entries: Map<String, CeManifestEntry>,
) {

    fun baselineOf(rel: String): String? = entries[rel]?.sha256

    fun retiredRels(): List<String> = entries.filterValues { it.retired }.keys.sorted()

    fun with(rel: String, sha256: String, retired: Boolean = false): CePackManifest =
        copy(entries = entries + (rel to CeManifestEntry(sha256, retired)))
}

/**
 * 清单的磁盘读写。损坏 / 版本不认识时**返回 null**（= 没有可用基线），
 * 让上层退回保守判定，而不是拿半份清单去自动覆盖用户文件。
 */
object CePackManifestStore {

    /** 清单文件名（包根，点号开头）。 */
    const val FILE_NAME = ".create_pack_manifest.yml"

    /** 清单格式版本；不匹配即视为不可用。 */
    const val FORMAT = 1

    private const val KEY_FORMAT = "format"
    private const val KEY_PLUGIN_VERSION = "plugin_version"
    private const val KEY_ENTRIES = "entries"
    private const val KEY_SHA256 = "sha256"
    private const val KEY_RETIRED = "retired"

    fun load(file: File): CePackManifest? {
        if (!file.isFile) return null
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val map = CeYaml.loadMap(text) ?: return null
        return fromMap(map)
    }

    /** @return true 表示已落盘；失败由调用方记日志（不静默） */
    fun save(file: File, manifest: CePackManifest): Boolean {
        val tmp = File(file.parentFile, "$FILE_NAME.tmp")
        return runCatching {
            tmp.parentFile?.mkdirs()
            tmp.writeText(CeYaml.dump(toMap(manifest)), Charsets.UTF_8)
            moveInto(tmp, file)
            true
        }.getOrElse { false }
    }

    /** 同目录原子替换；文件系统不支持原子移动时退回普通替换。 */
    private fun moveInto(from: File, to: File) {
        runCatching {
            Files.move(
                from.toPath(), to.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
            )
        }.onFailure {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun toMap(manifest: CePackManifest): Map<String, Any?> {
        val entries = LinkedHashMap<String, Any?>(manifest.entries.size)
        // 排序后写出：同一份基线永远产生同一份文本，便于 diff 与排查
        for (rel in manifest.entries.keys.sorted()) {
            val entry = manifest.entries.getValue(rel)
            val body = LinkedHashMap<String, Any?>(2)
            body[KEY_SHA256] = entry.sha256
            if (entry.retired) body[KEY_RETIRED] = true
            entries[rel] = body
        }
        val root = LinkedHashMap<String, Any?>(3)
        root[KEY_FORMAT] = FORMAT
        root[KEY_PLUGIN_VERSION] = manifest.pluginVersion
        root[KEY_ENTRIES] = entries
        return root
    }

    fun fromMap(map: Map<String, Any?>): CePackManifest? {
        val format = (map[KEY_FORMAT] as? Number)?.toInt() ?: return null
        if (format != FORMAT) return null
        val version = map[KEY_PLUGIN_VERSION]?.toString() ?: ""
        val rawEntries = map[KEY_ENTRIES] as? Map<*, *> ?: return null
        val entries = LinkedHashMap<String, CeManifestEntry>(rawEntries.size)
        for ((rawRel, rawBody) in rawEntries) {
            val rel = rawRel?.toString() ?: continue
            val body = rawBody as? Map<*, *> ?: continue
            val sha = body[KEY_SHA256]?.toString() ?: continue
            // 哈希必须是 64 位十六进制；不合法就当这条记录不存在（宁可保守也不误判）
            if (sha.length != 64 || !sha.all { it in '0'..'9' || it in 'a'..'f' }) continue
            val retired = body[KEY_RETIRED] == true
            entries[rel] = CeManifestEntry(sha, retired)
        }
        return CePackManifest(version, entries)
    }
}
