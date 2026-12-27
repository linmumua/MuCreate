package com.linmumua.mucreate.resource

import com.linmumua.mucreate.hud.HudShaderWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 受管文件升级判定的真值表。
 *
 * 这些用例钉的是**安全属性**，不是实现细节：
 * 1. 只有「磁盘内容 == 已知基线」才允许自动替换 —— 一旦放宽，服主手改的
 *    `configuration/`（本项目 generated 配置是人工精修过的）会被静默冲掉；
 * 2. 没有基线时**不得**假定未改 —— 旧版升级上来、清单被删或损坏都是这种情况；
 * 3. jar 已移除的文件只报退役，不删服务器文件；
 * 4. 插件自己改写过、但其余内容没变的文件（悬停面板 `text.vsh`）不能被当成用户改动，
 *    否则着色器永远升不了级。
 *
 * @author linmumua
 */
class CeManagedPlannerTest {

    private val jar = "j".repeat(64)
    private val disk = "d".repeat(64)
    private val baseline = "b".repeat(64)

    @Test
    fun `jar 有磁盘没有 是新文件 直接写`() {
        assertEquals(CeFileAction.WRITE_NEW, CeManagedPlanner.decide(jar, null, null))
        assertTrue(CeFileAction.WRITE_NEW.writesJarContent)
        assertFalse(CeFileAction.WRITE_NEW.isConflict)
    }

    @Test
    fun `磁盘与 jar 内容一致 不写盘 只补记基线`() {
        assertEquals(CeFileAction.SKIP_IDENTICAL, CeManagedPlanner.decide(jar, jar, null))
        assertEquals(CeFileAction.SKIP_IDENTICAL, CeManagedPlanner.decide(jar, jar, baseline))
        assertFalse(CeFileAction.SKIP_IDENTICAL.writesJarContent)
    }

    @Test
    fun `磁盘等于已知基线 才允许自动替换`() {
        assertEquals(CeFileAction.REPLACE_BASELINE, CeManagedPlanner.decide(jar, baseline, baseline))
        assertTrue(CeFileAction.REPLACE_BASELINE.writesJarContent)
        assertFalse(CeFileAction.REPLACE_BASELINE.isConflict)
    }

    @Test
    fun `磁盘不等于基线 判为用户修改 禁止覆盖`() {
        assertEquals(CeFileAction.CONFLICT_USER_MODIFIED, CeManagedPlanner.decide(jar, disk, baseline))
        // 基线恰好等于 jar（本版本内容没变），磁盘却不同 —— 仍然是用户改过
        assertEquals(CeFileAction.CONFLICT_USER_MODIFIED, CeManagedPlanner.decide(jar, disk, jar))
        assertTrue(CeFileAction.CONFLICT_USER_MODIFIED.isConflict)
        assertFalse(CeFileAction.CONFLICT_USER_MODIFIED.writesJarContent)
    }

    @Test
    fun `没有基线记录且与 jar 不同 不可假定未改`() {
        assertEquals(CeFileAction.CONFLICT_UNKNOWN_BASELINE, CeManagedPlanner.decide(jar, disk, null))
        assertTrue(CeFileAction.CONFLICT_UNKNOWN_BASELINE.isConflict)
        assertFalse(CeFileAction.CONFLICT_UNKNOWN_BASELINE.writesJarContent)
    }

    @Test
    fun `jar 已移除 磁盘还在 只报退役 磁盘也没了就从基线移除`() {
        assertEquals(CeFileAction.RETIRED, CeManagedPlanner.decide(null, disk, baseline))
        assertFalse(CeFileAction.RETIRED.writesJarContent)
        assertEquals(CeFileAction.FORGET, CeManagedPlanner.decide(null, null, baseline))
        assertFalse(CeFileAction.FORGET.writesJarContent)
    }

    @Test
    fun `冲突原因写明是用户修改还是基线未知`() {
        assertTrue(
            CeConflict("a.yml", CeFileAction.CONFLICT_USER_MODIFIED).reason.contains("用户修改"),
        )
        assertTrue(
            CeConflict("a.yml", CeFileAction.CONFLICT_UNKNOWN_BASELINE).reason.contains("旧基线未知"),
        )
    }

    @Test
    fun `plan 逐条给出动作且保留原始观测`() {
        val entries = listOf(
            CeManagedEntry("new.yml", jar, null, null),
            CeManagedEntry("same.yml", jar, jar, null),
            CeManagedEntry("edited.yml", jar, disk, baseline),
            CeManagedEntry("gone.yml", null, disk, baseline),
        )
        val plans = CeManagedPlanner.plan(entries)
        assertEquals(
            listOf(
                CeFileAction.WRITE_NEW,
                CeFileAction.SKIP_IDENTICAL,
                CeFileAction.CONFLICT_USER_MODIFIED,
                CeFileAction.RETIRED,
            ),
            plans.map { it.action },
        )
        assertEquals(entries.map { it.rel }, plans.map { it.rel })
    }

    @Test
    fun `悬停着色器的常量块被改写后仍算同一内容`() {
        val jarText = shader(constBlock(scale = "1.0"))
        // 插件运行期按 hover.shader.* 改写了常量块
        val diskText = shader(constBlock(scale = "2.5"))

        assertNotEquals(jarText, diskText, "两份文本确实不同")
        assertEquals(
            CeHashes.of(CeSelfManagedFiles.HUD_SHADER, jarText.toByteArray(Charsets.UTF_8)),
            CeHashes.of(CeSelfManagedFiles.HUD_SHADER, diskText.toByteArray(Charsets.UTF_8)),
            "只有常量块不同时，归一化后的哈希必须相同",
        )
    }

    @Test
    fun `悬停着色器常量块之外的改动仍然算用户修改`() {
        val jarText = shader(constBlock(scale = "1.0"))
        val userText = shader(constBlock(scale = "1.0"), body = "void main() {\n    fragColor = vec4(0.0);\n}")
        assertNotEquals(
            CeHashes.of(CeSelfManagedFiles.HUD_SHADER, jarText.toByteArray(Charsets.UTF_8)),
            CeHashes.of(CeSelfManagedFiles.HUD_SHADER, userText.toByteArray(Charsets.UTF_8)),
            "常量块以外被改过就必须判为不同，否则会覆盖用户改动",
        )
    }

    @Test
    fun `普通文件不做归一化 内容不同即哈希不同`() {
        val rel = "configuration/items/x.yml"
        assertFalse(CeSelfManagedFiles.isSelfManaged(rel))
        assertNotEquals(
            CeHashes.of(rel, "items: {}\n".toByteArray(Charsets.UTF_8)),
            CeHashes.of(rel, "items: { }\n".toByteArray(Charsets.UTF_8)),
        )
    }

    private fun constBlock(scale: String): String = buildString {
        append(HudShaderWriter.BEGIN).append('\n')
        append("const float MC_HUD_SCALE = ").append(scale).append(";\n")
        append(HudShaderWriter.END)
    }

    private fun shader(
        constBlock: String,
        body: String = "void main() {\n    fragColor = vec4(1.0);\n}",
    ): String = "#version 150\n\n$body\n\n$constBlock\n"
}
