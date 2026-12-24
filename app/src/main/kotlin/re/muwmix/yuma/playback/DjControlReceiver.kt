/*
 * YumaPlayer (2026) | Original work by MuwMix / GPL-3.0 License
 */

package re.muwmix.yuma.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.datastore.preferences.core.edit
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata as Media3Metadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import re.muwmix.yuma.MainActivity
import re.muwmix.yuma.constants.AutoPlayVideoModeKey
import re.muwmix.yuma.extensions.currentMetadata
import re.muwmix.yuma.innertube.models.WatchEndpoint
import re.muwmix.yuma.models.MediaMetadata
import re.muwmix.yuma.playback.queues.ListQueue
import re.muwmix.yuma.playback.queues.YouTubeQueue
import re.muwmix.yuma.playback.video.YouTubeVideoModeState
import re.muwmix.yuma.utils.dataStore
import java.io.File

/**
 * ADB / External DJ Remote Control API for YumaPlayer.
 *
 * Example ADB usage (works on both Phone and Android TV):
 *   adb shell am broadcast -a re.muwmix.yuma.action.DJ_COMMAND \
 *     -n re.muwmix.yumaplayer/re.muwmix.yuma.playback.DjControlReceiver \
 *     --es cmd play_id --es id tNc2coVC2aw --es mode audio
 *
 * Supported `cmd` values:
 *   play_id     (--es id <videoId> [--es mode audio|video] [--ez fullscreen true|false])
 *   play_queue  (--es ids "id1,id2,..." [--ei index 0] [--es mode audio|video] [--ez fullscreen true|false])
 *   play_query  (--es query "<search text>" [--es mode audio|video] [--ez fullscreen true|false])
 *   play_file   (--es path "/storage/emulated/0/..." [--es title "<optional>"])
 *   set_mode    (--es mode audio|video [--ez fullscreen true|false])
 *   play | pause | toggle | next | prev | stop | like | status
 *   seek        (--el position_ms <ms>)
 */
class DjControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_DJ_COMMAND) return
        val serviceIntent = Intent(context, MusicService::class.java).apply {
            action = ACTION_DJ_COMMAND
            intent.extras?.let { putExtras(it) }
        }
        runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
        }.onFailure { err ->
            Log.e(TAG, "Failed to forward DJ command to MusicService", err)
        }
    }

    companion object {
        const val TAG = "YumaDjApi"
        const val ACTION_DJ_COMMAND = "re.muwmix.yuma.action.DJ_COMMAND"
        const val STATUS_FILE_NAME = "dj_status.json"
    }
}

