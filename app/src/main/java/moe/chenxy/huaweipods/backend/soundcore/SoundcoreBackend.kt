package moe.chenxy.huaweipods.backend.soundcore

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.chenxy.huaweipods.BottomPopupActivity
import moe.chenxy.huaweipods.BottomPopupAutoShowPolicy
import moe.chenxy.huaweipods.BottomPopupSessions
import moe.chenxy.huaweipods.BuildConfig
import moe.chenxy.huaweipods.backend.BroadcastAudience
import moe.chenxy.huaweipods.backend.EarbudBackend
import moe.chenxy.huaweipods.backend.EarbudCommandCoordinator
import moe.chenxy.huaweipods.backend.EarbudCommunicationCenter
import moe.chenxy.huaweipods.backend.EarbudQueryKey
import moe.chenxy.huaweipods.backend.EarbudState
import moe.chenxy.huaweipods.backend.QueryAcquireStatus
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.config.ConfigManager
import moe.chenxy.huaweipods.config.LowLatencyPrefs
import moe.chenxy.huaweipods.hook.ColorOsSystemBatteryBridge
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.NoiseControlMode
import moe.chenxy.huaweipods.pods.encodeHuaweiDeviceRouteForBroadcast
import moe.chenxy.huaweipods.pods.huaweiDeviceRoute
import moe.chenxy.huaweipods.pods.isKnown
import moe.chenxy.huaweipods.pods.isSoundcore
import moe.chenxy.huaweipods.pods.supportsLowLatencyControl
import moe.chenxy.huaweipods.utils.miuiStrongToast.MiuiStrongToastUtil
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.BatteryParams
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.PodParams
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

object SoundcoreBackend : EarbudBackend {
    private const val TAG = "SoundcoreBackend"

    private val _state = MutableStateFlow(EarbudState())
    override val state: StateFlow<EarbudState> = _state.asStateFlow()

    @Volatile
    var activeRoute: HuaweiDeviceRoute = HuaweiDeviceRoute.SOUNDCORE_LIBERTY_4_NC
        private set

    @Volatile
    var activeModel: SoundcoreModel = SoundcoreModel.A3947
        private set

    @Volatile
    private var activeDevice: BluetoothDevice? = null
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var socket: BluetoothSocket? = null
    private val socketLock = Any()
    private val sessionStateLock = Any()

    private val sessionGenerationRef = AtomicLong(0)
    private val connectionAttemptRef = AtomicLong(0)
    private val bottomPopupAutoShowPolicy = BottomPopupAutoShowPolicy()
    @Volatile
    private var centralSessionGeneration: Long = 0L
    @Volatile
    private var bottomPopupSessionId = ""
    private var backendScope: CoroutineScope? = null
    private var connectionJob: Job? = null

    @Volatile
    private var hasReceivedStateUpdate: Boolean = false
    @Volatile
    private var hasRequestedLdacForState: Boolean = false
    @Volatile
    private var lastSetSoundModesTime: Long = 0L
    @Volatile
    private var pendingAncMode: NoiseControlMode? = null
    @Volatile
    private var pendingAncSubMode: Int? = null
    @Volatile
    private var pendingIsAdaptive: Boolean? = null
    @Volatile
    private var lastSetSurroundSoundTime: Long = 0L
    @Volatile
    private var pendingSurroundSound: Boolean? = null
    @Volatile
    private var awaitingSurroundAck: Boolean = false

