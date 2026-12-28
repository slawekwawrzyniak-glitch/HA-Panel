package io.github.chochb.hapanel

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.io.File

/**
 * ab 3.4.6 (HP-153): Video-Ebene des Schoners für die Quelle „Ambient“ – ruhige Loops von Pixabay, die HA ausliefert.
 * Ein Player (Hardware-Decoder, stumm, Endlosschleife) auf einer TextureView (überblendbar, wie object-fit: cover).
 * Dateien landen im Gerätepuffer (300 MB, älteste fliegen raus), damit Wiederholungen nicht erneut übers WLAN laufen.
 */
@OptIn(UnstableApi::class)
class AmbientVideo(ctx: Context) : FrameLayout(ctx), TextureView.SurfaceTextureListener {
    private val tv = TextureView(ctx)
    private var player: ExoPlayer? = null
    private var surface: Surface? = null
    private var pending: String? = null
    private var vw = 0
    private var vh = 0

    /** erstes Bild des aktuellen Videos ist gezeichnet */
    var onReady: (() -> Unit)? = null
    var onError: (() -> Unit)? = null
    /** Schoner-Inhalt verdeckt das Video ganz (z. B. Musik-Schoner mit deckendem Hintergrund) – dann ruht der Decoder. */
    var hiddenBy: (() -> Boolean)? = null
    private var held = false
    private var hidden = false
    private val watch = object : Runnable {
        override fun run() {
            val h = hiddenBy?.invoke() == true
            if (h != hidden) { hidden = h; apply() }
            if (isAttachedToWindow) postDelayed(this, 1000L)
        }
    }

    init {
        addView(tv, LayoutParams(-1, -1))
        tv.surfaceTextureListener = this
        alpha = 0f
    }

    fun play(url: String) {
        val s = surface
        if (s == null) { pending = url; return }
        start(url, s)
    }

    private fun start(url: String, s: Surface) {
        try {
            val p = player ?: ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(dataSource(context))).build().also { m ->
                m.volume = 0f
                m.repeatMode = Player.REPEAT_MODE_ONE
                m.setVideoSurface(s)
                m.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() { onReady?.invoke() }
                    override fun onVideoSizeChanged(size: VideoSize) { vw = size.width; vh = size.height; fit() }
                    override fun onPlayerError(error: PlaybackException) {
                        AppLog.add("Bildschirmschoner: Video ${error.errorCodeName}")
                        onError?.invoke()
                    }
                })
                player = m
            }
            p.setMediaItem(MediaItem.fromUri(Images.abs(url)))
            p.playWhenReady = !held && !hidden
            p.prepare()
        } catch (e: Exception) {
            AppLog.add("Bildschirmschoner: Video ${e.javaClass.simpleName} ${e.message}")
            onError?.invoke()
        }
    }

    /** Aktuelles Videobild (halbe Größe) – liegt beim Wechsel als Standbild darunter, damit weich überblendet wird. */
    fun snapshot(): Bitmap? = if (tv.isAvailable && alpha > 0f && width > 0) runCatching { tv.getBitmap(maxOf(1, width / 2), maxOf(1, height / 2)) }.getOrNull() else null

    /** Pause durch den Nutzer (Tippen auf den Schoner) */
    fun pause() { held = true; apply() }
    fun resume() { held = false; apply() }
    private fun apply() { player?.playWhenReady = !held && !hidden }
    fun stop() { pending = null; player?.stop() }

    fun release() {
        pending = null
        player?.let { runCatching { it.clearVideoSurface(); it.release() } }
        player = null
    }

    /** Wie object-fit: cover: mittig skalieren, Ränder abschneiden. */
    private fun fit() {
        val w = tv.width.toFloat(); val h = tv.height.toFloat()
        if (vw <= 0 || vh <= 0 || w <= 0f || h <= 0f) return
        val scale = maxOf(w / vw, h / vh)
        tv.setTransform(Matrix().apply { setScale(vw * scale / w, vh * scale / h, w / 2, h / 2) })
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        val s = Surface(st)
        surface = s
        player?.setVideoSurface(s)
        pending?.let { pending = null; start(it, s) }
        fit()
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = fit()

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        release()
        surface?.release(); surface = null
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    override fun onAttachedToWindow() { super.onAttachedToWindow(); removeCallbacks(watch); post(watch) }

    override fun onDetachedFromWindow() { removeCallbacks(watch); release(); super.onDetachedFromWindow() }

    companion object {
        private const val CACHE_BYTES = 300L * 1024 * 1024
        private var cache: SimpleCache? = null

        @Synchronized
        private fun cache(ctx: Context): SimpleCache = cache ?: SimpleCache(File(ctx.applicationContext.cacheDir, "ambient"),
            LeastRecentlyUsedCacheEvictor(CACHE_BYTES), StandaloneDatabaseProvider(ctx.applicationContext)).also { cache = it }

        /** HA-Anmeldung je Anfrage frisch (Zugangstoken gelten 30 min), Puffer vor dem Netz. */
        private fun dataSource(ctx: Context): DataSource.Factory {
            val http = DefaultHttpDataSource.Factory().setUserAgent("HA-Panel").setConnectTimeoutMs(15_000).setReadTimeoutMs(30_000)
            val auth = ResolvingDataSource.Factory(http) { spec ->
                val own = Images.baseUrl.isNotEmpty() && spec.uri.toString().startsWith(Images.baseUrl.trimEnd('/'))
                val t = if (own) (runCatching { Images.tokenSource?.invoke(false) }.getOrNull()?.ifEmpty { null } ?: Images.token) else ""
                if (t.isEmpty()) spec else spec.withAdditionalHeaders(mapOf("Authorization" to "Bearer $t"))
            }
            return CacheDataSource.Factory().setCache(cache(ctx)).setUpstreamDataSourceFactory(auth)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        }
    }
}
