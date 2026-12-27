package com.linmumua.mucreate.resource

import org.bukkit.plugin.Plugin
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.logging.Logger

/**
 * CraftEngine 资源释放：把 jar 内的 craftengine/create 目录托管到
 * `plugins/CraftEngine/resources/create/`，并在插件升级时**按文件内容哈希**做安全升级。
 *
 * 为什么必须由本插件自己释放：CE 不会去插件 jar 里找资源。一旦
 * `plugins/CraftEngine/resources/create/` 被删除或是新装的服，无论 reload 多少次
 * 都不会有 `create` 包 —— 这正是「reload 后为什么不会重新释放」的根因。
 *
 * 升级口径（逐文件判定，见 [CeManagedPlanner]）：
 * 1. **jar 新文件**（磁盘没有）→ 直接写入；
 * 2. 磁盘内容与 jar 完全一致 → 不写盘，静默把基线补记为本版哈希（首次建立基线靠这条）；
 * 3. 磁盘内容 == **已知基线**（[CePackManifest] 里记录的上一次写入哈希）→ 证明用户没改过，
 *    自动替换成本版内容；
 * 4. 磁盘内容 != 已知基线 → 用户改过 → **不覆盖**：现有内容备份到
 *    `plugins/MuCreate/ce-upgrade/<时间>/backup/`，jar 新内容作为候选放到
 *    `.../candidate/`，并写 `report.yml` + 控制台告警；
 * 5. 没有基线记录（旧版升级上来、清单被删或损坏）且磁盘内容与 jar 不同 → **不可假定未改**，
 *    按第 4 条同样处理（`CONFLICT_UNKNOWN_BASELINE`）；
 * 6. jar 里已移除、磁盘上还在 → **退役**：不删服务器文件、只上报（CE 仍会加载它，
 *    必须由服主或配置领域处理），也不把它重新写回包里冒充「还在用」。
 *
 * 明确不做的事：
 * - 不在 `configuration/` 里放 `.new.yml` 之类候选文件（CE 会把它当成配置加载，
 *   直接产生重复 id / 重复注册）；
 * - 不保留任何「版本变化就强写」「白名单强制覆盖」的旁路 —— 那会冲掉服主手改过的配置，
 *   本项目 `generated.yml` 等配置是人工精修过的，冲掉不可恢复；
 * - 不删服务器目录里的任何文件（退役文件只上报）。
 *
 * 插件自己会改写的文件（悬停面板 `text.vsh` 的常量块由 [com.linmumua.mucreate.hud.HudShaderWriter]
 * 按配置写入）在比对前先归一化，见 [CeSelfManagedFiles]，否则每次启动都会把自己上一次的写入
 * 误判成「用户改动」，着色器再也升不了级。
 *
 * 运行期 YAML 只走 SnakeYAML（[CeYaml]），不用 `YamlConfiguration`。
 *
 * @author linmumua
 */
object CraftEngineResources {

    /** CE 包命名空间，与 pack.yml 的 namespace 一致。 */
    private const val NAMESPACE = "create"

    /** 版本标记文件名（纯版本号），仅供排查，不参与升级判定。 */
    private const val MARKER = ".create_pack_version"

    /** jar 内资源根路径前缀。 */
    private const val BUNDLE_ROOT = "craftengine/$NAMESPACE"

    /** 备份 / 候选 / 报告的根目录（在插件数据目录下，**不在** CE 扫描目录里）。 */
    private const val UPGRADE_DIR = "ce-upgrade"

    /** 冲突/退役清单落盘文件名。 */
    private const val REPORT_FILE = "report.yml"

    /** 控制台逐条列出的上限；完整清单在 report.yml 里。 */
    private const val LOG_LIMIT = 10

    /** 资源目录：`plugins/CraftEngine/resources/create`。 */
    fun targetDir(plugin: Plugin): File =
        File(plugin.dataFolder.parentFile, "CraftEngine/resources/$NAMESPACE")

