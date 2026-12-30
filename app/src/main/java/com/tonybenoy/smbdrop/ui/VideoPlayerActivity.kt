package com.tonybenoy.smbdrop.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.PowerManager
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.PlayerView
import com.tonybenoy.smbdrop.App
import com.tonybenoy.smbdrop.data.Destination
import com.tonybenoy.smbdrop.stream.SmbDataSourceFactory
import kotlin.math.max
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Media3/ExoPlayer video player with Jellyfin-style controls, SMB DataSource and disk cache. */
@UnstableApi
class VideoPlayerActivity : ComponentActivity() {
    private val scope = CoroutineScope(Dispatchers.Main)
    private var playerState = mutableStateOf<ExoPlayer?>(null)
    private var player: ExoPlayer?
        get() = playerState.value
        set(v) { playerState.value = v }
    private var dest: Destination? = null
    private var smbFactory: SmbDataSourceFactory? = null
    private var currentSource: MediaSource? = null
    private var retries = 0
    private var destId = -1L
    private var path = ""
    private var title = ""
    private var profile = 1
    private var orientationLocked = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var currentOrientation = Configuration.ORIENTATION_PORTRAIT

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        destId = intent.getLongExtra("dest_id", -1L)
        path = intent.getStringExtra("path") ?: ""
        title = intent.getStringExtra("title") ?: path.substringAfterLast('/')
        val prefs = getSharedPreferences("video_player", MODE_PRIVATE)
        profile = prefs.getInt("buffer_profile", 1)
        currentOrientation = resources.configuration.orientation
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setNavigationBarColor(AndroidColor.BLACK)
        immersive()
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SMBDrop:Video").apply { acquire() }
        wifiLock = runCatching {
            (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SMBDrop:Video").apply { acquire() }
        }.getOrNull()
        runCatching { startForegroundService(Intent(this, PlaybackKeepAliveService::class.java)) }

        setContent { PlayerScreen() }
        if (destId < 0 || path.isEmpty()) { finish(); return }
        scope.launch {
            val d = withContext(Dispatchers.IO) {
                runCatching { (application as App).db.destinations().get(destId) }.getOrNull()
            }
            if (d == null) {
                Toast.makeText(this@VideoPlayerActivity, "Server not found", Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            dest = d
            startPlayback(0L)
        }
    }

    private fun profileLabel(p: Int) = when (p) {
        0 -> "快速起播（12 MB / 30 秒）"
        2 -> "大缓冲（128 MB / 5 分钟）"
        else -> "均衡（48 MB / 2 分钟）"
    }

    private fun loadControl(): DefaultLoadControl {
        val (minMs, maxMs, bytes) = when (profile) {
            0 -> Triple(8_000, 30_000, 12 * 1024 * 1024)
            2 -> Triple(30_000, 300_000, 128 * 1024 * 1024)
            else -> Triple(15_000, 120_000, 48 * 1024 * 1024)
        }
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(minMs, maxMs, 1_000, 3_000)
            .setTargetBufferBytes(bytes)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
    }

    private fun startPlayback(position: Long) {
        val d = dest ?: return
        val oldFactory = smbFactory
        val upstream = SmbDataSourceFactory(d, path)
        smbFactory = upstream
        val factory = CacheDataSource.Factory()
            .setCache(videoCache())
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val extractors = DefaultExtractorsFactory().apply {
            setConstantBitrateSeekingEnabled(true)
            setConstantBitrateSeekingAlwaysEnabled(true)
        }
        val msf = DefaultMediaSourceFactory(factory, extractors)
        val renderers = DefaultRenderersFactory(this).apply {
            setEnableDecoderFallback(true)
            setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        }
        val selector = DefaultTrackSelector(this).apply {
            setParameters(buildUponParameters().apply {
                setAudioOffloadPreferences(
                    TrackSelectionParameters.AudioOffloadPreferences.DEFAULT.buildUpon()
                        .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
                        .build()
                )
                setAllowInvalidateSelectionsOnRendererCapabilitiesChange(true)
            })
        }
        val src = msf.createMediaSource(MediaItem.fromUri(Uri.parse("smb://${d.id}/" + Uri.encode(path))))
        currentSource = src
        val exo = ExoPlayer.Builder(this)
            .setLoadControl(loadControl())
            .setRenderersFactory(renderers)
            .setTrackSelector(selector)
            .setMediaSourceFactory(msf)
            .build().apply {
                setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
                setMediaSource(src)
                seekTo(position)
                playWhenReady = true
                addListener(object : Player.Listener {
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        android.util.Log.w("SmbVideo", "ExoPlayer error", error)
                        // First retry in-place with Player.retry() (keeps the SMB connection and playback position);
                        // only rebuild the player after repeated failures. Never finish on transient IO errors.
                        val attempt = ++retries
                        if (attempt <= 20) {
                            if (attempt > 2) {
                                Toast.makeText(this@VideoPlayerActivity, "连接中断，正在重连（$attempt）", Toast.LENGTH_SHORT).show()
                            }
                            scope.launch {
                                delay(minOf(500L * attempt, 3_000L))
                                if (isFinishing) return@launch
                                if (attempt <= 4) {
                                    // reconnect SMB share in place without rebuilding the player
                                    runCatching { smbFactory?.reconnect() }
                                    val at = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
                                    runCatching {
                                        player?.let { p ->
                                            currentSource?.let { p.setMediaSource(it) }
                                            p.seekTo(at)
                                            p.playWhenReady = true
                                            p.prepare()
                                        }
                                    }
                                } else {
                                    val at = if (error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
                                        0L else (player?.currentPosition ?: position).coerceAtLeast(0L)
                                    restart(at)
                                }
                            }
                        } else {
                            Toast.makeText(this@VideoPlayerActivity, error.message ?: "Playback failed", Toast.LENGTH_LONG).show()
                        }
                    }
                })
                prepare()
            }
        player?.let { old -> old.release() }
        oldFactory?.close()
        player = exo
    }

    private fun restart(position: Long) {
        player?.let { old -> old.release() }
        player = null
        smbFactory?.close()
        smbFactory = null
        startPlayback(position)
    }

    private fun applyBufferProfile() {
        val pos = player?.currentPosition ?: 0L
        getSharedPreferences("video_player", MODE_PRIVATE).edit().putInt("buffer_profile", profile).apply()
        retries = 0
        restart(pos)
    }

    private fun toggleOrientation() {
        if (orientationLocked) return
        val land = currentOrientation == Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (land) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                               else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    }

    private fun immersive() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        currentOrientation = newConfig.orientation
        immersive()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        smbFactory?.close()
        smbFactory = null
        runCatching { wakeLock?.release() }; wakeLock = null
        runCatching { wifiLock?.release() }; wifiLock = null
        runCatching { stopService(Intent(this, PlaybackKeepAliveService::class.java)) }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        @Volatile private var cache: SimpleCache? = null
        @Synchronized fun videoCache(context: android.content.Context): SimpleCache =
            cache ?: SimpleCache(
                java.io.File(context.cacheDir, "video-cache"),
                LeastRecentlyUsedCacheEvictor(2L shl 30),
                StandaloneDatabaseProvider(context)
            ).also { cache = it }
    }

    private fun videoCache() = videoCache(applicationContext)

    @Composable
    private fun PlayerScreen() {
        val ctx = LocalContext.current
        var controls by remember { mutableStateOf(true) }
        var dialog by remember { mutableStateOf<String?>(null) }
        var pos by remember { mutableLongStateOf(0L) }
        var dur by remember { mutableLongStateOf(0L) }
        var buf by remember { mutableLongStateOf(0L) }
        var playing by remember { mutableStateOf(true) }
        var speed by remember { mutableFloatStateOf(1f) }
        var selectedAudio by remember { mutableIntStateOf(-1) }
        var streamsText by remember { mutableStateOf("") }
        var cacheSpans by remember { mutableStateOf(emptyList<Pair<Long, Long>>()) }
        val cacheKey = "smb://${destId}/" + Uri.encode(path)

        LaunchedEffect(Unit) {
            while (true) {
                val p = player
                if (p != null) {
                    pos = p.currentPosition.coerceAtLeast(0L)
                    dur = if (p.duration == C.TIME_UNSET) 0L else p.duration
                    buf = p.bufferedPosition.coerceAtLeast(0L)
                    playing = p.isPlaying
                    speed = p.playbackParameters.speed
                    if (p.isPlaying && buf > pos + 10_000L && retries > 0) retries = 0
                    if (dur > 0L) {
                        cacheSpans = runCatching {
                            videoCache().getCachedSpans(cacheKey).map { it.position to (it.position + it.length) }
                        }.getOrDefault(emptyList())
                    }
                }
                delay(250L)
            }
        }
        LaunchedEffect(controls, dialog) {
            if (controls && dialog == null) {
                delay(5000L)
                controls = false
            }
        }

        Box(Modifier.fillMaxSize().background(Color.Black)
            .pointerInput(Unit) { detectTapGestures { controls = !controls } }) {
            AndroidView(
                factory = { c -> PlayerView(c).apply { useController = false } },
                update = { it.player = player },
                modifier = Modifier.fillMaxSize()
            )
            if (controls) {
                // Top bar: back + title, matching the reference player.
                Row(
                    Modifier.fillMaxWidth().background(Color(0xCC000000))
                        .statusBarsPadding().padding(horizontal = 4.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton({ finish() }) {
                        Icon(Icons.Rounded.ArrowBack, null, tint = Color.White, modifier = Modifier.size(26.dp))
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(title, color = Color.White, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                // Center transport controls
                Row(
                    Modifier.align(Alignment.Center).fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton({ player?.seekTo((player?.currentPosition ?: 0L) - 10_000L) }) {
                        Icon(Icons.Rounded.SkipPrevious, null, tint = Color.White, modifier = Modifier.size(36.dp))
                    }
                    Spacer(Modifier.width(36.dp))
                    IconButton({ player?.let { if (it.isPlaying) it.pause() else it.play() } }) {
                        Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null,
                            tint = Color.White, modifier = Modifier.size(44.dp))
                    }
                    Spacer(Modifier.width(36.dp))
                    IconButton({ player?.seekTo((player?.currentPosition ?: 0L) + 10_000L) }) {
                        Icon(Icons.Rounded.SkipNext, null, tint = Color.White, modifier = Modifier.size(36.dp))
                    }
                }
                // Bottom controls
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .background(Color(0xCC000000)).navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(fmtTime(pos), color = Color.White, fontSize = 14.sp)
                        Spacer(Modifier.width(10.dp))
                        BufferedSeekBar(
                            position = pos, duration = dur, buffered = buf, cacheSpans = cacheSpans,
                            onSeek = { ms -> player?.seekTo(ms) }, modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(fmtTime(dur), color = Color.White, fontSize = 14.sp)
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        RoundIcon(Icons.Rounded.Lock, "锁定方向") {
                            orientationLocked = !orientationLocked
                            if (orientationLocked) {
                                requestedOrientation = when (currentOrientation) {
                                    Configuration.ORIENTATION_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                                    else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                }
                            } else requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                            Toast.makeText(ctx, if (orientationLocked) "已锁定方向" else "已解锁方向", Toast.LENGTH_SHORT).show()
                        }
                        RoundIcon(Icons.Rounded.MusicNote, "音轨") {
                            selectedAudio = -1
                            dialog = "audio"
                        }
                        RoundIcon(Icons.Rounded.Speed, "倍速") { dialog = "speed" }
                        RoundIcon(Icons.Rounded.Settings, "缓冲与解码") { dialog = "settings" }
                        RoundIcon(Icons.Rounded.Info, "媒体信息") {
                            streamsText = describeStreams(player)
                            dialog = "info"
                        }
                        RoundIcon(
                            if (currentOrientation == Configuration.ORIENTATION_LANDSCAPE)
                                Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                            "切换横竖屏"
                        ) { toggleOrientation() }
                    }
                }
            }
            when (dialog) {
                "speed" -> ChoiceMenu(
                    items = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f).map {
                        "${it}x" to (kotlin.math.abs(speed - it) < 0.01f)
                    },
                    onPick = { idx, _ ->
                        val s = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)[idx]
                        player?.playbackParameters = PlaybackParameters(s)
                        dialog = null
                    }, onDismiss = { dialog = null }
                )
                "audio" -> {
                    val groups = player?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_AUDIO } ?: emptyList()
                    val items = mutableListOf<Pair<String, Boolean>>()
                    groups.forEach { g ->
                        for (i in 0 until g.length) {
                            val f = g.getTrackFormat(i)
                            val lang = f.language ?: "und"
                            val label = "${f.label ?: "AAC"} - $lang"
                            items += label to (g.isTrackSelected(i))
                        }
                    }
                    if (items.isEmpty()) items += "默认" to true
                    ChoiceMenu(items, onPick = { idx, _ ->
                        var n = 0
                        for (g in groups) for (i in 0 until g.length) {
                            if (n++ == idx) {
                                player?.trackSelectionParameters = player!!.trackSelectionParameters
                                    .buildUpon().setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
                            }
                        }
                        dialog = null
                    }, onDismiss = { dialog = null })
                }
                "settings" -> ChoiceMenu(
                    items = listOf(
                        "缓冲：${profileLabel(0)}" to (profile == 0),
                        "缓冲：${profileLabel(1)}" to (profile == 1),
                        "缓冲：${profileLabel(2)}" to (profile == 2)
                    ),
                    onPick = { idx, _ ->
                        if (idx in 0..2) { profile = idx; applyBufferProfile() }
                        dialog = null
                    }, onDismiss = { dialog = null }
                )
                "info" -> AlertDialog(
                    onDismissRequest = { dialog = null },
                    containerColor = Color(0xFF2E2E2E),
                    title = { Text("媒体信息", color = Color.White) },
                    text = { Text(streamsText, color = Color.White, fontSize = 14.sp, lineHeight = 22.sp) },
                    confirmButton = { TextButton({ dialog = null }) { Text("关闭", color = Color(0xFF64B5F6)) } }
                )
            }
        }
    }

