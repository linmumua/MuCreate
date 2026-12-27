package com.linmumua.mucreate.model

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.GearKinematics
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 倍率上限跟随 `max-rotation-speed` 的回归测试（保留自旧停转状态测试里仍然成立的纯逻辑）。
 *
 * @author linmumua
 */
class TrackerStopStateTest {

    @AfterTest
    fun resetSettings() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
    }

    @Test
    fun `MAX_SPEED 跟随 max-rotation-speed 而不是固定 256`() {
        MuCreateSettings.apply(mapOf("max-rotation-speed" to 512))
        assertEquals(GearKinematics.maxSpeedFor(512.0), GearKinematics.MAX_SPEED, 1e-6f)
        assertEquals(512.0f / 30f, GearKinematics.MAX_SPEED, 1e-3f)
        assertEquals(
            GearKinematics.MAX_SPEED,
            GearKinematics.rpmToSpeedMultiplier(10_000.0),
            1e-6f,
            "超速换算必须钳到当前配置的上限，而不是固定 8.5333",
        )

        MuCreateSettings.apply(mapOf("max-rotation-speed" to 128))
        assertEquals(128.0f / 30f, GearKinematics.MAX_SPEED, 1e-3f)
    }
}
