package com.linmumua.mucreate.valuebox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.yaml.snakeyaml.Yaml

/**
 * [ValueBoxPanel] 序列化器：确认生成的菜单/动画是 ArcMenu 能解析的 YAML，且关键字段/节点都在。
 * 逻辑一旦改坏（画布参数、节点 id、会话占位符丢失），这里会失败。
 */
class ValueBoxPanelTest {

    @Suppress("UNCHECKED_CAST")
    private fun parse(yaml: String): Map<String, Any> = Yaml().load(yaml) as Map<String, Any>

    @Test
    fun `菜单 YAML 可解析且画布参数正确`() {
        val doc = parse(ValueBoxPanel.menuYaml())
        assertEquals(ValueBoxMenuMath.LOCAL_ID, doc["id"])
        val canvas = doc["canvas"] as Map<String, Any>
        assertEquals(400.0, canvas["width"])
        assertEquals(160.0, canvas["height"])
        assertEquals(42.7, canvas["pixels-per-block"])
        assertEquals(3.0, canvas["distance"])
        assertEquals("layered", canvas["depth-mode"])
    }

    @Test
    fun `菜单 YAML 含底板骨架、滑块槽位、数值标题与点击区域`() {
        val doc = parse(ValueBoxPanel.menuYaml())
        val front = doc["frontend"] as Map<String, Any>
        for (id in listOf(
            "backdrop", "label-box", "bar-0", "label-0", "hint",
            ValueBoxMenuMath.slotNodeId(0), ValueBoxMenuMath.slotNodeId(ValueBoxMenuMath.SLOT_COUNT - 1),
        )) {
            assertTrue(front.containsKey(id), "缺少节点 $id")
        }
        // 数值显示在标题行的 meta 占位符里
        val title = front["title"] as Map<String, Any>
        assertTrue((title["content"] as String).contains("{meta:${ValueBoxMenuMath.META_NUM}}"))
        // 滑块槽位是 text 节点，content 是 meta 占位符、font 是 images 字体
        val slot0 = front[ValueBoxMenuMath.slotNodeId(0)] as Map<String, Any>
        assertEquals("text", slot0["type"])
        assertTrue((slot0["content"] as String).contains("{meta:${ValueBoxMenuMath.slotMetaKey(0)}}"))
        assertEquals(ValueBoxMenuMath.SLOT_FONT, slot0["font"])
        val backend = doc["backend"] as Map<String, Any>
        assertTrue(backend.containsKey(ValueBoxMenuMath.REGION_ID))
    }

    @Test
    fun `序列化后的菜单里每个 image 节点 source 都是固定小写 PNG 路径`() {
        val doc = parse(ValueBoxPanel.menuYaml())
        val front = doc["frontend"] as Map<String, Any>
        val allowed = Regex("^/[a-z0-9_/.-]+\\.png$")
        var imageCount = 0
        for ((id, raw) in front) {
            @Suppress("UNCHECKED_CAST")
            val n = raw as Map<String, Any>
            if (n["type"] != "image") continue
            imageCount++
            val src = n["source"] as String
            assertFalse(src.contains("{"), "image 节点 $id 的 source 不得含占位符：$src")
            assertTrue(allowed.matches(src), "image 节点 $id 的 source 不是合法小写 PNG 路径：$src")
        }
        assertTrue(imageCount > 0)
    }

    @Test
    fun `数值与滑块字形原样进入菜单 YAML 的 meta 占位符`() {
        val doc = parse(ValueBoxPanel.menuYaml())
        val front = doc["frontend"] as Map<String, Any>
        val title = front["title"] as Map<String, Any>
        assertTrue((title["content"] as String).contains("{meta:${ValueBoxMenuMath.META_NUM}}"))
        val slot = front[ValueBoxMenuMath.slotNodeId(3)] as Map<String, Any>
        assertTrue((slot["content"] as String).contains("{meta:${ValueBoxMenuMath.slotMetaKey(3)}}"))
    }

    @Test
    fun `动画 YAML 可解析并绑定局部菜单 id`() {
        val doc = parse(ValueBoxPanel.animationsYaml())
        val menus = doc["menus"] as Map<String, Any>
        assertTrue(menus.containsKey(ValueBoxMenuMath.LOCAL_ID))
        assertTrue(doc.containsKey("transitions"))
    }

    @Test
    fun `菜单与动画 YAML 有缓存：重复调用返回同一实例、不再重复序列化`() {
        // 若有人把缓存去掉、改回每次 dump，这里会失败（这是「打开延迟」的一个直接来源）。
        assertSame(ValueBoxPanel.menuYaml(), ValueBoxPanel.menuYaml(), "菜单 YAML 应缓存，重复调用返回同一实例")
        assertSame(ValueBoxPanel.animationsYaml(), ValueBoxPanel.animationsYaml(), "动画 YAML 应缓存")
        assertSame(ValueBoxPanel.peekMenuYamlForTest(), ValueBoxPanel.menuYaml(), "内部缓存与对外结果应一致")
        // 缓存内容仍是可解析的同一份菜单
        val doc = parse(ValueBoxPanel.menuYaml())
        assertEquals(ValueBoxMenuMath.LOCAL_ID, doc["id"])
    }
}
