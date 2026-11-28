package moe.chenxy.huaweipods.ui.components

import androidx.compose.runtime.Composable
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.supportsSurroundSound
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction

@Composable
fun SurroundSoundControl(address: String, route: HuaweiDeviceRoute) {
    if (!route.supportsSurroundSound) return
    SoundcoreFlagSwitch(
        address = address,
        titleRes = R.string.soundcore_surround_sound,
        summaryRes = R.string.soundcore_surround_sound_summary,
        prefKeyPrefix = "soundcore_surround_",
        setAction = HuaweiPodsAction.ACTION_SOUNDCORE_SURROUND_SET,
        refreshAction = HuaweiPodsAction.ACTION_SOUNDCORE_SURROUND_REFRESH,
        changedAction = HuaweiPodsAction.ACTION_SOUNDCORE_SURROUND_CHANGED,
        enabledExtra = HuaweiPodsAction.EXTRA_SOUNDCORE_SURROUND_ENABLED,
        writeSuccessExtra = HuaweiPodsAction.EXTRA_SOUNDCORE_SURROUND_WRITE_SUCCESS,
    )
}
