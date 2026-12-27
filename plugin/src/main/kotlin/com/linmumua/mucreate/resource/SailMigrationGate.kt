package com.linmumua.mucreate.resource

import org.bukkit.plugin.Plugin
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.logging.Logger

/**
 * 旧帆迁移的**门禁与进度**：决定「兼容定义还需不需要留」，并给出管理员可核查的有限报告。
 *
 * ## 判据换成了「持久归属清单的完成覆盖」
 *
 * 早先按「扫已加载区块、连续几次扫到 0 就判迁完」是**错的**：
 * - Bukkit 没有"世界里一共有多少已生成区块"的 API，`worldBorder` 只是边界声明，
 *   与"已生成"无关 —— 拿它当分母会把未生成区域算成"已覆盖"；
 * - 未加载区块里可能还有存量，扫不到 ≠ 没有。
 *
 * 现在只认**持久归属清单**（[SailClaims]）：
 * - 清单里每一条都是本插件写下的或管理员核对过的「世界+坐标+旧家具 id+根 UUID」；
 * - 迁移进度持久化在 `sail-migration-progress.yml`（已完成的格子集合）；
 * - **完成 = 清单全部完成**。清单为空/没提供 → 视为「历史未知」，永远不撤销兼容。
 *
 * 未加载区块只会让那一条**暂时无法执行**（计入 `pendingUnloaded`），
 * 既不算完成、也不影响"要不要保留兼容定义"的判定。
 *
 * ## 不做什么
 *
 * - 不扫世界推断存量（[SailClaims] 只读持久数据）；
 * - 不因为"扫不到"就删兼容定义或删世界里的东西；
 * - 不要求管理员 forceload 整个边界。
 *
 * @author linmumua
 */
object SailMigrationGate {

    /** 迁移阶段。 */
    enum class Phase {
        /** 兼容期：还有清单条目没迁完，或**历史未知**（没有清单），必须保留兼容定义。 */
        COMPAT,

        /**
         * 可退役：清单条目**全部**完成，**且**管理员显式声明该清单是完整覆盖。
         *
         * 只满足前者**不算** —— 清单可能只是部分导出，剩余存量在清单之外。
         */
        RETIRE_READY,

        /** 已退役：兼容定义已不在 CE 注册表里（终态）。 */
        RETIRED,
    }

    /** 进度文件名（插件数据目录）。 */
    const val PROGRESS_FILE = "sail-migration-progress.yml"

    private const val FORMAT = 1

    /** 已完成的格子键（`world|x|y|z`）。 */
    private val done = LinkedHashSet<String>()

    /** 一次对账结果。 */
    data class Report(
        /** 清单总条数。 */
        val claims: Int,
        /** 已完成条数。 */
        val completed: Int,
        /** 尚未完成、且所在世界/区块此刻可执行的条数。 */
        val runnable: Int,
        /** 尚未完成、但所在世界未加载（本轮无法执行）。 */
        val pendingUnloaded: Int,
        /** 清单里已经找不到实体的条数（方块/家具都不在：人工确认后可手工清理）。 */
        val missing: Int,
        /**
         * 管理员是否**显式声明**这份清单覆盖了全部存量（清单里 `complete: true`）。
         *
         * 没有这个声明时，即使清单全部完成也只说明「清单内做完了」，
         * 不能据此认为未知历史已被覆盖 —— 见 [readyToRetire]。
         */
        val completeCoverage: Boolean = false,
    ) {
        val remaining: Int get() = claims - completed

        /** 只有清单非空且全部完成，才允许退役兼容定义。 */
        /**
         * 只有「清单非空 + 全部完成 + 管理员声明完整覆盖」三者同时成立才允许退役。
         *
         * **不允许**仅凭"清单全部完成"就判可退役：清单可能是部分导出，
         * 未列出的存量仍会失去兼容定义而无法迁移。
         */
        val readyToRetire: Boolean get() = claims > 0 && completed == claims && completeCoverage
    }

    fun isDone(world: String, x: Int, y: Int, z: Int): Boolean = key(world, x, y, z) in done

    /** 标记一条完成（由迁移执行器在**成功后**调用）。 */
    fun markDone(world: String, x: Int, y: Int, z: Int) {
        if (done.add(key(world, x, y, z))) dirty = true
    }

    fun completedCount(): Int = done.size

    private var dirty = false

    fun progressFile(plugin: Plugin): File = File(plugin.dataFolder, PROGRESS_FILE)

