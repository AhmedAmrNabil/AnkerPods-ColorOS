package moe.chenxy.huaweipods.backend

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import moe.chenxy.huaweipods.BottomPopupSessions
import moe.chenxy.huaweipods.BuildConfig
import moe.chenxy.huaweipods.backend.soundcore.SoundcoreBackend
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.broadcast.sendHeadsetAppBroadcast
import moe.chenxy.huaweipods.hook.Log
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.HuaweiHfpController
import moe.chenxy.huaweipods.pods.encodeHuaweiDeviceRouteForBroadcast
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.addHuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast
import moe.chenxy.huaweipods.utils.notificationDisplayName

/**
 * Logical state domains that can be queried either as a whole-state snapshot (Soundcore)
 * or individually like GraphQL fields (Huawei).
 */
enum class EarbudQueryKey {
    FULL_STATE,
    LDAC_STATE,
    BATTERY,
    ANC,
    GESTURE,
    WEAR_DETECTION,
    EQUALIZER,
    FREECLIP2_AUDIO,
    SPATIAL,
    DEVICE_IDENTITY,
}

enum class QueryAcquireStatus {
    ACQUIRED,
    DEDUPLICATED,
    THROTTLED,
    STALE_SESSION,
}

data class CoordinatorStats(
    val executedWrites: Int,
    val supersededWrites: Int,
    val executedQueries: Int,
    val deduplicatedQueries: Int,
    val throttledQueries: Int,
)

/**
 * Pure JVM-testable coordinator that serializes all writes (with optional coalescing and inter-write
 * pacing), enforces post-write read holdoffs, and deduplicates/throttles read queries per session.
 */
