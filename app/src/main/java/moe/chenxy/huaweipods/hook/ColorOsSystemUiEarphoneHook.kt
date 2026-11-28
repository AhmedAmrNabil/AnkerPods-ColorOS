package moe.chenxy.huaweipods.hook

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.Spatializer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import moe.chenxy.huaweipods.BuildConfig
import moe.chenxy.huaweipods.backend.soundcore.SoundcoreDeviceIdentifier
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.pods.NoiseControlMode
import moe.chenxy.huaweipods.pods.displayName
import moe.chenxy.huaweipods.pods.resolveHuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.supportsAnc
import moe.chenxy.huaweipods.pods.supportsTransparency
import moe.chenxy.huaweipods.pods.isSupported
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.addHuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast

/**
 * Exposes connected Soundcore & Huawei ANC/Spatial Audio capabilities to SystemUI's
 * Quick Settings Volume Detail Panel (`EarphoneController`), so expanding the volume
 * slider shows the Noise Reduction and Spatial Audio tiles alongside Silent Mode.
 */
@SuppressLint("MissingPermission")
internal object ColorOsSystemUiEarphoneHook : HookContext() {
    private const val TAG = "HuaweiPods-SysUiEarphone"
    private const val EARPHONE_CONTROLLER = "com.oplus.systemui.qs.slider.detail.data.EarphoneController"
    private const val ACTIVE_DEVICE_CLASS =
        "com.oplus.systemui.qs.slider.detail.data.EarphoneController\$ActiveDevice"
    private const val TILE_REPOSITORY =
        "com.oplus.systemui.qs.slider.detail.data.OplusQsSliderDetailTileRepository"
    private const val NOISE_DETAIL_TILE =
        "com.oplus.systemui.qs.slider.detail.tile.volume.NoiseReductionDetailTile"
    private const val SPATIAL_DETAIL_TILE =
        "com.oplus.systemui.qs.slider.detail.tile.volume.SpatialAudioDetailTile"
    private const val HUAWEIPODS_MAIN_ACTIVITY = "moe.chenxy.huaweipods.MainActivity"
    private const val METHOD_NOISE = "melody_method_noise_reduction"
    private const val METHOD_SPATIAL = "melody_method_spatial"
    private const val BLUETOOTH_PACKAGE = "com.android.bluetooth"

    private val main = Handler(Looper.getMainLooper())
    private val controllers = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val latestAncModes = ConcurrentHashMap<String, NoiseControlMode>()
    private val latestAncAdaptive = ConcurrentHashMap<String, Boolean>()
    private val ownedAddresses = ConcurrentHashMap<String, String>()
    private val ownedSupportTypes = ConcurrentHashMap<String, Map<String, List<Int>>>()

    @Volatile private var stopped = false
    @Volatile private var appContext: Context? = null
    @Volatile private var stateReceiver: BroadcastReceiver? = null
    @Volatile private var spatializerListener: Spatializer.OnSpatializerStateChangedListener? = null
    @Volatile private var lastRefreshRequestAt = 0L

    private data class SupportedHeadset(
        val address: String,
        val name: String,
        val supportsAnc: Boolean,
        val supportsTransparency: Boolean,
    )

    override fun onHook() {
        stopped = false
        runCatching { hookEarphoneController() }
            .onSuccess { Log.i(TAG, "EarphoneController hook installed") }
            .onFailure { Log.w(TAG, "EarphoneController hook unavailable", it) }

        runCatching {
            hookAfter(
                Application::class.java.getDeclaredMethod("attach", Context::class.java)
                    .apply { isAccessible = true },
            ) {
                (instance as? Application)?.let(::attachContext)
            }
        }.onFailure { Log.w(TAG, "Application.attach hook unavailable", it) }
        currentApplicationOrNull()?.let(::attachContext)
    }

