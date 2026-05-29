package com.protvguide.player

import android.app.PictureInPictureParams
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay

class PlayerActivity : ComponentActivity() {

    private var isClosingPlayer = false

    // Mutable state so Compose reacts when a new stream arrives via onNewIntent
    private val currentStreamUrl = mutableStateOf("")
    private val currentTitle = mutableStateOf("")
    private val currentProviderId = mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        loadFromIntent(intent)

        setContent {
            val streamUrl by currentStreamUrl
            val title by currentTitle
            val providerId by currentProviderId

            PlayerScreen(
                streamUrl = streamUrl,
                title = title,
                onBack = {
                    isClosingPlayer = true
                    finish()
                },
                onBrowseChannels = {
                    isClosingPlayer = true
                    val browseIntent = Intent("com.protvguide.app.BROWSE_CHANNELS").apply {
                        setPackage("com.protvguide.app")
                        putExtra("provider_id", providerId)
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        )
                    }
                    startActivity(browseIntent)
                    finish()
                },
                onPip = { enterPip() }
            )
        }
    }

    // Called when a new stream is requested while player is already running (e.g. from PiP)
    // Instead of launching a new PlayerActivity, the existing one receives the new stream
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        loadFromIntent(intent)
        // Exit PiP if active so user sees the new stream full screen
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setPictureInPictureParams(
                    PictureInPictureParams.Builder().setAutoEnterEnabled(false).build()
                )
            }
        }
    }

    private fun loadFromIntent(intent: Intent) {
        currentStreamUrl.value = intent.getStringExtra("stream_url") ?: ""
        currentTitle.value = intent.getStringExtra("title") ?: "PTG Player"
        currentProviderId.value = intent.getStringExtra("provider_id") ?: ""
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            enterPictureInPictureMode(params)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!isClosingPlayer && !isFinishing) {
            enterPip()
        }
    }
}