    internal fun handleCentralCommand(
        action: String,
        receivedIntent: Intent,
        sentFromPackage: String?,
    ) {
        val currentDevice = activeDevice ?: return
        val targetAddress = receivedIntent.getStringExtra("address")
        if (targetAddress != null && !targetAddress.equals(currentDevice.address, ignoreCase = true)) {
            return
        }

        when (action) {
            HuaweiPodsAction.ACTION_ANC_SELECT -> {
                val status = receivedIntent.getIntExtra("status", NoiseControlMode.UNKNOWN.broadcastStatus)
                val mode = NoiseControlMode.fromBroadcastStatus(status)
                val isAdaptive = receivedIntent.getBooleanExtra("is_adaptive", false)
                val subMode = if (receivedIntent.hasExtra("submode")) {
                    receivedIntent.getIntExtra("submode", -1).takeIf { it >= 0 }
                } else if (receivedIntent.hasExtra("level")) {
                    receivedIntent.getIntExtra("level", -1).takeIf { it >= 0 }
                } else if (isAdaptive) {
                    if (activeModel == SoundcoreModel.A3952) 0 else 3
                } else {
                    SoundcoreStateManager.cachedManualAncLevel
                }
                Log.i(TAG, "Incoming action ACTION_ANC_SELECT: status=$status, mode=$mode, adaptive=$isAdaptive, subMode=$subMode")
                if (mode != NoiseControlMode.UNKNOWN) {
                    setAncMode(mode, subMode, isAdaptive)
                }
            }
            HuaweiPodsAction.ACTION_HUAWEI_ANC_LEVEL_SET -> {
                val level = receivedIntent.getIntExtra("level", -1).takeIf { it >= 0 } ?: return
                Log.i(TAG, "Incoming action ACTION_HUAWEI_ANC_LEVEL_SET: level=$level")
                if (_state.value.ancMode == NoiseControlMode.NOISE_CANCELLATION && !_state.value.isAdaptiveAnc && SoundcoreStateManager.cachedManualAncLevel == level) {
                    return
                }
                setAncMode(NoiseControlMode.NOISE_CANCELLATION, level, false)
            }
            HuaweiPodsAction.ACTION_HUAWEI_ANC_REFRESH -> {
                val currentAnc = _state.value.ancMode
                if (currentAnc.isKnown()) {
                    sendAnc(currentAnc)
                    val effectiveLevel = if (currentAnc == NoiseControlMode.NOISE_CANCELLATION && !_state.value.isAdaptiveAnc) {
                        _state.value.ancSubMode ?: SoundcoreStateManager.cachedManualAncLevel
                    } else {
                        SoundcoreStateManager.cachedManualAncLevel
                    }
                    sendAncLevel(effectiveLevel)
                }
                if (!hasReceivedStateUpdate || !SoundcoreStateManager.isReady) {
                    sendRequestState()
                }
            }
            HuaweiPodsAction.ACTION_CYCLE_ANC -> {
                cycleAncMode()
            }
            HuaweiPodsAction.ACTION_HUAWEI_LOW_LATENCY_SET -> {
                val enabled = receivedIntent.getBooleanExtra(HuaweiPodsAction.EXTRA_HUAWEI_LOW_LATENCY_ENABLED, false)
                setGamingMode(enabled)
            }
            HuaweiPodsAction.ACTION_HUAWEI_WEAR_DETECTION_SET -> {
                val enabled = receivedIntent.getBooleanExtra(HuaweiPodsAction.EXTRA_HUAWEI_WEAR_DETECTION_ENABLED, false)
                setWearingDetection(enabled)
            }
            HuaweiPodsAction.ACTION_HUAWEI_WEAR_DETECTION_REFRESH -> {
                val currentWear = SoundcoreStateManager.wearDetection
                if (currentWear != null) {
                    sendWearDetection(currentWear)
                } else {
                    sendRequestState(force = true)
                }
            }
            HuaweiPodsAction.ACTION_SOUNDCORE_BUTTON_SET -> {
                if (!HuaweiPodsBroadcastTrustPolicy.isTrustedAppControlSender(sentFromPackage)) {
                    Log.w(TAG, "Rejected soundcore button set from untrusted sender")
                    return
                }
                val slot = SoundcoreButtonSlot.fromKey(
                    receivedIntent.getStringExtra(SoundcoreButtonConfiguration.EXTRA_SLOT),
                ) ?: return
                val buttonAction = SoundcoreButtonAction.fromExtra(
                    receivedIntent.getStringExtra(SoundcoreButtonConfiguration.EXTRA_ACTION),
                ) ?: return
                setButtonAction(slot, buttonAction)
            }
            HuaweiPodsAction.ACTION_SOUNDCORE_BUTTON_RESET -> {
                if (!HuaweiPodsBroadcastTrustPolicy.isTrustedAppControlSender(sentFromPackage)) {
                    Log.w(TAG, "Rejected soundcore button reset from untrusted sender")
                    return
                }
                resetButtonConfiguration()
            }
            HuaweiPodsAction.ACTION_SOUNDCORE_BUTTON_REFRESH -> {
                refreshButtonConfiguration()
            }
            HuaweiPodsAction.ACTION_SOUNDCORE_LDAC_SET -> {
                if (!HuaweiPodsBroadcastTrustPolicy.isTrustedAppControlSender(sentFromPackage)) {
                    Log.w(TAG, "Rejected soundcore ldac set from untrusted sender")
                    return
                }
                val enabled = receivedIntent.getBooleanExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_LDAC_ENABLED, false)
                setLdac(enabled)
            }
            HuaweiPodsAction.ACTION_SOUNDCORE_LDAC_REFRESH -> {
                val currentLdac = SoundcoreStateManager.ldac
                if (currentLdac != null) {
                    sendLdac(currentLdac)
                } else if (activeModel == SoundcoreModel.A3947) {
                    requestLdacState()
                } else {
                    sendRequestState(force = true)
                }
            }
            HuaweiPodsAction.ACTION_SOUNDCORE_SURROUND_SET -> {
                if (!HuaweiPodsBroadcastTrustPolicy.isTrustedAppControlSender(sentFromPackage)) {
                    Log.w(TAG, "Rejected soundcore surround set from untrusted sender")
                    return
                }
                val enabled = receivedIntent.getBooleanExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_SURROUND_ENABLED, false)
                setSurroundSound(enabled)
            }
            HuaweiPodsAction.ACTION_SOUNDCORE_SURROUND_REFRESH -> {
                val currentSurround = SoundcoreStateManager.surroundSound
                if (currentSurround != null) {
                    sendSurroundSound(currentSurround)
                } else {
                    sendRequestState(force = true)
                }
            }
            HuaweiPodsAction.ACTION_SOUNDCORE_ENVIRONMENT_DETECTION_SET -> {
                if (!HuaweiPodsBroadcastTrustPolicy.isTrustedAppControlSender(sentFromPackage)) {
                    Log.w(TAG, "Rejected soundcore env detection set from untrusted sender")
                    return
                }
                val enabled = receivedIntent.getBooleanExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_ENVIRONMENT_DETECTION, false)
                setEnvironmentDetection(enabled)
            }
            HuaweiPodsAction.ACTION_SOUNDCORE_TRANSPARENCY_MODE_SET -> {
                if (!HuaweiPodsBroadcastTrustPolicy.isTrustedAppControlSender(sentFromPackage)) {
                    Log.w(TAG, "Rejected soundcore transparency mode set from untrusted sender")
                    return
                }
                val mode = receivedIntent.getIntExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_TRANSPARENCY_MODE, 0)
                setTransparencyMode(mode)
            }
            HuaweiPodsAction.ACTION_SOUNDCORE_WIND_NOISE_SET -> {
                if (!HuaweiPodsBroadcastTrustPolicy.isTrustedAppControlSender(sentFromPackage)) {
                    Log.w(TAG, "Rejected soundcore wind noise set from untrusted sender")
                    return
                }
                val enabled = receivedIntent.getBooleanExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_WIND_NOISE, true)
                setWindNoiseReduction(enabled)
            }
            HuaweiPodsAction.ACTION_SOUNDCORE_AUDIO_SETTINGS_REFRESH -> {
                if (hasReceivedStateUpdate) {
                    sendAudioSettings()
                } else {
                    sendRequestState(force = true)
                }
            }
            HuaweiPodsAction.ACTION_REFRESH_STATUS,
            HuaweiPodsAction.ACTION_PODS_UI_INIT -> {
                Log.i(TAG, "Received $action: refreshing status and polling earbud state (hasState=$hasReceivedStateUpdate, ready=${SoundcoreStateManager.isReady})")
                activeDevice?.takeIf { _state.value.isConnected }?.let { dev ->
                    val name = dev.name ?: dev.alias ?: activeModel.displayName
                    sendConnectionState("connected")
                    sendConnectedBroadcast(dev, name)
                }
                if (SoundcoreStateManager.isReady) {
                    _state.value.battery?.takeIf { it.left?.isConnected == true || it.right?.isConnected == true }?.let { sendBattery(it) }
                }
                val currentAnc = _state.value.ancMode
                if (currentAnc.isKnown()) {
                    sendAnc(currentAnc)
                    val effectiveLevel = if (currentAnc == NoiseControlMode.NOISE_CANCELLATION && !_state.value.isAdaptiveAnc) {
                        _state.value.ancSubMode ?: SoundcoreStateManager.cachedManualAncLevel
                    } else {
                        SoundcoreStateManager.cachedManualAncLevel
                    }
                    sendAncLevel(effectiveLevel)
                }
                if (hasReceivedStateUpdate) {
                    sendAudioSettings()
                }
                SoundcoreStateManager.gamingMode?.let { sendLowLatency(it) }
                SoundcoreStateManager.wearDetection?.let { sendWearDetection(it) }
                SoundcoreStateManager.buttonConfig?.let { sendButtonConfiguration(it) }
                SoundcoreStateManager.surroundSound?.let { sendSurroundSound(it) }
                SoundcoreStateManager.ldac?.let { sendLdac(it) }
                sendRequestState()
            }
        }
    }

    override fun isSupported(device: BluetoothDevice): Boolean {
        return SoundcoreDeviceIdentifier.isSoundcoreDevice(device)
    }

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
        EarbudCommunicationCenter.init(context)
    }

    @SuppressLint("MissingPermission")
    override fun connect(context: Context, device: BluetoothDevice, isSessionRestore: Boolean) {
        if (!isSupported(device)) return
        Log.i(TAG, "Connecting to Soundcore device: ${device.address} restore=$isSessionRestore")

        val resolvedRoute = device.huaweiDeviceRoute().takeIf { it.isSoundcore }
            ?: SoundcoreDeviceIdentifier.resolveRoute(device)
        val resolvedModel = SoundcoreDeviceIdentifier.resolveModel(resolvedRoute, device.name ?: device.alias)

        var reuseActiveConnection = false
        val generation: Long
        val attemptId: Long
        val deviceName = runCatching { device.name ?: device.alias }.getOrNull()
            ?: resolvedModel.displayName
        synchronized(sessionStateLock) {
            val previousDevice = activeDevice
            val deviceChanged = previousDevice != null &&
                !previousDevice.address.equals(device.address, ignoreCase = true)
            val routeChanged = previousDevice != null && activeRoute != resolvedRoute
            val newSession = previousDevice == null || deviceChanged || routeChanged
            val gen = if (newSession) sessionGenerationRef.incrementAndGet() else sessionGenerationRef.get()
            if (newSession) {
                bottomPopupSessionId = UUID.randomUUID().toString()
                SoundcoreStateManager.onDisconnect()
            }
            // Do not allow duplicate connect() calls for an active session to upgrade restore -> auto-show.
            bottomPopupAutoShowPolicy.beginSession(gen, isSessionRestore)

            appContext = context.applicationContext ?: context
            activeDevice = device
            activeRoute = resolvedRoute
            activeModel = resolvedModel

            val hasLiveSocket = synchronized(socketLock) {
                socket?.isConnected == true
            }
            if (!newSession && hasLiveSocket && connectionJob?.isActive == true && _state.value.isConnected) {
                reuseActiveConnection = true
                generation = gen
                attemptId = connectionAttemptRef.get()
            } else {
                reuseActiveConnection = false
                generation = gen
                attemptId = connectionAttemptRef.incrementAndGet()
                hasReceivedStateUpdate = false
                hasRequestedLdacForState = false
                pendingAncMode = null
                pendingAncSubMode = null
                pendingIsAdaptive = null
                lastSetSoundModesTime = 0L
                lastSetSurroundSoundTime = 0L
                pendingSurroundSound = null
                awaitingSurroundAck = false
            }
            centralSessionGeneration = EarbudCommunicationCenter.beginSession(
                context = context,
                device = device,
                route = resolvedRoute,
                vendor = "soundcore",
                deviceName = deviceName,
                bottomPopupSessionId = bottomPopupSessionId,
            )
        }

        moe.chenxy.huaweipods.hook.MiBluetoothToastHook.markConnected(device.address)
        SoundcoreStateManager.activeModel = resolvedModel
        val defaultLevel = if (resolvedModel == SoundcoreModel.A3952) 3 else 5
        val savedLevel = loadCachedManualAncLevel(device.address) ?: defaultLevel
        if (!reuseActiveConnection) {
            SoundcoreStateManager.cachedManualAncLevel = savedLevel
        }

        if (reuseActiveConnection) {
            Log.i(TAG, "Reusing active Soundcore RFCOMM connection for ${device.address} (gen=$generation, attempt=$attemptId)")
            sendConnectionState("connected")
            sendConnectedBroadcast(device, deviceName)
            if (SoundcoreStateManager.isReady) {
                _state.value.battery?.let { sendBattery(it) }
            }
            if (_state.value.ancMode.isKnown()) {
                sendAnc(_state.value.ancMode)
                sendAncLevel(SoundcoreStateManager.cachedManualAncLevel)
            }
            sendRequestState(force = true)
            return
        }

        _state.update {
            it.copy(
                isConnecting = true,
                isConnected = false,
                device = device,
                deviceName = deviceName,
                deviceAddress = device.address,
                battery = null,
                ancMode = NoiseControlMode.UNKNOWN,
                ancSubMode = null,
            )
        }

        // Close any lingering RFCOMM socket before cancelling/restarting the loop so blocking reads
        // unblock immediately and the remote SPP channel is released before reconnecting.
        synchronized(socketLock) {
            try {
                socket?.close()
            } catch (_: Exception) {}
            socket = null
        }
        connectionJob?.cancel()
        backendScope?.cancel()
        val scope = CoroutineScope(Dispatchers.IO)
        backendScope = scope

        connectionJob = scope.launch {
            runConnectionLoop(context, device, generation, attemptId)
        }
    }

    private fun isCurrentAttempt(expectedGeneration: Long, expectedAttempt: Long): Boolean =
        sessionGenerationRef.get() == expectedGeneration &&
            connectionAttemptRef.get() == expectedAttempt

    @SuppressLint("MissingPermission")
    private suspend fun connectRfcommWithRetry(
        device: BluetoothDevice,
        expectedGeneration: Long,
        expectedAttempt: Long,
    ): BluetoothSocket? {
        val retryDelays = SoundcoreSyncPolicy.CONNECT_RETRY_DELAYS_MS
        val maxAttempts = retryDelays.size + 1
        for (attemptIndex in 0 until maxAttempts) {
            if (!isCurrentAttempt(expectedGeneration, expectedAttempt)) return null
            val candidates = SoundcoreUuid.selectCandidateUuids(device)
            val uuid = if (attemptIndex == maxAttempts - 1 && candidates.size > 1) {
                candidates.last()
            } else {
                candidates.first()
            }
            Log.i(TAG, "Attempting RFCOMM connection (${attemptIndex + 1}/$maxAttempts) with UUID=$uuid to device=${device.address}")

            val candidateSocket = try {
                device.createRfcommSocketToServiceRecord(uuid)
            } catch (e: IOException) {
                Log.e(TAG, "Failed to create RFCOMM socket on attempt ${attemptIndex + 1}", e)
                null
            }

            if (candidateSocket != null) {
                try {
                    withContext(Dispatchers.IO) {
                        candidateSocket.connect()
                    }
                    if (isCurrentAttempt(expectedGeneration, expectedAttempt)) {
                        return candidateSocket
                    }
                    try { candidateSocket.close() } catch (_: Exception) {}
                    return null
                } catch (e: IOException) {
                    Log.w(TAG, "Socket connection failed on attempt ${attemptIndex + 1}/$maxAttempts", e)
                    try { candidateSocket.close() } catch (_: Exception) {}
                }
            }

            if (attemptIndex < retryDelays.size && isCurrentAttempt(expectedGeneration, expectedAttempt)) {
                delay(retryDelays[attemptIndex])
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private suspend fun runConnectionLoop(
        context: Context,
        device: BluetoothDevice,
        expectedGeneration: Long,
        expectedAttempt: Long,
    ) {
        val newSocket = connectRfcommWithRetry(device, expectedGeneration, expectedAttempt)
        if (newSocket == null) {
            if (isCurrentAttempt(expectedGeneration, expectedAttempt)) {
                disconnect(context, device)
            }
            return
        }

        val inStream = try {
            newSocket.inputStream
        } catch (e: IOException) {
            Log.e(TAG, "Failed to open inputStream", e)
            try { newSocket.close() } catch (_: Exception) {}
            if (isCurrentAttempt(expectedGeneration, expectedAttempt)) {
                disconnect(context, device)
            }
            return
        }

        if (!isCurrentAttempt(expectedGeneration, expectedAttempt)) {
            try { newSocket.close() } catch (_: Exception) {}
            return
        }

        synchronized(socketLock) {
            socket = newSocket
        }

        val deviceName = runCatching { device.name ?: device.alias }.getOrNull()
            ?: activeModel.displayName

        _state.update {
            it.copy(
                isConnected = true,
                isConnecting = false,
                device = device,
                deviceName = deviceName,
                deviceAddress = device.address,
            )
        }

        sendConnectionState("connected")
        sendConnectedBroadcast(device, deviceName)
        maybeShowBottomPopup(context, device)

        try {
            coroutineScope {
                val syncJob = launch(Dispatchers.IO) {
                    // Send initial RequestState immediately, then retry quickly if dropped or
                    // until StateUpdate reports a ready battery state.
                    sendRequestState(force = true)
                    for (retryDelay in SoundcoreSyncPolicy.INITIAL_RETRY_DELAYS_MS) {
                        delay(retryDelay)
                        if (!isActive || !isCurrentAttempt(expectedGeneration, expectedAttempt)) return@launch
                        if (hasReceivedStateUpdate && SoundcoreStateManager.isReady) break
                        Log.i(TAG, "Retrying initial Soundcore RequestState (hasState=$hasReceivedStateUpdate, ready=${SoundcoreStateManager.isReady})")
                        sendRequestState(force = true)
                    }

                    var ldacRetryCount = 0
                    while (isActive && isCurrentAttempt(expectedGeneration, expectedAttempt) && newSocket.isConnected) {
                        if (hasReceivedStateUpdate &&
                            SoundcoreSyncPolicy.shouldRequestLdacAfterStateUpdate(
                                model = activeModel,
                                ldac = SoundcoreStateManager.ldac,
                                hasRequestedLdac = false,
                            ) &&
                            ldacRetryCount < 2
                        ) {
                            ldacRetryCount++
                            delay(SoundcoreSyncPolicy.LDAC_QUERY_DELAY_MS)
                            if (!isActive || !isCurrentAttempt(expectedGeneration, expectedAttempt)) return@launch
                            requestLdacState()
                        }

                        val interval = SoundcoreSyncPolicy.heartbeatIntervalMs(
                            hasReceivedStateUpdate = hasReceivedStateUpdate,
                            isReady = SoundcoreStateManager.isReady,
                        )
                        delay(interval)
                        if (!isActive || !isCurrentAttempt(expectedGeneration, expectedAttempt)) return@launch
                        sendRequestState(force = !hasReceivedStateUpdate || !SoundcoreStateManager.isReady)
                    }
                }

                val buffer = ByteArray(4096)
                var bufferPos = 0

                try {
                    while (isActive && isCurrentAttempt(expectedGeneration, expectedAttempt) && newSocket.isConnected) {
                        val bytesRead = withContext(Dispatchers.IO) {
                            inStream.read(buffer, bufferPos, buffer.size - bufferPos)
                        }
                        if (bytesRead <= 0) break
                        bufferPos += bytesRead

                        while (true) {
                            when (val step = SoundcorePacket.parseInboundStep(buffer, bufferPos)) {
                                is SoundcoreInboundParseResult.Packet -> {
                                    handleInboundPacket(context, device, step.packet, expectedGeneration, expectedAttempt)
                                    val remainder = bufferPos - step.consumed
                                    if (remainder > 0) {
                                        System.arraycopy(buffer, step.consumed, buffer, 0, remainder)
                                    }
                                    bufferPos = remainder
                                }
                                is SoundcoreInboundParseResult.Discard -> {
                                    val discard = step.count.coerceAtMost(bufferPos)
                                    val discardHex = (0 until discard.coerceAtMost(64))
                                        .joinToString(" ") { "%02X".format(buffer[it]) }
                                    val remainder = bufferPos - discard
                                    if (remainder > 0) {
                                        System.arraycopy(buffer, discard, buffer, 0, remainder)
                                    }
                                    bufferPos = remainder
                                    Log.w(TAG, "Discarded $discard malformed/garbage RFCOMM byte(s): [$discardHex]; remaining=$bufferPos")
                                }
                                SoundcoreInboundParseResult.NeedMore -> break
                            }
                        }

                        if (bufferPos == buffer.size) {
                            // Unrecoverable oversized frame: shift out oldest bytes while preserving tail header candidates.
                            val drop = buffer.size / 2
                            val remainder = bufferPos - drop
                            System.arraycopy(buffer, drop, buffer, 0, remainder)
                            bufferPos = remainder
                            Log.w(TAG, "RFCOMM read buffer saturated; dropped oldest $drop bytes")
                        }
                    }
                } finally {
                    syncJob.cancel()
                }
            }
        } catch (e: IOException) {
            Log.i(TAG, "Socket read ended or disconnected", e)
        } finally {
            if (isCurrentAttempt(expectedGeneration, expectedAttempt)) {
                disconnect(context, device)
            } else {
                try { newSocket.close() } catch (_: Exception) {}
            }
        }
    }

    private fun handleInboundPacket(
        context: Context,
        device: BluetoothDevice,
        packet: SoundcoreInboundPacket,
        expectedGeneration: Long,
        expectedAttempt: Long,
    ) {
        when (packet.command) {
            SoundcorePacket.CMD_STATE_UPDATE -> {
                val isFirstStateUpdate = !hasReceivedStateUpdate
                hasReceivedStateUpdate = true
                EarbudCommunicationCenter.markQueryCompleted(centralSessionGeneration, EarbudQueryKey.FULL_STATE)

                val now = SystemClock.elapsedRealtime()
                val isPending = (now - lastSetSoundModesTime < 1500L) && pendingAncMode != null
                val isSurroundPending = awaitingSurroundAck &&
                    (now - lastSetSurroundSoundTime < 1500L) &&
                    pendingSurroundSound != null
                val prevManualLevel = SoundcoreStateManager.cachedManualAncLevel
                val prevTransMode = SoundcoreStateManager.transparencyMode
                val prevWindNoise = SoundcoreStateManager.windNoiseReduction
                val prevEnvDetection = SoundcoreStateManager.environmentDetection

                val success = SoundcoreStateManager.updateFromStateUpdate(packet.body, activeModel)
                activeModel = SoundcoreStateManager.activeModel
                if (activeModel == SoundcoreModel.A3952 && activeRoute != HuaweiDeviceRoute.SOUNDCORE_LIBERTY_3_PRO) {
                    activeRoute = HuaweiDeviceRoute.SOUNDCORE_LIBERTY_3_PRO
                } else if (activeModel == SoundcoreModel.A3947 && activeRoute != HuaweiDeviceRoute.SOUNDCORE_LIBERTY_4_NC) {
                    activeRoute = HuaweiDeviceRoute.SOUNDCORE_LIBERTY_4_NC
                }

                if (isPending) {
                    SoundcoreStateManager.cachedManualAncLevel = prevManualLevel
                    SoundcoreStateManager.transparencyMode = prevTransMode
                    SoundcoreStateManager.windNoiseReduction = prevWindNoise
                    SoundcoreStateManager.environmentDetection = prevEnvDetection
                }

                val rawSurroundSound = SoundcoreStateManager.surroundSound
                if (isSurroundPending) {
                    if (rawSurroundSound == pendingSurroundSound) {
                        pendingSurroundSound = null
                        awaitingSurroundAck = false
                    } else {
                        SoundcoreStateManager.surroundSound = pendingSurroundSound
                    }
                } else {
                    pendingSurroundSound = null
                }

                val rawAncMode = SoundcoreStateManager.ancMode
                val rawAncSubMode = SoundcoreStateManager.ancSubMode
                val rawIsAdaptive = SoundcoreStateManager.isAdaptiveAnc

                val ancMode = if (isPending) pendingAncMode!! else rawAncMode
                val isAdaptive = if (isPending) pendingIsAdaptive!! else rawIsAdaptive
                val ancSubMode = if (isPending) {
                    pendingAncSubMode ?: if (isAdaptive) rawAncSubMode else SoundcoreStateManager.cachedManualAncLevel
                } else {
                    rawAncSubMode
                }

                if (isPending) {
                    SoundcoreStateManager.ancMode = ancMode
                    SoundcoreStateManager.isAdaptiveAnc = isAdaptive
                    SoundcoreStateManager.ancSubMode = ancSubMode
                }

                val gamingMode = SoundcoreStateManager.gamingMode
                val wearDetection = SoundcoreStateManager.wearDetection
                val buttonConfig = SoundcoreStateManager.buttonConfig
                val surroundSoundState = SoundcoreStateManager.surroundSound
                val ldacState = SoundcoreStateManager.ldac

                if (success && SoundcoreStateManager.isReady) {
                    val battery = SoundcoreStateManager.toBatteryParams()
                    Log.i(TAG, "Soundcore state update received ($activeModel): L=${battery.left?.battery}% R=${battery.right?.battery}% Case=${battery.case?.battery}% ANC=$ancMode Sub=$ancSubMode Adaptive=$isAdaptive Gaming=$gamingMode Wear=$wearDetection Surround=$surroundSoundState Buttons=${buttonConfig?.slots?.size ?: 0} (isPending=$isPending)")
                    _state.update {
                        it.copy(
                            battery = battery,
                            ancMode = ancMode,
                            ancSubMode = ancSubMode ?: it.ancSubMode,
                            isAdaptiveAnc = isAdaptive,
                            soundcoreButtonConfig = buttonConfig ?: it.soundcoreButtonConfig,
                        )
                    }
                    saveCachedManualAncLevel(device.address, SoundcoreStateManager.cachedManualAncLevel)
                    ColorOsSystemBatteryBridge.publish(context, device, battery, isReady = true)
                    sendBattery(battery)
                    if (ancMode.isKnown()) {
                        sendAnc(ancMode, isAdaptive)
                        sendAncLevel(SoundcoreStateManager.cachedManualAncLevel)
                    }
                    sendAudioSettings()
                    gamingMode?.let {
                        if (activeRoute.supportsLowLatencyControl) {
                            sendLowLatency(it)
                            val prefs = context.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
                            LowLatencyPrefs.setDesired(prefs, null, device.address, activeRoute, it)
                        }
                    }
                    wearDetection?.let { sendWearDetection(it) }
                    buttonConfig?.let { sendButtonConfiguration(it) }
                    surroundSoundState?.let { sendSurroundSound(it) }
                    ldacState?.let { sendLdac(it) }
                    MiuiStrongToastUtil.showPodsNotificationByMiuiBt(context, battery, device)
                    maybeShowBottomPopup(context, device)
                } else {
                    Log.i(TAG, "Soundcore state update received ($activeModel) with unready battery (raw buds disconnected); updating non-battery fields ANC=$ancMode")
                    _state.update {
                        it.copy(
                            ancMode = if (ancMode.isKnown()) ancMode else it.ancMode,
                            ancSubMode = ancSubMode ?: it.ancSubMode,
                            isAdaptiveAnc = isAdaptive,
                            soundcoreButtonConfig = buttonConfig ?: it.soundcoreButtonConfig,
                        )
                    }
                    if (ancMode.isKnown()) {
                        sendAnc(ancMode, isAdaptive)
                        sendAncLevel(SoundcoreStateManager.cachedManualAncLevel)
                    }
                    sendAudioSettings()
                    wearDetection?.let { sendWearDetection(it) }
                    buttonConfig?.let { sendButtonConfiguration(it) }
                    surroundSoundState?.let { sendSurroundSound(it) }
                    ldacState?.let { sendLdac(it) }
                }

                if (SoundcoreSyncPolicy.shouldRequestLdacAfterStateUpdate(
                        model = activeModel,
                        ldac = SoundcoreStateManager.ldac,
                        hasRequestedLdac = hasRequestedLdacForState,
                    )
                ) {
                    hasRequestedLdacForState = true
                    backendScope?.launch(Dispatchers.IO) {
                        delay(if (isFirstStateUpdate) SoundcoreSyncPolicy.LDAC_QUERY_DELAY_MS else 50L)
                        if (isCurrentAttempt(expectedGeneration, expectedAttempt)) {
                            requestLdacState()
                        }
                    }
                }
            }
            SoundcorePacket.CMD_TWS_STATUS -> {
                val twsConnected = packet.body.size > 1 && (packet.body[1].toInt() and 0xFF) == 1
                Log.i(TAG, "Soundcore TWS status changed: connected=$twsConnected; requesting state refresh")
                sendRequestState(force = true)
            }
            SoundcorePacket.CMD_BATTERY_LEVEL -> {
                val success = SoundcoreStateManager.updateFromDualBatteryLevel(packet.body)
                if (success && SoundcoreStateManager.isReady) {
                    val battery = SoundcoreStateManager.toBatteryParams()
                    _state.update { it.copy(battery = battery) }
                    Log.d(TAG, "Soundcore battery level update published: L=${battery.left?.battery}% R=${battery.right?.battery}% Case=${battery.case?.battery}%")
                    ColorOsSystemBatteryBridge.publish(context, device, battery, isReady = true)
                    sendBattery(battery)
                    MiuiStrongToastUtil.showPodsNotificationByMiuiBt(context, battery, device)
                }
            }
            SoundcorePacket.CMD_BATTERY_CHARGING -> {
                val success = SoundcoreStateManager.updateFromDualBatteryCharging(packet.body)
                if (success && SoundcoreStateManager.isReady) {
                    val battery = SoundcoreStateManager.toBatteryParams()
                    _state.update { it.copy(battery = battery) }
                    Log.d(TAG, "Soundcore charging state update published")
                    ColorOsSystemBatteryBridge.publish(context, device, battery, isReady = true)
                    sendBattery(battery)
                    MiuiStrongToastUtil.showPodsNotificationByMiuiBt(context, battery, device)
                }
            }
            SoundcorePacket.CMD_SOUND_MODES_INBOUND -> {
                pendingAncMode = null
                pendingAncSubMode = null
                pendingIsAdaptive = null
                val soundModes = SoundcorePacket.parseSoundModesWithSubMode(packet.body, activeModel)
                val hexBody = packet.body.joinToString(" ") { "%02X".format(it) }
                Log.i(TAG, "<<< RECEIVED CONFIRMATION [SoundModes]: mode=${soundModes.ancMode}, adaptive=${soundModes.isAdaptive}, subMode=${soundModes.ancSubMode} | body=[$hexBody]")
                if (packet.body.size > 1 && soundModes.ancMode == NoiseControlMode.NOISE_CANCELLATION && !soundModes.isAdaptive) {
                    val manual = (packet.body[1].toInt() and 0xF0) shr 4
                    val maxManual = if (activeModel == SoundcoreModel.A3952) 3 else 5
                    if (manual in 1..maxManual) {
                        SoundcoreStateManager.cachedManualAncLevel = manual
                        saveCachedManualAncLevel(device.address, manual)
                    }
                }
                SoundcoreStateManager.ancMode = soundModes.ancMode
                SoundcoreStateManager.ancSubMode = if (soundModes.isAdaptive) soundModes.ancSubMode else SoundcoreStateManager.cachedManualAncLevel
                SoundcoreStateManager.isAdaptiveAnc = soundModes.isAdaptive
                SoundcoreStateManager.transparencyMode = soundModes.transparencyMode
                SoundcoreStateManager.windNoiseReduction = soundModes.windNoise
                SoundcoreStateManager.environmentDetection = soundModes.environmentDetection
                _state.update {
                    it.copy(
                        ancMode = soundModes.ancMode,
                        ancSubMode = SoundcoreStateManager.ancSubMode ?: SoundcoreStateManager.cachedManualAncLevel,
                        isAdaptiveAnc = soundModes.isAdaptive,
                    )
                }
                sendAnc(soundModes.ancMode, soundModes.isAdaptive)
                sendAncLevel(SoundcoreStateManager.cachedManualAncLevel)
                sendAudioSettings()
                if (SoundcoreStateManager.isReady) {
                    MiuiStrongToastUtil.showPodsNotificationByMiuiBt(context, SoundcoreStateManager.toBatteryParams(), device)
                }
            }
            SoundcorePacket.CMD_LDAC_STATE_INBOUND -> {
                EarbudCommunicationCenter.markQueryCompleted(centralSessionGeneration, EarbudQueryKey.LDAC_STATE)
                if (packet.body.isNotEmpty()) {
                    val ldacEnabled = (packet.body[0].toInt() and 0xFF) == 1
                    SoundcoreStateManager.ldac = ldacEnabled
                    sendLdac(ldacEnabled)
                    Log.i(TAG, "Soundcore LDAC state received: enabled=$ldacEnabled")
                }
            }
            SoundcorePacket.CMD_SET_BUTTON_ACTION,
            SoundcorePacket.CMD_SET_BUTTON_ENABLED -> {
                Log.i(TAG, "Soundcore button command confirmed cmd=0x${packet.command.toString(16)}")
            }
            SoundcorePacket.CMD_RESET_BUTTONS -> {
                Log.i(TAG, "Soundcore button reset confirmed; requesting state refresh")
                sendRequestState(force = true)
            }
            SoundcorePacket.CMD_SET_SURROUND_SOUND -> {
                val hexBody = packet.body.joinToString(" ") { "%02X".format(it) }
                Log.i(TAG, "<<< RECEIVED ACK [SetSurroundSound]: body=[$hexBody]")
                awaitingSurroundAck = false
                EarbudCommunicationCenter.clearWriteHoldoff(centralSessionGeneration)
                backendScope?.launch(Dispatchers.IO) {
                    delay(100L)
                    if (isCurrentAttempt(expectedGeneration, expectedAttempt)) {
                        sendRequestState(force = true)
                    }
                }
            }
            SoundcorePacket.CMD_SET_LDAC -> {
                val hexBody = packet.body.joinToString(" ") { "%02X".format(it) }
                Log.i(TAG, "<<< RECEIVED ACK [SetLdac]: body=[$hexBody]")
            }
            else -> {
                val hexBody = packet.body.joinToString(" ") { "%02X".format(it) }
                Log.d(TAG, "<<< RECEIVED INBOUND cmd=0x${packet.command.toString(16)} body=[$hexBody]")
            }
        }
    }

    override fun disconnect(context: Context, device: BluetoothDevice) {
        synchronized(sessionStateLock) {
            val current = activeDevice
            if (current != null && !current.address.equals(device.address, ignoreCase = true)) {
                return
            }
            synchronized(socketLock) {
                try {
                    socket?.close()
                } catch (_: Exception) {}
                socket = null
            }

            connectionAttemptRef.incrementAndGet()
            connectionJob?.cancel()
            connectionJob = null
            backendScope?.cancel()
            backendScope = null

            hasReceivedStateUpdate = false
            hasRequestedLdacForState = false
            pendingAncMode = null
            pendingAncSubMode = null
            pendingIsAdaptive = null
            lastSetSoundModesTime = 0L
            lastSetSurroundSoundTime = 0L
            pendingSurroundSound = null
            awaitingSurroundAck = false
            val disconnectingCentralGen = centralSessionGeneration
            centralSessionGeneration = 0L
            SoundcoreStateManager.onDisconnect()
            ColorOsSystemBatteryBridge.clear(context, device)
            MiuiStrongToastUtil.cancelPodsNotificationByMiuiBt(context, device)
            sendConnectionState("disconnected")
            sendDisconnectedBroadcast(device)
            EarbudCommunicationCenter.endSession(
                address = device.address,
                expectedGeneration = disconnectingCentralGen,
            )

            sessionGenerationRef.incrementAndGet()
            bottomPopupSessionId = ""
            activeRoute = HuaweiDeviceRoute.SOUNDCORE_LIBERTY_4_NC
            activeModel = SoundcoreModel.A3947
            _state.update { EarbudState() }
            activeDevice = null
        }
    }

    override fun setAncMode(mode: NoiseControlMode) {
        setAncMode(mode, null, false)
    }

    override fun setAncMode(mode: NoiseControlMode, subMode: Int?) {
        setAncMode(mode, subMode, false)
    }

    override fun setAncMode(mode: NoiseControlMode, subMode: Int?, isAdaptive: Boolean) {
        setAncMode(mode, subMode, isAdaptive, null, null, null)
    }

    fun setAncMode(
        mode: NoiseControlMode,
        subMode: Int? = null,
        isAdaptive: Boolean = false,
        transparencyMode: Int? = null,
        windNoise: Boolean? = null,
        environmentDetection: Boolean? = null,
    ) {
        val maxLevel = if (activeModel == SoundcoreModel.A3952) 3 else 5
        val targetSubMode = if (mode == NoiseControlMode.NOISE_CANCELLATION) {
            if (isAdaptive) {
                subMode ?: (if (activeModel == SoundcoreModel.A3952) 0 else 3)
            } else {
                val effLevel = (subMode ?: SoundcoreStateManager.cachedManualAncLevel).coerceIn(1, maxLevel)
                SoundcoreStateManager.cachedManualAncLevel = effLevel
                saveCachedManualAncLevel(activeDevice?.address, effLevel)
                effLevel
            }
        } else null

        if (transparencyMode != null) {
            SoundcoreStateManager.transparencyMode = transparencyMode
        }
        if (windNoise != null) {
            SoundcoreStateManager.windNoiseReduction = windNoise
        }
        if (environmentDetection != null) {
            SoundcoreStateManager.environmentDetection = environmentDetection
        }

        val effTransparency = transparencyMode ?: SoundcoreStateManager.transparencyMode
        val effWindNoise = windNoise ?: SoundcoreStateManager.windNoiseReduction
        val effEnvDetection = environmentDetection ?: SoundcoreStateManager.environmentDetection

        val packetBytes = SoundcorePacket.buildSetSoundModesPacket(
            mode = mode,
            subMode = targetSubMode,
            isAdaptive = isAdaptive,
            model = activeModel,
            cachedManualLevel = SoundcoreStateManager.cachedManualAncLevel,
            transparencyMode = effTransparency,
            windNoise = effWindNoise,
            environmentDetection = effEnvDetection,
        )
        val hexBytes = packetBytes.joinToString(" ") { "%02X".format(it) }
        val expectedGen = sessionGenerationRef.get()
        val expectedAttempt = connectionAttemptRef.get()
        val expectedCentralGen = centralSessionGeneration
        lastSetSoundModesTime = SystemClock.elapsedRealtime()
        pendingAncMode = mode
        pendingIsAdaptive = isAdaptive
        pendingAncSubMode = if (isAdaptive) targetSubMode else SoundcoreStateManager.cachedManualAncLevel
        EarbudCommunicationCenter.submitWrite(
            sessionGeneration = expectedCentralGen,
            coalesceKey = "soundcore:sound_modes",
            holdoffMs = 350L,
            onComplete = { success ->
                if (!isCurrentAttempt(expectedGen, expectedAttempt)) return@submitWrite
                if (!success) {
                    pendingAncMode = null
                    pendingIsAdaptive = null
                    pendingAncSubMode = null
                    sendAudioSettings(writeSuccess = false)
                    return@submitWrite
                }

                SoundcoreStateManager.ancMode = mode
                SoundcoreStateManager.ancSubMode = if (isAdaptive) targetSubMode else SoundcoreStateManager.cachedManualAncLevel
                SoundcoreStateManager.isAdaptiveAnc = isAdaptive
                _state.update {
                    it.copy(
                        ancMode = mode,
                        ancSubMode = SoundcoreStateManager.ancSubMode ?: SoundcoreStateManager.cachedManualAncLevel,
                        isAdaptiveAnc = isAdaptive,
                    )
                }
                sendAnc(mode, isAdaptive)
                sendAncLevel(SoundcoreStateManager.cachedManualAncLevel)
                sendAudioSettings(writeSuccess = true)

                val currentDevice = activeDevice
                val currentContext = appContext
                if (currentDevice != null && currentContext != null && SoundcoreStateManager.isReady) {
                    val effectiveBattery = SoundcoreStateManager.toBatteryParams()
                    MiuiStrongToastUtil.showPodsNotificationByMiuiBt(currentContext, effectiveBattery, currentDevice)
                }
            },
        ) {
            Log.i(TAG, ">>> SENDING CONTROL [SetSoundModes]: mode=$mode, adaptive=$isAdaptive, targetSubMode=$targetSubMode (cachedManual=${SoundcoreStateManager.cachedManualAncLevel}, trans=$effTransparency, wind=$effWindNoise, env=$effEnvDetection) | bytes=[$hexBytes]")
            sendRawPacket(packetBytes)
        }
    }

    fun setTransparencyMode(mode: Int) {
        val currentMode = _state.value.ancMode.takeIf { it.isKnown() }
            ?: SoundcoreStateManager.ancMode.takeIf { it.isKnown() }
            ?: run {
                sendRequestState(force = true)
                sendAudioSettings(writeSuccess = false)
                return
            }
        setAncMode(
            mode = currentMode,
            subMode = _state.value.ancSubMode,
            isAdaptive = _state.value.isAdaptiveAnc,
            transparencyMode = mode,
        )
    }

    fun setWindNoiseReduction(enabled: Boolean) {
        val currentMode = _state.value.ancMode.takeIf { it.isKnown() }
            ?: SoundcoreStateManager.ancMode.takeIf { it.isKnown() }
            ?: run {
                sendRequestState(force = true)
                sendAudioSettings(writeSuccess = false)
                return
            }
        setAncMode(
            mode = currentMode,
            subMode = _state.value.ancSubMode,
            isAdaptive = _state.value.isAdaptiveAnc,
            windNoise = enabled,
        )
    }

    fun setEnvironmentDetection(enabled: Boolean) {
        setAncMode(
            mode = NoiseControlMode.NOISE_CANCELLATION,
            subMode = _state.value.ancSubMode,
            isAdaptive = true,
            environmentDetection = enabled,
        )
    }

    fun setSurroundSound(enabled: Boolean) {
        val packet = SoundcorePacket.buildSetSurroundSoundPacket(enabled)
        val hexBytes = packet.joinToString(" ") { "%02X".format(it) }
        val now = SystemClock.elapsedRealtime()
        lastSetSurroundSoundTime = now
        pendingSurroundSound = enabled
        awaitingSurroundAck = true
        val expectedGen = sessionGenerationRef.get()
        val expectedAttempt = connectionAttemptRef.get()
        val expectedCentralGen = centralSessionGeneration
        EarbudCommunicationCenter.submitWrite(
            sessionGeneration = expectedCentralGen,
            coalesceKey = "soundcore:surround",
            holdoffMs = 750L,
            onComplete = { success ->
                if (!isCurrentAttempt(expectedGen, expectedAttempt)) return@submitWrite
                if (success) {
                    SoundcoreStateManager.surroundSound = enabled
                    backendScope?.launch(Dispatchers.IO) {
                        delay(750L)
                        if (isCurrentAttempt(expectedGen, expectedAttempt) &&
                            awaitingSurroundAck &&
                            lastSetSurroundSoundTime == now
                        ) {
                            awaitingSurroundAck = false
                            sendRequestState(force = true)
                        }
                    }
                } else {
                    pendingSurroundSound = null
                    awaitingSurroundAck = false
                    lastSetSurroundSoundTime = 0L
                }
                sendSurroundSound(SoundcoreStateManager.surroundSound ?: enabled, writeSuccess = success)
                Log.i(TAG, "Set surround sound (3D audio): enabled=$enabled success=$success")
            },
        ) {
            Log.i(TAG, ">>> SENDING CONTROL [SetSurroundSound]: enabled=$enabled ldac=${SoundcoreStateManager.ldac} | bytes=[$hexBytes]")
            sendRawPacket(packet)
        }
    }

    fun setLdac(enabled: Boolean) {
        val packet = SoundcorePacket.buildSetLdacPacket(enabled)
        val hexBytes = packet.joinToString(" ") { "%02X".format(it) }
        val expectedGen = sessionGenerationRef.get()
        val expectedAttempt = connectionAttemptRef.get()
        val expectedCentralGen = centralSessionGeneration
        EarbudCommunicationCenter.submitWrite(
            sessionGeneration = expectedCentralGen,
            coalesceKey = "soundcore:ldac",
            holdoffMs = 500L,
            onComplete = { success ->
                if (!isCurrentAttempt(expectedGen, expectedAttempt)) return@submitWrite
                if (success) {
                    SoundcoreStateManager.ldac = enabled
                }
                sendLdac(SoundcoreStateManager.ldac ?: enabled, writeSuccess = success)
                Log.i(TAG, "Set LDAC: enabled=$enabled success=$success")
            },
        ) {
            Log.i(TAG, ">>> SENDING CONTROL [SetLdac]: enabled=$enabled | bytes=[$hexBytes]")
            sendRawPacket(packet)
        }
    }

    fun requestLdacState(force: Boolean = false) {
        val expectedCentralGen = centralSessionGeneration
        val status = EarbudCommunicationCenter.submitQuery(
            sessionGeneration = expectedCentralGen,
            queryKey = EarbudQueryKey.LDAC_STATE,
            minIntervalMs = 1_500L,
            force = force,
            inFlightTimeoutMs = 1_500L,
            onRefetchRequested = { requestLdacState(force = true) },
        ) {
            val packet = SoundcorePacket.buildRequestLdacStatePacket()
            Log.i(TAG, ">>> SENDING CONTROL [RequestLdacState]")
            if (!sendRawPacket(packet)) {
                EarbudCommunicationCenter.markQueryCompleted(expectedCentralGen, EarbudQueryKey.LDAC_STATE)
            }
        }
        if (status == QueryAcquireStatus.THROTTLED || status == QueryAcquireStatus.DEDUPLICATED) {
            Log.d(TAG, "requestLdacState skipped ($status)")
        }
    }

    private fun sendSurroundSound(enabled: Boolean, writeSuccess: Boolean? = null) {
        EarbudCommunicationCenter.publishStatus(
            action = HuaweiPodsAction.ACTION_SOUNDCORE_SURROUND_CHANGED,
            audience = BroadcastAudience.APP_AND_EXTERNAL,
            contextOverride = appContext,
            deviceOverride = activeDevice,
            routeOverride = activeRoute,
            vendorOverride = "soundcore",
            deviceNameOverride = activeDevice?.let { it.name ?: it.alias ?: activeModel.displayName },
            sessionIdOverride = bottomPopupSessionId,
        ) {
            putExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_SURROUND_ENABLED, enabled)
            writeSuccess?.let { putExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_SURROUND_WRITE_SUCCESS, it) }
        }
    }

    private fun sendLdac(enabled: Boolean, writeSuccess: Boolean? = null) {
        EarbudCommunicationCenter.publishStatus(
            action = HuaweiPodsAction.ACTION_SOUNDCORE_LDAC_CHANGED,
            audience = BroadcastAudience.APP_AND_EXTERNAL,
            contextOverride = appContext,
            deviceOverride = activeDevice,
            routeOverride = activeRoute,
            vendorOverride = "soundcore",
            deviceNameOverride = activeDevice?.let { it.name ?: it.alias ?: activeModel.displayName },
            sessionIdOverride = bottomPopupSessionId,
        ) {
            putExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_LDAC_ENABLED, enabled)
            writeSuccess?.let { putExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_LDAC_WRITE_SUCCESS, it) }
        }
    }

    private fun sendAudioSettings(writeSuccess: Boolean? = null) {
        EarbudCommunicationCenter.publishStatus(
            action = HuaweiPodsAction.ACTION_SOUNDCORE_AUDIO_SETTINGS_CHANGED,
            audience = BroadcastAudience.APP_AND_EXTERNAL,
            contextOverride = appContext,
            deviceOverride = activeDevice,
            routeOverride = activeRoute,
            vendorOverride = "soundcore",
            deviceNameOverride = activeDevice?.let { it.name ?: it.alias ?: activeModel.displayName },
            sessionIdOverride = bottomPopupSessionId,
        ) {
            putExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_TRANSPARENCY_MODE, SoundcoreStateManager.transparencyMode)
            putExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_WIND_NOISE, SoundcoreStateManager.windNoiseReduction)
            putExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_ENVIRONMENT_DETECTION, SoundcoreStateManager.environmentDetection)
            writeSuccess?.let { putExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_AUDIO_WRITE_SUCCESS, it) }
        }
    }

    override fun cycleAncMode() {
        val current = _state.value.ancMode
        val next = when (current) {
            NoiseControlMode.OFF -> NoiseControlMode.NOISE_CANCELLATION
            NoiseControlMode.NOISE_CANCELLATION -> NoiseControlMode.TRANSPARENCY
            NoiseControlMode.TRANSPARENCY -> NoiseControlMode.OFF
            else -> NoiseControlMode.NOISE_CANCELLATION
        }
        setAncMode(next)
    }

    fun setGamingMode(enabled: Boolean) {
        if (activeModel == SoundcoreModel.A3952 || !activeRoute.supportsLowLatencyControl) {
            Log.i(TAG, "Gaming mode not supported on $activeRoute ($activeModel), ignoring")
            return
        }
        val packet = SoundcorePacket.buildSetGamingModePacket(enabled)
        val hexBytes = packet.joinToString(" ") { "%02X".format(it) }
        val expectedGen = sessionGenerationRef.get()
        val expectedAttempt = connectionAttemptRef.get()
        val expectedCentralGen = centralSessionGeneration
        EarbudCommunicationCenter.submitWrite(
            sessionGeneration = expectedCentralGen,
            coalesceKey = "soundcore:gaming",
            holdoffMs = 300L,
            onComplete = { success ->
                if (!isCurrentAttempt(expectedGen, expectedAttempt)) return@submitWrite
                if (success) {
                    SoundcoreStateManager.gamingMode = enabled
                }
                sendLowLatency(SoundcoreStateManager.gamingMode ?: enabled, writeSuccess = success)
                if (success) {
                    activeDevice?.let { dev ->
                        appContext?.let { ctx ->
                            val prefs = ctx.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
                            LowLatencyPrefs.setDesired(prefs, null, dev.address, activeRoute, enabled)
                        }
                    }
                }
                Log.i(TAG, "Set gaming mode (low latency): enabled=$enabled success=$success")
            },
        ) {
            Log.i(TAG, ">>> SENDING CONTROL [SetGamingMode]: enabled=$enabled | bytes=[$hexBytes]")
            sendRawPacket(packet)
        }
    }

    fun setWearingDetection(enabled: Boolean) {
        val packet = SoundcorePacket.buildSetWearingDetectionPacket(enabled)
        val hexBytes = packet.joinToString(" ") { "%02X".format(it) }
        val expectedGen = sessionGenerationRef.get()
        val expectedAttempt = connectionAttemptRef.get()
        val expectedCentralGen = centralSessionGeneration
        EarbudCommunicationCenter.submitWrite(
            sessionGeneration = expectedCentralGen,
            coalesceKey = "soundcore:wear_detection",
            holdoffMs = 300L,
            onComplete = { success ->
                if (!isCurrentAttempt(expectedGen, expectedAttempt)) return@submitWrite
                if (success) {
                    SoundcoreStateManager.wearDetection = enabled
                }
                sendWearDetection(SoundcoreStateManager.wearDetection ?: enabled, writeSuccess = success)
                Log.i(TAG, "Set wearing detection (auto play/pause): enabled=$enabled success=$success")
            },
        ) {
            Log.i(TAG, ">>> SENDING CONTROL [SetWearingDetection]: enabled=$enabled | bytes=[$hexBytes]")
            sendRawPacket(packet)
        }
    }

    private fun sendLowLatency(enabled: Boolean, writeSuccess: Boolean? = null) {
        EarbudCommunicationCenter.publishStatus(
            action = HuaweiPodsAction.ACTION_HUAWEI_LOW_LATENCY_CHANGED,
            audience = BroadcastAudience.APP_AND_EXTERNAL,
            contextOverride = appContext,
            deviceOverride = activeDevice,
            routeOverride = activeRoute,
            vendorOverride = "soundcore",
            deviceNameOverride = activeDevice?.let { it.name ?: it.alias ?: activeModel.displayName },
            sessionIdOverride = bottomPopupSessionId,
        ) {
            putExtra(HuaweiPodsAction.EXTRA_HUAWEI_LOW_LATENCY_ENABLED, enabled)
            writeSuccess?.let {
                putExtra(HuaweiPodsAction.EXTRA_HUAWEI_LOW_LATENCY_WRITE_SUCCESS, it)
            }
        }
    }

    private fun sendWearDetection(enabled: Boolean, writeSuccess: Boolean? = null) {
        EarbudCommunicationCenter.publishStatus(
            action = HuaweiPodsAction.ACTION_HUAWEI_WEAR_DETECTION_CHANGED,
            audience = BroadcastAudience.APP_AND_EXTERNAL,
            contextOverride = appContext,
            deviceOverride = activeDevice,
            routeOverride = activeRoute,
            vendorOverride = "soundcore",
            deviceNameOverride = activeDevice?.let { it.name ?: it.alias ?: activeModel.displayName },
            sessionIdOverride = bottomPopupSessionId,
        ) {
            putExtra(HuaweiPodsAction.EXTRA_HUAWEI_WEAR_DETECTION_ENABLED, enabled)
            writeSuccess?.let {
                putExtra(HuaweiPodsAction.EXTRA_HUAWEI_WEAR_DETECTION_WRITE_SUCCESS, it)
            }
        }
    }

    fun currentButtonConfiguration(): SoundcoreButtonConfiguration? = SoundcoreStateManager.buttonConfig

    fun setButtonAction(
        side: SoundcoreButtonSide,
        pressKind: SoundcoreButtonPressKind,
        action: SoundcoreButtonAction,
    ): Boolean = setButtonAction(SoundcoreButtonSlot.forSideAndKind(side, pressKind), action)

    fun setButtonAction(
        slot: SoundcoreButtonSlot,
        action: SoundcoreButtonAction,
    ): Boolean {
        val current = SoundcoreStateManager.buttonConfig ?: run {
            sendRequestState(force = true)
            return false
        }
        val mutation = current.withAction(slot, action) ?: return false
        val packets = SoundcorePacket.buildButtonWritePackets(mutation.writes)
        val expectedGen = sessionGenerationRef.get()
        val expectedAttempt = connectionAttemptRef.get()
        val expectedCentralGen = centralSessionGeneration
        EarbudCommunicationCenter.submitWrite(
            sessionGeneration = expectedCentralGen,
            coalesceKey = "soundcore:button:${slot.key}",
            holdoffMs = 350L,
            onComplete = { allSucceeded ->
                if (!isCurrentAttempt(expectedGen, expectedAttempt)) return@submitWrite
                if (allSucceeded) {
                    SoundcoreStateManager.buttonConfig = mutation.updatedConfig
                    _state.update { it.copy(soundcoreButtonConfig = mutation.updatedConfig) }
                }
                val snapshot = if (allSucceeded) mutation.updatedConfig else current
                sendButtonConfiguration(snapshot, writeSuccess = allSucceeded)
                if (allSucceeded) {
                    sendRequestState(force = true)
                }
            },
        ) {
            var allSucceeded = true
            packets.forEachIndexed { index, packet ->
                if (index > 0) {
                    runCatching { Thread.sleep(EarbudCommandCoordinator.DEFAULT_WRITE_SPACING_MS) }
                }
                val hexBytes = packet.joinToString(" ") { "%02X".format(it) }
                Log.i(TAG, ">>> SENDING CONTROL [SetButton]: slot=${slot.key} action=${action.extraName} | bytes=[$hexBytes]")
                if (!sendRawPacket(packet)) {
                    allSucceeded = false
                }
            }
            allSucceeded
        }
        return true
    }

    fun resetButtonConfiguration(): Boolean {
        val packet = SoundcorePacket.buildResetButtonConfigPacket()
        val hexBytes = packet.joinToString(" ") { "%02X".format(it) }
        val expectedGen = sessionGenerationRef.get()
        val expectedAttempt = connectionAttemptRef.get()
        val expectedCentralGen = centralSessionGeneration
        EarbudCommunicationCenter.submitWrite(
            sessionGeneration = expectedCentralGen,
            coalesceKey = "soundcore:button_reset",
            holdoffMs = 450L,
            onComplete = { success ->
                if (!isCurrentAttempt(expectedGen, expectedAttempt)) return@submitWrite
                if (success) {
                    sendRequestState(force = true)
                } else {
                    SoundcoreStateManager.buttonConfig?.let { sendButtonConfiguration(it, writeSuccess = false) }
                }
            },
        ) {
            Log.i(TAG, ">>> SENDING CONTROL [ResetButtons]: bytes=[$hexBytes]")
            sendRawPacket(packet)
        }
        return true
    }

    fun refreshButtonConfiguration() {
        val current = SoundcoreStateManager.buttonConfig
        if (current != null) {
            sendButtonConfiguration(current)
        } else {
            sendRequestState(force = true)
        }
    }

    private fun sendButtonConfiguration(
        config: SoundcoreButtonConfiguration,
        writeSuccess: Boolean? = null,
    ) {
        EarbudCommunicationCenter.publishStatus(
            action = HuaweiPodsAction.ACTION_SOUNDCORE_BUTTON_CHANGED,
            audience = BroadcastAudience.APP_AND_EXTERNAL,
            contextOverride = appContext,
            deviceOverride = activeDevice,
            routeOverride = activeRoute,
            vendorOverride = "soundcore",
            deviceNameOverride = activeDevice?.let { it.name ?: it.alias ?: activeModel.displayName },
            sessionIdOverride = bottomPopupSessionId,
        ) {
            config.writeToIntent(this)
            writeSuccess?.let { putExtra(SoundcoreButtonConfiguration.EXTRA_WRITE_SUCCESS, it) }
        }
    }

    fun sendRequestState(force: Boolean = false) {
        val minInterval = if (!hasReceivedStateUpdate || !SoundcoreStateManager.isReady) {
            SoundcoreSyncPolicy.INITIAL_REQUEST_COALESCE_MS
        } else {
            SoundcoreSyncPolicy.STEADY_REQUEST_COALESCE_MS
        }
        val expectedCentralGen = centralSessionGeneration
        val status = EarbudCommunicationCenter.submitQuery(
            sessionGeneration = expectedCentralGen,
            queryKey = EarbudQueryKey.FULL_STATE,
            minIntervalMs = minInterval,
            force = force,
            inFlightTimeoutMs = 1_500L,
            onRefetchRequested = { sendRequestState(force = true) },
        ) {
            val packetBytes = SoundcorePacket.buildRequestStatePacket()
            val hexBytes = packetBytes.joinToString(" ") { "%02X".format(it) }
            Log.i(TAG, ">>> SENDING CONTROL [RequestState]: force=$force hasState=$hasReceivedStateUpdate ready=${SoundcoreStateManager.isReady} | bytes=[$hexBytes]")
            if (!sendRawPacket(packetBytes)) {
                EarbudCommunicationCenter.markQueryCompleted(expectedCentralGen, EarbudQueryKey.FULL_STATE)
            }
        }
        if (status == QueryAcquireStatus.THROTTLED || status == QueryAcquireStatus.DEDUPLICATED) {
            Log.d(TAG, "sendRequestState skipped ($status; hasState=$hasReceivedStateUpdate, ready=${SoundcoreStateManager.isReady})")
        }
    }

    private fun sendRawPacket(bytes: ByteArray): Boolean {
        synchronized(socketLock) {
            val currentSocket = socket ?: return false
            return try {
                currentSocket.outputStream.write(bytes)
                currentSocket.outputStream.flush()
                true
            } catch (e: IOException) {
                Log.w(TAG, "Failed to write raw packet to socket", e)
                false
            }
        }
    }

    private fun sendConnectionState(state: String) {
        val currentDevice = activeDevice ?: return
        val deviceName = currentDevice.name ?: currentDevice.alias ?: activeModel.displayName
        EarbudCommunicationCenter.publishStatus(
            action = HuaweiPodsAction.ACTION_PODS_CONNECTION_STATE_CHANGED,
            audience = BroadcastAudience.APP_ONLY,
            contextOverride = appContext,
            deviceOverride = currentDevice,
            routeOverride = activeRoute,
            vendorOverride = "soundcore",
            deviceNameOverride = deviceName,
            sessionIdOverride = bottomPopupSessionId,
        ) {
            putExtra("address", currentDevice.address)
            putExtra("device_name", deviceName)
            putExtra("state", state)
        }
    }

    private fun sendConnectedBroadcast(device: BluetoothDevice, deviceName: String) {
        val routeStr = encodeHuaweiDeviceRouteForBroadcast(activeRoute)
        EarbudCommunicationCenter.publishStatus(
            action = HuaweiPodsAction.ACTION_PODS_CONNECTED,
            audience = BroadcastAudience.ALL_INCLUDING_WIDGET,
            contextOverride = appContext,
            deviceOverride = device,
            routeOverride = activeRoute,
            vendorOverride = "soundcore",
            deviceNameOverride = deviceName,
            sessionIdOverride = bottomPopupSessionId,
        ) {
            putExtra("device_name", deviceName)
            routeStr?.let { putExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE, it) }
        }
    }

    private fun sendDisconnectedBroadcast(device: BluetoothDevice) {
        val deviceName = runCatching { device.name ?: device.alias }.getOrNull() ?: activeModel.displayName
        EarbudCommunicationCenter.publishStatus(
            action = HuaweiPodsAction.ACTION_PODS_DISCONNECTED,
            audience = BroadcastAudience.ALL_INCLUDING_WIDGET,
            contextOverride = appContext,
            deviceOverride = device,
            routeOverride = activeRoute,
            vendorOverride = "soundcore",
            deviceNameOverride = deviceName,
            sessionIdOverride = bottomPopupSessionId,
        ) {
            putExtra("address", device.address)
        }
    }

    private fun sendBattery(battery: BatteryParams) {
        val hasLeft = battery.left?.isConnected == true && (battery.left?.battery ?: 0) > 0
        val hasRight = battery.right?.isConnected == true && (battery.right?.battery ?: 0) > 0
        if (!hasLeft && !hasRight) {
            Log.d(TAG, "Skipping sendBattery: no valid non-zero earbud battery")
            return
        }
        val knownAncMode = resolveSoundcoreBatteryAncExtra(SoundcoreStateManager.isReady, _state.value.ancMode)
        Log.i(TAG, "sendBattery: L=${battery.left?.battery}%(chg=${battery.left?.isCharging}) R=${battery.right?.battery}%(chg=${battery.right?.isCharging}) Case=${battery.case?.battery}%(chg=${battery.case?.isCharging}) isReady=${SoundcoreStateManager.isReady} anc=$knownAncMode")
        EarbudCommunicationCenter.publishStatus(
            action = HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED,
            audience = BroadcastAudience.ALL_INCLUDING_WIDGET,
            contextOverride = appContext,
            deviceOverride = activeDevice,
            routeOverride = activeRoute,
            vendorOverride = "soundcore",
            deviceNameOverride = activeDevice?.let { it.name ?: it.alias ?: activeModel.displayName },
            sessionIdOverride = bottomPopupSessionId,
            fillApp = {
                knownAncMode?.let { putExtra("anc_status", it) }
            },
        ) {
            putExtra("status", battery)
            putExtra("is_ready", SoundcoreStateManager.isReady)
            putBatteryExtras(battery)
        }
    }

    private fun loadCachedManualAncLevel(address: String?): Int? {
        if (address.isNullOrBlank()) return null
        val ctx = appContext ?: return null
        val prefs = ctx.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
        val level = prefs.getInt("soundcore_manual_anc_level_$address", -1)
        val maxLevel = if (activeModel == SoundcoreModel.A3952) 3 else 5
        return if (level in 1..maxLevel) level else null
    }

    private fun saveCachedManualAncLevel(address: String?, level: Int) {
        if (address.isNullOrBlank()) return
        val ctx = appContext ?: return
        val prefs = ctx.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putInt("soundcore_manual_anc_level_$address", level).apply()
    }

    private fun sendAnc(mode: NoiseControlMode, isAdaptiveOverride: Boolean? = null) {
        if (!SoundcoreSyncPolicy.shouldBroadcastAnc(mode)) {
            Log.d(TAG, "Skipping sendAnc for unknown mode")
            return
        }
        val isAdaptive = isAdaptiveOverride ?: _state.value.isAdaptiveAnc
        val subMode = SoundcoreStateManager.cachedManualAncLevel
        activeDevice?.let { ColorOsSystemBatteryBridge.setLatestAnc(it.address, mode, isAdaptive) }
        EarbudCommunicationCenter.publishStatus(
            action = HuaweiPodsAction.ACTION_PODS_ANC_CHANGED,
            audience = BroadcastAudience.ALL_INCLUDING_WIDGET,
            contextOverride = appContext,
            deviceOverride = activeDevice,
            routeOverride = activeRoute,
            vendorOverride = "soundcore",
            deviceNameOverride = activeDevice?.let { it.name ?: it.alias ?: activeModel.displayName },
            sessionIdOverride = bottomPopupSessionId,
        ) {
            putExtra("status", mode.broadcastStatus)
            putExtra("is_adaptive", isAdaptive)
            if (subMode != null) putExtra("submode", subMode)
        }
    }

    private fun sendAncLevel(level: Int) {
        EarbudCommunicationCenter.publishStatus(
            action = HuaweiPodsAction.ACTION_HUAWEI_ANC_LEVEL_CHANGED,
            audience = BroadcastAudience.APP_AND_EXTERNAL,
            contextOverride = appContext,
            deviceOverride = activeDevice,
            routeOverride = activeRoute,
            vendorOverride = "soundcore",
            deviceNameOverride = activeDevice?.let { it.name ?: it.alias ?: activeModel.displayName },
            sessionIdOverride = bottomPopupSessionId,
        ) {
            putExtra("level", level)
        }
    }

    private fun Intent.putBatteryExtras(status: BatteryParams) {
        putExtra("left_battery", status.left?.battery ?: 0)
        putExtra("left_charging", status.left?.isCharging ?: false)
        putExtra("left_connected", status.left?.isConnected ?: false)
        putExtra("right_battery", status.right?.battery ?: 0)
        putExtra("right_charging", status.right?.isCharging ?: false)
        putExtra("right_connected", status.right?.isConnected ?: false)
        putExtra("case_battery", status.case?.battery ?: 0)
        putExtra("case_charging", status.case?.isCharging ?: false)
        putExtra("case_connected", status.case?.isConnected ?: false)
    }

    @SuppressLint("MissingPermission")
    private fun maybeShowBottomPopup(
        context: Context,
        device: BluetoothDevice,
    ) {
        val generation: Long
        val address: String
        val route: HuaweiDeviceRoute
        val sessionId: String
        val deviceName: String
        synchronized(sessionStateLock) {
            if (!activeDevice?.address.equals(device.address, ignoreCase = true)) return
            generation = sessionGenerationRef.get()
            address = device.address
            route = activeRoute
            sessionId = bottomPopupSessionId
            if (!bottomPopupAutoShowPolicy.claim(generation, ConfigManager.bottomPopupEnabled())) return
            deviceName = runCatching { device.name ?: device.alias }.getOrNull()
                ?: activeModel.displayName
        }
        runCatching {
            val validator = BottomPopupSessions.createHostValidator(context) {
                synchronized(sessionStateLock) {
                    isCurrentSession(generation, address, route) &&
                        bottomPopupSessionId == sessionId &&
                        bottomPopupAutoShowPolicy.isAllowed(generation) &&
                        ConfigManager.bottomPopupEnabled()
                }
            }
            val token = BottomPopupSessions.requestLaunchToken(
                context = context,
                sessionId = sessionId,
                address = address,
                deviceName = deviceName,
                route = route,
                validator = validator,
            ) ?: return
            val intent = Intent().apply {
                // Runs in Bluetooth UID; token is issued after verifying caller UID in BottomPopupSessionProvider.
                setClassName(BuildConfig.APPLICATION_ID, BottomPopupActivity::class.java.name)
                putExtra(BottomPopupSessions.EXTRA_LAUNCH_TOKEN, token)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onSuccess {
            Log.i(TAG, "Soundcore bottom popup requested route=$route")
        }.onFailure {
            Log.e(TAG, "Soundcore bottom popup launch failed safely route=$route", it)
        }
    }

    private fun isCurrentSession(
        generation: Long,
        address: String,
        route: HuaweiDeviceRoute,
    ): Boolean = sessionGenerationRef.get() == generation &&
        activeDevice?.address.equals(address, ignoreCase = true) &&
        activeRoute == route

    override fun audioSessionAddress(): String? = activeDevice?.address

    override fun audioSessionGeneration(): Long = sessionGenerationRef.get()

    override fun saveHotReloadState(outState: Bundle) {}
    override fun restoreHotReloadState(savedState: Bundle) {}
    override fun hotReloadSessionAddress(savedState: Bundle): String? = null
    override fun closeForHotReload() {
        val dev = activeDevice
        val ctx = appContext
        if (dev != null && ctx != null) {
            disconnect(ctx, dev)
        }
    }
}

internal fun resolveSoundcoreBatteryAncExtra(
    isReady: Boolean,
    ancMode: NoiseControlMode,
): Int? = ancMode.takeIf { isReady && it.isKnown() }?.broadcastStatus
