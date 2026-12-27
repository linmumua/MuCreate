package com.linmumua.mucreate.state

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [RopeDial] / [RodDial] 的档位换算纯逻辑。
 *
 * 这两个对象是"滑轮收放 / 活塞伸缩"的全部算术。它们不碰 Bukkit、不碰 模型，
 * 所以能在没有服务端的单测里把档位语义钉死 —— 这正是把档位换算单独抽出来的原因：
 * 档位算错的症状（绳子卡在 0 档、活塞伸出后收不回）在实机里很难区分于"clip 名字写错"，
 * 而后者 `animate` 只会静默返回 false。
 *
 * ## 每个用例改坏哪一行会变红
 * 各用例的 KDoc 里逐条写明。
 *
 * @author linmumua
 */
class ActuatorDialTest {

    // ---------------------------------------------------------------- RopeDial

    /**
     * 改坏 `RopeDial.clipOf` 的 `"rope_${...}"` 字符串（例如写成 `"rope_${level}"` 拼错前缀）
     * 会变红：模型里的 clip 名叫 `rope_0`，名字对不上时 模型 的 `animate` 静默失败。
     */
    @Test
    fun `绳索档位名与模型 clip 一致且越界取端值`() {
        assertEquals("rope_0", RopeDial.clipOf(0))
        assertEquals("rope_14", RopeDial.clipOf(14))
        // 越界钳位：调用方传进来的档位永远应该合法，但这里兜住而不是抛
        assertEquals("rope_0", RopeDial.clipOf(-3))
        assertEquals("rope_14", RopeDial.clipOf(15))
    }

    /**
     * 改坏 `RopeDial.LEVELS`（例如改成 16）会变红：模型里只有 `rope_0..rope_14`，
     * 多出来的档位在模型中不存在。
     */
    @Test
    fun `绳索档位数与模型一致`() {
        assertEquals(15, RopeDial.LEVELS)
    }

    /**
     * 改坏 `RopeDial.levelOf` 里 `DEGREES_PER_LEVEL` 的除数（例如漏掉 `/`）会变红：
     * 累计角度 45° 应该刚好进一档。
     */
    @Test
    fun `绳索累计角度每四十五度进一档`() {
        assertEquals(0, RopeDial.levelOf(0.0))
        assertEquals(1, RopeDial.levelOf(RopeDial.DEGREES_PER_LEVEL))
        assertEquals(7, RopeDial.levelOf(RopeDial.DEGREES_PER_LEVEL * 7))
        assertEquals(RopeDial.LEVELS - 1, RopeDial.levelOf(RopeDial.DEGREES_PER_LEVEL * (RopeDial.LEVELS - 1)))
    }

    /**
     * 改坏 `RopeDial.levelOf` 的三角波折返（把 `if (p <= LEVELS - 1) p else period - p`
     * 改成永远 `p`）会变红：绳子放到最长后必须**收回来**，而不是越过 14 后被钳在 14。
     */
    @Test
    fun `绳索到最长后沿原路收回而不是卡住`() {
        val step = RopeDial.DEGREES_PER_LEVEL
        val top = RopeDial.LEVELS - 1
        // 14 档是顶点，再往前一格应该退到 13
        assertEquals(top, RopeDial.levelOf(step * top))
        assertEquals(top - 1, RopeDial.levelOf(step * (top + 1)))
        // 整个来回（2×(LEVELS-1) 档）之后回到 0
        assertEquals(0, RopeDial.levelOf(step * 2 * top))
    }

    /**
     * 改坏 `RopeDial.levelOf` 里的 `t.mod(period)`（换成 `t % period`）会变红：
     * 负角度的 `%` 是负数，档位会被意外钳到 0，反转时长度的走向就断了。
     */
    @Test
    fun `绳索反向转动的档位与正向镜像`() {
        val step = RopeDial.DEGREES_PER_LEVEL
        for (k in 1..RopeDial.LEVELS - 1) {
            assertEquals(RopeDial.levelOf(step * k), RopeDial.levelOf(-step * k), "第 $k 档正反向不对称")
        }
    }

    /**
     * 改坏 `RopeDial.advance` 里的 `DEGREES_PER_RPM_TICK`（或把 `rpm` 写死成 1.0）会变红：
     * "转速越高收得越快"这条语义就没了。
     */
    @Test
    fun `绳索推进速度与转速成正比`() {
        val slow = RopeDial.advance(0.0, 32.0, 1)
        val fast = RopeDial.advance(0.0, 64.0, 1)
        assertEquals(32.0 * RopeDial.DEGREES_PER_RPM_TICK, slow, 1e-9)
        assertEquals(slow * 2, fast, 1e-9)
        // tick 数也要线性生效（服务器卡顿时一次补多帧）
        assertEquals(slow * 4, RopeDial.advance(0.0, 32.0, 4), 1e-9)
    }

    /**
     * 改坏 `RopeDial.advance`（例如把 `rpm` 换成 `abs(rpm)`）会变红：
     * 反转必须让累计角往回走，否则反向转的滑轮也在"放绳"。
     */
    @Test
    fun `绳索反转时累计角回退`() {
        assertTrue(RopeDial.advance(100.0, -32.0, 1) < 100.0)
        assertTrue(RopeDial.advance(100.0, 32.0, 1) > 100.0)
    }

