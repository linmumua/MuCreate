package com.linmumua.mucreate.resource

import com.linmumua.mucreate.preserve.PreserveCatalog
import com.linmumua.mucreate.preserve.PreserveMigration
import org.bukkit.Bukkit
import org.bukkit.plugin.Plugin
import java.io.File
import java.util.UUID
import java.util.logging.Logger

/**
 * 保留家具（座椅 / 工具箱 / 邮箱 / 桌布 / 窗 / 栅栏，共 6 个家族）旧存量的**归属来源**，
 * 是 [PreserveMigration.ClaimStore] 的唯一实现。
 *
 * ## 与帆同一套口径
 *
 * 授权只能来自两类**真实存在**的数据：
 * 1. [com.linmumua.mucreate.virtual.PacketFurnitureHost] 的持久记录（`furniture-host.yml`）
 *    里 `ownerTag == "preserve"` 且 `furnitureId` 属于保留家具家族；
 * 2. 管理员显式清单 `carrier-claims.yml`（升级前导出并核对过）。
 *
 * **不做**现场扫描认领：一次快照 ≠ 历史授权，用户只同意"座椅整格碰撞"，
 * 没有同意"认领全服家具"。
 *
 * ## 清单格式（与 sail-claims.yml 同构）
 *
 * ```yaml
 * format: 1
 * # 管理员声明"这份清单覆盖了全部存量"。缺省/false 时门禁永不自动退役兼容层。
 * complete: true
 * claims:
 *   - world: world
 *     x: 10
 *     y: 64
 *     z: -3
 *     furniture: black_seat   # 旧家具 id（不含命名空间）
 *     root: 0f0e...-...
 * ```
 *
 * @author linmumua
 */
object CarrierClaims : PreserveMigration.ClaimStore {

    const val FILE_NAME = "carrier-claims.yml"

    private const val FORMAT = 1

    /** 一条归属。 */
    data class Entry(
        val world: String,
        val x: Int,
        val y: Int,
        val z: Int,
        val furnitureId: String,
        val rootUuid: UUID,
        /** `host` = 托管层持久记录；`manifest` = 管理员清单。 */
        val source: String,
    ) {
        val key: String get() = "$world|$x|$y|$z"
    }

    private val byKey = LinkedHashMap<String, Entry>()

    /**
     * 管理员是否**显式声明**这份清单覆盖了全部存量（清单 `complete: true`）。
     *
     * 默认 `false`：没有声明的清单只代表"我列出了这些"。
     */
    private var completeCoverage = false

    fun declaresCompleteCoverage(): Boolean = completeCoverage

    fun all(): List<Entry> = byKey.values.toList()

    fun size(): Int = byKey.size

    fun clear() {
        byKey.clear()
        completeCoverage = false
    }

    /** 重新载入：托管层持久记录 + 管理员清单。 */
    fun load(plugin: Plugin, logger: Logger): Int {
        byKey.clear()
        completeCoverage = false
        loadFromHostRecords(plugin, logger)
        loadFromManifest(plugin, logger)
        return byKey.size
    }

    override fun claimAt(world: String, x: Int, y: Int, z: Int): PreserveMigration.Claim? {
        val entry = byKey["$world|$x|$y|$z"] ?: return null
        return PreserveMigration.Claim(entry.furnitureId, entry.rootUuid)
    }

    /**
     * 是否属于本模块要迁移的保留家具家族。
     *
     * 判据是 [PreserveCatalog.familyOf]（含 seat/toolbox/postbox/table_cloth/window/bars 六族），
     * **不是**硬编码四类 —— 新增家族时这里自动跟随，不需要再改。
     */
    fun isPreserveFurniture(furnitureId: String): Boolean =
        PreserveCatalog.familyOf(furnitureId) != null

