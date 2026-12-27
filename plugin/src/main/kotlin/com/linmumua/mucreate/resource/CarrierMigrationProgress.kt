package com.linmumua.mucreate.resource

import org.bukkit.plugin.Plugin
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.logging.Logger

/**
 * 保留家具迁移**进度**（与帆分开记账，互不拖累）。
 *
 * 只记录"哪些格已完成迁移"，落在 `carrier-migration-progress.yml`。
 *
 * 完成判据是**清单内的完成覆盖**，不是扫描计数：
 * - 清单来自 [CarrierClaims]（托管记录 ∪ 管理员清单）；
 * - 未加载区块里的条目既不算完成，也不影响"是否要保留兼容层"的判定；
 * - 只有「清单非空 + 全部完成 + 管理员显式 `complete: true`」才允许退役兼容层
 *   （见 [CarrierClaims.declaresCompleteCoverage]）。
 *
 * @author linmumua
 */
object CarrierMigrationProgress {

    const val FILE_NAME = "carrier-migration-progress.yml"

    private const val FORMAT = 1

    private val done = LinkedHashSet<String>()

    @Volatile
    private var dirty = false

    fun isDone(world: String, x: Int, y: Int, z: Int): Boolean = key(world, x, y, z) in done

    fun markDone(world: String, x: Int, y: Int, z: Int) {
        if (done.add(key(world, x, y, z))) dirty = true
    }

    fun completedCount(): Int = done.size

    fun fileOf(plugin: Plugin): File = File(plugin.dataFolder, FILE_NAME)

    /** 读进度；文件损坏时**不加载任何完成项**（宁可重复迁移，不可误判迁完）。 */
    fun load(plugin: Plugin, logger: Logger): Int {
        done.clear()
        dirty = false
        val file = fileOf(plugin)
        if (!file.isFile) return 0
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        if (text == null) {
            logger.warning("[carrier-progress] 进度文件读取失败：${file.path}；本次按「零完成」处理")
            return 0
        }
        val root = CeYaml.loadMap(text)
        if (root == null || (root["format"] as? Number)?.toInt() != FORMAT) {
            logger.warning("[carrier-progress] 进度文件无法解析或格式不符：${file.path}；本次按「零完成」处理")
            return 0
        }
        val rows = root["done"] as? List<*> ?: return 0
        for (row in rows) {
            val s = row as? String ?: continue
            if (s.split('|').size == 4) done.add(s)
        }
        return done.size
    }

    fun save(plugin: Plugin, logger: Logger): Boolean {
        if (!dirty) return true
        val file = fileOf(plugin)
        val tmp = File(file.parentFile, "$FILE_NAME.tmp")
        val root = LinkedHashMap<String, Any?>()
        root["format"] = FORMAT
        root["done"] = done.sorted()
        return runCatching {
            tmp.parentFile?.mkdirs()
            tmp.writeText(CeYaml.dump(root), Charsets.UTF_8)
            runCatching {
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
                )
            }.onFailure { Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            dirty = false
            true
        }.getOrElse { e ->
            logger.warning("[carrier-progress] 进度写入失败 ${file.path}: ${e.message}")
            false
        }
    }

    /** 对账：清单 vs 进度（未加载世界不算完成）。 */
    data class Report(
        val claims: Int,
        val completed: Int,
        val pendingUnloaded: Int,
        val completeCoverage: Boolean,
    ) {
        val remaining: Int get() = claims - completed
        val readyToRetire: Boolean get() = claims > 0 && completed == claims && completeCoverage
    }

    fun reconcile(worldLoaded: (String) -> Boolean = { true }): Report {
        var completed = 0
        var pendingUnloaded = 0
        for (entry in CarrierClaims.all()) {
            if (isDone(entry.world, entry.x, entry.y, entry.z)) {
                completed++
                continue
            }
            if (!worldLoaded(entry.world)) pendingUnloaded++
        }
        return Report(
            claims = CarrierClaims.size(),
            completed = completed,
            pendingUnloaded = pendingUnloaded,
            completeCoverage = CarrierClaims.declaresCompleteCoverage(),
        )
    }

    fun statusLines(report: Report): List<String> = buildList {
        add(
            "保留家具迁移：清单=${report.claims}，已完成=${report.completed}，" +
                "世界未加载=${report.pendingUnloaded}，" +
                "完整覆盖声明=${if (report.completeCoverage) "是" else "否（永不自动退役）"}",
        )
        add(CarrierClaims.statusLine())
        when {
            report.claims == 0 ->
                add("清单为空：历史未知，兼容层（legacy_carrier_compat.yml）必须保留。需要迁移请提供 ${CarrierClaims.FILE_NAME}")
            report.readyToRetire ->
                add("清单已全部完成且管理员已声明完整覆盖：可以移除 legacy_carrier_compat.yml")
            report.remaining == 0 ->
                add("清单已全部完成，但未声明完整覆盖（缺 complete: true）：兼容层必须保留")
            else ->
                add("仍有 ${report.remaining} 条未完成：兼容层必须保留")
        }
    }

    private fun key(world: String, x: Int, y: Int, z: Int): String = "$world|$x|$y|$z"
}
