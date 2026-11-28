package moe.chenxy.huaweipods.ui.components

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.delay
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.config.ConfigManager
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast
import top.yukonga.miuix.kmp.preference.SwitchPreference

private const val SOUNDCORE_BLUETOOTH_PACKAGE = "com.android.bluetooth"
private const val SOUNDCORE_WRITE_TIMEOUT_MS = 3_000L

@Composable
internal fun SoundcoreFlagSwitch(
    address: String,
    @StringRes titleRes: Int,
    @StringRes summaryRes: Int,
    prefKeyPrefix: String,
    setAction: String,
    refreshAction: String,
    changedAction: String,
    enabledExtra: String,
    writeSuccessExtra: String,
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE) }
    val prefKey = "$prefKeyPrefix${address.lowercase()}"
    var enabled by remember(address, prefKeyPrefix) {
        mutableStateOf(prefs.getBoolean(prefKey, false))
    }
    var pending by remember(address, prefKeyPrefix) { mutableStateOf(false) }

    LaunchedEffect(pending) {
        if (pending) {
            delay(SOUNDCORE_WRITE_TIMEOUT_MS)
            pending = false
        }
    }

    DisposableEffect(address, changedAction, refreshAction) {
        val receiverContext = context.applicationContext ?: context
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val receivedIntent = intent ?: return
                if (!HuaweiPodsAction.matches(receivedIntent.action, changedAction)) return
                val sender = runCatching { sentFromPackage }.getOrNull()
                if (!HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(receivedIntent.action, sender)) {
                    return
                }
                val receivedAddress = receivedIntent.getStringExtra("address")
                if (address.isNotBlank() &&
                    !receivedAddress.isNullOrBlank() &&
                    !receivedAddress.equals(address, ignoreCase = true)
                ) {
                    return
                }
                val writeSuccess = if (receivedIntent.hasExtra(writeSuccessExtra)) {
                    receivedIntent.getBooleanExtra(writeSuccessExtra, true)
                } else {
                    null
                }
                val confirmedState = receivedIntent.getBooleanExtra(enabledExtra, enabled)
                pending = false
                if (writeSuccess == false) {
                    enabled = confirmedState
                    Toast.makeText(context, R.string.connect_failed, Toast.LENGTH_SHORT).show()
                } else {
                    enabled = confirmedState
                    prefs.edit().putBoolean(prefKey, confirmedState).apply()
                }
            }
        }
        receiverContext.registerReceiver(
            receiver,
            IntentFilter(changedAction),
            Context.RECEIVER_EXPORTED,
        )

        fun sendRefresh() {
            receiverContext.sendIdentitySharingBroadcast(
                Intent(refreshAction).apply {
                    setPackage(SOUNDCORE_BLUETOOTH_PACKAGE)
                    if (address.isNotBlank()) putExtra("address", address)
                    addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                },
            )
        }

        val lifecycleOwner = context as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                sendRefresh()
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        sendRefresh()

        onDispose {
            lifecycleOwner?.lifecycle?.removeObserver(observer)
            runCatching { receiverContext.unregisterReceiver(receiver) }
        }
    }

    val toggle: (Boolean) -> Unit = { target ->
        if (!pending) {
            pending = true
            val appCtx = context.applicationContext ?: context
            appCtx.sendIdentitySharingBroadcast(
                Intent(setAction).apply {
                    setPackage(SOUNDCORE_BLUETOOTH_PACKAGE)
                    if (address.isNotBlank()) putExtra("address", address)
                    putExtra(enabledExtra, target)
                    addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                },
            )
        }
    }

    SwitchPreference(
        title = stringResource(titleRes),
        summary = stringResource(summaryRes),
        checked = enabled,
        enabled = !pending,
        onCheckedChange = toggle,
    )
}