class EarbudCommandCoordinator(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleepMs: (Long) -> Unit = Thread::sleep,
    private val writeSpacingMs: Long = DEFAULT_WRITE_SPACING_MS,
    private val defaultWriteHoldoffMs: Long = DEFAULT_WRITE_HOLDOFF_MS,
    private val defaultInFlightTimeoutMs: Long = DEFAULT_IN_FLIGHT_TIMEOUT_MS,
    private val executorFactory: () -> ExecutorService = {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "HuaweiPods-CommandWorker").apply { isDaemon = true }
        }
    },
) {
    private data class QueuedWrite(
        val sessionGeneration: Long,
        val coalesceKey: String?,
        val holdoffMs: Long,
        val action: () -> Boolean,
        val onComplete: ((Boolean) -> Unit)?,
        @Volatile var cancelled: Boolean = false,
    )

    private data class InFlightQueryState(
        val startedAtMs: Long,
        val expiresAtMs: Long,
        var forcedRefetch: Boolean = false,
        var onForcedRefetch: (() -> Unit)? = null,
    )

    private val lock = Any()
    private val generationRef = AtomicLong(0L)
    private val activeWorkerExecutions = AtomicInteger(0)

    private var worker: ExecutorService? = null
    private val pendingCoalescedWrites = HashMap<String, QueuedWrite>()
    private val inFlightQueries = HashMap<EarbudQueryKey, InFlightQueryState>()
    private val lastQueryTimes = HashMap<EarbudQueryKey, Long>()
    private var lastWriteFinishedAtMs: Long = 0L
    private var writeHoldoffUntilMs: Long = 0L

    private var executedWritesCount = 0
    private var supersededWritesCount = 0
    private var executedQueriesCount = 0
    private var deduplicatedQueriesCount = 0
    private var throttledQueriesCount = 0

    fun currentGeneration(): Long = generationRef.get()

    fun beginSession(): Long {
        synchronized(lock) {
            val gen = generationRef.incrementAndGet()
            resetSessionTrackingLocked()
            ensureWorkerLocked()
            return gen
        }
    }

    fun endSession(expectedGeneration: Long? = null) {
        synchronized(lock) {
            if (expectedGeneration != null && expectedGeneration != generationRef.get()) {
                return
            }
            generationRef.incrementAndGet()
            resetSessionTrackingLocked()
        }
    }

    fun canCloseForHotReload(): Boolean = activeWorkerExecutions.get() == 0

    fun shutdown(timeoutMs: Long = 1_000L): Boolean {
        val currentWorker: ExecutorService?
        synchronized(lock) {
            generationRef.incrementAndGet()
            resetSessionTrackingLocked()
            currentWorker = worker
            worker = null
        }
        if (currentWorker == null) return true
        currentWorker.shutdownNow()
        return runCatching {
            currentWorker.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
    }

    fun submitWrite(
        sessionGeneration: Long,
        coalesceKey: String? = null,
        holdoffMs: Long = defaultWriteHoldoffMs,
        action: () -> Boolean,
        onComplete: ((Boolean) -> Unit)? = null,
    ) {
        val queuedTask: QueuedWrite
        val executor: ExecutorService
        synchronized(lock) {
            if (sessionGeneration != generationRef.get()) {
                onComplete?.invoke(false)
                return
            }
            if (coalesceKey != null) {
                pendingCoalescedWrites.remove(coalesceKey)?.let { previous ->
                    previous.cancelled = true
                    supersededWritesCount++
                }
            }
            queuedTask = QueuedWrite(
                sessionGeneration = sessionGeneration,
                coalesceKey = coalesceKey,
                holdoffMs = holdoffMs.coerceAtLeast(0L),
                action = action,
                onComplete = onComplete,
            )
            if (coalesceKey != null) {
                pendingCoalescedWrites[coalesceKey] = queuedTask
            }
            executor = ensureWorkerLocked()
        }

        val accepted = runCatching {
            executor.execute {
                executeQueuedWrite(queuedTask)
            }
        }.isSuccess
        if (!accepted) {
            synchronized(lock) {
                if (coalesceKey != null && pendingCoalescedWrites[coalesceKey] === queuedTask) {
                    pendingCoalescedWrites.remove(coalesceKey)
                }
            }
            onComplete?.invoke(false)
        }
    }

    fun submitQuery(
        sessionGeneration: Long,
        queryKey: EarbudQueryKey,
        minIntervalMs: Long,
        force: Boolean = false,
        inFlightTimeoutMs: Long = defaultInFlightTimeoutMs,
        bypassWriteHoldoff: Boolean = force,
        onRefetchRequested: (() -> Unit)? = null,
        action: () -> Unit,
    ): QueryAcquireStatus {
        val status = tryAcquireQuery(
            sessionGeneration = sessionGeneration,
            queryKey = queryKey,
            minIntervalMs = minIntervalMs,
            force = force,
            inFlightTimeoutMs = inFlightTimeoutMs,
            bypassWriteHoldoff = bypassWriteHoldoff,
            onRefetchRequested = onRefetchRequested,
        )
        if (status != QueryAcquireStatus.ACQUIRED) {
            return status
        }
        val executor = synchronized(lock) {
            if (sessionGeneration != generationRef.get()) {
                inFlightQueries.remove(queryKey)
                return QueryAcquireStatus.STALE_SESSION
            }
            ensureWorkerLocked()
        }
        val accepted = runCatching {
            executor.execute {
                executeSerializedQuery(sessionGeneration, queryKey, action)
            }
        }.isSuccess
        if (!accepted) {
            markQueryCompleted(sessionGeneration, queryKey)
        }
        return status
    }

    fun tryAcquireQuery(
        sessionGeneration: Long,
        queryKey: EarbudQueryKey,
        minIntervalMs: Long,
        force: Boolean = false,
        inFlightTimeoutMs: Long = defaultInFlightTimeoutMs,
        bypassWriteHoldoff: Boolean = force,
        onRefetchRequested: (() -> Unit)? = null,
    ): QueryAcquireStatus {
        synchronized(lock) {
            if (sessionGeneration != generationRef.get()) {
                return QueryAcquireStatus.STALE_SESSION
            }
            val now = clockMs()
            val existing = inFlightQueries[queryKey]
            if (existing != null && now < existing.expiresAtMs) {
                if (force) {
                    existing.forcedRefetch = true
                    if (onRefetchRequested != null) {
                        existing.onForcedRefetch = onRefetchRequested
                    }
                }
                deduplicatedQueriesCount++
                return QueryAcquireStatus.DEDUPLICATED
            }

            if (!force) {
                if (!bypassWriteHoldoff && now < writeHoldoffUntilMs) {
                    throttledQueriesCount++
                    return QueryAcquireStatus.THROTTLED
                }
                val lastAt = lastQueryTimes[queryKey]
                if (lastAt != null && now - lastAt < minIntervalMs) {
                    throttledQueriesCount++
                    return QueryAcquireStatus.THROTTLED
                }
            }

            inFlightQueries[queryKey] = InFlightQueryState(
                startedAtMs = now,
                expiresAtMs = now + inFlightTimeoutMs.coerceAtLeast(100L),
                onForcedRefetch = onRefetchRequested,
            )
            lastQueryTimes[queryKey] = now
            return QueryAcquireStatus.ACQUIRED
        }
    }

    fun markQueryCompleted(
        sessionGeneration: Long,
        queryKey: EarbudQueryKey,
    ) {
        val refetchCallback: (() -> Unit)?
        synchronized(lock) {
            if (sessionGeneration != generationRef.get()) return
            val removed = inFlightQueries.remove(queryKey) ?: return
            refetchCallback = if (removed.forcedRefetch) removed.onForcedRefetch else null
        }
        refetchCallback?.invoke()
    }

    fun extendWriteHoldoff(sessionGeneration: Long, holdoffMs: Long) {
        synchronized(lock) {
            if (sessionGeneration != generationRef.get()) return
            val target = clockMs() + holdoffMs.coerceAtLeast(0L)
            if (target > writeHoldoffUntilMs) {
                writeHoldoffUntilMs = target
            }
        }
    }

    fun clearWriteHoldoff(sessionGeneration: Long) {
        synchronized(lock) {
            if (sessionGeneration != generationRef.get()) return
            writeHoldoffUntilMs = 0L
        }
    }

    fun drainForTests(timeoutMs: Long = 2_000L): Boolean {
        val currentWorker = synchronized(lock) { worker } ?: return true
        val latch = java.util.concurrent.CountDownLatch(1)
        val submitted = runCatching {
            currentWorker.execute { latch.countDown() }
        }.isSuccess
        if (!submitted) return true
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    fun snapshotStats(): CoordinatorStats = synchronized(lock) {
        CoordinatorStats(
            executedWrites = executedWritesCount,
            supersededWrites = supersededWritesCount,
            executedQueries = executedQueriesCount,
            deduplicatedQueries = deduplicatedQueriesCount,
            throttledQueries = throttledQueriesCount,
        )
    }

    private fun executeQueuedWrite(task: QueuedWrite) {
        activeWorkerExecutions.incrementAndGet()
        try {
            synchronized(lock) {
                if (task.coalesceKey != null && pendingCoalescedWrites[task.coalesceKey] === task) {
                    pendingCoalescedWrites.remove(task.coalesceKey)
                }
                if (task.cancelled || task.sessionGeneration != generationRef.get()) {
                    return
                }
                val now = clockMs()
                val elapsedSinceWrite = now - lastWriteFinishedAtMs
                if (lastWriteFinishedAtMs > 0L && elapsedSinceWrite in 0 until writeSpacingMs) {
                    val waitMs = writeSpacingMs - elapsedSinceWrite
                    if (waitMs > 0L) {
                        sleepMs(waitMs)
                    }
                }
                if (task.cancelled || task.sessionGeneration != generationRef.get()) {
                    return
                }
                val afterPaceNow = clockMs()
                val holdoffTarget = afterPaceNow + task.holdoffMs
                if (holdoffTarget > writeHoldoffUntilMs) {
                    writeHoldoffUntilMs = holdoffTarget
                }
                executedWritesCount++
            }

            val success = runCatching { task.action() }.getOrDefault(false)
            synchronized(lock) {
                if (task.sessionGeneration != generationRef.get()) {
                    return
                }
                val finishedNow = clockMs()
                lastWriteFinishedAtMs = finishedNow
                if (success && task.holdoffMs > 0L) {
                    val holdoffTarget = finishedNow + task.holdoffMs
                    if (holdoffTarget > writeHoldoffUntilMs) {
                        writeHoldoffUntilMs = holdoffTarget
                    }
                }
            }
            task.onComplete?.invoke(success)
        } finally {
            activeWorkerExecutions.decrementAndGet()
        }
    }

    private fun executeSerializedQuery(
        sessionGeneration: Long,
        queryKey: EarbudQueryKey,
        action: () -> Unit,
    ) {
        activeWorkerExecutions.incrementAndGet()
        try {
            synchronized(lock) {
                if (sessionGeneration != generationRef.get()) {
                    inFlightQueries.remove(queryKey)
                    return
                }
                val now = clockMs()
                val elapsedSinceWrite = now - lastWriteFinishedAtMs
                if (lastWriteFinishedAtMs > 0L && elapsedSinceWrite in 0 until writeSpacingMs) {
                    val waitMs = writeSpacingMs - elapsedSinceWrite
                    if (waitMs > 0L) {
                        sleepMs(waitMs)
                    }
                }
                if (sessionGeneration != generationRef.get()) {
                    inFlightQueries.remove(queryKey)
                    return
                }
                executedQueriesCount++
            }
            runCatching { action() }
        } finally {
            activeWorkerExecutions.decrementAndGet()
        }
    }

    private fun ensureWorkerLocked(): ExecutorService {
        val existing = worker
        if (existing != null && !existing.isShutdown && !existing.isTerminated) {
            return existing
        }
        val created = executorFactory()
        worker = created
        return created
    }

    private fun resetSessionTrackingLocked() {
        pendingCoalescedWrites.values.forEach { it.cancelled = true }
        pendingCoalescedWrites.clear()
        inFlightQueries.clear()
        lastQueryTimes.clear()
        lastWriteFinishedAtMs = 0L
        writeHoldoffUntilMs = 0L
    }

    companion object {
        const val DEFAULT_WRITE_SPACING_MS = 45L
        const val DEFAULT_WRITE_HOLDOFF_MS = 350L
        const val DEFAULT_IN_FLIGHT_TIMEOUT_MS = 2_500L
    }
}

enum class BroadcastAudience {
    APP_ONLY,
    APP_AND_EXTERNAL,
    ALL_INCLUDING_WIDGET,
}

/**
 * Single centralized hub inside `com.android.bluetooth` that owns:
 * - Incoming control & status-query broadcasts
 * - Serialized anti-collision writes & deduplicated/throttled read queries via [EarbudCommandCoordinator]
 * - Outbound status broadcasts across app UI, SystemUI, MyDevices, WirelessSettings, and widgets
 */
@SuppressLint("MissingPermission")
object EarbudCommunicationCenter {
    private const val TAG = "EarbudCommCenter"
    private const val SOUNDCORE_WIDGET_RECEIVER = "moe.chenxy.huaweipods.widget.SoundcoreWidgetReceiver"

    private val EXTERNAL_BASE_TARGETS = listOf(
        "com.heytap.mydevices",
        "com.oplus.wirelesssettings",
        "com.android.bluetooth",
    )

    private val SYSTEM_UI_STATE_ACTIONS = setOf(
        HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED,
        HuaweiPodsAction.ACTION_PODS_DISCONNECTED,
        HuaweiPodsAction.ACTION_PODS_ANC_CHANGED,
        HuaweiPodsAction.ACTION_SOUNDCORE_SURROUND_CHANGED,
    )

    private val ANDROID_SETTINGS_STATE_ACTIONS = setOf(
        HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED,
        HuaweiPodsAction.ACTION_PODS_DISCONNECTED,
    )

    private val PUBLIC_QUERY_ACTIONS = setOf(
        HuaweiPodsAction.ACTION_PODS_UI_INIT,
        HuaweiPodsAction.ACTION_REFRESH_STATUS,
        HuaweiPodsAction.ACTION_HUAWEI_ANC_REFRESH,
        HuaweiPodsAction.ACTION_HUAWEI_WEAR_DETECTION_REFRESH,
        HuaweiPodsAction.ACTION_SOUNDCORE_BUTTON_REFRESH,
        HuaweiPodsAction.ACTION_SOUNDCORE_LDAC_REFRESH,
        HuaweiPodsAction.ACTION_SOUNDCORE_SURROUND_REFRESH,
        HuaweiPodsAction.ACTION_SOUNDCORE_AUDIO_SETTINGS_REFRESH,
        HuaweiPodsAction.ACTION_HUAWEI_GESTURE_REFRESH,
        HuaweiPodsAction.ACTION_FREECLIP2_AUDIO_REFRESH,
        HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_REFRESH,
        HuaweiPodsAction.ACTION_HUAWEI_EQUALIZER_REFRESH,
    )

    data class SessionSnapshot(
        val generation: Long,
        val device: BluetoothDevice,
        val route: HuaweiDeviceRoute,
        val vendor: String,
        val deviceName: String,
        val bottomPopupSessionId: String,
    )

    val coordinator = EarbudCommandCoordinator()

    private val sessionLock = Any()
    private val receiverRegistered = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var receiverContext: Context? = null

    @Volatile
    private var activeSession: SessionSnapshot? = null

    private val inboundCommandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val receivedIntent = intent ?: return
            val action = HuaweiPodsAction.canonical(receivedIntent.action) ?: return
            val sender = runCatching { sentFromPackage }.getOrNull()
            dispatchInboundCommand(action, receivedIntent, sender)
        }
    }

    fun init(context: Context) {
        val app = context.applicationContext ?: context
        appContext = app
        registerReceiver(app)
    }

    fun beginSession(
        context: Context,
        device: BluetoothDevice,
        route: HuaweiDeviceRoute,
        vendor: String,
        deviceName: String? = null,
        bottomPopupSessionId: String? = null,
    ): Long {
        val app = context.applicationContext ?: context
        init(app)
        synchronized(sessionLock) {
            val existing = activeSession
            val sameSession = existing != null &&
                existing.device.address.equals(device.address, ignoreCase = true) &&
                existing.route == route &&
                existing.vendor == vendor
            val resolvedName = deviceName?.takeIf { it.isNotBlank() }
                ?: runCatching { device.name ?: device.alias }.getOrNull()
                ?: existing?.deviceName
                ?: ""
            if (sameSession) {
                activeSession = existing.copy(
                    device = device,
                    deviceName = resolvedName,
                    bottomPopupSessionId = bottomPopupSessionId ?: existing.bottomPopupSessionId,
                )
                return existing.generation
            }
            val generation = coordinator.beginSession()
            activeSession = SessionSnapshot(
                generation = generation,
                device = device,
                route = route,
                vendor = vendor,
                deviceName = resolvedName,
                bottomPopupSessionId = bottomPopupSessionId ?: UUID.randomUUID().toString(),
            )
            return generation
        }
    }

    fun endSession(
        address: String? = null,
        expectedGeneration: Long? = null,
    ) {
        synchronized(sessionLock) {
            val current = activeSession ?: return
            if (address != null && !current.device.address.equals(address, ignoreCase = true)) {
                return
            }
            if (expectedGeneration != null && current.generation != expectedGeneration) {
                return
            }
            coordinator.endSession(current.generation)
            activeSession = null
        }
    }

    fun currentSession(): SessionSnapshot? = activeSession

    fun canCloseForHotReload(): Boolean = coordinator.canCloseForHotReload()

    fun closeForHotReload(): Boolean {
        val ctx = receiverContext
        if (receiverRegistered.compareAndSet(true, false) && ctx != null) {
            runCatching { ctx.unregisterReceiver(inboundCommandReceiver) }
                .onFailure { error ->
                    if (error !is IllegalArgumentException) {
                        Log.w(TAG, "Failed to unregister centralized command receiver", error)
                    }
                }
        }
        receiverContext = null
        synchronized(sessionLock) {
            activeSession = null
        }
        val workerStopped = coordinator.shutdown()
        appContext = null
        return workerStopped
    }

    fun submitWrite(
        sessionGeneration: Long,
        coalesceKey: String? = null,
        holdoffMs: Long = EarbudCommandCoordinator.DEFAULT_WRITE_HOLDOFF_MS,
        onComplete: ((Boolean) -> Unit)? = null,
        action: () -> Boolean,
    ) {
        coordinator.submitWrite(
            sessionGeneration = sessionGeneration,
            coalesceKey = coalesceKey,
            holdoffMs = holdoffMs,
            action = action,
            onComplete = onComplete,
        )
    }

    fun submitQuery(
        sessionGeneration: Long,
        queryKey: EarbudQueryKey,
        minIntervalMs: Long,
        force: Boolean = false,
        inFlightTimeoutMs: Long = EarbudCommandCoordinator.DEFAULT_IN_FLIGHT_TIMEOUT_MS,
        bypassWriteHoldoff: Boolean = force,
        onRefetchRequested: (() -> Unit)? = null,
        action: () -> Unit,
    ): QueryAcquireStatus = coordinator.submitQuery(
        sessionGeneration = sessionGeneration,
        queryKey = queryKey,
        minIntervalMs = minIntervalMs,
        force = force,
        inFlightTimeoutMs = inFlightTimeoutMs,
        bypassWriteHoldoff = bypassWriteHoldoff,
        onRefetchRequested = onRefetchRequested,
        action = action,
    )

    fun tryAcquireQuery(
        sessionGeneration: Long,
        queryKey: EarbudQueryKey,
        minIntervalMs: Long,
        force: Boolean = false,
        inFlightTimeoutMs: Long = EarbudCommandCoordinator.DEFAULT_IN_FLIGHT_TIMEOUT_MS,
        bypassWriteHoldoff: Boolean = force,
        onRefetchRequested: (() -> Unit)? = null,
    ): QueryAcquireStatus = coordinator.tryAcquireQuery(
        sessionGeneration = sessionGeneration,
        queryKey = queryKey,
        minIntervalMs = minIntervalMs,
        force = force,
        inFlightTimeoutMs = inFlightTimeoutMs,
        bypassWriteHoldoff = bypassWriteHoldoff,
        onRefetchRequested = onRefetchRequested,
    )

    fun markQueryCompleted(sessionGeneration: Long, queryKey: EarbudQueryKey) {
        coordinator.markQueryCompleted(sessionGeneration, queryKey)
    }

    fun clearWriteHoldoff(sessionGeneration: Long) {
        coordinator.clearWriteHoldoff(sessionGeneration)
    }

    fun publishStatus(
        action: String,
        audience: BroadcastAudience = BroadcastAudience.APP_AND_EXTERNAL,
        contextOverride: Context? = null,
        deviceOverride: BluetoothDevice? = null,
        routeOverride: HuaweiDeviceRoute? = null,
        vendorOverride: String? = null,
        deviceNameOverride: String? = null,
        sessionIdOverride: String? = null,
        externalIncludeBluetooth: Boolean = true,
        fillApp: (Intent.() -> Unit)? = null,
        fillExternal: (Intent.() -> Unit)? = null,
        fillWidget: (Intent.() -> Unit)? = null,
        fill: Intent.() -> Unit = {},
    ) {
        val ctx = contextOverride ?: appContext ?: return
        val session = activeSession
        val targetDevice = deviceOverride ?: session?.device
        val route = routeOverride ?: session?.route
        val vendor = vendorOverride ?: session?.vendor
        val deviceName = deviceNameOverride ?: session?.deviceName ?: targetDevice?.let {
            runCatching { it.name ?: it.alias }.getOrNull()
        }
        val sessionId = sessionIdOverride ?: session?.bottomPopupSessionId

        publishAppBroadcast(
            ctx = ctx,
            action = action,
            device = targetDevice,
            route = route,
            vendor = vendor,
            deviceName = deviceName,
            sessionId = sessionId,
        ) {
            fill()
            fillApp?.invoke(this)
        }

        if (audience == BroadcastAudience.APP_AND_EXTERNAL ||
            audience == BroadcastAudience.ALL_INCLUDING_WIDGET
        ) {
            publishExternalBroadcast(
                ctx = ctx,
                action = action,
                device = targetDevice,
                route = route,
                vendor = vendor,
                deviceName = deviceName,
                includeBluetooth = externalIncludeBluetooth,
            ) {
                fill()
                fillExternal?.invoke(this)
            }
        }

        if (audience == BroadcastAudience.ALL_INCLUDING_WIDGET) {
            publishWidgetBroadcast(
                ctx = ctx,
                action = action,
                device = targetDevice,
                vendor = vendor,
                deviceName = deviceName,
            ) {
                fill()
                fillWidget?.invoke(this)
            }
        }
    }

    fun publishAppBroadcast(
        ctx: Context,
        action: String,
        device: BluetoothDevice? = activeSession?.device,
        route: HuaweiDeviceRoute? = activeSession?.route,
        vendor: String? = activeSession?.vendor,
        deviceName: String? = activeSession?.deviceName,
        sessionId: String? = activeSession?.bottomPopupSessionId,
        fill: Intent.() -> Unit = {},
    ) {
        Intent(action).apply {
            vendor?.let { putExtra("vendor", it) }
            if (!sessionId.isNullOrEmpty()) {
                putExtra(BottomPopupSessions.EXTRA_SESSION_ID, sessionId)
            }
            putExtra(HuaweiPodsAction.EXTRA_EVENT_ELAPSED_REALTIME, SystemClock.elapsedRealtime())
            route?.let(::encodeHuaweiDeviceRouteForBroadcast)?.let {
                putExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE, it)
            }
            device?.let { dev ->
                putExtra("address", dev.address)
                putExtra("device_name", deviceName ?: dev.name ?: dev.alias ?: "")
                putExtra(HuaweiPodsAction.EXTRA_DEVICE_DISPLAY_NAME, dev.notificationDisplayName())
            }
            fill()
            setPackage(BuildConfig.APPLICATION_ID)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            runCatching { ctx.sendHeadsetAppBroadcast(this) }
        }
    }

    fun publishExternalBroadcast(
        ctx: Context,
        action: String,
        device: BluetoothDevice? = activeSession?.device,
        route: HuaweiDeviceRoute? = activeSession?.route,
        vendor: String? = activeSession?.vendor,
        deviceName: String? = activeSession?.deviceName,
        includeBluetooth: Boolean = true,
        fill: Intent.() -> Unit = {},
    ) {
        val canonical = HuaweiPodsAction.canonical(action)
        val targets = buildList {
            add("com.heytap.mydevices")
            add("com.oplus.wirelesssettings")
            if (includeBluetooth) {
                add("com.android.bluetooth")
            }
            if (canonical in SYSTEM_UI_STATE_ACTIONS) {
                add("com.android.systemui")
            }
            if (canonical in ANDROID_SETTINGS_STATE_ACTIONS) {
                add("com.android.settings")
            }
        }
        val routeStr = route?.let(::encodeHuaweiDeviceRouteForBroadcast)
        targets.forEach { targetPackage ->
            Intent(action).apply {
                vendor?.let { putExtra("vendor", it) }
                putExtra(HuaweiPodsAction.EXTRA_EVENT_ELAPSED_REALTIME, SystemClock.elapsedRealtime())
                routeStr?.let { putExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE, it) }
                device?.let { dev ->
                    putExtra("address", dev.address)
                    putExtra("device_name", deviceName ?: dev.name ?: dev.alias ?: "")
                    putExtra(HuaweiPodsAction.EXTRA_DEVICE_DISPLAY_NAME, dev.notificationDisplayName())
                }
                fill()
                setPackage(targetPackage)
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                runCatching { ctx.sendIdentitySharingBroadcast(this) }
            }
        }
    }

    fun publishWidgetBroadcast(
        ctx: Context,
        action: String,
        device: BluetoothDevice? = activeSession?.device,
        vendor: String? = activeSession?.vendor,
        deviceName: String? = activeSession?.deviceName,
        fill: Intent.() -> Unit = {},
    ) {
        runCatching {
            val intent = Intent(action).apply {
                setClassName(BuildConfig.APPLICATION_ID, SOUNDCORE_WIDGET_RECEIVER)
                vendor?.let { putExtra("vendor", it) }
                device?.let { dev ->
                    putExtra("address", dev.address)
                    putExtra("device_name", deviceName ?: dev.name ?: dev.alias ?: "")
                }
                fill()
            }
            ctx.sendBroadcast(intent)
        }
    }

    private fun dispatchInboundCommand(
        action: String,
        intent: Intent,
        sentFromPackage: String?,
    ) {
        val isSmartAudioAction = action == HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_RESULT ||
            action == HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_QUERY_RESULT ||
            action == HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_STATE
        if (!isSmartAudioAction &&
            action !in PUBLIC_QUERY_ACTIONS &&
            !HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(action, sentFromPackage)
        ) {
            Log.w(TAG, "Rejected untrusted command action=$action sender=$sentFromPackage")
            return
        }
        val session = activeSession ?: return
        val targetAddress = intent.getStringExtra("address")
        if (targetAddress != null && !targetAddress.equals(session.device.address, ignoreCase = true)) {
            return
        }

        when (session.vendor) {
            "soundcore" -> SoundcoreBackend.handleCentralCommand(action, intent, sentFromPackage)
            "huawei" -> HuaweiHfpController.handleCentralCommand(action, intent, sentFromPackage)
        }
    }

    private fun registerReceiver(context: Context) {
        if (!receiverRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_PODS_UI_INIT)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_REFRESH_STATUS)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_ANC_SELECT)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_CYCLE_ANC)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_ANC_LEVEL_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_ANC_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_LOW_LATENCY_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_WEAR_DETECTION_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_WEAR_DETECTION_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SOUNDCORE_BUTTON_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SOUNDCORE_BUTTON_RESET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SOUNDCORE_BUTTON_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SOUNDCORE_LDAC_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SOUNDCORE_LDAC_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SOUNDCORE_SURROUND_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SOUNDCORE_SURROUND_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SOUNDCORE_AUDIO_SETTINGS_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SOUNDCORE_ENVIRONMENT_DETECTION_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SOUNDCORE_TRANSPARENCY_MODE_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SOUNDCORE_WIND_NOISE_SET)
            if (BuildConfig.DEBUG) {
                addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_LEGACY_DEBUG_SEND)
            }
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_GESTURE_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_GESTURE_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_FREECLIP2_AUDIO_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_FREECLIP2_AUDIO_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_EQUALIZER_PRESET_SET)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_EQUALIZER_REFRESH)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_FREECLIP_CONTROL_REQUEST)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SHARED_CONTROL_REQUEST)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_RESULT)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_QUERY_RESULT)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_SMART_AUDIO_FREECLIP2_STATE)
        }
        runCatching {
            context.registerReceiver(inboundCommandReceiver, filter, Context.RECEIVER_EXPORTED)
            receiverContext = context
        }.onFailure { error ->
            receiverRegistered.set(false)
            Log.w(TAG, "Failed to register centralized command receiver", error)
        }
    }
}