    override fun onClose() {
        stopped = true
        main.removeCallbacksAndMessages(null)
        val ctx = appContext
        val receiver = stateReceiver
        stateReceiver = null
        if (ctx != null && receiver != null) {
            runCatching { ctx.unregisterReceiver(receiver) }
        }
        val listener = spatializerListener
        spatializerListener = null
        if (ctx != null && listener != null) {
            runCatching {
                val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                audioManager?.spatializer?.removeOnSpatializerStateChangedListener(listener)
            }
        }
        clearOwnedActiveDevices()
        synchronized(controllers) { controllers.clear() }
        latestAncModes.clear()
        latestAncAdaptive.clear()
        ownedAddresses.clear()
        ownedSupportTypes.clear()
        appContext = null
    }

    private fun attachContext(context: Context) {
        if (stopped) return
        val app = context.applicationContext ?: context
        appContext = app
        if (stateReceiver == null) {
            registerStateReceiver(app)
        }
        if (spatializerListener == null) {
            registerSpatializerListener(app)
        }
    }

    private fun hookEarphoneController() {
        val controllerCls = findClass(EARPHONE_CONTROLLER)
        val activeDeviceCls = findClass(ACTIVE_DEVICE_CLASS)

        runCatching {
            val callbackCls = findClass("com.oplus.systemui.qs.slider.detail.data.EarphoneController\$Callback")
            val regMethod = controllerCls.getDeclaredMethod("registerCallback", callbackCls)
            hookBefore(regMethod) {
                if (stopped) return@hookBefore
                val controller = instance ?: return@hookBefore
                trackController(controller)
                applyActiveHeadsetIfUnclaimed(controller, controllerCls, activeDeviceCls)
            }
        }.onFailure { Log.w(TAG, "EarphoneController.registerCallback hook unavailable", it) }

        runCatching {
            val repoCls = findClass(TILE_REPOSITORY)
            val createTiles = repoCls.getDeclaredMethod("createTiles", Int::class.javaPrimitiveType!!)
            hookBefore(createTiles) {
                if (stopped) return@hookBefore
                val detailType = args.firstOrNull() as? Int ?: return@hookBefore
                if (detailType == 2) {
                    refreshControllersSync(controllerCls, activeDeviceCls)
                }
            }
        }.onFailure { Log.w(TAG, "OplusQsSliderDetailTileRepository.createTiles hook unavailable", it) }

        runCatching {
            val refreshMethod = controllerCls.getDeclaredMethod("refreshActiveDevice")
            hookAfter(refreshMethod) {
                if (stopped) return@hookAfter
                val controller = instance ?: return@hookAfter
                trackController(controller)
                applyActiveHeadsetIfUnclaimed(controller, controllerCls, activeDeviceCls)
            }
        }.onFailure { Log.w(TAG, "EarphoneController.refreshActiveDevice hook unavailable", it) }

        runCatching {
            val method = controllerCls.getDeclaredMethod("getNoiseReductionMode", String::class.java)
            hookBefore(method) {
                val addr = args.firstOrNull() as? String ?: return@hookBefore
                if (isOwnedAddress(addr)) {
                    val controller = instance ?: return@hookBefore
                    ensureSupportTypePresent(controller, addr, "noise")
                    result = systemUiNoiseMode(addr)
                }
            }
        }.onFailure { Log.w(TAG, "EarphoneController.getNoiseReductionMode hook unavailable", it) }

        runCatching {
            val method = controllerCls.getDeclaredMethod("getSpatialAudioType", String::class.java)
            hookBefore(method) {
                val addr = args.firstOrNull() as? String ?: return@hookBefore
                if (isOwnedAddress(addr)) {
                    val controller = instance ?: return@hookBefore
                    ensureSupportTypePresent(controller, addr, "spatial")
                    val ctx = controllerContext(controller)
                    result = if (isSpatialAudioEnabled(ctx)) 1 else 0
                }
            }
        }.onFailure { Log.w(TAG, "EarphoneController.getSpatialAudioType hook unavailable", it) }

        runCatching {
            val method = controllerCls.getDeclaredMethod(
                "setNoiseReductionMode",
                activeDeviceCls,
                Int::class.javaPrimitiveType!!,
            )
            hookBefore(method) {
                val active = args.firstOrNull() ?: return@hookBefore
                val modeValue = args.getOrNull(1) as? Int ?: return@hookBefore
                val addr = activeDeviceAddress(active) ?: return@hookBefore
                if (isOwnedAddress(addr)) {
                    applyNoiseReductionSelection(controllerContext(instance), addr, modeValue)
                    result = Unit
                }
            }
        }.onFailure { Log.w(TAG, "EarphoneController.setNoiseReductionMode hook unavailable", it) }

        runCatching {
            val method = controllerCls.getDeclaredMethod(
                "setSpatialAudioType",
                activeDeviceCls,
                Int::class.javaPrimitiveType!!,
            )
            hookBefore(method) {
                val active = args.firstOrNull() ?: return@hookBefore
                val typeValue = args.getOrNull(1) as? Int ?: return@hookBefore
                val addr = activeDeviceAddress(active) ?: return@hookBefore
                if (isOwnedAddress(addr)) {
                    applySpatialAudioSelection(controllerContext(instance), typeValue != 0)
                    result = Unit
                }
            }
        }.onFailure { Log.w(TAG, "EarphoneController.setSpatialAudioType hook unavailable", it) }

        runCatching {
            val method = controllerCls.getDeclaredMethod(
                "setType",
                activeDeviceCls,
                Int::class.javaPrimitiveType!!,
                String::class.java,
            )
            hookBefore(method) {
                val active = args.firstOrNull() ?: return@hookBefore
                val value = args.getOrNull(1) as? Int ?: return@hookBefore
                val actionMethod = args.getOrNull(2) as? String ?: return@hookBefore
                val addr = activeDeviceAddress(active) ?: return@hookBefore
                if (!isOwnedAddress(addr)) return@hookBefore
                when (actionMethod) {
                    METHOD_NOISE -> {
                        applyNoiseReductionSelection(controllerContext(instance), addr, value)
                        result = Unit
                    }
                    METHOD_SPATIAL -> {
                        applySpatialAudioSelection(controllerContext(instance), value != 0)
                        result = Unit
                    }
                }
            }
        }.onFailure { Log.w(TAG, "EarphoneController.setType hook unavailable", it) }

        val getActiveDeviceMethod = runCatching { controllerCls.getDeclaredMethod("getActiveDevice") }.getOrNull()
        if (getActiveDeviceMethod != null) {
            listOf(NOISE_DETAIL_TILE, SPATIAL_DETAIL_TILE).forEach { tileClassName ->
                runCatching {
                    val tileCls = findClass(tileClassName)
                    val ecField = tileCls.getDeclaredField("earphoneController").apply { isAccessible = true }
                    val longClickMethod = tileCls.getDeclaredMethod("getLongClickIntent")
                    hookBefore(longClickMethod) {
                        if (stopped) return@hookBefore
                        val controller = runCatching { ecField.get(instance) }.getOrNull() ?: return@hookBefore
                        val active = runCatching { getActiveDeviceMethod.invoke(controller) }.getOrNull() ?: return@hookBefore
                        val addr = activeDeviceAddress(active) ?: return@hookBefore
                        if (!isOwnedAddress(addr)) return@hookBefore
                        result = Intent().apply {
                            setClassName(BuildConfig.APPLICATION_ID, HUAWEIPODS_MAIN_ACTIVITY)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        }
                    }
                }.onFailure { Log.w(TAG, "$tileClassName.getLongClickIntent hook unavailable", it) }
            }
        }
    }

