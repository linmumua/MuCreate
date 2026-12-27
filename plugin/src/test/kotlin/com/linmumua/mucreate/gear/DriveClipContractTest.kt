package com.linmumua.mucreate.gear

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 全部模型的 `drive` 系列 clip 契约（多档版）。
 *
 * drive clip 是 modifier 模式的"骨骼回调骨架"：模型 的 `addLocalRotModifier`
 * 只在骨骼推进到新关键帧时被调用，所以每条 drive clip 的关键帧必须整体压进同一个
 * 模型 `delay` 桶里，才能按该档位的节奏稳定回调。
 *
 * 本测试钉死四件事（任何一项错了都会在实机表现为掉帧 / 卡顿 / 不转 / 换档后跳变）：
 * 1. **命名规则**：每个带 spin 的模型、每个基础 spin clip 都有全部 5 个档位
 *    `{1,2,4,8,16}`；delay=2 用旧名（`drive` / `drive_x` …），其余用 `_i<N>`；
 * 2. **每档的 length / 关键帧 time / delay / duration** 都等于该档标称值；
 * 3. **`interval_ms == duration_ms`**：`interval_ms = max(50, delay×25)`（客户端 20fps，
 *    比 50ms 更密的更新不可见），`duration_ms = round(frame/2)×50`。五档全部严格相等。
 * 4. **选档函数**：32→16、64→8、128→4、256→2、低于下限→16、高于上限→1。
 *
 * 推导详见 `tools/add_drive_clips.py` 头注释。
 *
 * @author linmumua
 */
class DriveClipContractTest {

    /** 一个 delay 档的标称参数（必须与 `GearKinematics.DRIVE_DELAY_TIER_SPECS` 一致）。 */
    private data class Tier(val delay: Int, val frameStart: Double, val length: Double)

    private val tiers = listOf(
        Tier(1, 0.025, 0.035),
        Tier(2, 0.049, 0.059),
        Tier(4, 0.099, 0.109),
        Tier(8, 0.199, 0.209),
        Tier(16, 0.399, 0.409),
    )

    private val baseRegex = Regex("^spin(?:_(?:neg_)?[xyz]|_up)?$")
    private val driveRegex = Regex("^drive(?:_(?:neg_)?[xyz]|_up)?(?:_i(\\d+))?$")

    private fun modelsDir(): File =
        listOf(File("../models"), File("models")).first { it.isDirectory }

    private fun models(): List<File> =
        modelsDir().listFiles { f -> f.name.endsWith(".bbmodel") }!!.sorted()

    private fun animations(model: JsonObject): List<JsonObject> =
        model.getAsJsonArray("animations")?.map { it.asJsonObject }.orEmpty()

    private fun baseClips(model: JsonObject): List<JsonObject> =
        animations(model).filter { baseRegex.matches(it["name"].asString) }

    private fun driveClips(model: JsonObject): List<JsonObject> =
        animations(model).filter { driveRegex.matches(it["name"].asString) }

    private fun animators(clip: JsonObject): List<JsonObject> =
        clip.getAsJsonObject("animators")?.entrySet()?.map { it.value.asJsonObject }.orEmpty()

    private fun keyframeTimes(animator: JsonObject): List<Double> =
        animator.getAsJsonArray("keyframes").map { it.asJsonObject }
            .filter { it["channel"].asString == "rotation" }
            .map { it["time"].asDouble }
            .sorted()

    /** 从 drive 名解析档位：无 `_i<N>` 后缀的是 delay=2（向后兼容）。 */
    private fun delayOfDrive(name: String): Int? {
        val match = driveRegex.matchEntire(name) ?: return null
        return match.groupValues[1].toIntOrNull() ?: 2
    }

    /** drive 名对应的基础 spin 名：`drive_x_i16` → `spin_x`。 */
    private fun baseOfDrive(name: String): String {
        val core = name.removePrefix("drive").substringBefore("_i")
        return "spin" + core
    }

    /** 模型 `AnimationStateHandler.frame()`：40 × (关键帧时间 + 0.001)。 */
    private fun frame(time: Double): Double = 40.0 * (time + 0.001)

    /** 模型 `delay = round(frame())`，单位 模型 tick（25ms）。Java Math.round = floor(x+0.5)。 */
    private fun delay(time: Double): Int = Math.round(frame(time)).toInt()

    /** 模型 `interpolationDuration = round(frame() / 2)`，单位 MC tick（50ms）。 */
    private fun duration(time: Double): Int = Math.round(frame(time) / 2.0).toInt()

    /** 客户端可见的更新间隔（ms）：20fps 渲染，低于 50ms 的更新看不见。 */
    private fun rawClipIntervalMs(delay: Int): Int = maxOf(50, delay * 25)

