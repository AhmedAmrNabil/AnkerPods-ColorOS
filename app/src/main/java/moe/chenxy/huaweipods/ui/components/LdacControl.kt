package moe.chenxy.huaweipods.ui.components

import androidx.compose.runtime.Composable
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.supportsLdac
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction

@Composable
fun LdacControl(address: String, route: HuaweiDeviceRoute) {
    if (!route.supportsLdac) return
    SoundcoreFlagSwitch(
        address = address,
        titleRes = R.string.soundcore_ldac,
        summaryRes = R.string.soundcore_ldac_summary,
        prefKeyPrefix = "soundcore_ldac_",
        setAction = HuaweiPodsAction.ACTION_SOUNDCORE_LDAC_SET,
        refreshAction = HuaweiPodsAction.ACTION_SOUNDCORE_LDAC_REFRESH,
        changedAction = HuaweiPodsAction.ACTION_SOUNDCORE_LDAC_CHANGED,
        enabledExtra = HuaweiPodsAction.EXTRA_SOUNDCORE_LDAC_ENABLED,
        writeSuccessExtra = HuaweiPodsAction.EXTRA_SOUNDCORE_LDAC_WRITE_SUCCESS,
    )
}
