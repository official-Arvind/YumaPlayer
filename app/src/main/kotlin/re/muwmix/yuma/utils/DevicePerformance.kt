/*
 * YumaPlayer (2026) | Modified work by MuwMix
 * ArchiveTune (2026) | Original work by © Rukamori
 * GPL-3.0 License | Contributors: see git history
 */

package re.muwmix.yuma.utils

import android.app.ActivityManager
import android.content.Context

private const val LOW_RAM_THRESHOLD_BYTES = 2_147_483_648L

fun Context.isLowRamDevice(): Boolean {
    if (isTvDevice()) return true
    val activityManager = applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        ?: return false
    if (activityManager.isLowRamDevice) return true
    val memInfo = ActivityManager.MemoryInfo()
    activityManager.getMemoryInfo(memInfo)
    return memInfo.totalMem in 1L..LOW_RAM_THRESHOLD_BYTES
}
