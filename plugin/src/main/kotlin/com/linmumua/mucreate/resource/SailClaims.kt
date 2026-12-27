package com.linmumua.mucreate.resource

import com.linmumua.mucreate.sail.SailMigration
import org.bukkit.Bukkit
import org.bukkit.plugin.Plugin
import java.io.File
import java.util.UUID
import java.util.logging.Logger

/**
 * 旧帆迁移的**授权来源**（[SailMigration.ClaimStore] 的唯一实现）。
 *
 * ## 为什么必须有这一层
 *
 * 旧帆在旧版本里是**玩家用 CE 物品摆下的家具**，本插件从来没有把它持久化过
 * （`anchors.yml` 只存传动件：`modelId` 反推 `GearType`，与帆无关）。
 * 也就是说：**世界里的旧帆实体本身不带任何"这是本插件登记的"证据** ——
 * 它的 CE id 与 `uuid()` 对任何插件/玩家摆的帆都成立。
 *
 * 所以授权只能来自两类**真实存在**的数据，缺一不可地"有据可查"：
 *
 * 1. **[PacketFurnitureHost] 的持久记录**（`furniture-host.yml`）里 `ownerTag` 为本插件模块
 *    且 `furnitureId` 是旧帆的那些 —— 那是本插件自己写下去的所有权；
 * 2. **管理员显式清单**（`sail-claims.yml`）：升级前由管理员/脚本导出并核对过的
 *    「世界 + 坐标 + 旧家具 id + 根 UUID」。
 *
 * **绝不做的事**：现场扫描实体、拿它的 `id + uuid` 现造一条 claim 充数 ——
 * 那等于"无主即可认领"，会把别人的帆算成本插件的（A4 的 `ClaimStore` KDoc 明令禁止）。
 *
 * ## 清单文件格式
 *
 * ```yaml
 * format: 1
 * # 管理员显式声明"这份清单覆盖了全部存量"。缺省/false 时门禁永不自动退役。
 * complete: true
 * claims:
 *   - world: world
 *     x: 10
 *     y: 64
 *     z: -3
 *     furniture: white_sail      # 旧家具 id（不含命名空间）
 *     root: 0f0e...-...          # 旧家具根实体 UUID
 * ```
 *
 * @author linmumua
 */
object SailClaims : SailMigration.ClaimStore {

    /** 管理员清单文件名（插件数据目录）。 */
    const val FILE_NAME = "sail-claims.yml"

    private const val FORMAT = 1

    /** 一条持久归属。 */
    data class Entry(
        val world: String,
        val x: Int,
        val y: Int,
        val z: Int,
        val furnitureId: String,
        val rootUuid: UUID,
        /** 来源：`host` = 托管层持久记录；`manifest` = 管理员清单。 */
        val source: String,
    ) {
        val key: String get() = "$world|$x|$y|$z"
    }

    private val byKey = LinkedHashMap<String, Entry>()

    /**
     * 管理员是否在清单里**显式声明**"这份清单覆盖了全部存量"（`complete: true`）。
     *
     * 默认 `false`：没有声明的清单只代表"我列出了这些"，不代表"没有别的了"。
     */
    private var completeCoverage = false

    fun declaresCompleteCoverage(): Boolean = completeCoverage

    /** 已加载的条目（诊断 / 命令输出用）。 */
    fun all(): List<Entry> = byKey.values.toList()

    fun size(): Int = byKey.size

    fun clear() {
        byKey.clear()
        completeCoverage = false
    }

    /**
     * 重新载入：托管层持久记录 + 管理员清单。
     *
     * @return 载入的条目数
     */
    fun load(plugin: Plugin, logger: Logger): Int {
        byKey.clear()
        completeCoverage = false
        loadFromHostRecords(plugin, logger)
        loadFromManifest(plugin, logger)
        return byKey.size
    }

    override fun claimAt(world: String, x: Int, y: Int, z: Int): SailMigration.Claim? {
        val entry = byKey["$world|$x|$y|$z"] ?: return null
        return SailMigration.Claim(entry.furnitureId, entry.rootUuid)
    }