    /**
     * 释放 / 升级结果。
     *
     * @param released 新写入的文件数（jar 新文件）
     * @param skipped 内容已一致、未写盘的文件数
     * @param failed 读写失败的文件数
     * @param target CE 资源目录
     * @param replaced 已确认用户未改、被自动替换的文件数
     * @param conflicts 需要人工裁决的文件（已备份 + 已生成候选）
     * @param retired jar 已移除但服务器目录仍有残留的文件（未删除）
     * @param upgradeDir 备份 / 候选 / 报告所在目录；没有冲突也没有退役时为 null
     */
    data class Result(
        val released: Int,
        val skipped: Int,
        val failed: Int,
        val target: File,
        val replaced: Int = 0,
        val conflicts: List<CeConflict> = emptyList(),
        val retired: List<String> = emptyList(),
        val upgradeDir: File? = null,
        /** 已执行的 ID 唯一所有权仲裁（从非 owner 文件里移除了哪些重复声明）。 */
        val reconciled: List<CeIdReconciliation> = emptyList(),
        /** 无法自动处理的重复（服主自定义字段 / 非受管文件 / owner 缺失），需裁决。 */
        val manualIds: List<CeOwnershipManual> = emptyList(),
    ) {
        val ok: Boolean get() = failed == 0 && conflicts.isEmpty() && manualIds.isEmpty()

        val summary: String
            get() = buildString {
                append("释放 ").append(released)
                append(" / 替换 ").append(replaced)
                append(" / 跳过 ").append(skipped)
                append(" / 冲突 ").append(conflicts.size)
                append(" / 退役 ").append(retired.size)
                append(" / 失败 ").append(failed)
                if (reconciled.isNotEmpty()) append(" / 去重 ").append(reconciled.sumOf { it.removed.size })
                if (manualIds.isNotEmpty()) append(" / 待裁决 ").append(manualIds.size)
                append(" → ").append(target.path)
            }
    }