    private fun trackController(controller: Any) {
        synchronized(controllers) { controllers.add(controller) }
        controllerContext(controller)?.let(::attachContext)
    }

    private fun controllerContext(controller: Any?): Context? {
        if (controller != null) {
            runCatching {
                controller.javaClass.getDeclaredField("context").apply { isAccessible = true }.get(controller) as? Context
            }.getOrNull()?.let { return it }
        }
        return appContext ?: currentApplicationOrNull()
    }

    private fun applyActiveHeadsetIfUnclaimed(
        controller: Any,
        controllerCls: Class<*>,
        activeDeviceCls: Class<*>,
    ) {
        val current = runCatching {
            controllerCls.getDeclaredMethod("getActiveDevice").invoke(controller)
        }.getOrNull()
        val currentAddr = activeDeviceAddress(current)
        if (current != null && !isOwnedAddress(currentAddr)) {
            // HeyMelody claimed a native ColorOS/OPPO/OnePlus earphone; stay out of its way.
            return
        }

        val ctx = controllerContext(controller) ?: return
        val headset = resolveActiveSupportedHeadset(ctx)
        if (headset == null) {
            if (current != null && isOwnedAddress(currentAddr)) {
                setControllerActiveDevice(controller, controllerCls, null)
                setControllerEarState(controller, controllerCls, 0)
            }
            return
        }

        val upper = headset.address.uppercase()
        val supportType = LinkedHashMap<String, List<Int>>()
        if (headset.supportsAnc) {
            val modes = buildList {
                add(1) // Off
                add(5) // Noise cancellation
                if (headset.supportsTransparency) add(2) // Transparency
            }
            supportType["noise"] = modes
        }
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (isSpatialAudioAvailable(audioManager)) {
            supportType["spatial"] = listOf(0, 1)
        }
        if (supportType.isEmpty()) return

        ownedAddresses[upper] = headset.name
        ownedSupportTypes[upper] = supportType
        requestCurrentStatus(ctx)

        if (currentAddr == null || !currentAddr.equals(headset.address, ignoreCase = true) || current == null) {
            val activeObj = runCatching {
                val ctor = activeDeviceCls.getDeclaredConstructor(
                    String::class.java,
                    String::class.java,
                    Map::class.java,
                )
                ctor.isAccessible = true
                ctor.newInstance(headset.name, headset.address, supportType)
            }.getOrNull() ?: return
            setControllerActiveDevice(controller, controllerCls, activeObj)
        } else {
            @Suppress("UNCHECKED_CAST")
            val map = runCatching {
                current.javaClass.getDeclaredMethod("getSupportType").invoke(current) as? MutableMap<String, List<Int>>
            }.getOrNull()
            map?.putAll(supportType)
        }

        if (headset.supportsAnc && currentEarState(controller, controllerCls) == 0) {
            setControllerEarState(controller, controllerCls, 3)
        }
    }

