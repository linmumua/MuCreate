package com.linmumua.mucreate.resource

import com.linmumua.mucreate.hud.HudShaderWriter
import com.linmumua.mucreate.shaderspin.ShaderSpinShader
import java.io.File
import java.security.MessageDigest

/**
 * 受管资源文件的升级判定：把「jar 里的新内容」与「服务器目录里的现状」分开归类，
 * 只自动替换**能证明用户没改过**的文件。
 *
 * 为什么不能沿用「目录存在就跳过 / 版本变了就强写」：
 * - 目录级判断无法处理「上一版有 A 文件、这一版新增 B 文件」，新文件永远不落盘；
 * - 版本变化就强写会把服主手改过的 `configuration/`（本项目 generated 配置是人工精修过的）
 *   直接冲掉，属于不可恢复的数据损失。
 *
 * 因此这里改用**逐文件内容哈希**：
 * 1. 基线清单（[CePackManifest]）记录「上一次由本插件写入磁盘的内容哈希」；
 * 2. 只有「磁盘内容 == 基线哈希」才算**已知旧基线 → 用户未改**，可以自动替换；
 * 3. 没有基线记录（旧版升级上来、清单被删、清单损坏）时**不可假定未改** ——
 *    哪怕它看起来像出厂内容，也只能备份并报冲突，交服主裁决。
 *
 * 纯逻辑，不碰 Bukkit、不读写文件（哈希工具除外），单测直接调用。
 *
 * @author linmumua
 */
enum class CeFileAction {

    /** jar 里有、磁盘没有：新文件，直接写入。 */
    WRITE_NEW,

    /** 磁盘内容与 jar 完全一致：不写盘，只把基线补记为 jar 哈希。 */
    SKIP_IDENTICAL,

    /** 磁盘内容与**已知基线**一致：用户没改过，可安全替换成 jar 新内容。 */
    REPLACE_BASELINE,

    /** 磁盘内容与基线不一致：用户改过，禁止覆盖（备份 + 候选放扫描目录外）。 */
    CONFLICT_USER_MODIFIED,

    /** 没有基线记录且磁盘内容与 jar 不同：无法证明未改，同样禁止覆盖。 */
    CONFLICT_UNKNOWN_BASELINE,

    /** jar 里已无此文件、磁盘上还在：退役。**不删服务器文件**，只上报。 */
    RETIRED,

    /** jar 里没有、磁盘上也没有：从基线清单里移除，不做任何文件操作。 */
    FORGET,
    ;

    /** 需要把 jar 内容写到磁盘的动作。 */
    val writesJarContent: Boolean
        get() = this == WRITE_NEW || this == REPLACE_BASELINE

    /** 需要备份 + 候选 + 上报的动作。 */
    val isConflict: Boolean
        get() = this == CONFLICT_USER_MODIFIED || this == CONFLICT_UNKNOWN_BASELINE
}

/**
 * 单个受管文件的三方观测值。`null` 一律表示「不存在」，不表示「空内容」。
 *
 * @param rel jar 内相对路径（同时是磁盘上的相对路径），用 `/` 分隔
 * @param jarSha 本版本 jar 内的内容哈希
 * @param diskSha 服务器目录里现有内容哈希
 * @param baselineSha 基线清单里记录的、上一次由本插件写入的内容哈希
 */
data class CeManagedEntry(
    val rel: String,
    val jarSha: String?,
    val diskSha: String?,
    val baselineSha: String?,
)

/** 判定结果：[entry] 的三方观测 + [action] 决策。 */
data class CeManagedPlan(val entry: CeManagedEntry, val action: CeFileAction) {
    val rel: String get() = entry.rel
}

/**
 * 一条冲突：需要人工裁决的受管文件。资源层对它**不做任何写入**，
 * 只把服务器现有内容备份、把 jar 新内容作为候选放到扫描目录外。
 */
data class CeConflict(val rel: String, val action: CeFileAction) {

    val reason: String
        get() = when (action) {
            CeFileAction.CONFLICT_USER_MODIFIED -> "用户修改过（磁盘内容与已知基线不同）"
            CeFileAction.CONFLICT_UNKNOWN_BASELINE -> "旧基线未知（没有历史哈希，无法证明未改）"
            else -> action.name
        }
}

