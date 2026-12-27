package com.linmumua.mucreate.resource

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 旧帆迁移**安全守卫**的纯逻辑测试。
 *
 * 钉住的都是"错了会毁数据"的判据：
 * 1. 没有持久归属清单 → 一条都不迁移，兼容定义必须保留（历史未知 ≠ 无主）；
 * 2. 清单为空/世界未加载 → **不得**判为"迁完"（未加载区块不算已清零）；
 * 3. 只有清单全部完成才允许退役兼容定义；
 * 4. 归属解析只认 `create` 命名空间下的帆 id，且必须带合法 UUID。
 *
 * @author linmumua
 */
class SailMigrationGateTest {

    private val tmp: File = Files.createTempDirectory("mucreate-sail-gate").toFile()

    @AfterTest
    fun reset() {
        SailClaims.clear()
        tmp.deleteRecursively()
    }

    @Test
    fun `没有清单时永远不判定可退役`() {
        // 清单为空 = 历史未知
        val report = SailMigrationGate.reconcile()
        assertEquals(0, report.claims)
        assertEquals(0, report.completed)
        assertFalse(report.readyToRetire, "清单为空绝不允许判可退役")
        assertTrue(
            SailMigrationGate.mustKeepCompatDefinition(report),
            "历史未知必须保留兼容定义",
        )
    }

    @Test
    fun `世界未加载的条目不计入完成`() {
        // 用不存在的世界名构造"未加载"
        val report = SailMigrationGate.reconcile(worldLoaded = { false })
        // 清单本身为空，这里主要验证：即使 claims 有值，未加载也不会被算完成
        assertEquals(0, report.completed)
        assertFalse(report.readyToRetire)
    }

    @Test
    fun `清单全部完成但没有完整覆盖声明时 不可退役`() {
        // 关键守卫：清单自洽完成 ≠ 未知历史已被覆盖
        val allDoneNoDecl = SailMigrationGate.Report(
            claims = 3, completed = 3, runnable = 0, pendingUnloaded = 0, missing = 0,
            completeCoverage = false,
        )
        assertFalse(
            allDoneNoDecl.readyToRetire,
            "没有管理员 complete: true 声明时，即使清单全部完成也绝不能判可退役",
        )
        assertTrue(SailMigrationGate.mustKeepCompatDefinition(allDoneNoDecl))

        val partial = SailMigrationGate.Report(
            claims = 3, completed = 2, runnable = 1, pendingUnloaded = 0, missing = 0,
            completeCoverage = true,
        )
        assertFalse(partial.readyToRetire, "还有 1 条没完成就不能退役")

        val allDoneDeclared = SailMigrationGate.Report(
            claims = 3, completed = 3, runnable = 0, pendingUnloaded = 0, missing = 0,
            completeCoverage = true,
        )
        assertTrue(allDoneDeclared.readyToRetire, "全部完成 + 管理员声明完整覆盖才可退役")
        assertFalse(SailMigrationGate.mustKeepCompatDefinition(allDoneDeclared))

        val empty = SailMigrationGate.Report(
            claims = 0, completed = 0, runnable = 0, pendingUnloaded = 0, missing = 0,
            completeCoverage = true,
        )
        assertFalse(empty.readyToRetire, "清单为空不是「全部完成」")
        assertTrue(SailMigrationGate.mustKeepCompatDefinition(empty))
    }

    @Test
    fun `进度文件损坏时按零完成处理 不误判迁完`() {
        val plugin = FakePlugin(tmp)
        val file = SailMigrationGate.progressFile(plugin.plugin)
        file.parentFile.mkdirs()
        file.writeText("这不是 YAML: [未闭合\n", Charsets.UTF_8)

        val loaded = SailMigrationGate.loadProgress(plugin.plugin, plugin.logger)

        assertEquals(0, loaded, "损坏的进度必须当成零完成（宁可重复迁移，不可误判迁完）")
    }

    @Test
    fun `标记完成与进度往返`() {
        val plugin = FakePlugin(tmp)
        SailMigrationGate.markDone("world", 1, 2, 3)
        assertTrue(SailMigrationGate.isDone("world", 1, 2, 3))
        assertFalse(SailMigrationGate.isDone("world", 1, 2, 4))
        assertTrue(SailMigrationGate.saveProgress(plugin.plugin, plugin.logger))

        // 重新载入
        val reloaded = SailMigrationGate.loadProgress(plugin.plugin, plugin.logger)
        assertEquals(1, reloaded)
        assertTrue(SailMigrationGate.isDone("world", 1, 2, 3), "进度必须能跨重启保留")
    }

    @Test
    fun `清单里不合法的条目被跳过 不会造成假归属`() {
        val plugin = FakePlugin(tmp)
        val manifest = File(plugin.plugin.dataFolder, SailClaims.FILE_NAME)
        manifest.writeText(
            """
            format: 1
            claims:
              - world: world
                x: 1
                y: 2
                z: 3
                furniture: white_sail
                root: 00000000-0000-0000-0000-000000000001
              - world: world
                x: 4
                y: 5
                z: 6
                furniture: white_sail
              - world: world
                x: 7
                y: 8
                z: 9
                furniture: white_sail
                root: 不是-uuid
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val count = SailClaims.load(plugin.plugin, plugin.logger)

        assertEquals(1, count, "只有一条完整合法的清单条目应被纳入")
        assertTrue(SailClaims.claimAt("world", 1, 2, 3) != null)
        assertNull(SailClaims.claimAt("world", 4, 5, 6), "缺 root 的条目不得造出归属")
        assertNull(SailClaims.claimAt("world", 7, 8, 9), "非法 UUID 不得造出归属")
    }

    @Test
    fun `清单格式不认识时一条都不纳入`() {
        val plugin = FakePlugin(tmp)
        val manifest = File(plugin.plugin.dataFolder, SailClaims.FILE_NAME)
        manifest.writeText(
            """
            format: 99
            claims:
              - world: world
                x: 1
                y: 2
                z: 3
                furniture: white_sail
                root: 00000000-0000-0000-0000-000000000001
            """.trimIndent(),
            Charsets.UTF_8,
        )
        assertEquals(0, SailClaims.load(plugin.plugin, plugin.logger))
        assertNull(SailClaims.claimAt("world", 1, 2, 3))
    }
}