    @Test
    fun `每个带 spin 的模型为每个基础 clip 生成全部 5 个档位`() {
        var checkedModels = 0
        var checkedDrives = 0
        for (file in models()) {
            val model = JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject
            val bases = baseClips(model)
            val drives = driveClips(model)
            if (bases.isEmpty()) {
                assertTrue(drives.isEmpty(), "${file.name}: 没有 spin 却残留 drive")
                continue
            }
            checkedModels++
            checkedDrives += drives.size
            val expected = bases.flatMap { base ->
                tiers.map { tier -> GearKinematics.driveClipName(base["name"].asString, tier.delay) }
            }.toSet()
            val actual = drives.map { it["name"].asString }.toSet()
            assertEquals(expected, actual, "${file.name}: drive 档位不齐 / 命名不符")
        }
        assertEquals(46, checkedModels, "带 spin 的模型数变了，模型目录可能不对")
        assertEquals(905, checkedDrives, "drive clip 总数应为 181 个基础 clip × 5 档")
    }

    @Test
    fun `每档 length 与关键帧时间逐帧等于标称值`() {
        for (file in models()) {
            val model = JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject
            for (clip in driveClips(model)) {
                val name = clip["name"].asString
                val tier = tiers.firstOrNull { it.delay == delayOfDrive(name) }
                    ?: error("${file.name}/$name 的档位无法解析")
                assertEquals(tier.length, clip["length"].asDouble, 1e-9, "${file.name}/$name 长度")
                for (animator in animators(clip)) {
                    val bone = animator["name"].asString
                    val times = keyframeTimes(animator)
                    if (bone.contains("_spin")) {
                        assertEquals(21, times.size, "${file.name}/$name/$bone 自转骨骼必须有 21 帧")
                        for (index in 0 until 21) {
                            assertEquals(
                                tier.frameStart + index * 0.0005,
                                times[index],
                                1e-6,
                                "${file.name}/$name/$bone 第 $index 帧时间",
                            )
                        }
                    } else {
                        assertEquals(1, times.size, "${file.name}/$name/$bone 朝向骨骼只能有 1 帧")
                        assertEquals(tier.frameStart, times[0], 1e-9, "${file.name}/$name/$bone 帧时间")
                    }
                }
            }
        }
    }

    @Test
    fun `每档 delay duration 与原始 interval 墙面时间严格相等`() {
        for (file in models()) {
            val model = JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject
            for (clip in driveClips(model)) {
                val name = clip["name"].asString
                val tier = tiers.firstOrNull { it.delay == delayOfDrive(name) }
                    ?: error("${file.name}/$name 的档位无法解析")
                for (animator in animators(clip)) {
                    val bone = animator["name"].asString
                    val times = keyframeTimes(animator)
                    val delays = times.map(::delay).toSet()
                    val durations = times.map(::duration).toSet()
                    assertEquals(setOf(tier.delay), delays, "${file.name}/$name/$bone delay 必须恒为 ${tier.delay}")
                    val expectedDuration = Math.round(frame(tier.frameStart) / 2.0).toInt()
                    assertEquals(
                        setOf(expectedDuration),
                        durations,
                        "${file.name}/$name/$bone duration 必须恒为 $expectedDuration",
                    )
                    // 墙钟等式：可见 interval（ms） == duration × 50ms，五档全部成立
                    assertEquals(
                        rawClipIntervalMs(tier.delay),
                        expectedDuration * 50,
                        "${file.name}/$name/$bone 档 ${tier.delay}：interval 与 duration 不相等",
                    )
                }
            }
        }
    }

    @Test
    fun `档位标称参数与运行时常量完全一致`() {
        assertEquals(tiers.map { it.delay }, GearKinematics.DRIVE_DELAY_TIERS)
        assertEquals(
            tiers.map { GearKinematics.DriveDelayTier(it.delay, it.frameStart, it.length) },
            GearKinematics.DRIVE_DELAY_TIER_SPECS,
        )
        // speed=0.5 是「档位 N = N 个客户端 tick」的前提；改成 1.0 会让所有档位只更新一半时间。
        assertEquals(0.5f, GearKinematics.DRIVE_PLAYBACK_SPEED)
        // 前视量必须等于档位；固定 1 tick 会让慢档"走一下停 15 下"。
        assertEquals(16.0, GearKinematics.driveLookAheadTicks(16), 1e-9)
        assertEquals(2.0, GearKinematics.driveLookAheadTicks(2), 1e-9)
    }

