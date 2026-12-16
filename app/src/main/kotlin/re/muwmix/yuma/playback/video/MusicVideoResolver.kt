/*
 * YumaPlayer (2026) | Adapted from Metrolist (GPL-3.0)
 * https://github.com/MetrolistGroup/Metrolist
 */

package re.muwmix.yuma.playback.video

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import re.muwmix.yuma.innertube.SearchFilter
import re.muwmix.yuma.innertube.YouTube
import re.muwmix.yuma.innertube.musicvideo.CounterpartPositionMap
import timber.log.Timber

data class ResolvedMusicVideoCounterpart(
    val targetVideoId: String,
    val positionMap: CounterpartPositionMap? = null,
    val isAuthoritative: Boolean = false,
)

object MusicVideoResolver {
    private const val TAG = "MusicVideoResolver"
    private const val CACHE_TTL_MS = 6L * 60 * 60 * 1000
    private const val CACHE_MAX_ENTRIES = 200

    private data class CacheEntry(
        val resolved: ResolvedMusicVideoCounterpart,
        val cachedAtMs: Long,
    )

    private val mutex = Mutex()
    private val cache = LinkedHashMap<String, CacheEntry>()
    private val inFlight = mutableMapOf<String, CompletableDeferred<ResolvedMusicVideoCounterpart>>()

    suspend fun resolveMusicVideo(
        songId: String,
        title: String,
        artists: List<String>,
        durationSec: Int?,
    ): ResolvedMusicVideoCounterpart =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val deferred: CompletableDeferred<ResolvedMusicVideoCounterpart>
            val isOwner: Boolean
            mutex.withLock {
                cache[songId]?.takeIf { now - it.cachedAtMs < CACHE_TTL_MS }?.let { return@withContext it.resolved }
                val existing = inFlight[songId]
                if (existing != null) {
                    deferred = existing
                    isOwner = false
                } else {
                    deferred = CompletableDeferred()
                    inFlight[songId] = deferred
                    isOwner = true
                }
            }
            if (!isOwner) return@withContext deferred.await()

            try {
                val resolved = resolveUncoalesced(songId, title, artists, durationSec)
                mutex.withLock {
                    cache[songId] = CacheEntry(resolved, System.currentTimeMillis())
                    while (cache.size > CACHE_MAX_ENTRIES) {
                        cache.remove(cache.keys.first())
                    }
                }
                deferred.complete(resolved)
                resolved
            } catch (e: CancellationException) {
                deferred.cancel(e)
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Counterpart resolution failed for %s; using original videoId", songId)
                val fallback = ResolvedMusicVideoCounterpart(targetVideoId = songId)
                deferred.complete(fallback)
                fallback
            } finally {
                withContext(NonCancellable) {
                    mutex.withLock { if (inFlight[songId] === deferred) inFlight.remove(songId) }
                }
            }
        }

    private suspend fun resolveUncoalesced(
        songId: String,
        title: String,
        artists: List<String>,
        durationSec: Int?,
    ): ResolvedMusicVideoCounterpart {
        // 1. Authoritative YouTube Music /next counterpart (playlistPanelVideoWrapperRenderer + segmentMap)
        val counterpart = YouTube.getMusicVideoCounterpart(songId).getOrNull()
        if (counterpart != null && counterpart.targetVideoId != songId) {
            val type = counterpart.targetMusicVideoType
            val isAcceptable = type == null || type.contains("OMV", ignoreCase = true) || type.contains("LIVE", ignoreCase = true) || type.contains("UGC", ignoreCase = true)
            if (isAcceptable) {
                Timber.tag(TAG).i(
                    "Authoritative counterpart for %s -> %s (type=%s, segments=%d)",
                    songId,
                    counterpart.targetVideoId,
                    type,
                    counterpart.positionMap?.segments?.size ?: 0,
                )
                return ResolvedMusicVideoCounterpart(
                    targetVideoId = counterpart.targetVideoId,
                    positionMap = counterpart.positionMap,
                    isAuthoritative = true,
                )
            }
        }

        // 2. Fallback: YouTube Music VIDEO search + Metrolist MusicVideoMatcher scoring
        if (title.isNotBlank()) {
            val artistPart = artists.map { it.trim() }.filter { it.isNotBlank() }.take(2).joinToString(" ")
            val baseQuery = if (artistPart.isBlank()) title.trim() else "${title.trim()} $artistPart"

            val officialMatch =
                YouTube.search("$baseQuery official video", SearchFilter.FILTER_VIDEO)
                    .getOrNull()
                    ?.items
                    ?.let { MusicVideoMatcher.findBestMatch(title, artists, durationSec, it) }

            val matched =
                officialMatch ?: YouTube.search(baseQuery, SearchFilter.FILTER_VIDEO)
                    .getOrNull()
                    ?.items
                    ?.let { MusicVideoMatcher.findBestMatch(title, artists, durationSec, it) }

            if (matched != null && matched.id != songId) {
                Timber.tag(TAG).i("Heuristic OMV match for %s -> %s (%s)", songId, matched.id, matched.title)
                return ResolvedMusicVideoCounterpart(targetVideoId = matched.id, isAuthoritative = false)
            }
        }

        // 3. Fallback: play the track's own YouTube videoId
        Timber.tag(TAG).d("No separate OMV counterpart for %s; using original videoId", songId)
        return ResolvedMusicVideoCounterpart(targetVideoId = songId, isAuthoritative = false)
    }

    suspend fun clearCache() {
        mutex.withLock { cache.clear() }
    }
}
