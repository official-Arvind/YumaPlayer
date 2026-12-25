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
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata as Media3Metadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import re.muwmix.yuma.MainActivity
import re.muwmix.yuma.constants.AutoPlayVideoModeKey
import re.muwmix.yuma.extensions.currentMetadata
import re.muwmix.yuma.innertube.models.WatchEndpoint
import re.muwmix.yuma.models.MediaMetadata
import re.muwmix.yuma.playback.queues.ListQueue
import re.muwmix.yuma.playback.queues.YouTubeQueue
import re.muwmix.yuma.playback.video.YumaVideoModeController
import re.muwmix.yuma.utils.dataStore
import java.io.File

/**
 * Full ADB / External DJ & App Configuration API for YumaPlayer (Phone & Android TV).
 *
 * Invoke directly via:
 *   am start-foreground-service -n re.muwmix.yumaplayer/re.muwmix.yuma.playback.MusicService \
 *     -a re.muwmix.yuma.action.DJ_COMMAND --es cmd <command> [extras...]
 *
 * Commands:
 *   play_id     (--es id <videoId> [--es mode audio|video] [--ez fullscreen true|false] [--ez open_ui true|false])
 *   play_queue  (--es ids "id1,id2,..." [--ei index 0] [--es mode audio|video] [--ez fullscreen true|false])
 *   play_next   (--es id <videoId> | --es ids "id1,id2,...")
 *   add_queue   (--es id <videoId> | --es ids "id1,id2,...")
 *   play_query  (--es query "<text>" [--es mode audio|video] [--ez fullscreen true|false])
 *   play_file   (--es path "/storage/emulated/0/..." [--es title "<opt>"])
 *   skip_to     (--ei index <0-based>)
 *   clear_queue | start_radio | play | pause | toggle | next | prev | stop | like
 *   seek        (--el position_ms <ms>)
 *   shuffle     (--ez enabled true|false)
 *   repeat      (--es mode off|one|all)
 *   set_volume  (--ef level 0.0..1.0 | --ei percent 0..100)
 *   set_speed   (--ef speed 0.5..2.0 [--ef pitch 0.5..2.0])
 *   sleep_timer (--ei minutes <N>; 0 cancels, -1 = end of song)
 *   set_mode    (--es mode audio|video [--ez fullscreen true|false] [--ez open_ui true|false])
 *   set_pref    (--es key "<prefKey>" --es type bool|int|float|long|string --es value "<val>")
 *   get_prefs   (writes dj_prefs.json)
 *   get_queue   (writes dj_queue.json)
 *   status      (writes dj_status.json)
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
        const val PREFS_FILE_NAME = "dj_prefs.json"
        const val QUEUE_FILE_NAME = "dj_queue.json"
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
            val ids = parseDjIds(intent)
            val startIndex = intent.getIntExtra("index", 0).coerceIn(0, (ids.size - 1).coerceAtLeast(0))
            if (ids.isNotEmpty()) {
                applyDjPlaybackMode(mode = mode, songId = ids[startIndex], fullscreen = fullscreen, openUi = openUi)
                scope.launch {
                    val items = buildDjMediaItems(ids)
                    playQueue(
                        ListQueue(title = "DJ Vee Queue", items = items, startIndex = startIndex),
                        playWhenReady = true,
                    )
                    writeDjStatusSnapshot()
                }
                return
            }
        }

        "play_next" -> {
            val ids = parseDjIds(intent)
            if (ids.isNotEmpty()) {
                scope.launch {
                    playNext(buildDjMediaItems(ids))
                    writeDjStatusSnapshot()
                }
                return
            }
        }

        "add_queue" -> {
            val ids = parseDjIds(intent)
            if (ids.isNotEmpty()) {
                scope.launch {
                    addToQueue(buildDjMediaItems(ids))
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

        "skip_to" -> {
            val idx = intent.getIntExtra("index", -1)
            if (idx in 0 until player.mediaItemCount) {
                player.seekToDefaultPosition(idx)
                player.prepare()
                player.play()
            }
        }

        "clear_queue" -> clearQueue()

        "start_radio" -> startRadioSeamlessly()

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

        "shuffle" -> {
            val enabled = intent.getBooleanExtra("enabled", !player.shuffleModeEnabled)
            player.shuffleModeEnabled = enabled
        }

        "repeat" -> {
            val rep = intent.getStringExtra("mode")?.trim()?.lowercase()
            player.repeatMode = when (rep) {
                "one" -> Player.REPEAT_MODE_ONE
                "all" -> Player.REPEAT_MODE_ALL
                else -> Player.REPEAT_MODE_OFF
            }
        }

        "set_volume" -> {
            val pct = intent.getIntExtra("percent", -1)
            val lvl = if (pct in 0..100) pct / 100f else intent.getFloatExtra("level", -1f)
            if (lvl in 0f..1f) player.volume = lvl
        }

        "set_speed" -> {
            val spd = intent.getFloatExtra("speed", 1f).coerceIn(0.25f, 3f)
            val pitch = intent.getFloatExtra("pitch", player.playbackParameters.pitch).coerceIn(0.25f, 3f)
            player.playbackParameters = PlaybackParameters(spd, pitch)
        }

        "sleep_timer" -> {
            val mins = intent.getIntExtra("minutes", 0)
            if (mins == 0) {
                sleepTimer.stop()
            } else {
                sleepTimer.start(mins)
            }
        }

        "set_pref" -> {
            val key = intent.getStringExtra("key")?.trim().orEmpty()
            val type = intent.getStringExtra("type")?.trim()?.lowercase().orEmpty()
            val value = intent.getStringExtra("value")
            if (key.isNotBlank() && value != null) {
                ioScope.launch {
                    runCatching {
                        dataStore.edit { prefs ->
                            when (type) {
                                "bool", "boolean" -> prefs[booleanPreferencesKey(key)] = value.equals("true", ignoreCase = true)
                                "int", "integer" -> value.toIntOrNull()?.let { prefs[intPreferencesKey(key)] = it }
                                "float" -> value.toFloatOrNull()?.let { prefs[floatPreferencesKey(key)] = it }
                                "long" -> value.toLongOrNull()?.let { prefs[longPreferencesKey(key)] = it }
                                else -> prefs[stringPreferencesKey(key)] = value
                            }
                        }
                        Log.i(DjControlReceiver.TAG, "Updated pref $key ($type) = $value")
                    }.onFailure { err ->
                        Log.e(DjControlReceiver.TAG, "Failed set_pref $key", err)
                    }
                }
            }
        }

        "get_prefs" -> {
            ioScope.launch {
                runCatching {
                    val all = dataStore.data.first().asMap()
                    val json = JSONObject()
                    all.forEach { (k, v) -> json.put(k.name, v.toString()) }
                    val payload = json.toString()
                    Log.i(DjControlReceiver.TAG, "[YUMA_DJ_PREFS] $payload")
                    val outDir = getExternalFilesDir(null) ?: filesDir
                    File(outDir, DjControlReceiver.PREFS_FILE_NAME).writeText(payload)
                }
            }
            return
        }

        "get_queue" -> {
            val arr = JSONArray()
            for (i in 0 until player.mediaItemCount) {
                val item = player.getMediaItemAt(i)
                arr.put(
                    JSONObject().apply {
                        put("index", i)
                        put("id", item.mediaId)
                        put("title", item.mediaMetadata.title?.toString() ?: "")
                        put("artist", item.mediaMetadata.artist?.toString() ?: "")
                    }
                )
            }
            val payload = JSONObject().apply {
                put("currentIndex", player.currentMediaItemIndex)
                put("count", player.mediaItemCount)
                put("items", arr)
            }.toString()
            Log.i(DjControlReceiver.TAG, "[YUMA_DJ_QUEUE] $payload")
            ioScope.launch {
                runCatching {
                    val outDir = getExternalFilesDir(null) ?: filesDir
                    File(outDir, DjControlReceiver.QUEUE_FILE_NAME).writeText(payload)
                }
            }
            return
        }

        "stop" -> stopAndClearPlayback(clearPersistentState = false)

        "like" -> toggleLike()

        "status" -> { /* snapshot written below */ }
    }

    writeDjStatusSnapshot()
}