    /**
     * 读取 jar 内的资源索引。
     *
     * 为什么需要 `.index`：jar 内目录不可枚举（`getResource` 只能按名取单文件），
     * 所以构建期会把所有相对路径写进 `.index`，运行期按索引逐条释放。
     */
    private fun readIndex(plugin: Plugin): List<String> {
        val stream = plugin.getResource("$BUNDLE_ROOT/.index") ?: return emptyList()
        return stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toList()
        }
    }

    private fun readJarBytes(plugin: Plugin, rel: String): ByteArray? =
        runCatching { plugin.getResource("$BUNDLE_ROOT/$rel")?.use { it.readBytes() } }.getOrNull()

    /** 释放资源；可重复调用（幂等）。 */
    fun release(plugin: Plugin, logger: Logger): Result {
        val target = targetDir(plugin)
        val index = readIndex(plugin)
        if (index.isEmpty()) {
            logger.warning("jar 内缺少 $BUNDLE_ROOT/.index，无法释放 CE 资源（构建未打包？）")
            return Result(0, 0, 0, target)
        }
        val freshInstall = !target.exists()
        if (freshInstall && !target.mkdirs() && !target.isDirectory) {
            logger.severe("无法创建 CE 资源目录：${target.path}")
            return Result(0, 0, index.size, target)
        }

        val manifestFile = File(target, CePackManifestStore.FILE_NAME)
        val previous = CePackManifestStore.load(manifestFile)
        if (previous == null && manifestFile.exists()) {
            logger.warning(
                "[create] 基线清单 ${CePackManifestStore.FILE_NAME} 无法解析（损坏或格式不认识）；" +
                    "本次按「旧基线未知」处理：不覆盖任何现有文件，冲突文件会备份并生成候选",
            )
        }

        // 实验着色器 item.vsh 是全服所有物品共用的核心着色器，与 ArcMenu 等资源包同名互斥，
        // 默认不随包释放，只有显式 /mucreate shaderspin install 过才落盘（见 ShaderSpinInstall）。
        val spinEnabled = com.linmumua.mucreate.shaderspin.ShaderSpinInstall.isEnabled(plugin)
        val jarRels = index.filter { it != CePackManifestStore.FILE_NAME && it != MARKER }
            .filter { com.linmumua.mucreate.shaderspin.ShaderSpinInstall.mayRelease(it, spinEnabled) }
            .sorted()
        val jarSet = jarRels.toHashSet()
        // 本版本 configuration 下声明的全部 id：退役判定要用它区分"整文件退役"与"文件里还有保留项"
        // jarDeclOwners 同时记录「每个 (段,id) 由 jar 内哪个文件声明」—— 这是 ID 唯一所有权仲裁的 owner 依据
        val jarConfigurationIds = LinkedHashSet<String>()
        val jarDeclOwners = LinkedHashMap<CeDeclKey, MutableSet<String>>()
        for (rel in jarRels) {
            if (!rel.startsWith("configuration/") || !rel.endsWith(".yml")) continue
            val text = readJarBytes(plugin, rel)?.toString(Charsets.UTF_8) ?: continue
            jarConfigurationIds += CeConfigIds.collect(text)
            for (key in CeIdOwnership.declarations(text).orEmpty()) {
                jarDeclOwners.getOrPut(key) { LinkedHashSet() } += rel
            }
        }

        // ---- ID 唯一所有权仲裁：必须在任何写入之前 ----
        // CE 的唯一性约束是跨文件的逐 ID 约束，而上面的逐文件判定不知道别的文件里有什么；
        // 只要有一个旧文件被保守保留下来，它里面那些已搬走的 id 就会和新 owner 同时存在。
        // 这里在写盘前把「非 owner 侧的重复声明」按块移除（受管文件 + 先备份 + 改后自证）。
        // 修好后主循环读到的是已去重的内容：**若连行尾都与 jar 一致**才会被判成 SKIP_IDENTICAL
        // 并补记基线；行尾不同（实服那份旧文件是 CRLF、jar 是 LF）时仍会照实报冲突。
        // 两种情况的共同点才是本步的承诺：**CE 加载时每 ID 只有一个声明**。
        val ownership = reconcileIdOwnership(plugin, target, logger, jarRels, jarDeclOwners, previous)
        var upgradeDir: File? = ownership.upgradeDir
        val reconciled = ArrayList<CeIdReconciliation>(ownership.reconciled)
        val manualIds = ArrayList<CeOwnershipManual>(ownership.manual)
        for (problem in ownership.problems) logger.warning("[create] ID 去重：$problem")

        val version = plugin.description.version
        var released = 0
        var replaced = 0
        var skipped = 0
        var failed = 0
        val conflicts = ArrayList<CeConflict>()
        val retired = ArrayList<String>()
        val entries = LinkedHashMap<String, CeManifestEntry>()

        for (rel in jarRels) {
            val bytes = readJarBytes(plugin, rel)
            if (bytes == null) {
                // 不记基线：下次启动继续重试，而不是把「没写成功」当成已同步
                logger.warning("jar 内缺少资源：$BUNDLE_ROOT/$rel")
                failed++
                continue
            }
            val dst = File(target, rel)
            val jarSha = CeHashes.of(rel, bytes)
            val baselineSha = previous?.baselineOf(rel)
            val diskSha = if (dst.isFile) CeHashes.ofFile(rel, dst) else null

            if (dst.exists() && diskSha == null) {
                // 存在但不是可读普通文件（权限 / 目录占位）：宁可报错也不覆盖
                logger.warning("[create] 无法读取 ${dst.path}（权限不足或不是普通文件），本次跳过，请人工核对")
                failed++
                if (baselineSha != null) entries[rel] = CeManifestEntry(baselineSha)
                continue
            }

            when (val action = CeManagedPlanner.decide(jarSha, diskSha, baselineSha)) {
                CeFileAction.WRITE_NEW -> {
                    if (writeFile(dst, bytes, logger)) {
                        entries[rel] = CeManifestEntry(jarSha)
                        released++
                    } else {
                        failed++
                    }
                }

                CeFileAction.REPLACE_BASELINE -> {
                    if (writeFile(dst, bytes, logger)) {
                        entries[rel] = CeManifestEntry(jarSha)
                        replaced++
                    } else {
                        failed++
                        entries[rel] = CeManifestEntry(baselineSha ?: jarSha)
                    }
                }

                CeFileAction.SKIP_IDENTICAL -> {
                    entries[rel] = CeManifestEntry(jarSha)
                    skipped++
                }

                CeFileAction.CONFLICT_USER_MODIFIED, CeFileAction.CONFLICT_UNKNOWN_BASELINE -> {
                    val dir = upgradeDir ?: createUpgradeDir(plugin, logger)
                    if (dir == null) {
                        // 备份目录建不出来就不能动这个文件，也不能假装处理完了
                        failed++
                        if (baselineSha != null) entries[rel] = CeManifestEntry(baselineSha)
                        continue
                    }
                    upgradeDir = dir
                    val backedUp = backupTo(dst, dir, rel)
                    val candidate = candidateTo(bytes, dir, rel)
                    if (backedUp && candidate) {
                        conflicts += CeConflict(rel, action)
                    } else {
                        logger.warning("[create] 备份或候选生成失败：$rel（备份=$backedUp 候选=$candidate），该文件未改动")
                        failed++
                    }
                    // 冲突文件**不记录 jar 新哈希**：保持旧基线（或继续无基线），
                    // 下次启动仍按冲突上报，不会被悄悄当成「已同步」
                    if (baselineSha != null) entries[rel] = CeManifestEntry(baselineSha)
                }

                // jar 里确有这个文件，不会走到退役 / 移除分支
                CeFileAction.RETIRED, CeFileAction.FORGET -> Unit
            }
        }

        // jar 里已经没有的文件：退役。**只上报，绝不动服务器目录里的文件**：
        // 移动/删除文件都不是本插件的权力 —— 移走等于让 CE 立刻不再加载这些 id，
        // 世界里引用它们的方块会失效，只能由服主按 ID 迁移清单人工处理。
        val previousEntries: Map<String, CeManifestEntry> = previous?.entries ?: emptyMap()
        for ((rel, entry) in previousEntries) {
            if (rel in jarSet) continue
            if (rel == CePackManifestStore.FILE_NAME || rel == MARKER) continue
            val dst = File(target, rel)
            val diskSha = if (dst.isFile) CeHashes.ofFile(rel, dst) else null
            when (CeManagedPlanner.decide(null, diskSha, entry.sha256)) {
                CeFileAction.RETIRED -> {
                    retired += rel
                    // 整个文件里若还夹着本版本仍保留的 id，服主拆分时不能连保留项一起删
                    val retainedIds = retainedIdsIn(dst, jarConfigurationIds)
                    if (retainedIds.isNotEmpty()) {
                        logger.warning(
                            "[create] 退役文件 $rel 里仍声明了本版本保留的 id（${retainedIds.take(5).joinToString(",")}" +
                                (if (retainedIds.size > 5) " 等 ${retainedIds.size} 个" else "") +
                                "），不能整文件删除，需人工拆分",
                        )
                    } else if (diskSha != null && diskSha != entry.sha256) {
                        logger.info(
                            "[create] 退役文件 $rel 内容与已知基线不一致（或基线未知），保留在服务器目录，仅上报",
                        )
                    }
                    entries[rel] = CeManifestEntry(diskSha ?: entry.sha256, retired = true)
                }

                CeFileAction.FORGET -> Unit // 磁盘上也没有：基线里删掉即可
                else -> Unit
            }
        }

        // 基线清单：内容有变化才写，避免每次启动都触碰文件
        if (previous == null || previous.entries != entries) {
            val saved = CePackManifestStore.save(manifestFile, CePackManifest(version, entries))
            if (!saved) {
                logger.warning(
                    "[create] 基线清单写入失败：${manifestFile.path}；" +
                        "下次启动会重新判定，可能重复上报同样的冲突",
                )
            }
        }

        // 版本标记（纯诊断信息，不参与判定）
        runCatching {
            val marker = File(target, MARKER)
            if (!marker.exists() || marker.readText(Charsets.UTF_8).trim() != version) {
                marker.writeText(version, Charsets.UTF_8)
            }
        }.onFailure { logger.warning("版本标记写入失败：${it.message}") }

        // 有冲突 / 退役 / 去重 / 待裁决就落一份报告：控制台只列前 LOG_LIMIT 条，完整清单必须能在磁盘上找到
        if ((conflicts.isNotEmpty() || retired.isNotEmpty() || reconciled.isNotEmpty() || manualIds.isNotEmpty()) &&
            upgradeDir == null
        ) {
            upgradeDir = createUpgradeDir(plugin, logger)
        }
        val result = Result(
            released, skipped, failed, target, replaced, conflicts, retired, upgradeDir, reconciled, manualIds,
        )
        val reportDir = upgradeDir
        if (reportDir != null &&
            (conflicts.isNotEmpty() || retired.isNotEmpty() || reconciled.isNotEmpty() || manualIds.isNotEmpty())
        ) {
            writeReport(reportDir, version, result, logger)
        }
        logResult(result, freshInstall, logger)
        return result
    }

    /** 仲裁阶段的产出（内部用）。 */
    private data class OwnershipOutcome(
        val reconciled: List<CeIdReconciliation>,
        val manual: List<CeOwnershipManual>,
        val problems: List<String>,
        val upgradeDir: File?,
    )

    /**
     * **每 ID 仅一个 owner** 的仲裁：在任何文件写入之前，把「非 owner 文件里的重复声明」按块移除。
     *
     * 为什么必须早于主写入循环：修好之后主循环读到的是**已去重**的内容，
     * 于是不会再有任何跨文件重复。若连行尾都与 jar 一致，还会顺带被判成
     * `SKIP_IDENTICAL` 并补记基线；行尾不同（实服旧文件是 CRLF）时仍照实报冲突。
     * 放到写盘之后再做则要等下一次启动才生效，期间 CE 会照旧报重复。
     *
     * 只处理 `configuration/` 下的 YAML（只有它们能声明 id）：
     * - **会被 jar 内容整体覆盖的文件直接跳过** —— 写盘后不可能残留重复，没必要动它、更不该给它留备份；
     * - 其余文件（含退役残留、服主自建文件）全部参与清点，因为 CE 会把它们统统加载。
     *
     * 具体能不能删由 [CeIdOwnership.plan] 的三分类决定；这里只负责「备份 → 落盘 → 记录」。
     */
    private fun reconcileIdOwnership(
        plugin: Plugin,
        target: File,
        logger: Logger,
        jarRels: List<String>,
        jarOwners: Map<CeDeclKey, Set<String>>,
        previous: CePackManifest?,
    ): OwnershipOutcome {
        val problems = ArrayList<String>()
        val jarSet = jarRels.toHashSet()

        // 1) 逐文件预判定（纯函数，不写盘），并据此算出「释放后 CE 真正会读到的内容」
        //
        // 关键：不能只看磁盘现状。新装时 owner 文件（legacy_*_compat.yml）还没落盘，
        // 只看磁盘会得出「只有一份声明、没有重复」的错误结论；而重复恰恰是**释放后**才出现的。
        val overwritten = LinkedHashSet<String>()
        val effective = LinkedHashMap<String, CeOwnershipFile>()
        for (rel in jarRels) {
            if (!rel.startsWith("configuration/") || !rel.endsWith(".yml")) continue
            val bytes = readJarBytes(plugin, rel) ?: continue
            val jarText = String(bytes, Charsets.UTF_8)
            val dst = File(target, rel)
            val diskSha = if (dst.isFile) CeHashes.ofFile(rel, dst) else null
            val action = CeManagedPlanner.decide(CeHashes.of(rel, bytes), diskSha, previous?.baselineOf(rel))
            if (action.writesJarContent) {
                // 本次会写成 jar 内容（新文件或已确认未改的替换）→ 不可能残留重复，且不要为它留备份
                overwritten += rel
                effective[rel] = CeOwnershipFile(rel, jarText, managed = true)
            } else {
                // 内容会被保留（冲突 / 已一致 / 磁盘缺失但读不出来）→ 以磁盘现状为准
                val text = runCatching { dst.readText(Charsets.UTF_8) }.getOrNull() ?: jarText
                effective[rel] = CeOwnershipFile(rel, text, managed = true)
            }
        }

        // 2) 磁盘上 jar 里已经没有的配置（退役残留 / 服主自建）：CE 同样会加载，必须一起清点
        val configRoot = File(target, "configuration")
        if (configRoot.isDirectory) {
            for (file in configRoot.walkTopDown()) {
                if (!file.isFile || !file.name.endsWith(".yml")) continue
                val rel = file.relativeTo(target).invariantSeparatorsPath
                if (rel in effective) continue
                val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: continue
                val managed = rel in jarSet || previous?.entries?.containsKey(rel) == true
                effective[rel] = CeOwnershipFile(rel, text, managed)
            }
        }
        if (effective.isEmpty()) return OwnershipOutcome(emptyList(), emptyList(), emptyList(), null)

        val plan = CeIdOwnership.plan(effective.values.toList(), jarOwners)
        problems += plan.problems

        val reconciled = ArrayList<CeIdReconciliation>()
        val manual = ArrayList<CeOwnershipManual>()
        var dir: File? = null

        // 3) 可安全移除的重复：备份 → 落盘
        for (fix in plan.fixes) {
            if (fix.rel in overwritten) continue
            val text = effective.getValue(fix.rel).text
            val stripped = CeIdOwnership.strip(text, fix.removed.toSet())
            if (stripped == null) {
                problems += "${fix.rel} 的重复声明无法安全移除（定位失败或自检不等），保持原样：" +
                    fix.removed.joinToString { it.label }
                continue
            }
            val upgrade = dir ?: createUpgradeDir(plugin, logger)
            if (upgrade == null) {
                problems += "无法创建备份目录，未改动 ${fix.rel}（不静默覆盖）"
                continue
            }
            dir = upgrade
            val dst = File(target, fix.rel)
            if (!backupTo(dst, upgrade, fix.rel)) {
                problems += "备份失败，未改动 ${fix.rel}（不静默覆盖）"
                continue
            }
            if (!writeFile(dst, stripped.toByteArray(Charsets.UTF_8), logger)) {
                problems += "写入失败 ${fix.rel}；改动前内容已备份到 ${upgrade.path}/backup/${fix.rel}"
                continue
            }
            reconciled += CeIdReconciliation(fix.rel, fix.removed, backedUp = true, differences = fix.differences)
        }

        // 4) 待裁决的重复：只上报，并把「去重后的候选文件」放到 CE 扫描目录之外
        for (entry in plan.manual) {
            if (entry.rel in overwritten) continue
            manual += entry
            val text = effective[entry.rel]?.text ?: continue
            val candidateText = CeIdOwnership.strip(text, entry.keys.toSet()) ?: continue
            val upgrade = dir ?: createUpgradeDir(plugin, logger) ?: continue
            dir = upgrade
            if (!candidateTo(candidateText.toByteArray(Charsets.UTF_8), upgrade, entry.rel)) {
                problems += "去重候选生成失败：${entry.rel}"
            }
        }

        return OwnershipOutcome(reconciled, manual, problems, dir)
    }

    private fun logResult(result: Result, freshInstall: Boolean, logger: Logger) {
        val kind = if (freshInstall) "首次安装" else "补齐缺失 / 安全升级"
        logger.info("CE 资源$kind：${result.summary}")

        if (result.conflicts.isNotEmpty()) {
            logger.warning(
                "[create] ${result.conflicts.size} 个受管文件与 jar 不一致且不能确认未改，已全部保持原样：" +
                    "现有内容备份在 ${result.upgradeDir?.path}/backup，jar 新内容在 .../candidate，" +
                    "核对后手工替换；清单见 .../$REPORT_FILE",
            )
            for (conflict in result.conflicts.take(LOG_LIMIT)) {
                logger.warning("[create]   冲突 ${conflict.rel}：${conflict.reason}")
            }
            if (result.conflicts.size > LOG_LIMIT) {
                logger.warning("[create]   ……其余 ${result.conflicts.size - LOG_LIMIT} 条见 $REPORT_FILE")
            }
        }
        if (result.retired.isNotEmpty()) {
            logger.warning(
                "[create] ${result.retired.size} 个文件本版本已移除，但服务器目录里仍有残留：" +
                    "本插件不会删除它们，CE 仍会加载其中的 id，请按 ID 迁移清单人工处理" +
                    "（完整清单见 ${result.upgradeDir?.path ?: "控制台"}）",
            )
            for (rel in result.retired.take(LOG_LIMIT)) logger.warning("[create]   退役 $rel")
            if (result.retired.size > LOG_LIMIT) {
                logger.warning("[create]   ……其余 ${result.retired.size - LOG_LIMIT} 条见 $REPORT_FILE")
            }
        }
        if (result.reconciled.isNotEmpty()) {
            val total = result.reconciled.sumOf { it.removed.size }
            logger.info(
                "[create] ID 唯一所有权去重：从 ${result.reconciled.size} 个非 owner 文件移除了 $total 个重复声明" +
                    "（原文已备份到 ${result.upgradeDir?.path}/backup，逐条见 $REPORT_FILE）",
            )
            for (item in result.reconciled.take(LOG_LIMIT)) {
                logger.info(
                    "[create]   去重 ${item.rel}：${item.removed.size} 条" +
                        if (item.differences.isEmpty()) "" else
                            "（其中 ${item.differences.size} 条旧定义与 owner 不同，按新定义统一，旧值见 $REPORT_FILE）",
                )
            }
            if (result.reconciled.size > LOG_LIMIT) {
                logger.info("[create]   ……其余 ${result.reconciled.size - LOG_LIMIT} 条见 $REPORT_FILE")
            }
        }
        if (result.manualIds.isNotEmpty()) {
            logger.warning(
                "[create] ${result.manualIds.size} 个重复 id 不能自动去重（旧定义含 owner 没有的字段，可能是服主自定义），" +
                    "已保持原样：去重后的候选在 ${result.upgradeDir?.path}/candidate，核对后手工替换；" +
                    "CE 仍会报这些 id 重复，详见 $REPORT_FILE",
            )
            for (item in result.manualIds.take(LOG_LIMIT)) {
                logger.warning("[create]   待裁决 ${item.rel}：${item.keys.joinToString { it.label }} —— ${item.reason}")
            }
            if (result.manualIds.size > LOG_LIMIT) {
                logger.warning("[create]   ……其余 ${result.manualIds.size - LOG_LIMIT} 条见 $REPORT_FILE")
            }
        }
    }

    private fun writeFile(dst: File, bytes: ByteArray, logger: Logger): Boolean =
        runCatching {
            dst.parentFile?.mkdirs()
            dst.writeBytes(bytes)
            true
        }.getOrElse { e ->
            logger.warning("写入失败 ${dst.path}: ${e.message}")
            false
        }

    /** 备份目录：`plugins/MuCreate/ce-upgrade/<时间>/`；同一秒内多次冲突只建一个。 */
    private fun createUpgradeDir(plugin: Plugin, logger: Logger): File? {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        var attempt = 0
        while (attempt < 100) {
            val name = if (attempt == 0) stamp else "$stamp-$attempt"
            val dir = File(plugin.dataFolder, "$UPGRADE_DIR/$name")
            if (!dir.exists()) {
                return if (dir.mkdirs() || dir.isDirectory) dir else {
                    logger.severe("[create] 无法创建升级备份目录：${dir.path}")
                    null
                }
            }
            attempt++
        }
        logger.severe("[create] 无法创建升级备份目录（同名目录过多）：$UPGRADE_DIR/$stamp")
        return null
    }

    private fun backupTo(src: File, dir: File, rel: String): Boolean =
        runCatching {
            val out = File(dir, "backup/$rel")
            out.parentFile?.mkdirs()
            src.copyTo(out, overwrite = true)
            true
        }.getOrElse { false }

    private fun candidateTo(bytes: ByteArray, dir: File, rel: String): Boolean =
        runCatching {
            val out = File(dir, "candidate/$rel")
            out.parentFile?.mkdirs()
            out.writeBytes(bytes)
            true
        }.getOrElse { false }

    /**
     * 该退役文件里是否还声明了**本版本仍保留**的 id。
     *
     * 只对 `configuration/` 目录（含子目录）下的 YAML 做判定（CE 配置）；其它文件（贴图/模型）没有 id 概念，
     * 直接返回空集（可以整文件退役）。
     *
     * 判定方式：把磁盘文件的 id 集合与本版本 jar 里**同名文件**的 id 集合取交集 ——
     * 交集非空说明这个文件里还有"保留项"，服主拆分退役文件时不能连它们一起删。
     */
    private fun retainedIdsIn(dst: File, jarConfigurationIds: Set<String>): Set<String> {
        if (!dst.name.endsWith(".yml")) return emptySet()
        val diskIds = CeConfigIds.collectFromFile(dst)
        if (diskIds.isEmpty()) return emptySet()
        // 本版本所有 configuration 文件声明的 id 全集
        val jarIds = jarConfigurationIds
        if (jarIds.isEmpty()) return emptySet()
        return diskIds.filter { it in jarIds }.toSortedSet()
    }

    private fun writeReport(dir: File, version: String, result: Result, logger: Logger) {
        val root = LinkedHashMap<String, Any?>()
        root["plugin_version"] = version
        root["generated_at"] = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())
        root["target"] = result.target.path
        root["released"] = result.released
        root["replaced"] = result.replaced
        root["skipped"] = result.skipped
        root["failed"] = result.failed
        root["conflicts"] = result.conflicts.map { conflict ->
            val item = LinkedHashMap<String, Any?>()
            item["file"] = conflict.rel
            item["reason"] = conflict.reason
            item
        }
        root["retired"] = result.retired
        root["deduplicated"] = result.reconciled.map { item ->
            val body = LinkedHashMap<String, Any?>()
            body["file"] = item.rel
            body["removed"] = item.removed.map { it.label }
            body["backed_up"] = item.backedUp
            if (item.differences.isNotEmpty()) {
                body["superseded_values"] = item.differences.mapKeys { it.key.label }
            }
            body
        }
        root["awaiting_arbitration"] = result.manualIds.map { item ->
            val body = LinkedHashMap<String, Any?>()
            body["file"] = item.rel
            body["ids"] = item.keys.map { it.label }
            body["reason"] = item.reason
            body
        }
        root["hint"] = "conflicts：backup/ 是服务器现有内容，candidate/ 是本版本 jar 内容，" +
            "核对后手工替换（本插件不会自动覆盖用户改过的文件）。" +
            "retired：文件仍在服务器目录、CE 仍会加载其中的 id，需按 ID 迁移清单人工处理，本插件不删文件。" +
            "deduplicated：这些重复声明已按 jar 的 owner 归属从非 owner 文件移除，原文在 backup/；" +
            "superseded_values 列出「旧值与新定义不同」的字段（旧值即备份里的值）。" +
            "awaiting_arbitration：旧定义里有 owner 没有的字段（可能是服主自定义），未自动移除，" +
            "去重后的候选在 candidate/，CE 仍会报这些 id 重复，需人工裁决。"
        runCatching {
            File(dir, REPORT_FILE).writeText(CeYaml.dump(root), Charsets.UTF_8)
        }.onFailure { logger.warning("[create] 升级报告写入失败：${it.message}") }
    }

    /**
     * 删项迁移勘察：清点「服务器磁盘配置里声明、本版本 jar 已不再声明」的 id，
     * 并与各领域通过 [CeIdChanges] 登记的权威变更清单合并上报。
     *
     * 只在显式调用时执行（P6 接线到 reload / 诊断命令），不参与启动期释放；
     * 它**只读**，不删服务器目录、不改世界数据、不把退役资源重新写回包里。
     */
    fun inspectIdChanges(plugin: Plugin, logger: Logger): CeIdMigrationReport {
        val target = targetDir(plugin)
        val removed = LinkedHashMap<String, Set<String>>()
        for (rel in readIndex(plugin)) {
            if (!rel.startsWith("configuration/") || !rel.endsWith(".yml")) continue
            val jarText = readJarBytes(plugin, rel)?.toString(Charsets.UTF_8) ?: continue
            val jarIds = CeConfigIds.collect(jarText)
            if (jarIds.isEmpty()) continue
            val diskIds = CeConfigIds.collectFromFile(File(target, rel))
            val gone = CeConfigIds.removedFrom(diskIds, jarIds)
            if (gone.isNotEmpty()) removed[rel] = gone
        }
        val report = CeIdMigrationReport(CeIdChanges.merged(), removed, CeIdChanges.conflicts())
        if (!report.isEmpty) logger.info("[create] 删项迁移勘察：\n${report.render()}")
        return report
    }
}
