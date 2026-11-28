package moe.chenxy.huaweipods.ui.components

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.pods.HuaweiAncLevel
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.NoiseControlMode
import moe.chenxy.huaweipods.pods.ancLevelOptions
import moe.chenxy.huaweipods.pods.isNoiseCancellation
import moe.chenxy.huaweipods.pods.supportsAncDirectionDial
import moe.chenxy.huaweipods.pods.supportsDiscreteAncLevels
import moe.chenxy.huaweipods.pods.supportsSoundcoreAnc
import moe.chenxy.huaweipods.pods.supportsTransparency
import moe.chenxy.huaweipods.pods.defaultTransparencySubMode
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.RadioButton
import top.yukonga.miuix.kmp.basic.RadioButtonDefaults
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.RadioButtonPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SinkFeedback
import top.yukonga.miuix.kmp.utils.pressable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
fun AncSwitch(
    ancStatus: NoiseControlMode,
    onAncModeChange: (NoiseControlMode) -> Unit,
    deviceRoute: HuaweiDeviceRoute = HuaweiDeviceRoute.HUAWEI_FREEBUDS3,
    compact: Boolean = false,
    huaweiAncLevel: Int = 0,
    onHuaweiAncLevelChange: ((Int) -> Unit)? = null,
    isAdaptive: Boolean = false,
    onAncModeSelect: ((NoiseControlMode, Boolean, Int?) -> Unit)? = null,
    showTitle: Boolean = true,
    isPopup: Boolean = false,
) {
    Column(
        modifier = Modifier.fillMaxWidth()
    ) {
        if (deviceRoute.supportsSoundcoreAnc) {
            SoundcoreNoiseControlSection(
                ancStatus = ancStatus,
                isAdaptive = isAdaptive,
                onModeSelect = { mode, adaptive, subMode ->
                    if (onAncModeSelect != null) {
                        onAncModeSelect(mode, adaptive, subMode)
                    } else {
                        onAncModeChange(mode)
                    }
                },
                huaweiAncLevel = huaweiAncLevel,
                onHuaweiAncLevelChange = onHuaweiAncLevelChange,
                compact = compact,
                maxManualLevel = if (deviceRoute == HuaweiDeviceRoute.SOUNDCORE_LIBERTY_3_PRO) 3 else 5,
                showTitle = showTitle,
                isPopup = isPopup,
            )
        } else {
            if (deviceRoute.supportsTransparency) {
                HuaweiNoiseControlSelector(
                    selectedMode = ancStatus,
                    onModeChange = onAncModeChange,
                    compact = compact,
                    showTitle = showTitle,
                )
            } else {
                HuaweiAncSimpleHeader(
                    enabled = ancStatus.isNoiseCancellation(),
                    onToggle = {
                        onAncModeChange(
                            if (ancStatus.isNoiseCancellation()) {
                                NoiseControlMode.OFF
                            } else {
                                NoiseControlMode.NOISE_CANCELLATION
                            },
                        )
                    },
                    compact = compact,
                )
            }

            if (
                ancStatus.isNoiseCancellation() &&
                onHuaweiAncLevelChange != null &&
                deviceRoute.supportsDiscreteAncLevels
            ) {
            HuaweiAncSubModeSelector(
                title = stringResource(R.string.anc_level_title),
                values = deviceRoute.ancLevelOptions.map { option ->
                    val label = when (option.level) {
                        HuaweiAncLevel.ADAPTIVE -> stringResource(
                            if (deviceRoute == HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5) {
                                R.string.freebuds_pro5_anc_level_adaptive
                            } else {
                                R.string.anc_level_adaptive
                            },
                        )
                        HuaweiAncLevel.LIGHT -> stringResource(R.string.anc_level_light)
                        HuaweiAncLevel.BALANCED -> stringResource(R.string.anc_level_balanced)
                        HuaweiAncLevel.DEEP -> stringResource(R.string.anc_level_deep)
                    }
                    option.protocolValue to label
                },
                selectedValue = huaweiAncLevel,
                onValueChange = onHuaweiAncLevelChange,
                compact = compact,
                modifier = Modifier.padding(top = if (compact) 8.dp else 14.dp),
            )
        } else if (
            ancStatus == NoiseControlMode.TRANSPARENCY &&
            deviceRoute != HuaweiDeviceRoute.HUAWEI_FREEBUDS7 &&
            onHuaweiAncLevelChange != null &&
            deviceRoute.supportsTransparency
        ) {
            val standardValue = deviceRoute.defaultTransparencySubMode ?: 0xFF
            val standard = standardValue to stringResource(R.string.transparency_standard)
            val voice = 0x01 to stringResource(R.string.transparency_voice)
            val values = if (deviceRoute == HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5) {
                listOf(
                    standard,
                    voice,
                    0x04 to stringResource(R.string.transparency_adaptive),
                )
            } else {
                listOf(standard, voice)
            }
            HuaweiAncSubModeSelector(
                title = stringResource(R.string.transparency_level_title),
                values = values,
                selectedValue = huaweiAncLevel,
                onValueChange = onHuaweiAncLevelChange,
                compact = compact,
                modifier = Modifier.padding(top = if (compact) 8.dp else 14.dp),
            )
        } else if (
            ancStatus.isNoiseCancellation() &&
            onHuaweiAncLevelChange != null &&
            deviceRoute.supportsAncDirectionDial
        ) {
            HuaweiAncLevelDial(
                level = huaweiAncLevel.coerceIn(0, 8),
                onLevelChange = onHuaweiAncLevelChange,
                compact = compact,
                modifier = Modifier.padding(top = if (compact) 8.dp else 14.dp)
            )
        }
    }
}
}