    /**
     * 从托管层持久记录里取「旧帆家具」的归属。
     *
     * 读的是 `furniture-host.yml`（[FurnitureHostStore] 写出的 `PacketFurnitureHost.export()`），
     * 只有 `ownerTag` 属于本插件模块且 `rootUuid` 非空的记录才算数。
     * 记录里的 `world` 是世界 **UUID**，这里换回世界名（换不回来就跳过并计数）。
     */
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
            if (!isOurs(owner)) continue
            val furnitureId = map["id"] as? String ?: continue
            // 只收旧帆家具（新载体是方块，不会出现在家具记录里）
            if (com.linmumua.mucreate.sail.SailIdentity.fromCeId(furnitureId) == null) continue
            val uuid = (map["rootUuid"] as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: continue
            val worldUuid = (map["world"] as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: continue
            val world = runCatching { Bukkit.getWorld(worldUuid)?.name }.getOrNull()
            if (world == null) {
                // 世界没加载：无法把 UUID 换回名字，不能瞎猜名字
                skippedWorld++
                continue
            }
            val x = (map["x"] as? Number)?.toInt() ?: continue
            val y = (map["y"] as? Number)?.toInt() ?: continue
            val z = (map["z"] as? Number)?.toInt() ?: continue
            put(Entry(world, x, y, z, furnitureId, uuid, "host"))
        }
        if (skippedWorld > 0) {
            logger.info("[sail-claims] $skippedWorld 条托管记录因所属世界未加载而暂未纳入（加载后再执行即可）")
        }
    }

    /** 管理员显式清单。文件不存在是正常情况（多数服不会有）。 */
    private fun loadFromManifest(plugin: Plugin, logger: Logger) {
        val file = File(plugin.dataFolder, FILE_NAME)
        if (!file.isFile) return
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        if (text == null) {
            logger.warning("[sail-claims] 清单读取失败：${file.path}")
            return
        }
        val root = CeYaml.loadMap(text)
        if (root == null) {
            logger.warning("[sail-claims] 清单无法解析（损坏？）：${file.path}；本次不纳入任何条目")
            return
        }
        val format = (root["format"] as? Number)?.toInt()
        if (format != FORMAT) {
            logger.warning("[sail-claims] 清单格式为 $format（期望 $FORMAT），本次不纳入任何条目")
            return
        }
        // 管理员显式声明完整覆盖：只有它为 true，门禁才可能在清单完成后允许退役
        completeCoverage = root["complete"] == true
        val rows = root["claims"] as? List<*> ?: return
        var bad = 0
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
            put(Entry(world, x, y, z, furnitureId, uuid, "manifest"))
        }
        if (bad > 0) logger.warning("[sail-claims] 清单里有 $bad 条不合法条目，已跳过")
        logger.info(
            "[sail-claims] 清单完整覆盖声明=" +
                (if (completeCoverage) "是（complete: true）" else "否（缺少 complete: true，永不自动退役）"),
        )
        logger.info("[sail-claims] 已从清单纳入 ${byKey.values.count { it.source == "manifest" }} 条归属")
    }

    private fun put(entry: Entry) {
        // 同一格两处来源：托管记录优先（它是本插件运行期写下的，比人工清单更贴近实际）
        val existing = byKey[entry.key]
        if (existing != null && existing.source == "host" && entry.source == "manifest") return
        byKey[entry.key] = entry
    }

    private fun isOurs(ownerTag: String): Boolean =
        ownerTag == com.linmumua.mucreate.sail.SailMigration.OWNER_TAG ||
            ownerTag == com.linmumua.mucreate.sail.SailDisplay.OWNER_TAG

    fun statusLine(): String =
        "旧帆归属：共 ${byKey.size} 条（托管记录 ${byKey.values.count { it.source == "host" }}，" +
            "管理员清单 ${byKey.values.count { it.source == "manifest" }}）"
}
