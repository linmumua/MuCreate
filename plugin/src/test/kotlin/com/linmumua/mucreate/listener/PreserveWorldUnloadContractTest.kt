package com.linmumua.mucreate.listener

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 世界卸载**源码契约**测试（纯静态，不启动服务器）。
 *
 * ## 为什么要有这个测试
 *
 * 零碰撞家具（桌布/窗/栅栏）在世界里**没有方块也没有实体**，身份只存在
 * `PacketFurnitureHost` 的记录里。一旦世界卸载时调 `releaseWorld` 删掉记录，
 * 随后的 `save()` 就会把"没有记录"永久落盘 —— 玩家重进世界，这些家具全部消失且无法恢复。
 *
 * 这个缺陷**没有运行期异常、没有日志**，只能靠源码契约钉住，所以用"读自己的源码并断言
 * 关键调用存在/不存在"的方式做回归保护。
 *
 * 断言三条：
 * 1. `onWorldUnload` 里**不得**调用 `PacketFurnitureHost.releaseWorld`（会删身份）；
 * 2. 必须调用 `detachDisplays`（只摘视觉、保留身份）；
 * 3. 必须调用 `VirtualEntityHub.releaseWorld`（纯客户端实体，兜底清理）。
 *
 * @author linmumua
 */
class PreserveWorldUnloadContractTest {

    /** 读监听器源码。用相对路径定位（测试工作目录 = 模块根）。 */
    private fun sourceOf(relative: String): String {
        val candidates = listOf(
            File("src/main/kotlin/com/linmumua/mucreate/$relative"),
            File("plugin/src/main/kotlin/com/linmumua/mucreate/$relative"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("找不到源码：$relative（尝试过 ${candidates.joinToString { it.path }}）")
        return file.readText(Charsets.UTF_8)
    }

    /** 取出 `onWorldUnload` 方法体（从函数签名到下一个 `@EventHandler`/`private fun`/结尾）。 */
    private fun worldUnloadBody(source: String): String {
        val start = source.indexOf("fun onWorldUnload(")
        assertTrue(start >= 0, "VirtualCleanupListener 里应当有 onWorldUnload")
        val rest = source.substring(start)
        val endMarkers = listOf("\n    @EventHandler", "\n    private fun ", "\n    fun ")
        val end = endMarkers.map { rest.indexOf(it, 1) }.filter { it > 0 }.minOrNull() ?: rest.length
        return rest.substring(0, end)
    }

    @Test
    fun `世界卸载不得调用 releaseWorld 删身份`() {
        val body = worldUnloadBody(sourceOf("listener/VirtualCleanupListener.kt"))
        assertFalse(
            body.contains("PacketFurnitureHost.releaseWorld"),
            "世界卸载调用 PacketFurnitureHost.releaseWorld 会删除该世界全部身份，" +
                "零碰撞家具（桌布/窗/栅栏）会因此永久丢失；应改用 detachDisplays 只摘视觉",
        )
    }

    @Test
    fun `世界卸载只摘家具视觉而保留身份`() {
        val body = worldUnloadBody(sourceOf("listener/VirtualCleanupListener.kt"))
        assertTrue(
            body.contains("detachDisplays"),
            "世界卸载必须用 detachDisplays(cell, ownerTag) 只摘发包成员、保留 Host 身份",
        )
        assertTrue(
            body.contains("PacketFurnitureHost.records()"),
            "应遍历内存台账（records()）筛本世界的格，而不是扫描世界方块",
        )
    }

    @Test
    fun `世界卸载仍清理纯客户端虚拟实体`() {
        val body = worldUnloadBody(sourceOf("listener/VirtualCleanupListener.kt"))
        assertTrue(
            body.contains("VirtualEntityHub.releaseWorld"),
            "虚拟实体是纯客户端的，世界卸载必须兜底释放，否则客户端会一直看到一群不动的实体",
        )
    }

    @Test
    fun `世界卸载不清帆登记缓存`() {
        val body = worldUnloadBody(sourceOf("listener/VirtualCleanupListener.kt"))
        assertFalse(
            body.contains("SailRegistry.forget"),
            "清空 SailRegistry 会让 restoreChunk 找不到待复建格，世界重载后帆视觉永久不出现",
        )
    }
}
