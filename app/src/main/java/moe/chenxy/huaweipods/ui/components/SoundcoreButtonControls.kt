package moe.chenxy.huaweipods.ui.components

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.backend.soundcore.SoundcoreButtonAction
import moe.chenxy.huaweipods.backend.soundcore.SoundcoreButtonConfiguration
import moe.chenxy.huaweipods.backend.soundcore.SoundcoreButtonPressKind
import moe.chenxy.huaweipods.backend.soundcore.SoundcoreButtonSlot
import moe.chenxy.huaweipods.backend.soundcore.SoundcoreDeviceIdentifier
import moe.chenxy.huaweipods.backend.soundcore.SoundcoreModel
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.config.ConfigManager
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.supportsSoundcoreButtons
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val BLUETOOTH_PACKAGE = "com.android.bluetooth"

@Composable
fun SoundcoreButtonControls(
    route: HuaweiDeviceRoute,
    address: String,
    modifier: Modifier = Modifier,
) {
    if (!route.supportsSoundcoreButtons) return
    val context = LocalContext.current
    val model = remember(route) { SoundcoreDeviceIdentifier.resolveModel(route) }
    val prefs = remember(context) {
        context.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
    }

    var buttonActions by remember(address, model) {
        mutableStateOf(readCachedButtonActions(prefs, address, model))
    }

    SoundcoreButtonReadbackEffect(
        address = address,
        onReadback = { config, writeSuccess ->
            val resolved = SoundcoreButtonSlot.orderFor(config.model).mapNotNull { slot ->
                config.actionFor(slot)?.let { action -> slot to action }
            }.toMap()
            if (resolved.isNotEmpty()) {
                buttonActions = resolved
                writeCachedButtonActions(prefs, address, resolved)
            }
            if (writeSuccess == false) {
                Toast.makeText(
                    context,
                    R.string.soundcore_gesture_send_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        },
    )

    val sections = remember(model) {
        buildList {
            add(SoundcoreButtonPressKind.SINGLE to (SoundcoreButtonSlot.LEFT_SINGLE to SoundcoreButtonSlot.RIGHT_SINGLE))
            add(SoundcoreButtonPressKind.DOUBLE to (SoundcoreButtonSlot.LEFT_DOUBLE to SoundcoreButtonSlot.RIGHT_DOUBLE))
            if (model == SoundcoreModel.A3947) {
                add(SoundcoreButtonPressKind.TRIPLE to (SoundcoreButtonSlot.LEFT_TRIPLE to SoundcoreButtonSlot.RIGHT_TRIPLE))
            }
            add(SoundcoreButtonPressKind.LONG to (SoundcoreButtonSlot.LEFT_LONG to SoundcoreButtonSlot.RIGHT_LONG))
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        SmallTitle(
            text = stringResource(R.string.huawei_gesture_controls_title),
            textColor = MiuixTheme.colorScheme.onSurfaceVariantActions,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
        )
        sections.forEachIndexed { idx, (kind, pair) ->
            SmallTitle(
                text = stringResource(pressKindSectionRes(kind)),
                textColor = MiuixTheme.colorScheme.onSurfaceVariantActions,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = if (idx == 0) 0.dp else 4.dp),
            )
            Card(modifier = Modifier.fillMaxWidth()) {
                Column {
                    listOf(pair.first, pair.second).forEachIndexed { rowIdx, slot ->
                        if (rowIdx > 0) {
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                        val currentAction = buttonActions[slot]
                        SoundcoreButtonActionRow(
                            title = stringResource(slotTitleRes(slot)),
                            selectedAction = currentAction,
                            onActionSelected = { chosen ->
                                buttonActions = applyOptimisticButtonAction(
                                    current = buttonActions,
                                    model = model,
                                    slot = slot,
                                    action = chosen,
                                )
                                writeCachedButtonActions(prefs, address, buttonActions)
                                context.sendSoundcoreButtonSet(address, slot, chosen)
                            },
                        )
                    }
                }
            }
        }
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
        ) {
            BasicComponent(
                title = stringResource(R.string.soundcore_gesture_reset),
                summary = stringResource(R.string.soundcore_gesture_reset_summary),
                onClick = { context.sendSoundcoreButtonReset(address) },
            )
        }
    }
}

@Composable
private fun SoundcoreButtonActionRow(
    title: String,
    selectedAction: SoundcoreButtonAction?,
    onActionSelected: (SoundcoreButtonAction) -> Unit,
) {
    var showDialog by remember { mutableStateOf(false) }
    val selectedLabel = stringResource(
        selectedAction?.labelRes() ?: R.string.soundcore_gesture_unconfirmed,
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button) { showDialog = true }
            .padding(horizontal = 24.dp, vertical = 16.dp),
    ) {
        Text(
            text = title,
            color = MiuixTheme.colorScheme.onSurface,
            style = MiuixTheme.textStyles.headline1,
        )
        Text(
            text = selectedLabel,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            style = MiuixTheme.textStyles.body2,
            modifier = Modifier.padding(top = 2.dp),
        )
    }

    OverlayDialog(
        title = title,
        summary = selectedLabel,
        show = showDialog,
        onDismissRequest = { showDialog = false },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SoundcoreButtonAction.selectableActions.forEach { action ->
                val label = stringResource(action.labelRes())
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(role = Role.RadioButton) {
                            showDialog = false
                            if (action != selectedAction) {
                                onActionSelected(action)
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = label,
                        color = MiuixTheme.colorScheme.onSurface,
                        style = MiuixTheme.textStyles.headline1,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(12.dp))
                    Checkbox(
                        state = ToggleableState(action == selectedAction),
                        onClick = {
                            showDialog = false
                            if (action != selectedAction) {
                                onActionSelected(action)
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SoundcoreButtonReadbackEffect(
    address: String,
    onReadback: (SoundcoreButtonConfiguration, Boolean?) -> Unit,
) {
    val context = LocalContext.current
    val currentOnReadback by rememberUpdatedState(onReadback)
    DisposableEffect(address, context) {
        val receiverContext = context.applicationContext ?: context
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val receivedIntent = intent ?: return
                if (!HuaweiPodsAction.matches(
                        receivedIntent.action,
                        HuaweiPodsAction.ACTION_SOUNDCORE_BUTTON_CHANGED,
                    )
                ) {
                    return
                }
                val sender = runCatching { sentFromPackage }.getOrNull()
                if (!HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(
                        receivedIntent.action,
                        sender,
                    )
                ) {
                    return
                }
                val receivedAddress = receivedIntent.getStringExtra("address")
                if (address.isNotBlank() &&
                    !receivedAddress.isNullOrBlank() &&
                    !receivedAddress.equals(address, ignoreCase = true)
                ) {
                    return
                }
                val config = SoundcoreButtonConfiguration.fromIntent(receivedIntent) ?: return
                val writeSuccess = if (receivedIntent.hasExtra(SoundcoreButtonConfiguration.EXTRA_WRITE_SUCCESS)) {
                    receivedIntent.getBooleanExtra(SoundcoreButtonConfiguration.EXTRA_WRITE_SUCCESS, true)
                } else {
                    null
                }
                currentOnReadback(config, writeSuccess)
            }
        }
        receiverContext.registerReceiver(
            receiver,
            IntentFilter(HuaweiPodsAction.ACTION_SOUNDCORE_BUTTON_CHANGED),
            Context.RECEIVER_EXPORTED,
        )
        val lifecycleOwner = context as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                receiverContext.sendSoundcoreButtonRefresh(address)
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        receiverContext.sendSoundcoreButtonRefresh(address)

        onDispose {
            lifecycleOwner?.lifecycle?.removeObserver(observer)
            runCatching { receiverContext.unregisterReceiver(receiver) }
        }
    }
}

private fun Context.sendSoundcoreButtonSet(
    address: String,
    slot: SoundcoreButtonSlot,
    action: SoundcoreButtonAction,
) {
    sendIdentitySharingBroadcast(
        Intent(HuaweiPodsAction.ACTION_SOUNDCORE_BUTTON_SET).apply {
            setPackage(BLUETOOTH_PACKAGE)
            if (address.isNotBlank()) putExtra("address", address)
            putExtra(SoundcoreButtonConfiguration.EXTRA_SLOT, slot.key)
            putExtra(SoundcoreButtonConfiguration.EXTRA_ACTION, action.extraName)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        },
    )
}

private fun Context.sendSoundcoreButtonReset(address: String) {
    sendIdentitySharingBroadcast(
        Intent(HuaweiPodsAction.ACTION_SOUNDCORE_BUTTON_RESET).apply {
            setPackage(BLUETOOTH_PACKAGE)
            if (address.isNotBlank()) putExtra("address", address)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        },
    )
}

private fun Context.sendSoundcoreButtonRefresh(address: String) {
    sendIdentitySharingBroadcast(
        Intent(HuaweiPodsAction.ACTION_SOUNDCORE_BUTTON_REFRESH).apply {
            setPackage(BLUETOOTH_PACKAGE)
            if (address.isNotBlank()) putExtra("address", address)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        },
    )
}

private fun applyOptimisticButtonAction(
    current: Map<SoundcoreButtonSlot, SoundcoreButtonAction?>,
    model: SoundcoreModel,
    slot: SoundcoreButtonSlot,
    action: SoundcoreButtonAction,
): Map<SoundcoreButtonSlot, SoundcoreButtonAction?> {
    val updated = current.toMutableMap()
    updated[slot] = action
    if (model == SoundcoreModel.A3952 && action == SoundcoreButtonAction.NONE) {
        updated[slot.peer()] = SoundcoreButtonAction.NONE
    }
    return updated
}

private fun readCachedButtonActions(
    prefs: SharedPreferences,
    address: String,
    model: SoundcoreModel,
): Map<SoundcoreButtonSlot, SoundcoreButtonAction?> {
    val addrKey = address.ifBlank { "unknown" }.uppercase()
    return buildMap {
        SoundcoreButtonSlot.orderFor(model).forEach { slot ->
            val saved = prefs.getString("soundcore_btn_${addrKey}_${slot.key}", null)
            put(slot, SoundcoreButtonAction.fromExtra(saved))
        }
    }
}

private fun writeCachedButtonActions(
    prefs: SharedPreferences,
    address: String,
    actions: Map<SoundcoreButtonSlot, SoundcoreButtonAction?>,
) {
    val addrKey = address.ifBlank { "unknown" }.uppercase()
    val editor = prefs.edit()
    actions.forEach { (slot, action) ->
        if (action != null) {
            editor.putString("soundcore_btn_${addrKey}_${slot.key}", action.extraName)
        }
    }
    editor.apply()
}

private fun pressKindSectionRes(kind: SoundcoreButtonPressKind): Int = when (kind) {
    SoundcoreButtonPressKind.SINGLE -> R.string.soundcore_gesture_single_tap_section
    SoundcoreButtonPressKind.DOUBLE,
    SoundcoreButtonPressKind.TRIPLE -> R.string.huawei_gesture_tap_section
    SoundcoreButtonPressKind.LONG -> R.string.huawei_gesture_hold_section
}

private fun slotTitleRes(slot: SoundcoreButtonSlot): Int = when (slot) {
    SoundcoreButtonSlot.LEFT_SINGLE -> R.string.soundcore_gesture_left_tap
    SoundcoreButtonSlot.RIGHT_SINGLE -> R.string.soundcore_gesture_right_tap
    SoundcoreButtonSlot.LEFT_DOUBLE -> R.string.huawei_gesture_left_double_tap
    SoundcoreButtonSlot.RIGHT_DOUBLE -> R.string.huawei_gesture_right_double_tap
    SoundcoreButtonSlot.LEFT_LONG -> R.string.huawei_gesture_left_hold
    SoundcoreButtonSlot.RIGHT_LONG -> R.string.huawei_gesture_right_hold
    SoundcoreButtonSlot.LEFT_TRIPLE -> R.string.huawei_gesture_left_triple_tap
    SoundcoreButtonSlot.RIGHT_TRIPLE -> R.string.huawei_gesture_right_triple_tap
}

private fun SoundcoreButtonAction.labelRes(): Int = when (this) {
    SoundcoreButtonAction.VOLUME_UP -> R.string.soundcore_gesture_action_volume_up
    SoundcoreButtonAction.VOLUME_DOWN -> R.string.soundcore_gesture_action_volume_down
    SoundcoreButtonAction.PREVIOUS_SONG -> R.string.huawei_gesture_action_previous
    SoundcoreButtonAction.NEXT_SONG -> R.string.huawei_gesture_action_next
    SoundcoreButtonAction.AMBIENT_SOUND_MODE -> R.string.soundcore_gesture_action_ambient_mode
    SoundcoreButtonAction.VOICE_ASSISTANT -> R.string.huawei_gesture_action_voice_assistant
    SoundcoreButtonAction.PLAY_PAUSE -> R.string.huawei_gesture_action_play_pause
    SoundcoreButtonAction.NONE -> R.string.huawei_gesture_action_none
}