    @Composable
    private fun RoundIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, label, tint = Color.White, modifier = Modifier.size(24.dp))
        }
    }

    @Composable
    private fun BufferedSeekBar(
        position: Long, duration: Long, buffered: Long, cacheSpans: List<Pair<Long, Long>>,
        onSeek: (Long) -> Unit, modifier: Modifier
    ) {
        val ratio = duration.coerceAtLeast(1L).toFloat()
        val playedF = (position / ratio).coerceIn(0f, 1f)
        val bufferedF = (buffered / ratio).coerceIn(0f, 1f)
        Box(modifier.height(32.dp)
            .pointerInput(duration) {
                detectTapGestures(onPress = { off ->
                    val x = off.x.coerceIn(0f, size.width.toFloat())
                    onSeek((x / size.width * duration).roundToInt().toLong())
                })
            }
            .pointerInput(duration + 1L) {
                detectHorizontalDragGestures { change, _ ->
                    val x = change.position.x.coerceIn(0f, size.width.toFloat())
                    onSeek((x / size.width * duration).roundToInt().toLong())
                }
            }, contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxWidth().height(28.dp)) {
                val y = size.height / 2
                val o = Offset(0f, y)
                drawLine(Color(0x44FFFFFF), o, Offset(size.width, y), strokeWidth = 4.dp.toPx())
                // Exact disk-cache coverage (persists across sessions and grows at full SMB speed).
                cacheSpans.forEach { (s, e) ->
                    val a = (s / ratio).coerceIn(0f, 1f) * size.width
                    val b = (e / ratio).coerceIn(0f, 1f) * size.width
                    if (b > a) drawLine(Color(0xFF7A7A7A), Offset(a, y), Offset(b, y), strokeWidth = 5.dp.toPx())
                }
                drawLine(Color(0xFFBDBDBD), o, Offset(size.width * bufferedF, y), strokeWidth = 3.dp.toPx())
                drawLine(Color(0xFF2196F3), o, Offset(size.width * playedF, y), strokeWidth = 4.dp.toPx())
                drawCircle(Color(0xFF2196F3), radius = 7.dp.toPx(),
                    center = Offset(size.width * playedF, y))
            }
        }
    }

    @Composable
    private fun ChoiceMenu(items: List<Pair<String, Boolean>>, onPick: (Int, String) -> Unit, onDismiss: () -> Unit) {
        Box(Modifier.fillMaxSize().background(Color(0x55000000)).clickable(onClick = onDismiss),
            contentAlignment = Alignment.BottomCenter) {
            Column(
                Modifier.padding(bottom = 96.dp, start = 120.dp, end = 16.dp)
                    .background(Color(0xFF2E2E2E), RoundedCornerShape(8.dp))
                    .padding(vertical = 8.dp)
            ) {
                items.forEachIndexed { idx, (label, selected) ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onPick(idx, label) }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(label, color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(16.dp))
                        if (selected) {
                            Box(Modifier.size(22.dp).clip(CircleShape)
                                .background(Color(0xFF2196F3), RoundedCornerShape(50))
                                .padding(5.dp).clip(CircleShape).background(Color(0xFF2E2E2E)))
                        } else {
                            Box(Modifier.size(22.dp).clip(CircleShape)
                                .background(Color.Transparent, RoundedCornerShape(50))
                                .border(2.dp, Color(0xFFAAAAAA), CircleShape))
                        }
                    }
                }
            }
        }
    }

    private fun describeStreams(p: ExoPlayer?): String {
        if (p == null) return "正在加载…"
        val sb = StringBuilder()
        sb.append("播放方式：DirectPlay\n\n")
        p.currentTracks.groups.forEach { g ->
            val kind = when (g.type) {
                C.TRACK_TYPE_VIDEO -> "视频流"
                C.TRACK_TYPE_AUDIO -> "音频流"
                C.TRACK_TYPE_TEXT -> "字幕流"
                else -> return@forEach
            }
            for (i in 0 until g.length) {
                val f = g.getTrackFormat(i)
                val bits = if (f.bitrate > 0) "%.2f Mbps".format(f.bitrate / 1_000_000.0) else "未知码率"
                val codec = f.codecs ?: f.sampleMimeType ?: "未知编码"
                val res = if (f.width > 0) "${f.height}p " else ""
                sb.append("$kind：\n- $res$codec ($bits)")
                if (i < g.length - 1) sb.append(" / ")
                sb.append("\n\n")
            }
        }
        return sb.toString().trimEnd()
    }

    private fun fmtTime(ms: Long): String {
        val s = (ms / 1000L).coerceAtLeast(0L)
        return "%02d:%02d".format(s / 3600L * 60 + (s % 3600L) / 60, s % 60)
    }
}
