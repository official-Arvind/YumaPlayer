/*
 * YumaPlayer (2026) | Original work by MuwMix / GPL-3.0 License
 */

@file:Suppress("UnstableApi")

package re.muwmix.yuma.ui.player.video

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.ConnectivityManager
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import re.muwmix.yuma.R
import re.muwmix.yuma.constants.LowDataModeKey
import re.muwmix.yuma.constants.PlayerStreamClient
import re.muwmix.yuma.constants.PlayerStreamClientKey
import re.muwmix.yuma.constants.VideoQuality
import re.muwmix.yuma.constants.VideoResizeMode
import re.muwmix.yuma.ui.player.player_0.buttons.PlayerAction
import re.muwmix.yuma.ui.theme.yumaClickable
import re.muwmix.yuma.utils.rememberEnumPreference
import re.muwmix.yuma.utils.rememberPreference
import re.muwmix.yuma.utils.resolver.ResolvedYouTubeVideo
import re.muwmix.yuma.utils.resolver.YouTubeVideoStreamResolver
import timber.log.Timber
import java.util.concurrent.TimeUnit
import kotlin.math.abs

private const val VideoSyncDriftThresholdMs = 250L
private const val VideoSyncPollIntervalMs = 400L

private val SharedVideoOkHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
}

private sealed interface VideoLoadState {
    data object Loading : VideoLoadState
    data class Ready(val video: ResolvedYouTubeVideo) : VideoLoadState
    data class Error(val message: String?) : VideoLoadState
}