internal fun MusicService.handleDjCommand(intent: Intent) {
    val cmd = intent.getStringExtra("cmd")?.trim()?.lowercase().orEmpty()
    if (cmd.isBlank()) {
        writeDjStatusSnapshot()
        return
    }

    val mode = intent.getStringExtra("mode")?.trim()?.lowercase()
    val fullscreen = intent.getBooleanExtra("fullscreen", mode == "video")
    val openUi = intent.getBooleanExtra("open_ui", mode == "video")

    Log.i(DjControlReceiver.TAG, "Received DJ command: cmd=$cmd mode=$mode fullscreen=$fullscreen")

    when (cmd) {
        "play_id" -> {
            val id = intent.getStringExtra("id")?.trim().orEmpty()
            if (id.isNotBlank()) {
                applyDjPlaybackMode(mode = mode, songId = id, fullscreen = fullscreen, openUi = openUi)
                playQueue(YouTubeQueue(endpoint = WatchEndpoint(videoId = id)), playWhenReady = true)
            }
        }

        "play_queue" -> {
            val rawIds = intent.getStringExtra("ids")?.trim().orEmpty()
            val ids = rawIds.split(",").map { it.trim() }.filter { it.isNotBlank() }
            val startIndex = intent.getIntExtra("index", 0).coerceIn(0, (ids.size - 1).coerceAtLeast(0))
            if (ids.isNotEmpty()) {
                val firstId = ids[startIndex]
                applyDjPlaybackMode(mode = mode, songId = firstId, fullscreen = fullscreen, openUi = openUi)
                scope.launch {
                    val items = withContext(Dispatchers.IO) {
                        ids.map { vid ->
                            val dbSong = runCatching { database.song(vid).first() }.getOrNull()
                            val title = dbSong?.song?.title ?: vid
                            val artistNames = dbSong?.artists?.joinToString(", ") { it.name }.orEmpty()
                            val meta = MediaMetadata(
                                id = vid,
                                title = title,
                                artists = dbSong?.artists?.map { MediaMetadata.Artist(it.id, it.name) } ?: emptyList(),
                                duration = dbSong?.song?.duration ?: -1,
                                thumbnailUrl = dbSong?.song?.thumbnailUrl,
                            )
                            MediaItem.Builder()
                                .setMediaId(vid)
                                .setUri(vid)
                                .setTag(meta)
                                .setMediaMetadata(
                                    Media3Metadata.Builder()
                                        .setTitle(title)
                                        .setArtist(artistNames)
                                        .setIsPlayable(true)
                                        .setMediaType(Media3Metadata.MEDIA_TYPE_MUSIC)
                                        .build()
                                )
                                .build()
                        }
                    }
                    playQueue(
                        ListQueue(title = "DJ Vee Queue", items = items, startIndex = startIndex),
                        playWhenReady = true,
                    )
                    writeDjStatusSnapshot()
                }
                return
            }
        }

        "play_query" -> {
            val query = intent.getStringExtra("query")?.trim().orEmpty()
            if (query.isNotBlank()) {
                applyDjPlaybackMode(mode = mode, songId = null, fullscreen = fullscreen, openUi = openUi)
                playFromVoiceSearch(query)
            }
        }

        "play_file" -> {
            val path = intent.getStringExtra("path")?.trim().orEmpty()
            if (path.isNotBlank()) {
                applyDjPlaybackMode(mode = mode ?: "audio", songId = null, fullscreen = false, openUi = openUi)
                val file = File(path)
                val uri = Uri.fromFile(file)
                val title = intent.getStringExtra("title")?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension
                val meta = MediaMetadata(
                    id = uri.toString(),
                    title = title,
                    artists = emptyList(),
                    duration = -1,
                )
                val item = MediaItem.Builder()
                    .setMediaId(uri.toString())
                    .setUri(uri)
                    .setTag(meta)
                    .setMediaMetadata(
                        Media3Metadata.Builder()
                            .setTitle(title)
                            .setIsPlayable(true)
                            .setMediaType(Media3Metadata.MEDIA_TYPE_MUSIC)
                            .build()
                    )
                    .build()
                playQueue(ListQueue(title = "DJ Vee Local FLAC", items = listOf(item)), playWhenReady = true)
            }
        }

        "set_mode" -> {
            val currentId = currentMediaMetadata.value?.id ?: player.currentMediaItem?.mediaId
            applyDjPlaybackMode(mode = mode, songId = currentId, fullscreen = fullscreen, openUi = openUi)
        }

        "play" -> {
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }

        "pause" -> player.pause()

        "toggle" -> {
            if (player.isPlaying) {
                player.pause()
            } else {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
            }
        }

        "next" -> {
            if (player.hasNextMediaItem()) {
                player.seekToNext()
                player.prepare()
                player.play()
            }
        }

        "prev", "previous" -> {
            if (player.hasPreviousMediaItem()) {
                player.seekToPrevious()
                player.prepare()
                player.play()
            }
        }

        "seek" -> {
            val pos = intent.getLongExtra("position_ms", -1L)
            if (pos >= 0L) player.seekTo(pos)
        }

        "stop" -> stopAndClearPlayback(clearPersistentState = false)

        "like" -> toggleLike()

        "status" -> { /* snapshot written below */ }
    }

    writeDjStatusSnapshot()
}

private fun MusicService.applyDjPlaybackMode(
    mode: String?,
    songId: String?,
    fullscreen: Boolean,
    openUi: Boolean,
) {
    if (mode == "video" || mode == "audio") {
        val wantVideo = (mode == "video")
        ioScope.launch {
            runCatching {
                dataStore.edit { prefs ->
                    prefs[AutoPlayVideoModeKey] = wantVideo
                }
            }
        }
        scope.launch {
            if (!songId.isNullOrBlank()) {
                YouTubeVideoModeState.clearTrackOverride(songId)
            }
            if (wantVideo && fullscreen) {
                YouTubeVideoModeState.enterFullscreen()
            } else if (!wantVideo) {
                YouTubeVideoModeState.exitFullscreen()
            }
        }
    }
    if (openUi) {
        runCatching {
            val uiIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(uiIntent)
        }
    }
}

internal fun MusicService.writeDjStatusSnapshot() {
    val meta = currentMediaMetadata.value ?: player.currentMetadata
    val audioFmt = (player as? ExoPlayer)?.audioFormat
    val json = JSONObject().apply {
        put("playing", player.isPlaying)
        put("playbackState", player.playbackState)
        put("videoId", meta?.id ?: player.currentMediaItem?.mediaId ?: "")
        put("title", meta?.title ?: player.currentMediaItem?.mediaMetadata?.title?.toString() ?: "")
        put("artist", meta?.artists?.joinToString(", ") { it.name } ?: "")
        put("positionMs", player.currentPosition)
        put("durationMs", player.duration.coerceAtLeast(0L))
        put("mimeType", audioFmt?.sampleMimeType ?: "")
        put("codecs", audioFmt?.codecs ?: "")
        put("sampleRate", audioFmt?.sampleRate ?: 0)
        put("bitrate", audioFmt?.bitrate ?: 0)
        put("isFlac", (audioFmt?.sampleMimeType?.contains("flac", ignoreCase = true) == true))
        put("isFullscreenVideo", YouTubeVideoModeState.isFullscreen)
        put("queueSize", player.mediaItemCount)
        put("currentIndex", player.currentMediaItemIndex)
        put("timestamp", System.currentTimeMillis())
    }
    val payload = json.toString()
    Log.i(DjControlReceiver.TAG, "[YUMA_DJ_STATUS] $payload")
    ioScope.launch {
        runCatching {
            val outDir = getExternalFilesDir(null) ?: filesDir
            File(outDir, DjControlReceiver.STATUS_FILE_NAME).writeText(payload)
        }
    }
}
