package com.alexis.iptvfiretv

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

class MainActivity : AppCompatActivity() {

    // ── Change this URL when moving to production (NAS) ─────────────────────
    private val APP_URL = "http://192.168.1.88:8080"

    private lateinit var webView: WebView
    private lateinit var playerView: PlayerView
    private lateinit var player: ExoPlayer
    private val handler = Handler(Looper.getMainLooper())

    // Track caches — updated on main thread by Player.Listener, read by JavascriptInterface
    @Volatile private var cachedAudioTracks: String = "[]"
    @Volatile private var cachedSubtitleTracks: String = "[]"

    // Pushes currentTime / duration to the HTML app every second while playing
    private val progressUpdater = object : Runnable {
        override fun run() {
            if (player.isPlaying) {
                val pos = player.currentPosition.toDouble() / 1000.0
                val dur = if (player.duration == C.TIME_UNSET) 0.0
                          else player.duration.toDouble() / 1000.0
                webView.post {
                    webView.evaluateJavascript(
                        "if(window._nativeProgress) window._nativeProgress($pos,$dur)", null
                    )
                }
            }
            handler.postDelayed(this, 1000)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Full-screen, keep screen on
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility = (
            android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
            android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        )

        setContentView(R.layout.activity_main)

        // ── ExoPlayer with tunneling enabled for 4K hardware decode ─────────
        val trackSelector = DefaultTrackSelector(this).apply {
            parameters = buildUponParameters()
                .setTunnelingEnabled(true)  // bypasses GPU composition for 4K HDR
                .build()
        }
        player = ExoPlayer.Builder(this)
            .setTrackSelector(trackSelector)
            .build()
        playerView = findViewById(R.id.player_view)
        playerView.player = player

        // Listen for playback state to notify HTML of errors / completion
        player.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                rebuildTrackCaches(tracks)
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                webView.post {
                    webView.evaluateJavascript(
                        "if(window._nativeError) window._nativeError('${error.message}')", null
                    )
                }
            }
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> {
                        // Refresh track cache now that all tracks are fully resolved
                        rebuildTrackCaches(player.currentTracks)
                        webView.post {
                            webView.evaluateJavascript(
                                "if(window._nativeReady) window._nativeReady()", null
                            )
                        }
                    }
                    Player.STATE_ENDED -> webView.post {
                        webView.evaluateJavascript(
                            "if(window._nativeEnded) window._nativeEnded()", null
                        )
                    }
                }
            }
        })

        // ── WebView ──────────────────────────────────────────────────────────
        webView = findViewById(R.id.web_view)
        webView.setBackgroundColor(Color.TRANSPARENT)
        // Calculate initial scale so the 1920px-wide page fits the screen.
        // On high-DPI devices (e.g. 320dpi Fire Stick) the CSS viewport is
        // narrower than 1920px, so we zoom out proportionally.
        val dm = resources.displayMetrics
        val cssWidth = dm.widthPixels / dm.density   // e.g. 1920/2 = 960 on 320dpi
        val scale = (cssWidth / 1920f * 100).toInt().coerceIn(1, 100)
        webView.setInitialScale(scale)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
        }
        webView.addJavascriptInterface(NativeBridge(), "Android")
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: android.webkit.ConsoleMessage): Boolean {
                android.util.Log.d("IPTV_JS", "${msg.messageLevel()} ${msg.message()} (${msg.sourceId()}:${msg.lineNumber()})")
                return true
            }
        }
        webView.loadUrl(APP_URL)

        // Inject Android bridge init once the page DOM is ready.
        // Retries every 500ms until playerOverlay and videoEl exist.
        injectAndroidInit()

        handler.post(progressUpdater)
    }

    // ── Android bridge init — retries until DOM is ready ─────────────────────
    private fun injectAndroidInit() {
        val js = """
            (function() {
                var overlay = document.getElementById('playerOverlay');
                var vid     = document.getElementById('videoEl');
                if (!overlay || !vid || window._androidInitDone) return 'done';

                window._androidInitDone = true;

                // Transparent overlay so ExoPlayer shows through
                overlay.style.background = 'transparent';

                // When player opens: hide browse panel + make body transparent
                // so ExoPlayer shows through the WebView
                new MutationObserver(function() {
                    var active = overlay.classList.contains('active');
                    document.body.style.background = active ? 'transparent' : '';
                    var browse = document.getElementById('browseScreen');
                    if (browse) { browse.style.visibility = active ? 'hidden' : ''; browse.style.display = active ? 'none' : ''; }
                }).observe(overlay, { attributes: true, attributeFilter: ['class'] });

                // Replace <video> with stub — playback goes through Android.playVideo()
                vid.style.visibility = 'hidden';
                vid.style.background = 'transparent';
                var _src = '', _pos = 0, _dur = 0, _paused = false;
                Object.defineProperty(vid, 'src', { configurable: true,
                    get: function()  { return _src; },
                    set: function(u) { _src=u; _pos=0; _dur=0; if(u) Android.playVideo(u); else Android.stopVideo(); }
                });
                Object.defineProperty(vid, 'currentTime', { configurable: true,
                    get: function()  { return _pos; },
                    set: function(t) { _pos=t; Android.seekVideo(Math.round(t*1000)); }
                });
                Object.defineProperty(vid, 'duration',   { configurable: true, get: function() { return _dur; } });
                Object.defineProperty(vid, 'paused',     { configurable: true, get: function() { return _paused; } });
                Object.defineProperty(vid, 'readyState', { configurable: true, get: function() { return 4; } });
                vid.play  = function() { _paused=false; Android.resumeVideo(); return Promise.resolve(); };
                vid.pause = function() { _paused=true;  Android.pauseVideo(); };
                vid.load  = function() {};

                window._nativeProgress = function(p,d) { _pos=p; _dur=d; };
                window._nativeReady    = function() {
                    vid.dispatchEvent(new Event('loadedmetadata'));
                    vid.dispatchEvent(new Event('canplay'));
                    vid.dispatchEvent(new Event('playing'));
                };
                window._nativeEnded = function() { vid.dispatchEvent(new Event('ended')); };
                window._nativeError = function(m) { console.warn('ExoPlayer:',m); };
                return 'done';
            })();
        """.trimIndent()

        webView.postDelayed({
            webView.evaluateJavascript(js) { result ->
                if (result != "\"done\"") {
                    // DOM not ready yet — retry in 500ms
                    injectAndroidInit()
                }
            }
        }, 500)
    }

    // ── Track cache — called on main thread via onTracksChanged ─────────────
    private fun rebuildTrackCaches(tracks: androidx.media3.common.Tracks) {
        val audio = mutableListOf<String>()
        val subs  = mutableListOf<String>()
        for (group in tracks.groups) {
            when (group.type) {
                C.TRACK_TYPE_AUDIO -> {
                    for (i in 0 until group.length) {
                        val fmt  = group.getTrackFormat(i)
                        val lang = fmt.language ?: "und"
                        val lbl  = fmt.label    ?: lang
                        val sel  = group.isTrackSelected(i)
                        audio.add("{\"index\":${audio.size},\"language\":\"$lang\",\"label\":\"$lbl\",\"enabled\":$sel}")
                    }
                }
                C.TRACK_TYPE_TEXT -> {
                    for (i in 0 until group.length) {
                        val fmt  = group.getTrackFormat(i)
                        val lang = fmt.language ?: "und"
                        val lbl  = fmt.label    ?: lang
                        subs.add("{\"index\":${subs.size},\"language\":\"$lang\",\"label\":\"$lbl\"}")
                    }
                }
            }
        }
        cachedAudioTracks    = "[${audio.joinToString(",")}]"
        cachedSubtitleTracks = "[${subs.joinToString(",")}]"
        android.util.Log.d("IPTV_TRACKS", "groups=${tracks.groups.size} audio=${cachedAudioTracks} subs=${cachedSubtitleTracks}")
    }

    // ── Playback controls (called from JS via NativeBridge on main thread) ──

    fun playVideo(url: String) {
        player.setMediaItem(MediaItem.fromUri(url))
        player.prepare()
        player.play()
    }

    fun stopVideo() {
        player.stop()
        player.clearMediaItems()
    }

    fun pauseVideo() {
        player.pause()
    }

    fun resumeVideo() {
        player.play()
    }

    fun seekVideo(posMs: Long) {
        player.seekTo(posMs)
    }

    // ── Back key: dispatch WebOS back keycode (461) into the HTML app ────────
    private var lastBackPress = 0L
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val now = System.currentTimeMillis()
            if (now - lastBackPress < 2000) {
                // Two quick back presses → exit the app
                finish()
                return true
            }
            lastBackPress = now
            webView.evaluateJavascript(
                "document.dispatchEvent(new KeyboardEvent('keydown',{keyCode:461,bubbles:true}))",
                null
            )
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(progressUpdater)
        player.release()
    }

    // Force a cache rebuild on the main thread and return the result.
    // Used by JavascriptInterface methods called from a background thread.
    private fun freshTracks(pick: () -> String): String {
        val latch = java.util.concurrent.CountDownLatch(1)
        runOnUiThread { rebuildTrackCaches(player.currentTracks); latch.countDown() }
        latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        return pick()
    }

    // ── JavaScript → Android bridge ─────────────────────────────────────────
    inner class NativeBridge {

        @JavascriptInterface
        fun isNative(): Boolean = true

        @JavascriptInterface
        fun writeCache(name: String, data: String) {
            try {
                java.io.File(filesDir, "cache_$name").writeText(data)
            } catch(e: Exception) { /* ignore */ }
        }

        @JavascriptInterface
        fun readCache(name: String): String {
            return try {
                val f = java.io.File(filesDir, "cache_$name")
                if (f.exists()) f.readText() else ""
            } catch(e: Exception) { "" }
        }

        @JavascriptInterface
        fun deleteCache(name: String) {
            try { java.io.File(filesDir, "cache_$name").delete() } catch(e: Exception) { }
        }

        // Native HTTP GET — bypasses WebView CORS entirely
        @JavascriptInterface
        fun nativeFetch(url: String): String {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout    = 60_000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            return try {
                conn.inputStream.bufferedReader().readText()
            } catch (e: Exception) {
                throw RuntimeException("nativeFetch failed: ${e.message}")
            } finally {
                conn.disconnect()
            }
        }

        @JavascriptInterface
        fun playVideo(url: String) = runOnUiThread { this@MainActivity.playVideo(url) }

        @JavascriptInterface
        fun stopVideo() = runOnUiThread { this@MainActivity.stopVideo() }

        @JavascriptInterface
        fun pauseVideo() = runOnUiThread { this@MainActivity.pauseVideo() }

        @JavascriptInterface
        fun resumeVideo() = runOnUiThread { this@MainActivity.resumeVideo() }

        @JavascriptInterface
        fun seekVideo(posMs: Long) = runOnUiThread { this@MainActivity.seekVideo(posMs) }

        // Returns JSON array of embedded audio tracks (built on main thread)
        @JavascriptInterface
        fun getAudioTracks(): String = freshTracks { cachedAudioTracks }

        // Select audio track by index (-1 = reset to auto)
        @JavascriptInterface
        fun selectAudioTrack(index: Int) = runOnUiThread {
            val params = player.trackSelectionParameters.buildUpon()
            if (index < 0) {
                params.clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            } else {
                val tg = player.currentTracks
                var trackIdx = 0
                for (group in tg.groups) {
                    if (group.type != C.TRACK_TYPE_AUDIO) continue
                    for (i in 0 until group.length) {
                        if (trackIdx == index) {
                            params.setOverrideForType(
                                androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, i)
                            )
                        }
                        trackIdx++
                    }
                }
            }
            player.trackSelectionParameters = params.build()
        }

        // Returns JSON array of embedded subtitle tracks (built on main thread)
        @JavascriptInterface
        fun getSubtitleTracks(): String = freshTracks { cachedSubtitleTracks }

        // Select embedded subtitle track by index (-1 = disable)
        @JavascriptInterface
        fun selectSubtitleTrack(index: Int) = runOnUiThread {
            val params = player.trackSelectionParameters.buildUpon()
            if (index < 0) {
                params.setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, true)
            } else {
                params.setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, false)
                    .setPreferredTextLanguage(null)
                    .setMaxVideoSizeSd() // no-op, just to get a mutable builder
                val tg = player.currentTracks
                var trackIdx = 0
                for (group in tg.groups) {
                    if (group.type != androidx.media3.common.C.TRACK_TYPE_TEXT) continue
                    for (i in 0 until group.length) {
                        if (trackIdx == index) {
                            params.setOverrideForType(
                                androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, i)
                            )
                        }
                        trackIdx++
                    }
                }
            }
            player.trackSelectionParameters = params.build()
        }
    }
}