    /** 读进度；不存在返回 0。损坏时**不加载任何完成项**（保守：宁可重复迁移也不误判迁完）。 */
    fun loadProgress(plugin: Plugin, logger: Logger): Int {
        done.clear()
        dirty = false
        val file = progressFile(plugin)
        if (!file.isFile) return 0
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        if (text == null) {
            logger.warning("[sail-gate] 进度文件读取失败：${file.path}；本次按「零完成」处理")
            return 0
        }
        val root = CeYaml.loadMap(text)
        if (root == null || (root["format"] as? Number)?.toInt() != FORMAT) {
            logger.warning("[sail-gate] 进度文件无法解析或格式不符：${file.path}；本次按「零完成」处理")
            return 0
        }
        val rows = root["done"] as? List<*> ?: return 0
        for (row in rows) {
            val s = row as? String ?: continue
            if (s.split('|').size == 4) done.add(s)
        }
        return done.size
    }

    /** 写进度（只在有变化时落盘；原子替换）。 */
    fun saveProgress(plugin: Plugin, logger: Logger): Boolean {
        if (!dirty) return true
        val file = progressFile(plugin)
        val tmp = File(file.parentFile, "$PROGRESS_FILE.tmp")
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
            logger.warning("[sail-gate] 进度写入失败 ${file.path}: ${e.message}")
            false
        }
    }

    /** 兼容定义是否仍被 CE 注册（只读，不改配置；配置唯一写入者是 A5）。 */
    fun compatDefinitionLoaded(): Boolean =
        runCatching {
            net.momirealms.craftengine.bukkit.api.CraftEngineFurniture
                .byId(net.momirealms.craftengine.core.util.Key.of("create", "white_sail")) != null
        }.getOrDefault(false)

    /**
     * 对账：把 [SailClaims] 的清单与持久进度比对。
     *
     * @param worldLoaded 世界是否已加载（未加载的条目计入 [Report.pendingUnloaded]，不算完成）
     * @param exists 该格是否还能找到旧实体（用于区分"待迁移"与"已不存在"）
     */
    fun reconcile(
        worldLoaded: (String) -> Boolean = { true },
        exists: (SailClaims.Entry) -> Boolean = { true },
    ): Report {
        val claims = SailClaims.all()
        var completed = 0
        var runnable = 0
        var pendingUnloaded = 0
        var missing = 0
        for (entry in claims) {
            if (isDone(entry.world, entry.x, entry.y, entry.z)) {
                completed++
                continue
            }
            if (!worldLoaded(entry.world)) {
                pendingUnloaded++
                continue
            }
            if (!exists(entry)) {
                missing++
                continue
            }
            runnable++
        }
        return Report(claims.size, completed, runnable, pendingUnloaded, missing, SailClaims.declaresCompleteCoverage())
    }

    fun phase(report: Report): Phase {
        if (!compatDefinitionLoaded()) return Phase.RETIRED
        return if (report.readyToRetire) Phase.RETIRE_READY else Phase.COMPAT
    }

    /**
     * 给 A5 的协作信号：现在是否**必须**保留旧家具定义。
     *
     * 判据刻意**不依赖 CE 是否已加载**（那属于 [phase] 的终态判定）：
     * - 没有清单（历史未知）→ 必须保留；
     * - 清单没全部完成 → 必须保留；
     * - 只有清单全部完成才允许移除。
     */
    fun mustKeepCompatDefinition(report: Report): Boolean =
        report.claims == 0 || !report.readyToRetire

    /** 管理员可核查的有限报告（一行一条，不含未加载区块的无限枚举）。 */
    fun statusLines(report: Report): List<String> = buildList {
        add(
            "旧帆迁移：阶段=${phase(report)}，清单=${report.claims}，已完成=${report.completed}，" +
                "待执行=${report.runnable}，世界未加载=${report.pendingUnloaded}，" +
                "已不存在=${report.missing}，兼容定义=${if (compatDefinitionLoaded()) "在" else "已移除"}",
        )
        add(SailClaims.statusLine())
        when {
            report.claims == 0 ->
                add("清单为空：历史未知，兼容定义必须保留。需要迁移请提供 ${SailClaims.FILE_NAME}")
            report.readyToRetire ->
                add("清单已全部完成且管理员已声明完整覆盖：可以移除旧帆兼容定义（legacy_sail_compat.yml）")
            report.remaining == 0 ->
                add(
                    "清单已全部完成，但**没有**管理员完整覆盖声明（清单缺少 complete: true）：" +
                        "兼容定义必须保留 —— 未列入清单的存量仍需要它才能迁移",
                )
            else ->
                add("仍有 ${report.remaining} 条未完成：兼容定义必须保留")
        }
        if (report.pendingUnloaded > 0) {
            add("其中 ${report.pendingUnloaded} 条因世界未加载本轮无法执行（加载后重跑即可，不计入完成）")
        }
        if (report.missing > 0) {
            add("其中 ${report.missing} 条在世界上已找不到旧实体：请人工核对后从清单移除，本插件不会自动销账")
        }
    }

    private fun key(world: String, x: Int, y: Int, z: Int): String = "$world|$x|$y|$z"
}
