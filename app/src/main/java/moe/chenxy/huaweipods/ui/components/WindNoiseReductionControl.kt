package moe.chenxy.huaweipods.ui.components

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.widget.Toast
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.HuaweiWindNoiseReductionController
import moe.chenxy.huaweipods.pods.isSoundcore
import moe.chenxy.huaweipods.pods.supportsWindNoiseReduction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable
fun WindNoiseReductionControl(address: String, route: HuaweiDeviceRoute) {
    if (!route.supportsWindNoiseReduction) return
    val context = LocalContext.current
    var enabled by remember(address, route) { mutableStateOf<Boolean?>(null) }
    var pending by remember(address, route) { mutableStateOf(false) }
    val device = remember(context, address) { context.windNoiseDevice(address) }

    LaunchedEffect(pending) {
        if (pending && route.isSoundcore) {
            delay(3_000L)
            pending = false
        }
    }

    DisposableEffect(device, address, route) {
        val receiverContext = context.applicationContext ?: context
        var receiver: BroadcastReceiver? = null
        if (route.isSoundcore) {
            receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    val received = intent ?: return
                    if (!HuaweiPodsAction.matches(received.action, HuaweiPodsAction.ACTION_SOUNDCORE_AUDIO_SETTINGS_CHANGED)) {
                        return
                    }
                    val sender = runCatching { sentFromPackage }.getOrNull()
                    if (!HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(received.action, sender)) {
                        return
                    }
                    val receivedAddress = received.getStringExtra("address")
                    if (address.isNotBlank() &&
                        !receivedAddress.isNullOrBlank() &&
                        !receivedAddress.equals(address, ignoreCase = true)
                    ) {
                        return
                    }
                    pending = false
                    val writeSuccess = if (received.hasExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_AUDIO_WRITE_SUCCESS)) {
                        received.getBooleanExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_AUDIO_WRITE_SUCCESS, true)
                    } else {
                        null
                    }
                    if (received.hasExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_WIND_NOISE)) {
                        enabled = received.getBooleanExtra(
                            HuaweiPodsAction.EXTRA_SOUNDCORE_WIND_NOISE,
                            enabled == true,
                        )
                    }
                    if (writeSuccess == false) {
                        Toast.makeText(context, R.string.connect_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            receiverContext.registerReceiver(
                receiver,
                IntentFilter(HuaweiPodsAction.ACTION_SOUNDCORE_AUDIO_SETTINGS_CHANGED),
                Context.RECEIVER_EXPORTED,
            )
        }

        device?.let {
            HuaweiWindNoiseReductionController.requestState(context, it, route) { value ->
                enabled = value
            }
        }

        onDispose {
            receiver?.let { runCatching { receiverContext.unregisterReceiver(it) } }
        }
    }

    val toggle = {
        if (!pending && device != null) {
            val target = enabled != true
            pending = true
            HuaweiWindNoiseReductionController.setEnabled(
                context = context,
                device = device,
                route = route,
                enabled = target,
                onState = { value -> enabled = value },
                onComplete = { success ->
                    pending = false
                    if (!success) {
                        Toast.makeText(context, R.string.connect_failed, Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
    }

    SwitchPreference(
        title = stringResource(R.string.wind_noise_reduction),
        summary = stringResource(R.string.wind_noise_reduction_summary),
        checked = enabled == true,
        enabled = !pending && device != null,
        onCheckedChange = { toggle() },
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    )
}

@SuppressLint("MissingPermission")
private fun Context.windNoiseDevice(address: String) =
    takeIf { BluetoothAdapter.checkBluetoothAddress(address) }
        ?.getSystemService(BluetoothManager::class.java)
        ?.adapter
        ?.getRemoteDevice(address)