private fun parseDjIds(intent: Intent): List<String> {
    val rawIds = intent.getStringExtra("ids")?.trim().orEmpty()
    if (rawIds.isNotBlank()) {
        return rawIds.split(",").map { it.trim() }.filter { it.isNotBlank() }
    }
    val single = intent.getStringExtra("id")?.trim().orEmpty()
    return if (single.isNotBlank()) listOf(single) else emptyList()
}

private suspend fun MusicService.buildDjMediaItems(ids: List<String>): List<MediaItem> =
    withContext(Dispatchers.IO) {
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
            val meta = currentMediaMetadata.value ?: player.currentMetadata
            val targetId = songId?.takeIf { it.isNotBlank() } ?: meta?.id ?: player.currentMediaItem?.mediaId
            if (!targetId.isNullOrBlank()) {
                videoModeController.setVideoMode(
                    enabled = wantVideo,
                    sourceSongId = targetId,
                    title = meta?.title.orEmpty(),
                    artists = meta?.artists?.map { it.name }.orEmpty(),
                    durationSec = meta?.duration?.takeIf { it > 0 },
                )
            }
            YumaVideoModeController.setFullscreenRequested(wantVideo && fullscreen)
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
        put("isVideoMode", videoModeController.isVideoModeEnabled.value)
        put("isFullscreenVideo", YumaVideoModeController.fullscreenRequested.value)
        put("shuffle", player.shuffleModeEnabled)
        put("repeatMode", player.repeatMode)
        put("volume", player.volume.toDouble())
        put("speed", player.playbackParameters.speed.toDouble())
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
