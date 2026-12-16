/*
 * YumaPlayer (2026) | Adapted from Metrolist (GPL-3.0)
 * https://github.com/MetrolistGroup/Metrolist
 */

package re.muwmix.yuma.ui.player.video

import android.graphics.Outline
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewOutlineProvider
import androidx.annotation.OptIn
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import re.muwmix.yuma.R
import re.muwmix.yuma.constants.VideoResizeMode
import re.muwmix.yuma.playback.video.VideoModeState
import re.muwmix.yuma.ui.player.player_0.buttons.PlayerAction
import timber.log.Timber
import kotlin.math.abs

private const val VIDEO_SYNC_DEADBAND_MS = 120L
private const val VIDEO_HARD_SEEK_DRIFT_MS = 4000L
private const val VIDEO_SYNC_POLL_MS = 500L
private const val VIDEO_SEEK_COOLDOWN_MS = 6000L
private const val DEFAULT_VIDEO_ASPECT_RATIO = 16f / 9f

@OptIn(UnstableApi::class)
@Composable
fun YouTubeVideoPlayer(
    videoModeState: VideoModeState,
    coverUrl: String?,
    isPlaying: Boolean,
    playbackProgress: StateFlow<Long>,
    resizeMode: VideoResizeMode,
    keepScreenOn: Boolean,
    isVisible: Boolean,
    onRetry: () -> Unit,
    onSwitchToSong: () -> Unit,
    onAction: (PlayerAction) -> Unit,
    onToggleFullscreen: (() -> Unit)? = null,
    cornerRadius: Dp = 16.dp,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current

    val activeStream = videoModeState as? VideoModeState.Active
    var hasFirstFrame by remember(activeStream?.streamUrl) { mutableStateOf(false) }
    var videoPlaybackState by remember(activeStream?.streamUrl) { mutableIntStateOf(Player.STATE_IDLE) }
    var videoAspectRatio by remember(activeStream?.streamUrl) {
        mutableStateOf(
            activeStream?.let {
                if (it.width > 0 && it.height > 0) it.width.toFloat() / it.height.toFloat() else null
            },
        )
    }
    var playbackError by remember(activeStream?.streamUrl) { mutableStateOf<String?>(null) }
    var playerView by remember { mutableStateOf<PlayerView?>(null) }

    val videoPlayer =
        remember(context) {
            val loadControl =
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(15_000, 30_000, 500, 1_000)
                    .build()
            ExoPlayer.Builder(context)
                .setLoadControl(loadControl)
                .build()
                .apply {
                    volume = 0f
                    repeatMode = Player.REPEAT_MODE_OFF
                    setSeekParameters(SeekParameters.CLOSEST_SYNC)
                }
        }

    DisposableEffect(videoPlayer, lifecycleOwner) {
        val listener =
            object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    hasFirstFrame = true
                    playbackError = null
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    videoPlaybackState = playbackState
                    if (playbackState == Player.STATE_READY) {
                        playbackError = null
                    }
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        val ar = (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height
                        if (ar.isFinite() && ar > 0f) videoAspectRatio = ar
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    Timber.tag("YouTubeVideoPlayer").w(error, "Video ExoPlayer error")
                    hasFirstFrame = false
                    playbackError = error.localizedMessage ?: "Video playback error"
                }
            }
        val lifecycleObserver =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> {
                        if (isVisible) playerView?.player = videoPlayer
                    }

                    Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> {
                        videoPlayer.pause()
                        playerView?.player = null
                    }

                    else -> Unit
                }
            }
        videoPlayer.addListener(listener)
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            videoPlayer.removeListener(listener)
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            playerView?.player = null
            videoPlayer.release()
        }
    }

    LaunchedEffect(activeStream?.streamUrl) {
        val url = activeStream?.streamUrl
        if (url.isNullOrBlank()) {
            videoPlayer.stop()
            videoPlayer.clearMediaItems()
            hasFirstFrame = false
            return@LaunchedEffect
        }
        hasFirstFrame = false
        videoPlaybackState = Player.STATE_BUFFERING
        playbackError = null
        val httpFactory =
            DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .apply {
                    val ua = activeStream.clientUserAgent
                    if (ua.isNotBlank()) setUserAgent(ua)
                }
        val mediaSource = DefaultMediaSourceFactory(httpFactory).createMediaSource(MediaItem.fromUri(url))
        videoPlayer.setMediaSource(mediaSource)
        videoPlayer.prepare()
        val masterPos = playbackProgress.value.coerceAtLeast(0L)
        if (masterPos > 0L) videoPlayer.seekTo(masterPos)
        videoPlayer.playWhenReady = isPlaying && isVisible
    }

    LaunchedEffect(isPlaying, isVisible, activeStream?.streamUrl) {
        if (activeStream == null) return@LaunchedEffect
        if (!isVisible) {
            videoPlayer.pause()
            return@LaunchedEffect
        }
        var lastSeekAtMs = 0L
        var lastSpeed = 1.0f
        while (true) {
            val masterPos = playbackProgress.value.coerceAtLeast(0L)
            val videoPos = videoPlayer.currentPosition.coerceAtLeast(0L)
            val driftMs = masterPos - videoPos
            val absDrift = abs(driftMs)
            val nowMs = SystemClock.elapsedRealtime()

            if (videoPlayer.playWhenReady != isPlaying) {
                videoPlayer.playWhenReady = isPlaying
            }

            if (isPlaying && videoPlayer.playbackState == Player.STATE_READY) {
                if (absDrift > VIDEO_HARD_SEEK_DRIFT_MS && (nowMs - lastSeekAtMs) >= VIDEO_SEEK_COOLDOWN_MS) {
                    if (lastSpeed != 1.0f) {
                        videoPlayer.setPlaybackSpeed(1.0f)
                        lastSpeed = 1.0f
                    }
                    videoPlayer.seekTo(masterPos)
                    lastSeekAtMs = nowMs
                } else {
                    val targetSpeed =
                        if (absDrift <= VIDEO_SYNC_DEADBAND_MS) {
                            1.0f
                        } else {
                            (1.0f + (driftMs / 2500f).coerceIn(-0.12f, 0.12f))
                        }
                    if (abs(targetSpeed - lastSpeed) >= 0.01f) {
                        videoPlayer.setPlaybackSpeed(targetSpeed)
                        lastSpeed = targetSpeed
                    }
                }
            } else if (!isPlaying && lastSpeed != 1.0f) {
                videoPlayer.setPlaybackSpeed(1.0f)
                lastSpeed = 1.0f
            }
            delay(VIDEO_SYNC_POLL_MS)
        }
    }

    val outlineProvider =
        remember(cornerRadius, density) {
            RoundedCornerOutlineProvider(with(density) { cornerRadius.toPx() })
        }
    val targetResizeMode =
        when (resizeMode) {
            VideoResizeMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            VideoResizeMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        }
    val isVideoReady = activeStream != null && (hasFirstFrame || videoPlaybackState == Player.STATE_READY)
    val videoAlpha by animateFloatAsState(
        targetValue = if (isVideoReady) 1f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "musicVideoFade",
    )
    val shape = RoundedCornerShape(cornerRadius)

    Box(
        modifier =
            modifier
                .clip(shape)
                .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        if (activeStream != null) {
            Box(
                modifier =
                    Modifier
                        .then(
                            if (resizeMode == VideoResizeMode.FIT) {
                                Modifier
                                    .wrapContentSize()
                                    .aspectRatio(videoAspectRatio ?: DEFAULT_VIDEO_ASPECT_RATIO)
                            } else {
                                Modifier.fillMaxSize()
                            },
                        ).clip(shape),
            ) {
                AndroidView(
                    factory = { ctx ->
                        (LayoutInflater.from(ctx).inflate(R.layout.music_video_player_view, null, false) as PlayerView).also {
                            playerView = it
                        }
                    },
                    update = { view ->
                        view.keepScreenOn = keepScreenOn && isPlaying && isVisible
                        if (view.resizeMode != targetResizeMode) {
                            view.resizeMode = targetResizeMode
                        }
                        if (view.outlineProvider !== outlineProvider) {
                            view.outlineProvider = outlineProvider
                            view.clipToOutline = true
                            view.invalidateOutline()
                        }
                        val attachPlayer =
                            videoPlayer.takeIf {
                                isVisible && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                            }
                        if (view.player !== attachPlayer) {
                            view.player = attachPlayer
                        }
                    },
                    onRelease = { view ->
                        view.player = null
                        if (playerView === view) playerView = null
                    },
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .clip(shape),
                )
            }
        }

        if (videoAlpha < 1f && !coverUrl.isNullOrBlank()) {
            AsyncImage(
                model = coverUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .alpha(1f - videoAlpha),
            )
        }

        if (videoModeState is VideoModeState.Resolving || (activeStream != null && !isVideoReady && playbackError == null)) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.35f)),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.primary,
                    strokeWidth = 2.5.dp,
                    modifier = Modifier.size(32.dp),
                )
            }
        }

        val errorMsg = (videoModeState as? VideoModeState.Error)?.message ?: playbackError
        if (errorMsg != null) {
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = stringResource(R.string.video_unavailable),
                    color = Color.White,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.clickable(onClick = onRetry),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = stringResource(R.string.video_retry),
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = Color.White.copy(alpha = 0.16f),
                        modifier = Modifier.clickable(onClick = onSwitchToSong),
                    ) {
                        Text(
                            text = stringResource(R.string.song_mode),
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }

        if (isVideoReady) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Color.Black.copy(alpha = 0.55f),
                modifier =
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp),
            ) {
                Text(
                    text = "${activeStream.qualityLabel} · OPUS",
                    color = Color.White.copy(alpha = 0.92f),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                )
            }

            if (onToggleFullscreen != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color.Black.copy(alpha = 0.55f),
                    modifier =
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(10.dp)
                            .clickable(onClick = onToggleFullscreen),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Fullscreen,
                        contentDescription = stringResource(R.string.video_fullscreen),
                        tint = Color.White,
                        modifier = Modifier.padding(6.dp).size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
fun FullscreenYouTubeVideoDialog(
    videoModeState: VideoModeState,
    coverUrl: String?,
    title: String,
    isPlaying: Boolean,
    playbackProgress: StateFlow<Long>,
    resizeMode: VideoResizeMode,
    keepScreenOn: Boolean,
    onRetry: () -> Unit,
    onAction: (PlayerAction) -> Unit,
    onSwitchToSong: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(Color.Black),
        ) {
            YouTubeVideoPlayer(
                videoModeState = videoModeState,
                coverUrl = coverUrl,
                isPlaying = isPlaying,
                playbackProgress = playbackProgress,
                resizeMode = resizeMode,
                keepScreenOn = keepScreenOn,
                isVisible = true,
                onRetry = onRetry,
                onSwitchToSong = {
                    onDismiss()
                    onSwitchToSong()
                },
                onAction = onAction,
                onToggleFullscreen = null,
                cornerRadius = 0.dp,
                modifier = Modifier.fillMaxSize(),
            )

            Row(
                modifier =
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(horizontal = 16.dp, vertical = 28.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.video_exit_fullscreen),
                        tint = Color.White,
                    )
                }
                Text(
                    text = title,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                )
            }

            Row(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 32.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { onAction(PlayerAction.SkipPrevious) }) {
                    Icon(Icons.Rounded.SkipPrevious, contentDescription = null, tint = Color.White, modifier = Modifier.size(32.dp))
                }
                IconButton(onClick = { onAction(PlayerAction.PlayPause) }) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(40.dp),
                    )
                }
                IconButton(onClick = { onAction(PlayerAction.Next) }) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = null, tint = Color.White, modifier = Modifier.size(32.dp))
                }
            }
        }
    }
}

private class RoundedCornerOutlineProvider(
    private val radiusPx: Float,
) : ViewOutlineProvider() {
    override fun getOutline(view: View, outline: Outline) {
        outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
    }
}
