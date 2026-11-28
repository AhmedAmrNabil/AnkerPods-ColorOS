package moe.chenxy.huaweipods.backend.soundcore

import moe.chenxy.huaweipods.pods.NoiseControlMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SoundcoreBackendHelperTest {
    @Test
    fun `resolveSoundcoreBatteryAncExtra returns null before ready or when unknown`() {
        assertNull(resolveSoundcoreBatteryAncExtra(isReady = false, ancMode = NoiseControlMode.NOISE_CANCELLATION))
        assertNull(resolveSoundcoreBatteryAncExtra(isReady = true, ancMode = NoiseControlMode.UNKNOWN))
    }

    @Test
    fun `resolveSoundcoreBatteryAncExtra returns broadcastStatus for known modes when ready`() {
        assertEquals(
            NoiseControlMode.OFF.broadcastStatus,
            resolveSoundcoreBatteryAncExtra(isReady = true, ancMode = NoiseControlMode.OFF),
        )
        assertEquals(
            NoiseControlMode.NOISE_CANCELLATION.broadcastStatus,
            resolveSoundcoreBatteryAncExtra(isReady = true, ancMode = NoiseControlMode.NOISE_CANCELLATION),
        )
        assertEquals(
            NoiseControlMode.TRANSPARENCY.broadcastStatus,
            resolveSoundcoreBatteryAncExtra(isReady = true, ancMode = NoiseControlMode.TRANSPARENCY),
        )
    }
}
