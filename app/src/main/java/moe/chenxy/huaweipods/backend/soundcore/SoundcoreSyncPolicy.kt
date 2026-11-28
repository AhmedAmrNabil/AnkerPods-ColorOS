package moe.chenxy.huaweipods.backend.soundcore

import moe.chenxy.huaweipods.pods.NoiseControlMode
import moe.chenxy.huaweipods.pods.isKnown

internal object SoundcoreSyncPolicy {
    val CONNECT_RETRY_DELAYS_MS = longArrayOf(600L, 1_000L)
    val INITIAL_RETRY_DELAYS_MS = longArrayOf(450L, 900L, 1_400L, 2_200L, 3_000L)
    const val UNREADY_HEARTBEAT_INTERVAL_MS = 5_000L
    const val STEADY_HEARTBEAT_INTERVAL_MS = 25_000L
    const val INITIAL_REQUEST_COALESCE_MS = 250L
    const val STEADY_REQUEST_COALESCE_MS = 1_000L
    const val LDAC_QUERY_DELAY_MS = 120L

    fun shouldAllowRequestState(
        force: Boolean,
        hasReceivedStateUpdate: Boolean,
        isReady: Boolean,
        elapsedSinceLastMs: Long,
    ): Boolean {
        if (force) return true
        val minInterval = if (!hasReceivedStateUpdate || !isReady) {
            INITIAL_REQUEST_COALESCE_MS
        } else {
            STEADY_REQUEST_COALESCE_MS
        }
        return elapsedSinceLastMs >= minInterval
    }

    fun heartbeatIntervalMs(hasReceivedStateUpdate: Boolean, isReady: Boolean): Long {
        return if (!hasReceivedStateUpdate || !isReady) {
            UNREADY_HEARTBEAT_INTERVAL_MS
        } else {
            STEADY_HEARTBEAT_INTERVAL_MS
        }
    }

    fun shouldRequestLdacAfterStateUpdate(
        model: SoundcoreModel,
        ldac: Boolean?,
        hasRequestedLdac: Boolean,
    ): Boolean = model == SoundcoreModel.A3947 && ldac == null && !hasRequestedLdac

    fun shouldBroadcastAnc(mode: NoiseControlMode): Boolean = mode.isKnown()
}
