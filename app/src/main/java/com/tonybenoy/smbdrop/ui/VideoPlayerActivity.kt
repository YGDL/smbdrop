package com.tonybenoy.smbdrop.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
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
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import com.tonybenoy.smbdrop.App
import com.tonybenoy.smbdrop.stream.SmbDataSourceFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Media3/ExoPlayer video player streaming directly from SMB with disk cache and configurable buffering. */
@UnstableApi
class VideoPlayerActivity : Activity() {
    private val scope = CoroutineScope(Dispatchers.Main)
    private var player: ExoPlayer? = null
    private var view: PlayerView? = null
    private var bufferBtn: TextView? = null
    private var orientBtn: TextView? = null
    private var destId: Long = -1L
    private var path: String = ""
    private var profile = 1   // 0 = fast start, 1 = balanced, 2 = large cache

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        destId = intent.getLongExtra("dest_id", -1L)
        path = intent.getStringExtra("path") ?: ""
        profile = getSharedPreferences("video_player", MODE_PRIVATE).getInt("buffer_profile", 1)
        // Follow system orientation by default; the top-right button switches landscape/portrait explicitly.
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setNavigationBarColor(Color.BLACK)
        immersive()

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val pv = PlayerView(this).apply {
            useController = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        view = pv
        root.addView(pv)
        // Make the buffered (cached/preloaded) range clearly visible as a gray bar in the timeline.
        pv.findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)?.apply {
            setBufferedColor(Color.argb(190, 200, 200, 200))
            setPlayedColor(Color.WHITE)
            setUnplayedColor(Color.argb(80, 255, 255, 255))
        }
        fun makeBtn(): TextView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(13f)
            setBackgroundColor(0xAA000000.toInt())
            setPadding(24, 12, 24, 12)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply { setMargins(0, 32, 32, 0) }
        }
        val btn = makeBtn().apply {
            text = profileLabel(profile)
            setOnClickListener {
                profile = (profile + 1) % 3
                getSharedPreferences("video_player", MODE_PRIVATE).edit().putInt("buffer_profile", profile).apply()
                text = profileLabel(profile)
                val pos = player?.currentPosition ?: 0L
                val playing = player?.isPlaying == true
                releasePlayer()
                startPlayback(pos, playing)
                Toast.makeText(this@VideoPlayerActivity, text, Toast.LENGTH_SHORT).show()
            }
        }
        val ori = makeBtn().apply {
            text = orientationLabel()
            setOnClickListener {
                val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                requestedOrientation = if (land) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                       else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
        }
        bufferBtn = btn
        orientBtn = ori
        bar.addView(btn)
        bar.addView(ori)
        root.addView(bar)
        setContentView(root)
        if (destId < 0 || path.isEmpty()) { finish(); return }

        scope.launch {
            val dest = withContext(Dispatchers.IO) {
                runCatching { (application as App).db.destinations().get(destId) }.getOrNull()
            }
            if (dest == null) {
                Toast.makeText(this@VideoPlayerActivity, "Server not found", Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            cachedDest = dest
            startPlayback(0L, true)
        }
    }

    private fun orientationLabel() =
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) "切换竖屏" else "切换横屏"

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        orientBtn?.text = orientationLabel()
        immersive()
    }

    private fun profileLabel(p: Int) = when (p) {
        0 -> "缓存：快速起播"
        2 -> "缓存：大缓冲"
        else -> "缓存：均衡"
    }

    private fun loadControl(): DefaultLoadControl {
        val (minMs, maxMs, targetBytes) = when (profile) {
            0 -> Triple(8_000, 30_000, 12 * 1024 * 1024)
            2 -> Triple(30_000, 300_000, 128 * 1024 * 1024)
            else -> Triple(15_000, 120_000, 48 * 1024 * 1024)
        }
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(minMs, maxMs, 1_000, 3_000)
            .setTargetBufferBytes(targetBytes)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
    }

    private fun startPlayback(position: Long, play: Boolean) {
        val dest = cachedDest ?: return
        val cache = videoCache()
        val factory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(SmbDataSourceFactory(dest, path))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        // Extractor / renderer / track-selection settings follow Jellyfin's ExoPlayerBackend.kt.
        val extractors = DefaultExtractorsFactory().apply {
            setConstantBitrateSeekingEnabled(true)
            setConstantBitrateSeekingAlwaysEnabled(true)
        }
        val renderers = DefaultRenderersFactory(this).apply {
            setEnableDecoderFallback(true)
            setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        }
        val trackSelector = DefaultTrackSelector(this).apply {
            setParameters(buildUponParameters().apply {
                setAudioOffloadPreferences(
                    TrackSelectionParameters.AudioOffloadPreferences.DEFAULT.buildUpon()
                        .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
                        .build()
                )
                setAllowInvalidateSelectionsOnRendererCapabilitiesChange(true)
            })
        }
        val mediaSourceFactory = DefaultMediaSourceFactory(factory, extractors)
        val source = mediaSourceFactory
            .createMediaSource(MediaItem.fromUri(Uri.parse("smb://${dest.id}/" + Uri.encode(path))))
        val exo = ExoPlayer.Builder(this)
            .setLoadControl(loadControl())
            .setRenderersFactory(renderers)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(mediaSourceFactory)
            .build().apply {
                setMediaSource(source)
                seekTo(position)
                playWhenReady = play
                addListener(object : Player.Listener {
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        android.util.Log.w("SmbVideo", "ExoPlayer error", error)
                        Toast.makeText(this@VideoPlayerActivity, error.message ?: "Playback failed", Toast.LENGTH_LONG).show()
                        finish()
                    }
                })
                prepare()
            }
        player = exo
        view?.player = exo
    }

    private var cachedDest: com.tonybenoy.smbdrop.data.Destination? = null

    private fun releasePlayer() {
        player?.let { p ->
            view?.player = null
            p.release()
        }
        player = null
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

    override fun onDestroy() {
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        releasePlayer()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        @Volatile private var cache: SimpleCache? = null

        @Synchronized fun videoCache(context: android.content.Context): SimpleCache {
            return cache ?: SimpleCache(
                java.io.File(context.cacheDir, "video-cache"),
                LeastRecentlyUsedCacheEvictor(2L shl 30),   // 2 GB LRU disk cache
                StandaloneDatabaseProvider(context)
            ).also { cache = it }
        }
    }

    private fun videoCache() = videoCache(applicationContext)
}