    private fun resolveActiveSupportedHeadset(context: Context): SupportedHeadset? {
        val adapter = runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull() ?: return null
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val a2dpDevice = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.firstOrNull { info ->
            info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                !info.address.isNullOrBlank() &&
                BluetoothAdapter.checkBluetoothAddress(info.address)
        }?.let { info ->
            runCatching { adapter.getRemoteDevice(info.address) }.getOrNull()
        }
        if (a2dpDevice != null) {
            buildSupportedHeadset(a2dpDevice)?.let { return it }
            // Active A2DP output belongs to a non-supported Bluetooth device (e.g. speaker/other).
            return null
        }
        return runCatching {
            adapter.bondedDevices?.firstNotNullOfOrNull { dev ->
                if (isDeviceConnected(dev)) buildSupportedHeadset(dev) else null
            }
        }.getOrNull()
    }

    private fun buildSupportedHeadset(device: BluetoothDevice): SupportedHeadset? {
        val addr = device.address ?: return null
        val name = runCatching { device.alias ?: device.name }.getOrNull().orEmpty()
        val isSoundcore = SoundcoreDeviceIdentifier.isSoundcoreDevice(device)
        var route = resolveHuaweiDeviceRoute(addr, name)
        if (!route.isSupported && SoundcoreDeviceIdentifier.isSoundcoreName(name)) {
            route = SoundcoreDeviceIdentifier.resolveRoute(name)
        }
        if (!isSoundcore && !route.isSupported) return null
        val supportsAnc = isSoundcore || route.supportsAnc
        val supportsTransparency = isSoundcore || route.supportsTransparency
        val displayName = name.ifBlank { route.displayName }
        return SupportedHeadset(
            address = addr,
            name = displayName,
            supportsAnc = supportsAnc,
            supportsTransparency = supportsTransparency,
        )
    }