    private fun loadFromHostRecords(plugin: Plugin, logger: Logger) {
        val file = FurnitureHostStore.fileOf(plugin)
        if (!file.isFile) return
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return
        val root = CeYaml.loadMap(text) ?: return
        val rows = root["records"] as? List<*> ?: return
        var skippedWorld = 0
        for (row in rows) {
            val map = row as? Map<*, *> ?: continue
            val owner = map["owner"] as? String ?: continue
            if (owner != PreserveMigration.OWNER_TAG) continue
            val furnitureId = map["id"] as? String ?: continue
            if (!isPreserveFurniture(furnitureId)) continue
            val uuid = (map["rootUuid"] as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: continue
            val worldUuid = (map["world"] as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: continue
            val world = runCatching { Bukkit.getWorld(worldUuid)?.name }.getOrNull()
            if (world == null) {
                skippedWorld++
                continue
            }
            val x = (map["x"] as? Number)?.toInt() ?: continue
            val y = (map["y"] as? Number)?.toInt() ?: continue
            val z = (map["z"] as? Number)?.toInt() ?: continue
            put(Entry(world, x, y, z, furnitureId, uuid, "host"))
        }
        if (skippedWorld > 0) {
            logger.info("[carrier-claims] $skippedWorld 条托管记录因所属世界未加载而暂未纳入（加载后再执行即可）")
        }
    }

    private fun loadFromManifest(plugin: Plugin, logger: Logger) {
        val file = File(plugin.dataFolder, FILE_NAME)
        if (!file.isFile) return
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        if (text == null) {
            logger.warning("[carrier-claims] 清单读取失败：${file.path}")
            return
        }
        val root = CeYaml.loadMap(text)
        if (root == null) {
            logger.warning("[carrier-claims] 清单无法解析（损坏？）：${file.path}；本次不纳入任何条目")
            return
        }
        val format = (root["format"] as? Number)?.toInt()
        if (format != FORMAT) {
            logger.warning("[carrier-claims] 清单格式为 $format（期望 $FORMAT），本次不纳入任何条目")
            return
        }
        completeCoverage = root["complete"] == true
        val rows = root["claims"] as? List<*> ?: return
        var bad = 0
        var notPreserve = 0
        for (row in rows) {
            val map = row as? Map<*, *>
            if (map == null) { bad++; continue }
            val world = map["world"] as? String
            val x = (map["x"] as? Number)?.toInt()
            val y = (map["y"] as? Number)?.toInt()
            val z = (map["z"] as? Number)?.toInt()
            val furnitureId = map["furniture"] as? String
            val uuid = (map["root"] as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (world == null || x == null || y == null || z == null || furnitureId == null || uuid == null) {
                bad++
                continue
            }
            if (!isPreserveFurniture(furnitureId)) {
                // 清单里混进非保留家族（例如唱片机）：不纳入，避免"清单写了就认领"
                notPreserve++
                continue
            }
            put(Entry(world, x, y, z, furnitureId, uuid, "manifest"))
        }
        if (bad > 0) logger.warning("[carrier-claims] 清单里有 $bad 条不合法条目，已跳过")
        if (notPreserve > 0) {
            logger.warning("[carrier-claims] 清单里有 $notPreserve 条不属于保留家具家族（见 PreserveCatalog.familyOf），已跳过")
        }
        logger.info(
            "[carrier-claims] 清单完整覆盖声明=" +
                (if (completeCoverage) "是（complete: true）" else "否（缺少 complete: true，永不自动退役）"),
        )
        logger.info("[carrier-claims] 已从清单纳入 ${byKey.values.count { it.source == "manifest" }} 条归属")
    }

    private fun put(entry: Entry) {
        // 同格两处来源：托管记录优先（运行期写下的更贴近实际）
        val existing = byKey[entry.key]
        if (existing != null && existing.source == "host" && entry.source == "manifest") return
        byKey[entry.key] = entry
    }

    fun statusLine(): String =
        "保留家具归属：共 ${byKey.size} 条（托管记录 ${byKey.values.count { it.source == "host" }}，" +
            "管理员清单 ${byKey.values.count { it.source == "manifest" }}）"
}