@Composable
private fun HuaweiNoiseControlSelector(
    selectedMode: NoiseControlMode,
    onModeChange: (NoiseControlMode) -> Unit,
    compact: Boolean,
    showTitle: Boolean = true,
) {
    if (showTitle) {
        Text(
            text = stringResource(R.string.noise_control_title),
            style = if (compact) MiuixTheme.textStyles.headline2 else MiuixTheme.textStyles.headline1,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onBackground,
            modifier = Modifier.padding(
                start = if (compact) 14.dp else 16.dp,
                end = if (compact) 14.dp else 16.dp,
                top = if (compact) 12.dp else 16.dp,
                bottom = if (compact) 2.dp else 4.dp,
            ),
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = if (compact) 8.dp else 12.dp,
                vertical = if (compact) 6.dp else 10.dp,
            ),
        horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
    ) {
        listOf(
            NoiseControlMode.TRANSPARENCY to R.string.transparency_mode,
            NoiseControlMode.NOISE_CANCELLATION to R.string.noise_cancellation_title,
            NoiseControlMode.OFF to R.string.off,
        ).forEach { (mode, labelRes) ->
            HuaweiAncChoice(
                label = stringResource(labelRes),
                selected = selectedMode == mode,
                onClick = { onModeChange(mode) },
                compact = compact,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SoundcoreNoiseControlSection(
    ancStatus: NoiseControlMode,
    isAdaptive: Boolean,
    onModeSelect: (NoiseControlMode, Boolean, Int?) -> Unit,
    huaweiAncLevel: Int,
    onHuaweiAncLevelChange: ((Int) -> Unit)?,
    compact: Boolean,
    maxManualLevel: Int,
    modifier: Modifier = Modifier,
    showTitle: Boolean = true,
    isPopup: Boolean = false,
) {
    var savedManualLevel by remember {
        mutableIntStateOf(huaweiAncLevel.takeIf { it in 1..maxManualLevel } ?: maxManualLevel)
    }
    var sliderFloat by remember {
        mutableFloatStateOf((huaweiAncLevel.takeIf { it in 1..maxManualLevel } ?: maxManualLevel).toFloat())
    }
    var envDetection by remember { mutableStateOf(false) }
    var transMode by remember { mutableIntStateOf(0) }
    val context = LocalContext.current

    DisposableEffect(Unit) {
        val receiverContext = context.applicationContext ?: context
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val received = intent ?: return
                if (!HuaweiPodsAction.matches(received.action, HuaweiPodsAction.ACTION_SOUNDCORE_AUDIO_SETTINGS_CHANGED)) {
                    return
                }
                val sender = runCatching { sentFromPackage }.getOrNull()
                if (!HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(received.action, sender)) {
                    return
                }
                if (received.hasExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_ENVIRONMENT_DETECTION)) {
                    envDetection = received.getBooleanExtra(
                        HuaweiPodsAction.EXTRA_SOUNDCORE_ENVIRONMENT_DETECTION,
                        envDetection,
                    )
                }
                if (received.hasExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_TRANSPARENCY_MODE)) {
                    transMode = received.getIntExtra(
                        HuaweiPodsAction.EXTRA_SOUNDCORE_TRANSPARENCY_MODE,
                        transMode,
                    )
                }
            }
        }
        receiverContext.registerReceiver(
            receiver,
            IntentFilter(HuaweiPodsAction.ACTION_SOUNDCORE_AUDIO_SETTINGS_CHANGED),
            Context.RECEIVER_EXPORTED,
        )
        receiverContext.sendIdentitySharingBroadcast(
            Intent(HuaweiPodsAction.ACTION_SOUNDCORE_AUDIO_SETTINGS_REFRESH).apply {
                setPackage("com.android.bluetooth")
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            },
        )
        onDispose {
            runCatching { receiverContext.unregisterReceiver(receiver) }
        }
    }

    LaunchedEffect(huaweiAncLevel) {
        if (huaweiAncLevel in 1..maxManualLevel) {
            savedManualLevel = huaweiAncLevel
            sliderFloat = huaweiAncLevel.toFloat()
        }
    }

    val isOffSelected = ancStatus == NoiseControlMode.OFF
    val isCancellingSelected = ancStatus == NoiseControlMode.NOISE_CANCELLATION && !isAdaptive
    val isTransparencySelected = ancStatus == NoiseControlMode.TRANSPARENCY
    val isAdaptiveSelected = ancStatus == NoiseControlMode.NOISE_CANCELLATION && isAdaptive

    Column(modifier = modifier.fillMaxWidth().animateContentSize()) {
        if (showTitle) {
            Text(
                text = stringResource(R.string.noise_control_title),
                style = if (compact) MiuixTheme.textStyles.headline2 else MiuixTheme.textStyles.headline1,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onBackground,
                modifier = Modifier.padding(
                    start = if (compact) 14.dp else 16.dp,
                    end = if (compact) 14.dp else 16.dp,
                    top = if (compact) 12.dp else 16.dp,
                    bottom = if (compact) 2.dp else 4.dp,
                ),
            )
        }

        val buttonsHorizontalPadding = if (isPopup) 0.dp else if (compact) 6.dp else 10.dp
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = buttonsHorizontalPadding,
                    vertical = if (compact) 8.dp else 12.dp,
                ),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.Top,
        ) {
            // 1. Noise cancelling (Manual)
            AncRoundButton(
                iconRes = R.drawable.ic_mydevices_anc_cancelling,
                label = stringResource(R.string.anc_mode_cancelling),
                selected = isCancellingSelected,
                onClick = {
                    onModeSelect(NoiseControlMode.NOISE_CANCELLATION, false, savedManualLevel)
                },
                compact = compact,
                modifier = Modifier.weight(1f),
            )
            // 2. Adaptive
            AncRoundButton(
                iconRes = R.drawable.ic_mydevices_anc_adaptive,
                label = stringResource(R.string.anc_mode_adaptive),
                selected = isAdaptiveSelected,
                onClick = { onModeSelect(NoiseControlMode.NOISE_CANCELLATION, true, null) },
                compact = compact,
                modifier = Modifier.weight(1f),
            )
            // 3. Off
            AncRoundButton(
                iconRes = R.drawable.ic_mydevices_anc_off,
                label = stringResource(R.string.anc_mode_off),
                selected = isOffSelected,
                onClick = { onModeSelect(NoiseControlMode.OFF, false, null) },
                compact = compact,
                modifier = Modifier.weight(1f),
            )
            // 4. Transparency
            AncRoundButton(
                iconRes = R.drawable.ic_mydevices_anc_transparency,
                label = stringResource(R.string.anc_mode_transparency),
                selected = isTransparencySelected,
                onClick = { onModeSelect(NoiseControlMode.TRANSPARENCY, false, null) },
                compact = compact,
                modifier = Modifier.weight(1f),
            )
        }

        val hasSubControl = isCancellingSelected || isAdaptiveSelected || isTransparencySelected
        if (hasSubControl) {
            val horizontalPadding = if (compact) 14.dp else 16.dp
            val subControlTopPadding = if (isPopup) (if (compact) 12.dp else 16.dp) else (if (compact) 8.dp else 12.dp)
            val subControlBottomPadding = if (compact) 10.dp else 14.dp

            val subControlContent: @Composable () -> Unit = {
                if (isCancellingSelected) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = horizontalPadding,
                                end = horizontalPadding,
                                top = subControlTopPadding,
                                bottom = subControlBottomPadding,
                            ),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.soundcore_anc_manual_level),
                                color = MiuixTheme.colorScheme.onBackground,
                                style = MiuixTheme.textStyles.headline1,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "$savedManualLevel/$maxManualLevel",
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                style = MiuixTheme.textStyles.body2,
                            )
                        }

                        Spacer(modifier = Modifier.height(if (compact) 6.dp else 8.dp))

                        Slider(
                            value = sliderFloat,
                            onValueChange = { newFloat ->
                                sliderFloat = newFloat
                                val rounded = newFloat.roundToInt().coerceIn(1, maxManualLevel)
                                if (rounded != savedManualLevel) {
                                    savedManualLevel = rounded
                                    onHuaweiAncLevelChange?.invoke(rounded)
                                }
                            },
                            onValueChangeFinished = {
                                val rounded = sliderFloat.roundToInt().coerceIn(1, maxManualLevel)
                                sliderFloat = rounded.toFloat()
                                if (rounded != savedManualLevel) {
                                    savedManualLevel = rounded
                                    onHuaweiAncLevelChange?.invoke(rounded)
                                }
                            },
                            valueRange = 1f..maxManualLevel.toFloat(),
                            steps = if (maxManualLevel > 2) maxManualLevel - 2 else 0,
                            showKeyPoints = true,
                            keyPoints = (1..maxManualLevel).map { it.toFloat() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else if (isAdaptiveSelected) {
                    SwitchPreference(
                        title = stringResource(R.string.soundcore_environment_detection),
                        summary = stringResource(R.string.soundcore_environment_detection_summary),
                        checked = envDetection,
                        insideMargin = PaddingValues(
                            start = horizontalPadding,
                            end = horizontalPadding,
                            top = subControlTopPadding,
                            bottom = subControlBottomPadding,
                        ),
                        onCheckedChange = { target ->
                            envDetection = target
                            (context.applicationContext ?: context).sendIdentitySharingBroadcast(
                                Intent(HuaweiPodsAction.ACTION_SOUNDCORE_ENVIRONMENT_DETECTION_SET).apply {
                                    setPackage("com.android.bluetooth")
                                    putExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_ENVIRONMENT_DETECTION, target)
                                    addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                                },
                            )
                        },
                    )
                } else if (isTransparencySelected) {
                    val isFull = transMode == 0
                    val isVocal = transMode == 1
                    val transVerticalPadding = if (isPopup) (if (compact) 10.dp else 12.dp) else 0.dp

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        RadioButtonPreference(
                            title = stringResource(R.string.soundcore_transparency_full),
                            selected = isFull,
                            insideMargin = PaddingValues(
                                horizontal = horizontalPadding,
                                vertical = transVerticalPadding,
                            ),
                            onClick = {
                                transMode = 0
                                (context.applicationContext ?: context).sendIdentitySharingBroadcast(
                                    Intent(HuaweiPodsAction.ACTION_SOUNDCORE_TRANSPARENCY_MODE_SET).apply {
                                        setPackage("com.android.bluetooth")
                                        putExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_TRANSPARENCY_MODE, 0)
                                        addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                                    },
                                )
                            },
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = horizontalPadding),
                        )
                        RadioButtonPreference(
                            title = stringResource(R.string.soundcore_transparency_vocal),
                            selected = isVocal,
                            insideMargin = PaddingValues(
                                horizontal = horizontalPadding,
                                vertical = transVerticalPadding,
                            ),
                            onClick = {
                                transMode = 1
                                (context.applicationContext ?: context).sendIdentitySharingBroadcast(
                                    Intent(HuaweiPodsAction.ACTION_SOUNDCORE_TRANSPARENCY_MODE_SET).apply {
                                        setPackage("com.android.bluetooth")
                                        putExtra(HuaweiPodsAction.EXTRA_SOUNDCORE_TRANSPARENCY_MODE, 1)
                                        addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                                    },
                                )
                            },
                        )
                    }
                }
            }

            if (isPopup) {
                Card(
                    colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.secondaryVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = if (compact) 8.dp else 10.dp),
                ) {
                    subControlContent()
                }
            } else {
                subControlContent()
            }
        }
    }
}

