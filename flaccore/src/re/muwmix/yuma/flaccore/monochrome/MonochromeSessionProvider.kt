/*
 * YumaPlayer (2026) | Modified work by MuwMix / official-Arvind
 * GPL-3.0 License
 */

package re.muwmix.yuma.flaccore.monochrome

interface MonochromeSessionProvider {
    suspend fun getSession(forceRefresh: Boolean = false): String?
    suspend fun invalidateSession()
}