    @Test
    fun `目标间隔与选档函数按转速自适应`() {
        // 公式：clamp(round(500 / RPM), 1, 16)。32→16、64→8、128→4、256→2。
        assertEquals(16, GearKinematics.driveIntervalTicks(32.0))
        assertEquals(8, GearKinematics.driveIntervalTicks(64.0))
        assertEquals(4, GearKinematics.driveIntervalTicks(128.0))
        assertEquals(2, GearKinematics.driveIntervalTicks(256.0))
        // 低于下限（0 / 极慢）→ 最慢档 16；高于上限（极快）→ 1
        assertEquals(16, GearKinematics.driveIntervalTicks(0.0))
        assertEquals(16, GearKinematics.driveIntervalTicks(10.0))
        assertEquals(1, GearKinematics.driveIntervalTicks(1_000.0))
        // 选档：从 {1,2,4,8,16} 里取最接近且不小于目标的档
        assertEquals(16, GearKinematics.driveDelayFor(32.0))
        assertEquals(8, GearKinematics.driveDelayFor(64.0))
        assertEquals(4, GearKinematics.driveDelayFor(128.0))
        assertEquals(2, GearKinematics.driveDelayFor(256.0))
        assertEquals(16, GearKinematics.driveDelayFor(0.0))
        assertEquals(1, GearKinematics.driveDelayFor(1_000.0))
        // 重算路径只有倍率：maxAbs × 30 = RPM
        assertEquals(16, GearKinematics.driveDelayForMultiplier(32.0 / GearKinematics.SPIN_CLIP_RPM))
        assertEquals(4, GearKinematics.driveDelayForMultiplier(128.0 / GearKinematics.SPIN_CLIP_RPM))
    }

    @Test
    fun `drive clip 命名规则与旧名兼容`() {
        assertEquals("drive", GearKinematics.driveClipName("spin", 2))
        assertEquals("drive_x", GearKinematics.driveClipName("spin_x", 2))
        assertEquals("drive_neg_z", GearKinematics.driveClipName("spin_neg_z", 2))
        assertEquals("drive_i1", GearKinematics.driveClipName("spin", 1))
        assertEquals("drive_i4", GearKinematics.driveClipName("spin", 4))
        assertEquals("drive_x_i8", GearKinematics.driveClipName("spin_x", 8))
        assertEquals("drive_x_i16", GearKinematics.driveClipName("spin_x", 16))
        assertEquals("drive_neg_x_i16", GearKinematics.driveClipName("spin_neg_x", 16))
        // 非档位名不能被解析成 drive
        assertNull(delayOfDrive("spin"), "spin 不是 drive clip")
    }

    @Test
    fun `每档 FRAME_START 落在 delay 容差区间且 21 帧不跨桶`() {
        for (tier in tiers) {
            val center = tier.delay / 40.0 - 0.001
            assertTrue(
                tier.frameStart >= center - 0.0125 && tier.frameStart < center + 0.0125,
                "delay=${tier.delay} FRAME_START=${tier.frameStart} 不在容差区间",
            )
            for (index in 0 until 21) {
                val time = tier.frameStart + index * 0.0005
                assertEquals(tier.delay, delay(time), "delay=${tier.delay} 第 $index 帧跨桶")
            }
            assertEquals(tier.length, tier.frameStart + 0.0005 * 20, 1e-9)
        }
    }

    @Test
    fun `运行时 speed 0_5 后每档 interval 与 duration 都是 delay 个客户端 tick`() {
        // 生成脚本的 delay 是 speed=1 的 模型 delay；运行时以 speed=0.5 播放后：
        // 关键帧间隔与 interpolationDuration 同时 ×2，所以档位 N = N 个客户端 tick。
        // 32 RPM 选 delay=16 → 16×50ms = 800ms = 1.25 次/秒。
        val expected = listOf(
            Triple(1, 50, 1),
            Triple(2, 100, 2),
            Triple(4, 200, 4),
            Triple(8, 400, 8),
            Triple(16, 800, 16),
        )
        for ((delay, intervalMs, durationTicks) in expected) {
            // TreeIterator.time = 关键帧时间 / speed；speed=0.5 时时间翻倍
            val effectiveTime = (delay / 40.0 - 0.001) / GearKinematics.DRIVE_PLAYBACK_SPEED
            val effectiveDuration = Math.round(40.0 * (effectiveTime + 0.001) / 2.0).toInt()
            assertEquals(durationTicks, effectiveDuration, "delay=$delay 的运行时 duration")
            assertEquals(intervalMs, effectiveDuration * 50, "delay=$delay 的 interval != duration")
            assertEquals(intervalMs, delay * 50, "档位 N 必须等于 N 个客户端 tick")
            assertTrue(abs(intervalMs - effectiveDuration * 50) == 0)
        }
    }
}