/**
 * 判定规则本体。规则顺序即优先级，任何一条都不允许被「版本变化」「白名单」旁路。
 */
object CeManagedPlanner {

    fun decide(jarSha: String?, diskSha: String?, baselineSha: String?): CeFileAction {
        // jar 里没有这个文件：磁盘还在 → 退役；磁盘也没有 → 从基线移除
        if (jarSha == null) {
            return if (diskSha != null) CeFileAction.RETIRED else CeFileAction.FORGET
        }
        // jar 有、磁盘没有 → 新文件
        if (diskSha == null) return CeFileAction.WRITE_NEW
        // 内容一模一样 → 不用写（这也是「首次建立基线」的正常路径：
        // 没被改过的文件天然与 jar 一致，于是静默补记基线，不会误报冲突）
        if (diskSha == jarSha) return CeFileAction.SKIP_IDENTICAL
        // 磁盘 == 已知基线 → 证明用户没动过，可以替换
        if (baselineSha != null && diskSha == baselineSha) return CeFileAction.REPLACE_BASELINE
        // 有基线但磁盘不是基线 → 用户改过
        if (baselineSha != null) return CeFileAction.CONFLICT_USER_MODIFIED
        // 没基线 → 不可假定未改
        return CeFileAction.CONFLICT_UNKNOWN_BASELINE
    }

    fun plan(entries: Collection<CeManagedEntry>): List<CeManagedPlan> =
        entries.map { CeManagedPlan(it, decide(it.jarSha, it.diskSha, it.baselineSha)) }
}

/**
 * 内容哈希。
 *
 * 对「插件自己会改写」的文件（目前只有悬停面板的 `text.vsh`，常量块由
 * [HudShaderWriter] 按配置写入）先抹掉插件自己写的那一段再算哈希：
 * 这样「只有我们改过」与「用户改过」才可区分 —— 否则每次启动都会把自己上一次的写入
 * 误判成用户改动，着色器再也升不了级。
 */
object CeHashes {

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** 按「归一化后」的内容算哈希；`rel` 决定是否归一化。 */
    fun of(rel: String, bytes: ByteArray): String =
        if (CeSelfManagedFiles.isSelfManaged(rel)) {
            sha256(CeSelfManagedFiles.normalize(rel, String(bytes, Charsets.UTF_8)).toByteArray(Charsets.UTF_8))
        } else {
            sha256(bytes)
        }

    /** 读文件算哈希；不存在或读不出来返回 null（调用方必须区分「不存在」与「读不出来」）。 */
    fun ofFile(rel: String, file: File): String? =
        runCatching { of(rel, file.readBytes()) }.getOrNull()
}

/**
 * 插件自身会改写、因此必须归一化后再比对的文件登记表。
 *
 * 加新条目时必须同时保证：[normalize] 对「jar 出厂内容」与「插件改写后的内容」得到同一个串。
 */
object CeSelfManagedFiles {

    /** 悬停面板着色器：`hover.shader.*` 会重写文件里的常量块。 */
    const val HUD_SHADER = "resourcepack/assets/minecraft/shaders/core/text.vsh"

    /** 测试齿轮着色器：`/mucreate shaderspin rpm` 会重写文件里的转速常量块。 */
    const val SPIN_SHADER = "resourcepack/assets/minecraft/shaders/core/item.vsh"

    private val MANAGED: Set<String> = setOf(HUD_SHADER, SPIN_SHADER)

    fun isSelfManaged(rel: String): Boolean = rel in MANAGED

    fun normalize(rel: String, text: String): String = when (rel) {
        HUD_SHADER -> stripBlock(text, HudShaderWriter.BEGIN, HudShaderWriter.END)
        SPIN_SHADER -> stripBlock(text, ShaderSpinShader.BEGIN, ShaderSpinShader.END)
        else -> text
    }

    /** 抹掉 `begin` 到 `end` 之间的常量块（含两端标记）。 */
    private fun stripBlock(text: String, begin: String, end: String): String {
        val start = text.indexOf(begin)
        if (start < 0) return text
        val endIdx = text.indexOf(end, start)
        if (endIdx < 0) return text
        return text.substring(0, start) + text.substring(endIdx + end.length)
    }
}