@Composable
internal fun YouTubeVideoPlayer(
    videoId: String,
    isPlaying: Boolean,
    playbackProgress: StateFlow<Long>,
    videoQuality: VideoQuality,
    resizeMode: VideoResizeMode,
    keepScreenOn: Boolean,
    isVisible: Boolean,
    onSwitchToSong: () -> Unit,
    onAction: (PlayerAction) -> Unit,
    modifier: Modifier = Modifier,
    isFullscreen: Boolean = false,
    onToggleFullscreen: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val localView = LocalView.current

    val (preferredStreamClient) = rememberEnumPreference(
        PlayerStreamClientKey,
        defaultValue = PlayerStreamClient.ANDROID_VR,
    )
    val (lowDataMode) = rememberPreference(LowDataModeKey, defaultValue = false)

    var retryToken by remember(videoId) { mutableIntStateOf(0) }
    var loadState by remember(videoId, videoQuality, retryToken) {
        mutableStateOf<VideoLoadState>(VideoLoadState.Loading)
    }
    var isFirstFrameRendered by remember(videoId, videoQuality, retryToken) {
        mutableStateOf(false)
    }
    var isLifecycleResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> isLifecycleResumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> isLifecycleResumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(localView, keepScreenOn, isVisible, isPlaying, isLifecycleResumed) {
        val shouldKeepOn = keepScreenOn && isVisible && isPlaying && isLifecycleResumed
        if (shouldKeepOn) {
            localView.keepScreenOn = true
        }
        onDispose {
            if (shouldKeepOn) {
                localView.keepScreenOn = false
            }
        }
    }

    LaunchedEffect(videoId, videoQuality, preferredStreamClient, lowDataMode, retryToken) {
        if (videoId.isBlank()) {
            loadState = VideoLoadState.Error(null)
            return@LaunchedEffect
        }
        loadState = VideoLoadState.Loading
        isFirstFrameRendered = false
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val result = withContext(Dispatchers.IO) {
            YouTubeVideoStreamResolver.resolveVideoStream(
                videoId = videoId,
                videoQuality = videoQuality,
                connectivityManager = connectivityManager,
                preferredStreamClient = preferredStreamClient,
                isLowDataMode = lowDataMode,
            )
        }
        result.fold(
            onSuccess = { resolved ->
                loadState = VideoLoadState.Ready(resolved)
            },
            onFailure = { err ->
                Timber.tag("YouTubeVideoPlayer").w(err, "Failed to resolve YouTube video for %s", videoId)
                loadState = VideoLoadState.Error(err.message)
            },
        )
    }

    val resolvedVideo = (loadState as? VideoLoadState.Ready)?.video
    val exoPlayer = remember(resolvedVideo?.streamUrl) {
        resolvedVideo?.let { video ->
            val dataSourceFactory = OkHttpDataSource.Factory(SharedVideoOkHttpClient)
                .setUserAgent(video.clientUserAgent)
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(2_000, 30_000, 1_000, 1_500)
                .build()
            ExoPlayer.Builder(context)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
                .setLoadControl(loadControl)
                .build()
                .apply {
                    volume = 0f // Audio is played by MusicService (YouTube Opus) for single-source DSP & background playback
                    setMediaItem(MediaItem.fromUri(video.streamUrl))
                    prepare()
                }
        }
    }

    var activeSurface by remember { mutableStateOf<Surface?>(null) }
    var aspectLayout by remember { mutableStateOf<AspectRatioFrameLayout?>(null) }
    val currentPlayer by rememberUpdatedState(exoPlayer)
    val shouldPlayVideo = isPlaying && isVisible && isLifecycleResumed

    DisposableEffect(exoPlayer) {
        val player = exoPlayer ?: return@DisposableEffect onDispose {}
        var initialSeekDone = false
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                isFirstFrameRendered = true
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                aspectLayout?.let { layout ->
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        val ratio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                        if (ratio.isFinite() && ratio > 0f) {
                            layout.setAspectRatio(ratio)
                        }
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY && !initialSeekDone) {
                    initialSeekDone = true
                    val targetPos = playbackProgress.value.coerceAtLeast(0L)
                    if (targetPos > 200L) {
                        player.seekTo(targetPos)
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Timber.tag("YouTubeVideoPlayer").w(error, "ExoPlayer video decode/stream error for %s", videoId)
                YouTubeVideoStreamResolver.invalidate(videoId)
                loadState = VideoLoadState.Error(error.message)
            }
        }
        player.addListener(listener)
        activeSurface?.takeIf { it.isValid }?.let { player.setVideoSurface(it) }
        onDispose {
            player.removeListener(listener)
            player.clearVideoSurface()
            player.release()
        }
    }

    LaunchedEffect(exoPlayer, shouldPlayVideo) {
        val player = exoPlayer ?: return@LaunchedEffect
        player.playWhenReady = shouldPlayVideo
        if (shouldPlayVideo) {
            val targetPos = playbackProgress.value.coerceAtLeast(0L)
            if (abs(player.currentPosition - targetPos) > VideoSyncDriftThresholdMs) {
                player.seekTo(targetPos)
            }
        }
    }

    LaunchedEffect(exoPlayer, shouldPlayVideo, isFirstFrameRendered) {
        val player = exoPlayer ?: return@LaunchedEffect
        if (!shouldPlayVideo) return@LaunchedEffect
        while (isActive) {
            delay(VideoSyncPollIntervalMs)
            if (player.playbackState == Player.STATE_READY) {
                val masterPos = playbackProgress.value.coerceAtLeast(0L)
                val drift = abs(player.currentPosition - masterPos)
                if (drift > VideoSyncDriftThresholdMs) {
                    player.seekTo(masterPos)
                }
            }
        }
    }

    val mediaResizeMode = remember(resizeMode) {
        when (resizeMode) {
            VideoResizeMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            VideoResizeMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        }
    }

    val videoAlpha by animateFloatAsState(
        targetValue = if (isFirstFrameRendered) 1f else 0f,
        animationSpec = tween(durationMillis = 200),
        label = "ytVideoAlpha",
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        if (exoPlayer != null) {
            AndroidView(
                factory = { ctx ->
                    val container = FrameLayout(ctx).apply {
                        clipChildren = true
                        clipToPadding = true
                    }
                    val aspect = AspectRatioFrameLayout(ctx).apply {
                        this.resizeMode = mediaResizeMode
                    }
                    val texture = TextureView(ctx).apply {
                        isOpaque = false
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                activeSurface?.let { old ->
                                    currentPlayer?.clearVideoSurface(old)
                                    old.release()
                                }
                                val surface = Surface(st)
                                activeSurface = surface
                                currentPlayer?.setVideoSurface(surface)
                            }

                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit

                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                val old = activeSurface
                                activeSurface = null
                                if (old != null) {
                                    currentPlayer?.clearVideoSurface(old)
                                    old.release()
                                }
                                return true
                            }

                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                        }
                    }
                    aspect.addView(
                        texture,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            Gravity.CENTER,
                        ),
                    )
                    container.addView(
                        aspect,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            Gravity.CENTER,
                        ),
                    )
                    aspectLayout = aspect
                    container
                },
                update = {
                    aspectLayout?.resizeMode = mediaResizeMode
                },
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(videoAlpha),
            )
        }

        // Loading indicator while fetching / buffering first frame
        AnimatedVisibility(
            visible = loadState is VideoLoadState.Loading || (loadState is VideoLoadState.Ready && !isFirstFrameRendered),
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(200)),
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.5.dp,
                    color = Color.White,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.video_loading),
                    color = Color.White.copy(alpha = 0.9f),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        // Error overlay with Retry & Switch to Song
        if (loadState is VideoLoadState.Error) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier
                    .padding(16.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black.copy(alpha = 0.72f))
                    .padding(horizontal = 20.dp, vertical = 16.dp),
            ) {
                Text(
                    text = stringResource(R.string.video_unavailable),
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.18f))
                            .yumaClickable(onClick = {
                                YouTubeVideoStreamResolver.invalidate(videoId)
                                retryToken++
                            })
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.video_retry),
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.85f))
                            .yumaClickable(onClick = onSwitchToSong)
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.song_mode),
                            color = MaterialTheme.colorScheme.onPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }

        // Quality + OPUS badge and Fullscreen toggle in top-right
        if (resolvedVideo != null) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.52f))
                        .border(1.dp, Color.White.copy(alpha = 0.14f), CircleShape)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${resolvedVideo.qualityLabel} • ${stringResource(R.string.video_opus_audio_badge)}",
                        color = Color.White.copy(alpha = 0.92f),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }

                if (onToggleFullscreen != null) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.52f))
                            .border(1.dp, Color.White.copy(alpha = 0.14f), CircleShape)
                            .yumaClickable(onClick = onToggleFullscreen),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(
                                id = if (isFullscreen) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen,
                            ),
                            contentDescription = stringResource(
                                id = if (isFullscreen) R.string.video_exit_fullscreen else R.string.video_fullscreen,
                            ),
                            tint = Color.White,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun FullscreenYouTubeVideoDialog(
    videoId: String,
    title: String,
    isPlaying: Boolean,
    playbackProgress: StateFlow<Long>,
    videoQuality: VideoQuality,
    resizeMode: VideoResizeMode,
    keepScreenOn: Boolean,
    onAction: (PlayerAction) -> Unit,
    onSwitchToSong: () -> Unit,
    onDismiss: () -> Unit,
) {
    var showControls by remember { mutableStateOf(true) }

    LaunchedEffect(showControls, isPlaying) {
        if (showControls && isPlaying) {
            delay(3_500)
            showControls = false
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clickable { showControls = !showControls },
        ) {
            YouTubeVideoPlayer(
                videoId = videoId,
                isPlaying = isPlaying,
                playbackProgress = playbackProgress,
                videoQuality = videoQuality,
                resizeMode = resizeMode,
                keepScreenOn = keepScreenOn,
                isVisible = true,
                onSwitchToSong = {
                    onDismiss()
                    onSwitchToSong()
                },
                onAction = onAction,
                isFullscreen = true,
                onToggleFullscreen = onDismiss,
                modifier = Modifier.fillMaxSize(),
            )

            AnimatedVisibility(
                visible = showControls,
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(200)),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    // Top-left title
                    Text(
                        text = title,
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(start = 16.dp, top = 16.dp, end = 120.dp),
                    )

                    // Center transport controls
                    Row(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.55f))
                                .yumaClickable(onClick = { onAction(PlayerAction.SkipPrevious) }),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.skip_previous),
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(62.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.9f))
                                .yumaClickable(onClick = { onAction(PlayerAction.PlayPause) }),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(if (isPlaying) R.drawable.pause else R.drawable.play),
                                contentDescription = null,
                                tint = Color.Black,
                                modifier = Modifier.size(30.dp),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.55f))
                                .yumaClickable(onClick = { onAction(PlayerAction.SkipNext) }),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.skip_next),
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