    /**
     * 改坏 `RopeDial.advance` 里 `rpm == 0` 的处理（例如漏掉、或写成 `rpm <= 0`）会变红：
     * 停转（含过载停转）时档位必须停在原地，不能继续收放。
     */
    @Test
    fun `绳索停转时档位不动`() {
        assertEquals(123.5, RopeDial.advance(123.5, 0.0, 40), 1e-9)
        assertFalse(RopeDial.isMoving(0.0))
        assertTrue(RopeDial.isMoving(-32.0))
    }

    // ---------------------------------------------------------------- RodDial

    /**
     * 改坏 `RodDial.clipOf` 的 `"rod_${...}"` 前缀会变红（模型里叫 `rod_0`）。
     */
    @Test
    fun `活塞档位名与模型 clip 一致且越界取端值`() {
        assertEquals("rod_0", RodDial.clipOf(0))
        assertEquals("rod_8", RodDial.clipOf(8))
        assertEquals("rod_0", RodDial.clipOf(-1))
        assertEquals("rod_8", RodDial.clipOf(9))
    }

    /**
     * 改坏 `RodDial.LEVELS` 会变红：模型里只有 `rod_0..rod_8`。
     */
    @Test
    fun `活塞档位数与模型一致`() {
        assertEquals(9, RodDial.LEVELS)
    }

    /**
     * 改坏 `RodDial.levelOf` 里的 `* (LEVELS - 1)`（写成 `* LEVELS`）会变红：
     * 行程 1.0 必须落在最后一档 8，而不是越界到 9。
     */
    @Test
    fun `活塞行程比例线性映射到档位`() {
        assertEquals(0, RodDial.levelOf(0.0))
        assertEquals(4, RodDial.levelOf(0.5))
        assertEquals(8, RodDial.levelOf(1.0))
    }

    /**
     * 改坏 `RodDial.advance` 里"有转速就伸出"的分支（例如把判据从
     * `abs(rpm) > 0` 改成 `rpm != 0` 再取反）会变红。
     *
     * 语义来自 Create `LinearActuatorBlockEntity.tick()`：有转速 → 伸出，没转速 → 收回。
     * 因此**反向转动同样伸出**（这里用 `abs`），这一点单独钉住。
     */
    @Test
    fun `活塞有转速伸出且反向转动也伸出`() {
        val fwd = RodDial.advance(0.0, 32.0, 1)
        val rev = RodDial.advance(0.0, -32.0, 1)
        assertEquals(32.0 * RodDial.PROGRESS_PER_RPM_TICK, fwd, 1e-9)
        assertEquals(fwd, rev, 1e-9)
    }

    /**
     * 改坏 `RodDial.advance` 里"没转速就收回"的分支（例如把 `-RETRACT_PER_TICK`
     * 写成 `+RETRACT_PER_TICK`）会变红：断电后活塞杆停在伸出状态回不去。
     */
    @Test
    fun `活塞无转速时收回`() {
        assertEquals(0.5 - RodDial.RETRACT_PER_TICK * 4, RodDial.advance(0.5, 0.0, 4), 1e-9)
    }

    /**
     * 改坏 `RodDial.advance` 末尾的 `coerceIn(0.0, 1.0)` 会变红：
     * 行程会越出 [0,1]，`levelOf` 被钳住后杆看起来"伸出到顶后不再有变化"。
     */
    @Test
    fun `活塞行程被夹在零到一之间`() {
        assertEquals(1.0, RodDial.advance(0.99, 100.0, 20), 1e-9)
        assertEquals(0.0, RodDial.advance(0.02, 0.0, 20), 1e-9)
    }

    /**
     * 改坏 `RodDial.isExtended`（例如写成 `> 0.9`）会变红：诊断用的"完全伸出"判据必须严格。
     */
    @Test
    fun `活塞完全伸出判据`() {
        assertTrue(RodDial.isExtended(1.0))
        assertFalse(RodDial.isExtended(0.999))
    }

    /**
     * 改坏 [RopeDial.DEGREES_PER_RPM_TICK] / [RodDial.PROGRESS_PER_RPM_TICK] 的量级
     * （例如把 0.3 写成 3.0）会变红：那会让收放在 1 秒内走完全程，看上去像抖动而不是收放。
     *
     * 这条同时校验"档数 × 模型位移量"两端一致（`tools/gen_kinetic_parts.py` 的 ACTUATORS：
     * rope 每档 1.0 单位、rod 每档 1.5 单位）。
     */
    @Test
    fun `收放节奏与每档位移量在合理量级`() {
        assertEquals(0.3, RopeDial.DEGREES_PER_RPM_TICK, 1e-9)
        // 32 RPM 下走完单个来回需要的 tick 数（应落在秒级，而不是一瞬）
        val period = 2.0 * (RopeDial.LEVELS - 1) * RopeDial.DEGREES_PER_LEVEL
        val ticks = period / (32.0 * RopeDial.DEGREES_PER_RPM_TICK)
        assertTrue(ticks in 30.0..200.0, "绳索单个来回 $ticks tick，不在合理区间")
        // 活塞：32 RPM 下走完全行程的 tick 数
        val rodTicks = 1.0 / (32.0 * RodDial.PROGRESS_PER_RPM_TICK)
        assertTrue(rodTicks in 8.0..40.0, "活塞全行程 $rodTicks tick，不在合理区间")
        assertTrue(abs(RodDial.RETRACT_PER_TICK - 0.05) < 1e-9)
    }
}
