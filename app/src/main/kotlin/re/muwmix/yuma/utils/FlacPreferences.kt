/*
 * YumaPlayer (2026) | Modified work by MuwMix / official-Arvind
 * GPL-3.0 License | Contributors: see git history
 */

package re.muwmix.yuma.utils

import androidx.compose.runtime.Composable
import re.muwmix.yuma.constants.EnableMonochromeKey
import re.muwmix.yuma.constants.EnableQobuzKey
import re.muwmix.yuma.constants.QobuzAppIdKey
import re.muwmix.yuma.constants.QobuzAppSecretKey
import re.muwmix.yuma.constants.QobuzUserAuthTokenKey

@Composable
fun rememberCanDownloadFlac(): Boolean {
    val (enableMonochrome) = rememberPreference(EnableMonochromeKey, true)
    val (enableQobuz) = rememberPreference(EnableQobuzKey, true)
    val (qobuzAppId) = rememberPreference(QobuzAppIdKey, "")
    val (qobuzAppSecret) = rememberPreference(QobuzAppSecretKey, "")
    val (qobuzUserAuthToken) = rememberPreference(QobuzUserAuthTokenKey, "")

    val hasQobuz =
        enableQobuz &&
            qobuzAppId.isNotBlank() &&
            qobuzAppSecret.isNotBlank() &&
            qobuzUserAuthToken.isNotBlank()

    return enableMonochrome || hasQobuz
}