@Composable
private fun AncRoundButton(
    iconRes: Int,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val primary = MiuixTheme.colorScheme.primary
    val circleSize = if (compact) 44.dp else 56.dp
    val iconSize = if (compact) 22.dp else 26.dp

    Column(
        modifier = modifier
            .pressable(interactionSource = interactionSource, indication = SinkFeedback())
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(circleSize)
                .background(
                    color = if (selected) primary else MiuixTheme.colorScheme.secondary,
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = label,
                tint = if (selected) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface,
                modifier = Modifier.size(iconSize),
            )
        }
        Spacer(modifier = Modifier.height(if (compact) 4.dp else 6.dp))
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote2,
            color = if (selected) primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}

@Composable
private fun HuaweiAncSubModeSelector(
    title: String,
    values: List<Pair<Int, String>>,
    selectedValue: Int,
    onValueChange: (Int) -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = if (compact) MiuixTheme.textStyles.headline2 else MiuixTheme.textStyles.headline1,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onBackground,
            modifier = Modifier.padding(horizontal = if (compact) 10.dp else 14.dp),
        )
        values.chunked(2).forEachIndexed { rowIndex, rowValues ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = if (compact) 8.dp else 12.dp,
                        end = if (compact) 8.dp else 12.dp,
                        top = if (rowIndex == 0) 4.dp else 6.dp,
                    ),
                horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
            ) {
                rowValues.forEach { (value, label) ->
                    HuaweiAncChoice(
                        label = label,
                        selected = selectedValue == value,
                        onClick = { onValueChange(value) },
                        compact = compact,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun HuaweiAncChoice(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val primary = MiuixTheme.colorScheme.primary
    Box(
        modifier = modifier
            .background(
                color = if (selected) primary else MiuixTheme.colorScheme.secondary,
                shape = RoundedCornerShape(if (compact) 9.dp else 11.dp),
            )
            .pressable(interactionSource = interactionSource, indication = SinkFeedback())
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(
                horizontal = if (compact) 6.dp else 10.dp,
                vertical = if (compact) 8.dp else 10.dp,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2,
            fontWeight = FontWeight.Normal,
            color = if (selected) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun HuaweiAncSimpleHeader(
    enabled: Boolean,
    onToggle: () -> Unit,
    compact: Boolean
) {
    val interactionSource = remember { MutableInteractionSource() }
    val primary = MiuixTheme.colorScheme.primary
    val trackColor = if (enabled) primary else MiuixTheme.colorScheme.secondary
    val thumbOffset = if (enabled) 22.dp else 2.dp

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = if (compact) 10.dp else 14.dp, vertical = if (compact) 2.dp else 4.dp)
            .pressable(interactionSource = interactionSource, indication = SinkFeedback())
            .clickable(interactionSource = interactionSource, indication = null, onClick = onToggle),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.noise_cancellation_title),
            style = if (compact) MiuixTheme.textStyles.headline2 else MiuixTheme.textStyles.headline1,
            fontWeight = FontWeight.SemiBold,
            color = MiuixTheme.colorScheme.onBackground,
            modifier = Modifier.weight(1f)
        )
        Box(
            modifier = Modifier
                .size(width = 46.dp, height = 26.dp)
                .background(trackColor, RoundedCornerShape(13.dp))
                .padding(2.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Box(
                modifier = Modifier
                    .padding(start = thumbOffset)
                    .size(22.dp)
                    .background(MiuixTheme.colorScheme.onPrimary, RoundedCornerShape(11.dp))
            )
        }
    }
}
@Composable
private fun HuaweiAncLevelDial(
    level: Int,
    onLevelChange: (Int) -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier
) {
    val primary = MiuixTheme.colorScheme.primary
    val tickColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val diskColor = MiuixTheme.colorScheme.secondary
    val ringColor = MiuixTheme.colorScheme.outline
    val dialSize = if (compact) 116.dp else 188.dp
    var displayedLevel by remember { mutableIntStateOf(level.coerceIn(0, HUAWEI_ANC_LEVEL_LAST)) }
    var sentLevel by remember { mutableIntStateOf(level.coerceIn(0, HUAWEI_ANC_LEVEL_LAST)) }

    LaunchedEffect(level) {
        val safeLevel = level.coerceIn(0, HUAWEI_ANC_LEVEL_LAST)
        displayedLevel = safeLevel
        sentLevel = safeLevel
    }

    fun updateLevel(nextLevel: Int) {
        val safeLevel = nextLevel.coerceIn(0, HUAWEI_ANC_LEVEL_LAST)
        displayedLevel = safeLevel
        if (safeLevel != sentLevel) {
            sentLevel = safeLevel
            onLevelChange(safeLevel)
        }
    }

    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        ComposeCanvas(
            modifier = Modifier
                .size(dialSize)
                .pointerInput(onLevelChange) {
                    detectTapGestures { position ->
                        updateLevel(position.toHuaweiAncLevel(size.width.toFloat(), size.height.toFloat()))
                    }
                }
                .pointerInput(onLevelChange) {
                    detectDragGestures(
                        onDragStart = { position ->
                            updateLevel(position.toHuaweiAncLevel(size.width.toFloat(), size.height.toFloat()))
                        },
                        onDrag = { change, _ ->
                            updateLevel(change.position.toHuaweiAncLevel(size.width.toFloat(), size.height.toFloat()))
                        }
                    )
                }
        ) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val radius = min(size.width, size.height) * 0.34f
            val outerTickRadius = radius + 19.dp.toPx()
            val innerTickRadius = radius + 8.dp.toPx()
            val selectedTick = displayedLevel.toDialTick()

            drawCircle(
                color = diskColor,
                radius = radius * 1.08f,
                center = center
            )
            drawCircle(
                color = ringColor,
                radius = radius,
                center = center,
                style = Stroke(width = 1.5.dp.toPx())
            )
            drawCircle(
                color = ringColor,
                radius = radius * 0.72f,
                center = center,
                style = Stroke(width = 1.dp.toPx())
            )

            repeat(HUAWEI_ANC_DIAL_TICKS) { tick ->
                val major = tick % HUAWEI_ANC_TICKS_PER_LEVEL == 0
                val highlighted = circularDistance(tick, selectedTick, HUAWEI_ANC_DIAL_TICKS) <= 2
                val angle = Math.toRadians(tick * HUAWEI_ANC_DIAL_TICK_DEGREES.toDouble())
                val start = center.pointOnCircle(if (major) innerTickRadius - 3.dp.toPx() else innerTickRadius, angle)
                val end = center.pointOnCircle(outerTickRadius, angle)
                drawLine(
                    color = if (highlighted) primary else tickColor,
                    start = start,
                    end = end,
                    strokeWidth = if (highlighted) 2.dp.toPx() else 1.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            val knobAngle = Math.toRadians(displayedLevel.toDialDegrees().toDouble())
            val knobCenter = center.pointOnCircle(radius * 0.86f, knobAngle)
            val knobRadius = if (compact) 9.dp.toPx() else 15.dp.toPx()
            drawCircle(
                color = diskColor,
                radius = knobRadius * 1.35f,
                center = knobCenter
            )
            drawCircle(
                color = primary,
                radius = knobRadius,
                center = knobCenter
            )
        }
    }
}
private const val HUAWEI_ANC_LEVEL_LAST = 8
private const val HUAWEI_ANC_DIAL_TICKS = 72
private const val HUAWEI_ANC_TICKS_PER_LEVEL = 8
private const val HUAWEI_ANC_DIAL_TICK_DEGREES = 5f
private const val HUAWEI_ANC_DIAL_START_DEGREES = 70f

private fun Int.toDialDegrees(): Float = HUAWEI_ANC_DIAL_START_DEGREES + (this * 360f / (HUAWEI_ANC_LEVEL_LAST + 1))

private fun Int.toDialTick(): Int = ((toDialDegrees() / HUAWEI_ANC_DIAL_TICK_DEGREES).roundToInt()) % HUAWEI_ANC_DIAL_TICKS

private fun Offset.toHuaweiAncLevel(width: Float, height: Float): Int {
    val dx = x - width / 2f
    val dy = y - height / 2f
    val degrees = ((atan2(dy, dx) * 180f / PI.toFloat()) + 360f) % 360f
    val normalized = (degrees - HUAWEI_ANC_DIAL_START_DEGREES + 360f) % 360f
    return ((normalized / (360f / (HUAWEI_ANC_LEVEL_LAST + 1))).roundToInt()) % (HUAWEI_ANC_LEVEL_LAST + 1)
}
private fun Offset.pointOnCircle(radius: Float, radians: Double): Offset {
    return Offset(
        x = x + cos(radians).toFloat() * radius,
        y = y + sin(radians).toFloat() * radius
    )
}

private fun circularDistance(a: Int, b: Int, modulo: Int): Int {
    val distance = abs(a - b)
    return min(distance, modulo - distance)
}