    private fun isDeviceConnected(device: BluetoothDevice?): Boolean {
        if (device == null) return false
        return runCatching {
            val method = device.javaClass.methods.firstOrNull {
                it.name == "isConnected" && it.parameterCount in 0..1
            } ?: return@runCatching false
            when (method.parameterCount) {
                0 -> method.invoke(device) as? Boolean ?: false
                else -> method.invoke(device, BluetoothDevice.TRANSPORT_AUTO) as? Boolean ?: false
            }
        }.getOrDefault(false)
    }

    private fun ensureSupportTypePresent(controller: Any, address: String, key: String) {
        val active = runCatching {
            controller.javaClass.getDeclaredMethod("getActiveDevice").invoke(controller)
        }.getOrNull() ?: return
        if (!address.equals(activeDeviceAddress(active), ignoreCase = true)) return
        val expected = ownedSupportTypes[address.uppercase()]?.get(key) ?: return
        @Suppress("UNCHECKED_CAST")
        val map = runCatching {
            active.javaClass.getDeclaredMethod("getSupportType").invoke(active) as? MutableMap<String, List<Int>>
        }.getOrNull() ?: return
        if (map[key] != expected) {
            map[key] = expected
        }
    }

    private fun systemUiNoiseMode(address: String): Int {
        val upper = address.uppercase()
        return when (latestAncModes[upper] ?: NoiseControlMode.OFF) {
            NoiseControlMode.NOISE_CANCELLATION -> if (latestAncAdaptive[upper] == true) 10 else 5
            NoiseControlMode.TRANSPARENCY -> 2
            else -> 1
        }
    }

    private fun applyNoiseReductionSelection(context: Context?, address: String, systemUiMode: Int) {
        val upper = address.uppercase()
        val (mode, isAdaptive, subMode) = when (systemUiMode) {
            5 -> Triple(NoiseControlMode.NOISE_CANCELLATION, false, null)
            10 -> Triple(NoiseControlMode.NOISE_CANCELLATION, true, 3)
            2 -> Triple(NoiseControlMode.TRANSPARENCY, false, null)
            else -> Triple(NoiseControlMode.OFF, false, null)
        }
        latestAncModes[upper] = mode
        latestAncAdaptive[upper] = isAdaptive
        notifyNoiseReductionChanged()

        val ctx = context ?: appContext ?: return
        val intent = Intent(HuaweiPodsAction.ACTION_ANC_SELECT).apply {
            putExtra("status", mode.broadcastStatus)
            putExtra("address", address)
            putExtra("is_adaptive", isAdaptive)
            if (subMode != null) putExtra("submode", subMode)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        }
        runCatching { ctx.sendIdentitySharingBroadcast(Intent(intent).apply { setPackage(BuildConfig.APPLICATION_ID) }) }
        runCatching { ctx.sendIdentitySharingBroadcast(Intent(intent).apply { setPackage(BLUETOOTH_PACKAGE) }) }
    }

    private fun applySpatialAudioSelection(context: Context?, enabled: Boolean) {
        val ctx = context ?: appContext ?: return
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            audioManager.setParameters("OPLUS_AUDIO_SET_SPATIALIZER_AUDIO;setEnabled;$enabled")
        }.onFailure { Log.w(TAG, "OPLUS_AUDIO_SET_SPATIALIZER_AUDIO failed", it) }