@Composable
fun PlayerScreen(
    streamUrl: String,
    title: String,
    onBack: () -> Unit,
    onBrowseChannels: () -> Unit,
    onPip: () -> Unit
) {
    BackHandler { onBack() }

    val context = LocalContext.current

    var isError by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf("") }
    var isBuffering by remember { mutableStateOf(true) }
    var bufferSeconds by remember { mutableStateOf(0) }
    var showSlowWarning by remember { mutableStateOf(false) }
    var retryCount by remember { mutableStateOf(0) }
    var lastError by remember { mutableStateOf("") }
    val maxSilentRetries = 3

    val exoPlayer = remember {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000,   // min buffer before playback starts
                120_000,  // max buffer to keep in memory
                2_500,    // min to resume after rebuffer
                5_000     // min to resume after seek
            )
            .build()

        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)  // increased from 20s — live streams can stall briefly
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(
                mapOf("User-Agent" to "ExoPlayer/2.0 (Linux; Android)")
            )

        ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .setBandwidthMeter(DefaultBandwidthMeter.getSingletonInstance(context))
            .build()
            .apply {
                if (streamUrl.isNotBlank()) {
                    val mediaSource = HlsMediaSource.Factory(httpDataSourceFactory)
                        .setAllowChunklessPreparation(true)
                        .createMediaSource(MediaItem.fromUri(streamUrl))
                    setMediaSource(mediaSource)
                    prepare()
                    playWhenReady = true
                    videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
                }

                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        when (state) {
                            Player.STATE_BUFFERING -> isBuffering = true
                            Player.STATE_READY -> {
                                isBuffering = false
                                isError = false
                                errorMessage = ""
                                bufferSeconds = 0
                                showSlowWarning = false
                                retryCount = 0
                            }
                            else -> isBuffering = false
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        isBuffering = false
                        lastError = "E${error.errorCode} retry$retryCount"
                        if (retryCount < maxSilentRetries) {
                            // Silent retry — user sees nothing, player just retries
                            retryCount++
                            android.util.Log.d("PTGPlayer", "Silent retry $retryCount/$maxSilentRetries: ${error.message}")
                            prepare()
                            playWhenReady = true
                        } else {
                            // All retries exhausted — show error screen
                            isError = true
                            errorMessage = when (error.errorCode) {
                                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ->
                                    "Network connection failed."
                                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                                    "Stream timed out."
                                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                                    "Stream unavailable."
                                else -> "Could not load stream."
                            }
                            val failIntent = Intent("com.protvguide.app.STREAM_FAILED").apply {
                                setPackage("com.protvguide.app")
                            }
                            context.sendBroadcast(failIntent)
                        }
                    }
                })
            }
    }

    // When streamUrl changes (new stream via onNewIntent), reload the player
    LaunchedEffect(streamUrl) {
        if (streamUrl.isNotBlank()) {
            isError = false
            isBuffering = true
            bufferSeconds = 0
            showSlowWarning = false
            retryCount = 0
            val httpDataSourceFactory = DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(30_000)
                .setAllowCrossProtocolRedirects(true)
                .setDefaultRequestProperties(mapOf("User-Agent" to "ExoPlayer/2.0 (Linux; Android)"))
            val mediaSource = HlsMediaSource.Factory(httpDataSourceFactory)
                .setAllowChunklessPreparation(true)
                .createMediaSource(MediaItem.fromUri(streamUrl))
            exoPlayer.setMediaSource(mediaSource)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
        }
    }

    // Buffer timeout — slow warning at 20s, error at 45s (more tolerant than before)
    LaunchedEffect(isBuffering) {
        if (isBuffering) {
            bufferSeconds = 0
            showSlowWarning = false
            while (isBuffering) {
                delay(1000)
                bufferSeconds++
                if (bufferSeconds >= 20) showSlowWarning = true
                if (bufferSeconds >= 45) {
                    isError = true
                    errorMessage = "Stream is taking too long to load."
                    break
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { exoPlayer.release() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (streamUrl.isBlank()) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("No stream available", color = Color.White, fontSize = 18.sp)
                Spacer(modifier = Modifier.height(24.dp))
                Button(
                    onClick = onBack,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE53935))
                ) { Text("Go Back") }
            }
        } else {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = exoPlayer
                        useController = true
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
                        setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    }
                },
                modifier = Modifier.fillMaxSize()
            )

            // ── Buffering overlay ─────────────────────────────────────────────
            if (isBuffering && !isError) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.6f)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(
                            color = Color(0xFFE53935),
                            modifier = Modifier.size(48.dp),
                            strokeWidth = 3.dp
                        )
                        Text(
                            "Loading stream...",
                            color = Color.White.copy(alpha = 0.9f),
                            fontSize = 14.sp
                        )
                        if (showSlowWarning) {
                            Text(
                                "Taking longer than usual...",
                                color = Color(0xFFFFB74D),
                                fontSize = 12.sp
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            OutlinedButton(
                                onClick = onBrowseChannels,
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("Browse Instead", color = Color.White, fontSize = 12.sp)
                            }
                        }
                        // Debug info — shows retry count and last error code on screen
                        // Remove before production release
                        if (retryCount > 0 || lastError.isNotBlank()) {
                            Text(
                                "buf:${bufferSeconds}s retries:$retryCount ${lastError}",
                                color = Color.White.copy(alpha = 0.4f),
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }

            // ── Error overlay ─────────────────────────────────────────────────
            if (isError) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.85f)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        modifier = Modifier
                            .background(Color(0xFF1A1A1A), shape = RoundedCornerShape(16.dp))
                            .padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Stream Unavailable", color = Color.White, fontSize = 18.sp)
                        Text(errorMessage, color = Color(0xFF888888), fontSize = 13.sp)
                        Spacer(modifier = Modifier.height(4.dp))
                        Button(
                            onClick = {
                                isError = false
                                isBuffering = true
                                retryCount = 0
                                bufferSeconds = 0
                                showSlowWarning = false
                                exoPlayer.prepare()
                                exoPlayer.play()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE53935)),
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        ) { Text("Try Again") }

                        OutlinedButton(
                            onClick = onBrowseChannels,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        ) { Text("Browse Instead", color = Color.White) }
                    }
                }
            }

            // ── Top controls ──────────────────────────────────────────────────
            if (!isError) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                        .align(Alignment.TopStart),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        title,
                        color = Color.White.copy(alpha = 0.8f),
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IconButton(onClick = onPip) {
                            Text("⧉", color = Color.White, fontSize = 16.sp)
                        }
                        IconButton(onClick = onBack) {
                            Text("✕", color = Color.White, fontSize = 16.sp)
                        }
                    }
                }
            }
        }
    }
}