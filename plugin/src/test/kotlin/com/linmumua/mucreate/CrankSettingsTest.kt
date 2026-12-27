package com.linmumua.mucreate

import com.linmumua.mucreate.gear.GearType
import org.yaml.snakeyaml.Yaml
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 曲柄时间配置：新键 `crank-hold-seconds` / `crank-decel-seconds`，以及旧键 `crank-active-seconds` 的兼容。
 *
 * 为什么钉死：
 * - 默认值就是"停手 2 秒内平滑停下"的手感，写错了玩家会直接感觉到；
 * - 老服务器的 config.yml 里只有旧键，升级后不能读不到配置，也不能因为旧出厂值 3.0 而保留"满速 3 秒后骤停"。
 *
 * @author linmumua
 */
class CrankSettingsTest {

    @Test
    fun `缺省时保持 0_25 秒 减速 2 秒`() {
        assertEquals(250L to 2_000L, MuCreateSettings.crankTiming(emptyMap<Any, Any>()))
    }

    @Test
    fun `新键优先于旧键`() {
        val root = mapOf("crank-hold-seconds" to 0.5, "crank-decel-seconds" to "1.5", "crank-active-seconds" to 8.0)
        assertEquals(500L to 1_500L, MuCreateSettings.crankTiming(root))
    }

    @Test
    fun `只有旧键时 自定义值当作保持段 出厂值 3 按新默认`() {
        assertEquals(5_000L to 2_000L, MuCreateSettings.crankTiming(mapOf("crank-active-seconds" to 5)))
        // 3.0 是被替换掉的骤停行为的出厂值，沿用它就看不到平滑减速
        assertEquals(250L to 2_000L, MuCreateSettings.crankTiming(mapOf("crank-active-seconds" to 3.0)))
    }

    @Test
    fun `随包默认配置就是新键与默认值`() {
        val text = javaClass.classLoader.getResourceAsStream("config.yml")!!.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = Yaml().load<Map<String, Any?>>(text)
        assertFalse(root.containsKey("crank-active-seconds"), "随包配置不应再带旧键")
        assertEquals(250L to 2_000L, MuCreateSettings.crankTiming(root))
    }

    @Test
    fun `迁移把旧键及其注释换成新键 其余原样保留`() {
        val old = """
            |# 头注释
            |rotation-mode: clip
            |
            |# 手摇曲柄被右键后多少秒内算动力源；期间再右键会续上
            |crank-active-seconds: 3.0
            |other: 1
        """.trimMargin()
        val migrated = MuCreateSettings.migrateText(old, 250L, 2_000L)!!
        assertFalse("crank-active-seconds" in migrated)
        assertFalse("算动力源" in migrated, "旧键的注释应一起删掉")
        assertTrue(migrated.startsWith("# 头注释\nrotation-mode: clip\n\n"), migrated)
        assertTrue(migrated.endsWith("other: 1"), migrated)
        val root = Yaml().load<Map<String, Any?>>(migrated)
        assertEquals(0.25, root["crank-hold-seconds"])
        assertEquals(2.0, root["crank-decel-seconds"])
        assertEquals("clip", root["rotation-mode"])
        // 迁移后的文件读回来仍是同一组参数
        assertEquals(250L to 2_000L, MuCreateSettings.crankTiming(root))
    }

    @Test
    fun `已有新键时迁移不重复写 没有旧键时不迁移`() {
        val mixed = "crank-decel-seconds: 1.0\ncrank-active-seconds: 4.0\n"
        val migrated = MuCreateSettings.migrateText(mixed, 4_000L, 1_000L)!!
        val root = Yaml().load<Map<String, Any?>>(migrated)
        assertEquals(4.0, root["crank-hold-seconds"])
        assertEquals(1.0, root["crank-decel-seconds"])
        assertEquals(1, Regex("crank-decel-seconds").findAll(migrated).count())
        assertNull(MuCreateSettings.migrateText("rotation-mode: modifier\n", 250L, 2_000L))
    }

    // ------------------------------------------------------------------ 最高转速

    /**
     * 最高转速是「会不会拆方块」的闸门，比曲柄手感危险得多：
     * 读不到数字时若回落成 0，服务器一放齿轮就会被全部拆光。
     */
    @Test
    fun `最高转速缺省为 256 且与官方默认一致`() {
        assertEquals(256.0, MuCreateSettings.maxRotationSpeedOf(null), 1e-9)
        assertEquals(GearType.MAX_RPM, MuCreateSettings.maxRotationSpeedOf(null), 1e-9)
    }

    @Test
    fun `最高转速接受数字与数字字符串`() {
        assertEquals(128.0, MuCreateSettings.maxRotationSpeedOf(128), 1e-9)
        assertEquals(128.0, MuCreateSettings.maxRotationSpeedOf(128.0), 1e-9)
        assertEquals(128.5, MuCreateSettings.maxRotationSpeedOf(" 128.5 "), 1e-9)
    }

    @Test
    fun `最高转速卡下限 64 与官方同口径`() {
        assertEquals(64.0, MuCreateSettings.maxRotationSpeedOf(1), 1e-9)
        assertEquals(64.0, MuCreateSettings.maxRotationSpeedOf(0), 1e-9)
        assertEquals(64.0, MuCreateSettings.maxRotationSpeedOf(-256.0), 1e-9)
        assertEquals(65.0, MuCreateSettings.maxRotationSpeedOf(65), 1e-9)
    }

    @Test
    fun `最高转速非法值回落到官方默认 而不是当成 0`() {
        // 当成 0 会让上限失去意义：任何转动的齿轮都算超速，一上线就被全拆
        assertEquals(256.0, MuCreateSettings.maxRotationSpeedOf("abc"), 1e-9)
        assertEquals(256.0, MuCreateSettings.maxRotationSpeedOf(Double.NaN), 1e-9)
        assertEquals(256.0, MuCreateSettings.maxRotationSpeedOf(Double.POSITIVE_INFINITY), 1e-9)
        assertEquals(256.0, MuCreateSettings.maxRotationSpeedOf(emptyList<Any>()), 1e-9)
    }

    @Test
    fun `随包默认配置带最高转速 且能被解析成 256`() {
        val text = javaClass.classLoader.getResourceAsStream("config.yml")!!.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = Yaml().load<Map<String, Any?>>(text)
        assertTrue(root.containsKey("max-rotation-speed"), "随包配置必须带 max-rotation-speed")
        assertEquals(256.0, MuCreateSettings.maxRotationSpeedOf(root["max-rotation-speed"]), 1e-9)
    }

    @Test
    fun `apply 把最高转速写进设置`() {
        MuCreateSettings.apply(mapOf("max-rotation-speed" to 512))
        assertEquals(512.0, MuCreateSettings.maxRotationSpeed, 1e-9)
        // 还原成出厂值，避免污染同进程里的其它用例（本对象是单例）
        MuCreateSettings.apply(emptyMap<Any, Any>())
        assertEquals(GearType.MAX_RPM, MuCreateSettings.maxRotationSpeed, 1e-9)
    }
}