        // Also update Android Spatializer compatible A2DP device list if SystemUI permits it (@SystemApi).
        runCatching {
            val spatializer = audioManager.spatializer
            val hasA2dp = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            if (hasA2dp) {
                val attrCls = Class.forName("android.media.AudioDeviceAttributes")
                val roleOutput = attrCls.getField("ROLE_OUTPUT").getInt(null)
                val attr = attrCls.getConstructor(
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    String::class.java,
                ).newInstance(roleOutput, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "")
                val methodName = if (enabled) "addCompatibleAudioDevice" else "removeCompatibleAudioDevice"
                spatializer.javaClass.getMethod(methodName, attrCls).invoke(spatializer, attr)
            }
        }
        notifySpatialAudioChanged()
    }

    private fun isSpatialAudioAvailable(audioManager: AudioManager?): Boolean {
        val spatializer = audioManager?.spatializer ?: return false
        return runCatching { spatializer.isAvailable }.getOrDefault(false)
    }

    private fun isSpatialAudioEnabled(context: Context?): Boolean {
        val audioManager = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val spatializer = audioManager.spatializer
        return runCatching { spatializer.isAvailable && spatializer.isEnabled }.getOrDefault(false)
    }

    private fun registerSpatializerListener(context: Context) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val spatializer = audioManager.spatializer
        val listener = object : Spatializer.OnSpatializerStateChangedListener {
            override fun onSpatializerEnabledChanged(spat: Spatializer, enabled: Boolean) {
                notifySpatialAudioChanged()
            }

            override fun onSpatializerAvailableChanged(spat: Spatializer, available: Boolean) {
                notifySpatialAudioChanged()
            }
        }
        runCatching {
            spatializer.addOnSpatializerStateChangedListener({ r -> main.post(r) }, listener)
            spatializerListener = listener
        }
    }

    private fun registerStateReceiver(context: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val trusted = runCatching {
                    context.packageManager.getPackagesForUid(sentFromUid)?.any { sender ->
                        HuaweiPodsBroadcastTrustPolicy.shouldAcceptMyDevicesStateBroadcast(
                            intent.action,
                            sender,
                        )
                    } == true
                }.getOrDefault(false)
                if (!trusted) return

                val action = HuaweiPodsAction.canonical(intent.action)
                val address = intent.getStringExtra("address")?.uppercase() ?: return
                when (action) {
                    HuaweiPodsAction.ACTION_PODS_ANC_CHANGED -> {
                        val mode = NoiseControlMode.fromBroadcastStatus(intent.getIntExtra("status", 0))
                        if (mode == NoiseControlMode.UNKNOWN) return
                        latestAncModes[address] = mode
                        latestAncAdaptive[address] = intent.getBooleanExtra("is_adaptive", false)
                        notifyNoiseReductionChanged()
                    }
                    HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED -> {
                        if (intent.hasExtra("anc_status")) {
                            val mode = NoiseControlMode.fromBroadcastStatus(
                                intent.getIntExtra("anc_status", NoiseControlMode.UNKNOWN.broadcastStatus),
                            )
                            if (mode != NoiseControlMode.UNKNOWN) {
                                latestAncModes[address] = mode
                                notifyNoiseReductionChanged()
                            }
                        }
                        refreshControllers()
                    }
                    HuaweiPodsAction.ACTION_PODS_DISCONNECTED -> {
                        latestAncModes.remove(address)
                        latestAncAdaptive.remove(address)
                        ownedAddresses.remove(address)
                        ownedSupportTypes.remove(address)
                        refreshControllers()
                    }
                }
            }
        }
        runCatching {
            context.registerReceiver(
                receiver,
                IntentFilter().apply {
                    addHuaweiPodsAction(HuaweiPodsAction.ACTION_PODS_ANC_CHANGED)
                    addHuaweiPodsAction(HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED)
                    addHuaweiPodsAction(HuaweiPodsAction.ACTION_PODS_DISCONNECTED)
                },
                Context.RECEIVER_EXPORTED,
            )
            stateReceiver = receiver
        }.onFailure { Log.w(TAG, "Unable to register EarphoneController state receiver", it) }
    }

    private fun requestCurrentStatus(context: Context) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRefreshRequestAt < 1500L) return
        lastRefreshRequestAt = now
        runCatching {
            context.sendIdentitySharingBroadcast(Intent(HuaweiPodsAction.ACTION_REFRESH_STATUS).apply {
                setPackage(BLUETOOTH_PACKAGE)
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            })
        }
    }

    private fun refreshControllersSync(controllerCls: Class<*>, activeDeviceCls: Class<*>) {
        val snapshot = synchronized(controllers) { controllers.toList() }
        snapshot.forEach { controller ->
            runCatching {
                applyActiveHeadsetIfUnclaimed(controller, controllerCls, activeDeviceCls)
            }
        }
    }

    private fun refreshControllers() {
        main.post {
            if (stopped) return@post
            val snapshot = synchronized(controllers) { controllers.toList() }
            snapshot.forEach { controller ->
                runCatching {
                    controller.javaClass.getDeclaredMethod("refreshActiveDevice").invoke(controller)
                }
            }
        }
    }

    private fun notifyNoiseReductionChanged() {
        main.post {
            if (stopped) return@post
            val snapshot = synchronized(controllers) { controllers.toList() }
            snapshot.forEach { controller ->
                iterateCallbacks(controller) { callback ->
                    callback.javaClass.getMethod("onNoiseReductionTypeChanged").invoke(callback)
                }
            }
        }
    }

    private fun notifySpatialAudioChanged() {
        main.post {
            if (stopped) return@post
            val snapshot = synchronized(controllers) { controllers.toList() }
            snapshot.forEach { controller ->
                iterateCallbacks(controller) { callback ->
                    callback.javaClass.getMethod("onSpatialAudioTypeChanged").invoke(callback)
                }
            }
        }
    }

    private inline fun iterateCallbacks(controller: Any, block: (Any) -> Unit) {
        runCatching {
            val callbacks = controller.javaClass.getDeclaredField("callbacks")
                .apply { isAccessible = true }
                .get(controller) as? Set<*> ?: return@runCatching
            callbacks.toList().forEach { cb ->
                if (cb != null) runCatching { block(cb) }
            }
        }
    }

    private fun clearOwnedActiveDevices() {
        val snapshot = synchronized(controllers) { controllers.toList() }
        snapshot.forEach { controller ->
            runCatching {
                val controllerCls = controller.javaClass
                val current = controllerCls.getDeclaredMethod("getActiveDevice").invoke(controller)
                if (isOwnedAddress(activeDeviceAddress(current))) {
                    setControllerActiveDevice(controller, controllerCls, null)
                    setControllerEarState(controller, controllerCls, 0)
                }
            }
        }
    }

    private fun setControllerActiveDevice(controller: Any, controllerCls: Class<*>, value: Any?) {
        runCatching {
            val activeDeviceCls = controllerCls.classLoader?.let {
                Class.forName(ACTIVE_DEVICE_CLASS, false, it)
            } ?: return@runCatching
            val method = controllerCls.getDeclaredMethod("setActiveDevice", activeDeviceCls)
            method.isAccessible = true
            method.invoke(controller, value)
        }
    }

    private fun currentEarState(controller: Any, controllerCls: Class<*>): Int = runCatching {
        val flow = controllerCls.getDeclaredField("_earState").apply { isAccessible = true }.get(controller)
            ?: return@runCatching 0
        flow.javaClass.getMethod("getValue").invoke(flow) as? Int ?: 0
    }.getOrDefault(0)

    private fun setControllerEarState(controller: Any, controllerCls: Class<*>, state: Int) {
        runCatching {
            val flow = controllerCls.getDeclaredField("_earState").apply { isAccessible = true }.get(controller)
                ?: return@runCatching
            val setter = flow.javaClass.methods.firstOrNull { m ->
                m.name == "setValue" && m.parameterCount == 1 && !Modifier.isStatic(m.modifiers)
            } ?: return@runCatching
            setter.invoke(flow, state)
        }
    }

    private fun activeDeviceAddress(active: Any?): String? {
        if (active == null) return null
        return runCatching {
            active.javaClass.getDeclaredMethod("getAddress").invoke(active) as? String
        }.getOrNull()
    }

    private fun isOwnedAddress(address: String?): Boolean {
        if (address.isNullOrBlank()) return false
        return ownedAddresses.containsKey(address.uppercase())
    }
}
