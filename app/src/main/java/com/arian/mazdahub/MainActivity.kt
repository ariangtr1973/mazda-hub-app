package com.arian.mazdahub

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.media.audiofx.Visualizer
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader

/**
 * Mazda Hub: shows the bundled hub page full screen and can act as the tablet's home screen.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private val assetHost = "appassets.androidplatform.net"
    private val main = Handler(Looper.getMainLooper())
    // v0.82b: shared by every copy of the hub screen, so a recreated hub cancels the old copy's start-up instead of running a second one beside it
    private var runId: Int
        get() = runIdShared
        set(v) { runIdShared = v }
    private var netCb: ConnectivityManager.NetworkCallback? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // v1.20: never two hubs in memory (one opened by its icon or by the car, one as the home screen): the older one goes
        live?.let { if (it !== this) { Ops.log(this, "[hub] closed a second copy of the hub"); try { it.finishAndRemoveTask() } catch (e: Exception) { } } }
        loadFloat()
        // v0.91: once, make Metrolist the music app (it can still be changed in the music picker).
        try {
            val p = Ops.prefs(this)
            if (!p.getBoolean("metro_default", false)) {
                packageManager.getPackageInfo(Ops.METRO, 0)
                p.edit().putString("music_pkg", Ops.METRO).putBoolean("metro_default", true).apply()
            }
        } catch (e: Exception) { }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val loader = WebViewAssetLoader.Builder()
            .setDomain(assetHost)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web = WebView(this)
        // v1.19: Android dropped the hub's page while another app was open; then the hub came back black for seconds
        if (Build.VERSION.SDK_INT >= 26) web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        web.setBackgroundColor(Color.BLACK)
        setContentView(web)
        goImmersive()
        houseHandler.postDelayed(houseTick, 25_000)

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        web.addJavascriptInterface(Bridge(), "HubNative")

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val u = request.url
                if (u.host == "tile.openstreetmap.org") return mapTile(u.toString())
                return loader.shouldInterceptRequest(u)
            }

            // Links in the hub (Open app, etc.) open outside the hub, so a service's own app can take them.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == assetHost) return false
                try {
                    val intent = if (url.scheme == "intent") {
                        Intent.parseUri(url.toString(), Intent.URI_INTENT_SCHEME)
                    } else {
                        Intent(Intent.ACTION_VIEW, url)
                    }
                    intent.addCategory(Intent.CATEGORY_BROWSABLE)
                    intent.flags = intent.flags or Intent.FLAG_ACTIVITY_NEW_TASK
                    startActivity(intent)
                } catch (e: ActivityNotFoundException) {
                    // No app can open this link
                } catch (e: Exception) {
                    // Ignore malformed links
                }
                return true
            }
        }

        // Lets the hub's "Add songs" button open the file picker.
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    startActivityForResult(params.createIntent(), REQ_FILE)
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    callback.onReceiveValue(null)
                    false
                }
            }
        }

        if (savedInstanceState == null) {
            web.loadUrl("https://$assetHost/assets/index.html")
        } else {
            web.restoreState(savedInstanceState)
        }
        live = this
        // v0.82b: only a fresh launch starts the car start-up; a hub that Android rebuilt keeps the old launch's "auto" flag and used to start a second run
        if (savedInstanceState == null && intent?.getBooleanExtra("auto", false) == true) { intent?.removeExtra("auto"); autoStart() }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.getBooleanExtra("auto", false) == true) { intent.removeExtra("auto"); autoStart() }
        // Home button = same as the X: close any hub screen that is open and put Maps back on its pane
        else if (intent?.hasCategory(Intent.CATEGORY_HOME) == true && SystemClock.elapsedRealtime() > ignoreHomeUntil) {
            ev("Home pressed")
            if (freeOk()) askPageForMaps(900L)
            pushJs("document.querySelectorAll('.picker.open').forEach(function(p){p.classList.remove('open')})")
            if (sheetOpen) { sheetOpen = false; if (tuckedPkg.isEmpty() && floatPkg.isNotEmpty()) tuckedPkg = floatPkg; restoreMaps() }
            else main.postDelayed({ try { if (!asking) recoverMaps() } catch (e: Exception) { } }, 900)
        }
    }

    // ---------------- car auto start: wait for internet, open the music app, press play ----------------
    fun pushJs(code: String) { runOnUiThread { try { web.evaluateJavascript("try{" + code + "}catch(e){}", null) } catch (e: Exception) { } } }

    // ---- live spectrum for the visualizer (needs the microphone permission; nothing is recorded) ----
    private var viz: Visualizer? = null
    private val waveNow = FloatArray(48)
    private var waveTaken = true; private var waveFresh = false; private var waveWall = 0L
    @Volatile private var waveShown = 0
    @Volatile private var waveLag = ""

    /**
     * v1.26: in step with the song. The old way got a sample 20 times a second, each one stretched by Android to the same loudness
     * (so hits hardly stood out), and samples queued up when the tablet was busy. Now the hub asks for the sound itself about 45 times a second,
     * keeps its real loudness, and the page takes the newest sample itself at the moment it draws: nothing is ever queued.
     */
    private fun startViz() {
        if (viz != null || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val v: Visualizer
        try {
            v = Visualizer(0)
            v.captureSize = Visualizer.getCaptureSizeRange()[1].coerceAtMost(1024)
            v.scalingMode = Visualizer.SCALING_MODE_AS_PLAYED
            v.enabled = true
            viz = v
        } catch (e: Exception) { viz = null; return }
        Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
            val nb = 48
            val fft = ByteArray(v.captureSize); val half = fft.size / 2; val m = FloatArray(nb)
            val lo = IntArray(nb) { Math.max(1, (Math.pow(it / nb.toDouble(), 2.0) * (half * 0.55)).toInt()) }
            val hi = IntArray(nb) { Math.max(lo[it] + 1, (Math.pow((it + 1) / nb.toDouble(), 2.0) * (half * 0.55)).toInt()) }
            var ref = 12f; var faint = 0; var last = SystemClock.uptimeMillis()
            var polls = 0; var rawTop = 0f; var statAt = last; var stats = 0
            while (viz === v) {
                try {
                    val t0 = SystemClock.uptimeMillis(); val wall = System.currentTimeMillis()
                    if (v.getFft(fft) != Visualizer.SUCCESS) { Thread.sleep(60); continue }
                    polls++
                    var top = 0f
                    for (i in 0 until nb) {
                        var x = 0f; var k = lo[i]
                        while (k < hi[i] && 2 * k + 1 < fft.size) { val re = fft[2 * k].toFloat(); val im = fft[2 * k + 1].toFloat(); x = Math.max(x, re * re + im * im); k++ }
                        m[i] = Math.sqrt(x.toDouble()).toFloat(); if (m[i] > top) top = m[i]
                    }
                    if (top > rawTop) rawTop = top
                    ref = Math.max(Math.max(4f, top), ref * (1f - 0.06f * (t0 - last) / 1000f)); last = t0
                    // turned down so far that the real loudness has no detail left: let Android stretch it after all
                    if (top > 0f && ref < 7f) { if (++faint == 150) try { v.scalingMode = Visualizer.SCALING_MODE_NORMALIZED } catch (e: Exception) { } } else if (faint < 150) faint = 0
                    synchronized(waveNow) {      // hits between two pictures are kept, not lost
                        if (waveTaken) { waveNow.fill(0f); waveTaken = false; waveWall = wall }
                        for (i in 0 until nb) { val q = Math.sqrt((m[i] / ref).toDouble()).toFloat(); if (q > waveNow[i]) waveNow[i] = q }
                        waveFresh = true
                    }
                    if (t0 - statAt > 8000) {
                        if (stats < 4 && rawTop > 0f) { stats++
                            val out = try { (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).getDevices(2).joinToString("/") { it.type.toString() } } catch (e: Exception) { "?" }
                            Ops.log(this, "[wave] " + polls * 1000L / (t0 - statAt) + " samples/s, " + waveShown * 1000L / (t0 - statAt) + " shown/s, delay " + waveLag + ", loudest " + rawTop.toInt() + ", out " + out + (if (faint >= 150) ", stretched" else "")) }
                        polls = 0; waveShown = 0; rawTop = 0f; statAt = t0
                    }
                    Thread.sleep(Math.max(4L, 22L - (SystemClock.uptimeMillis() - t0)))
                } catch (e: Exception) { if (viz === v) try { Thread.sleep(200) } catch (x: Exception) { } }
            }
        }.start()
    }

    // ---- live location for the hub map ----
    private var lm: LocationManager? = null
    private var locOn = false
    private var gpsAt = 0L
    private val locL = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            if (l.provider == LocationManager.GPS_PROVIDER) gpsAt = SystemClock.elapsedRealtime()
            else if (SystemClock.elapsedRealtime() - gpsAt < 15000) return   // GPS fix is fresher and better
            pushLoc(l)
        }
        @Deprecated("old API") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    private fun pushLoc(l: Location) {
        pushJs("hub.setLoc({lat:" + l.latitude + ",lon:" + l.longitude + ",acc:" + l.accuracy +
            ",bearing:" + (if (l.hasBearing()) l.bearing else -1f) + ",speed:" + (if (l.hasSpeed()) l.speed else 0f) +
            ",prov:'" + l.provider + "'})")
    }

    private fun startLoc() {
        if (locOn || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        try {
            val m = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            lm = m
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (m.isProviderEnabled(p)) m.requestLocationUpdates(p, 1000L, 0f, locL, Looper.getMainLooper())
            }
            for (p in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)) {
                m.getLastKnownLocation(p)?.let { pushLoc(it) }
            }
            locOn = true
        } catch (e: Exception) { locOn = false }
    }

    private fun stopLoc() {
        try { lm?.removeUpdates(locL) } catch (e: Exception) { }
        locOn = false
    }

    private fun stopViz() {
        try { viz?.enabled = false; viz?.release() } catch (e: Exception) { }
        viz = null
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) { startViz(); pushJs("renderSetup()") }
        if (requestCode == REQ_LOC) { startLoc(); pushJs("renderSetup()") }
    }

    private fun js(code: String) { runOnUiThread { web.evaluateJavascript(code, null) } }
    private fun say(msg: String) { js("window.hub&&hub.autoStatus&&hub.autoStatus(" + JSONObject.quote(msg) + ")") }

    fun autoStart(force: Boolean = false) {
        // v0.82b: the car can send its "connected" signal twice; ignore a second start within 90 s instead of running two start-ups
        val nowA = SystemClock.elapsedRealtime()
        if (!force && nowA - autoStartedAt < 90_000) { Ops.log(this, "Car start-up already running (" + ((nowA - autoStartedAt) / 1000) + " s ago), ignoring the second signal"); return }
        autoStartedAt = nowA
        Ops.cancelSleep(this)
        autoStop(quiet = true)
        val id = ++runId
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        js("window.hub&&hub.setAwake&&hub.setAwake(true)")
        say("Car connected. Waiting for the hotspot\u2026")
        rebindListener()
        Ops.log(this, "Waiting for the hotspot / internet. Now-playing listener " + (if (NowPlayingService.inst != null) "connected" else "NOT connected"))
        // Warm-up: the music app needs about 20 s to get going on this tablet, so if the hotspot is not up yet, open it now instead of after the wait.
        try {
            val cm0 = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val up = cm0.getNetworkCapabilities(cm0.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            val w0 = (Ops.prefs(this).getString("music_pkg", "") ?: "").let { if (Ops.ignorable(it)) "" else it }
            // v0.84: no longer opens the music app on top of the hub here (that window switch cost time and folded Maps)
            if (!up && w0.isNotEmpty()) Ops.log(this, "Hotspot not up yet: the music app will be started in the background once it is up")
        } catch (e: Exception) { }
        waitOnline(id, 180_000) {
            if (id != runId) return@waitOnline
            say("Starting music\u2026")
            val want0 = (Ops.prefs(this).getString("music_pkg", "") ?: "").let { if (Ops.ignorable(it)) "" else it }
            if (want0.isEmpty()) { openAndPlay(id); return@waitOnline }
            // v0.84: start the music without leaving the hub (the way a Bluetooth headset's Play button does). Only if that stays silent is the app opened.
            Ops.log(this, "Starting " + want0 + " in the background (the hub stays in front)")
            val t0 = SystemClock.elapsedRealtime()
            var busySince = 0L
            fun bg(n: Int) {
                if (id != runId) return
                val now = SystemClock.elapsedRealtime(); val secs = (now - t0) / 1000
                if (Ops.musicActive(this)) { Ops.log(this, "Music is playing (" + secs + " s, in the background, no window switch)"); say("Playing"); return }
                val svc = NowPlayingService.inst
                val busy = svc?.busy(want0) == true
                if (busy) { if (busySince == 0L) busySince = now } else busySince = 0L
                if (busy && now - busySince < 12_000) { main.postDelayed({ bg(n + 1) }, 1000); return }
                val metro = want0 == Ops.METRO && svc != null
                if (secs >= (if (metro) 30 else 16)) { Ops.log(this, "Background start stayed silent for " + secs + " s (player: " + (svc?.stateInfo(want0) ?: "no listener") + "), opening the app"); openAndPlay(id); return }
                val how = if (metro) when (n) {
                    0 -> { svc!!.metro("play") { it.transportControls.play() }; "asked Metrolist to play" }
                    10 -> { svc!!.metro("shuffle Liked music") { it.transportControls.playFromMediaId(Ops.METRO_SHUFFLE_LIKED, null) }; "nothing yet, shuffling Liked music" }
                    else -> ""
                } else when (n) {
                    0, 6 -> if (svc != null && svc.resume(want0)) "resume where it left off" else { Ops.mediaKeyTo(this, want0, android.view.KeyEvent.KEYCODE_MEDIA_PLAY); "sent Play to the app" }
                    11 -> if (svc != null && svc.playSaved(want0)) "play last track by name" else { Ops.mediaKeyTo(this, want0, android.view.KeyEvent.KEYCODE_MEDIA_PLAY); "sent Play again" }
                    else -> ""
                }
                if (how.isNotEmpty()) Ops.log(this, "Background (" + secs + " s): " + how + " | player: " + (svc?.stateInfo(want0) ?: "no listener"))
                main.postDelayed({ bg(n + 1) }, 1000)
            }
            bg(0)
        }
    }

    /** A manual Play with nothing loaded: resume the last queue, then Liked music, then open the app. */
    private fun playNow() {
        val id = ++runId
        val want = (Ops.prefs(this).getString("music_pkg", "") ?: "").let { if (Ops.ignorable(it)) "" else it }
        val svc = NowPlayingService.inst
        say("Starting music\u2026")
        if (want != Ops.METRO || svc == null) { openAndPlay(id); return }
        svc.metro("play") { it.transportControls.play() }
        main.postDelayed({ if (id == runId && !Ops.musicActive(this) && !svc.busy(want)) svc.metro("shuffle Liked music") { it.transportControls.playFromMediaId(Ops.METRO_SHUFFLE_LIKED, null) } }, 6000)
        main.postDelayed({ if (id == runId) { if (Ops.musicActive(this)) say("Playing") else if (!svc.busy(want)) openAndPlay(id) } }, 18000)
    }

    /** Fallback: open the music app on screen and press play there (what every version before v0.84 always did). */
    private fun openAndPlay(id: Int) {
        run {
            if (id != runId) return
            Ops.log(this, "Opening your music app")
            val prefs = Ops.prefs(this)
            val want = (prefs.getString("music_pkg", "") ?: "").let { if (Ops.ignorable(it)) "" else it }
            var used = if (want.isNotEmpty() && Ops.launchApp(this, want)) want else null
            if (used == null) {
                val alt = Ops.fallbackApp(this, want)
                if (alt != null && Ops.launchApp(this, alt)) {
                    used = alt
                    say("Your chosen app would not open. Using another music app.")
                }
            }
            if (used == null) { Ops.log(this, "No music app could be opened"); say("No music app found. Pick one in the music picker."); return }
            Ops.log(this, "Opened " + used + ", starting music in 1 s")
            val delay = 1000L
            // Keep trying for ~60 s: a freshly opened music app needs a while before it has a player to press play on.
            val usedPkg: String = used
            val startedAt = SystemClock.elapsedRealtime()
            // v0.82: one calm sequence instead of a different command every 1.2 s (on this slow tablet they cancelled each other out,
            // and the early voice search could start a different song). Each step gets 5 s to work before the next one.
            var busySince = 0L      // when the app began loading / playing without sound yet
            var lastActAt = 0L
            var step = 0
            fun attempt(n: Int) {
                if (id != runId) return
                val now = SystemClock.elapsedRealtime()
                val secs = (now - startedAt) / 1000
                if (Ops.musicActive(this)) {
                    bringHubToFront(id); Ops.log(this, "Music is playing (" + secs + " s after opening, step " + step + "). Back to the hub"); say("Playing"); return
                }
                if (secs >= 75) {
                    bringHubToFront(id); Ops.log(this, "Music still silent after 75 s. Players: " + (NowPlayingService.inst?.sessionsInfo() ?: "no listener") + ". Back to the hub"); say("Music app opened. Press play if it is quiet."); return
                }
                val svc = NowPlayingService.inst
                // The app is already loading or starting the song: leave it alone (pressing again would pause it).
                val busy = svc?.busy(usedPkg) == true
                if (busy) { if (busySince == 0L) busySince = now } else busySince = 0L
                if (busy && now - busySince < 12_000) {
                    if (n % 5 == 0) Ops.log(this, "(" + secs + " s) app is starting the music, waiting")
                    main.postDelayed({ attempt(n + 1) }, 1000); return
                }
                if (now - lastActAt >= 5000) {
                    lastActAt = now
                    val s = step++
                    val how = try { when {
                        s == 0 || s == 1 -> if (svc != null && svc.resume(usedPkg)) "resume where it left off" else { Ops.mediaKeyTo(this, usedPkg, android.view.KeyEvent.KEYCODE_MEDIA_PLAY); "no player yet, sent Play to the app" }
                        s == 2 || s == 4 -> { val t = MixService.inst?.tapPlay(usedPkg) ?: ""; if (t.isNotEmpty()) "tapped " + t else if (svc != null && svc.resume(usedPkg)) "nothing to tap, resume" else { Ops.mediaKey(this, android.view.KeyEvent.KEYCODE_MEDIA_PLAY); "nothing to tap, Play key" } }
                        s == 3 -> if (svc != null && svc.playSaved(usedPkg)) "play last track by name" else { Ops.mediaKey(this, android.view.KeyEvent.KEYCODE_MEDIA_PLAY); "no player yet, Play key" }
                        s == 5 -> "asked the app to play music (voice-search request): " + Ops.playFromSearch(this, usedPkg)
                        s % 2 == 0 -> { val t = MixService.inst?.tapPlay(usedPkg) ?: ""; if (t.isEmpty()) "nothing to tap" else "tapped " + t }
                        else -> if (svc != null && svc.resume(usedPkg)) "resume" else { Ops.mediaKey(this, android.view.KeyEvent.KEYCODE_MEDIA_PLAY); "Play key" }
                    } } catch (e: Exception) { "failed: " + e.javaClass.simpleName }
                    Ops.log(this, "Step " + (s + 1) + " (" + secs + " s): " + how + " | player: " + (svc?.stateInfo(usedPkg) ?: "no listener"))
                }
                main.postDelayed({ attempt(n + 1) }, 1000)
            }
            main.postDelayed({ attempt(0) }, delay)
        }
    }

    private var visible = false
    override fun onResume() { super.onResume(); visible = true; leavingAt = 0L; if (MixService.inst?.floating(MAPS) == null) coverPane(); Ops.fixStuckTimeout(this); startViz(); startLoc(); NowPlayingService.inst?.let { pushJs("hub.setNow(" + NowPlayingService.lastNow + ")") } }
    @Volatile var floatPkg = ""
    private var floatRect: android.graphics.Rect? = null
    private val adj = android.graphics.Rect(0, 0, 0, 0)
    private var calib = 0
    private var hubStarted = false
    private val lockHandler = Handler(Looper.getMainLooper())
    private var drift = 0
    private var lastRelaunchAt = 0L
    @Volatile private var paneRect: android.graphics.Rect? = null
    @Volatile private var sheetOpen = false
    private var nudges = 0
    private var gaveUp = false
    private var lastNudgeFrom: android.graphics.Rect? = null
    private val shieldViews = ArrayList<android.view.View>()
    @Volatile private var ringHue = 205
    private var ringView: android.view.View? = null
    @Volatile var calLog = ""

    /** Samsung keeps a handle bar above the window, so the window itself can never start above ~44 px. */
    private var minW = 0
    private var minH = 0   // smallest window Maps accepts on this tablet (learned the first time it refuses to shrink)
    private fun target(r: android.graphics.Rect): android.graphics.Rect {
        val t = android.graphics.Rect(r.left + 7, Math.max(r.top, 24) + 2, r.right - 10, r.bottom - 8)
        // v0.82: never widen Maps past the pane (that covered the clock/weather column). If Maps needs more height than the
        // pane has, grow it UPWARD into the empty space above the map (not below Samsung's handle bar), not down over the buttons.
        if (minH > 0 && t.height() < minH) {
            t.top = Math.max(44, t.bottom - minH)
            if (t.height() < minH) t.bottom = t.top + minH
        }
        return t
    }
    /** Maps sits inside its pane and is nearly as big as it: good enough, do not keep relaunching it for a few pixels. */
    private fun fitsPane(b: android.graphics.Rect, t: android.graphics.Rect): Boolean =
        b.left >= t.left - 8 && b.top >= t.top - 12 && b.right <= t.right + 8 && b.bottom <= t.bottom + 8 && b.width() >= t.width() * 0.8 && b.height() >= t.height() * 0.8
    private fun adjusted(r0: android.graphics.Rect): android.graphics.Rect { val r = target(r0); return android.graphics.Rect(r.left + adj.left, r.top + adj.top, r.right + adj.right, r.bottom + adj.bottom) }

    private fun ringDrawable(): android.graphics.drawable.Drawable {
        val accent = android.graphics.Color.HSVToColor(floatArrayOf(ringHue.toFloat(), 0.72f, 1f))
        val dm = resources.displayMetrics.density
        val outer = android.graphics.drawable.GradientDrawable().apply { setColor(android.graphics.Color.TRANSPARENT); setStroke((9 * dm).toInt(), android.graphics.Color.parseColor("#F2070B12")); cornerRadius = 16 * dm }
        val inner = android.graphics.drawable.GradientDrawable().apply { setColor(android.graphics.Color.TRANSPARENT); setStroke((3 * dm).toInt().coerceAtLeast(3), accent); cornerRadius = 12 * dm }
        return android.graphics.drawable.LayerDrawable(arrayOf(outer, inner)).also { it.setLayerInset(1, (3 * dm).toInt(), (3 * dm).toInt(), (3 * dm).toInt(), (3 * dm).toInt()) }
    }

    private fun removeShield() {
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            for (v in shieldViews) { try { wm.removeView(v) } catch (e: Exception) { } }
        } catch (e: Exception) { }
        shieldViews.clear()
    }

    private fun shieldParams(r: android.graphics.Rect): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(r.width(), r.height(), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT)
        lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
        lp.x = r.left; lp.y = r.top
        return lp
    }

    /** Invisible touch shield over the Maps window's edges and its top handle, so it cannot be dragged, resized or maximised by accident. */
    private fun updateShield(win: android.graphics.Rect?) {
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            if (win == null || !hubStarted || sheetOpen || !Settings.canDrawOverlays(this)) { removeShield(); return }
            val d = resources.displayMetrics.density
            val out = (8 * d).toInt(); val inn = (10 * d).toInt(); val top = (20 * d).toInt()
            val rects = listOf(
                android.graphics.Rect(win.left - out, win.top - out, win.right + out, win.top + top),
                android.graphics.Rect(win.left - out, win.bottom - inn, win.right + out, win.bottom + out),
                android.graphics.Rect(win.left - out, win.top + top, win.left + inn, win.bottom - inn),
                android.graphics.Rect(win.right - inn, win.top + top, win.right + out, win.bottom - inn))
            if (shieldViews.size != rects.size) {
                removeShield()
                for (r in rects) {
                    val v = android.view.View(this)
                    v.setOnTouchListener { _, _ -> true }
                    wm.addView(v, shieldParams(r)); shieldViews.add(v)
                }
            } else {
                for (n in rects.indices) wm.updateViewLayout(shieldViews[n], shieldParams(rects[n]))
            }
        } catch (e: Exception) { }
    }

    /** A thin theme-coloured frame drawn over the Maps window's own white edge. Needs Display over other apps. */
    private fun updateRing(win: android.graphics.Rect?) {
        updateShield(win)
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            if (win == null || !hubStarted || !Settings.canDrawOverlays(this)) { ringView?.let { wm.removeView(it) }; ringView = null; return }
            val grow = (7 * resources.displayMetrics.density).toInt()
            val lp = WindowManager.LayoutParams(win.width() + 2 * grow, win.height() + 2 * grow, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                android.graphics.PixelFormat.TRANSLUCENT)
            lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
            lp.x = win.left - grow; lp.y = win.top - grow
            val v = ringView
            if (v == null) { val nv = android.view.View(this); nv.background = ringDrawable(); wm.addView(nv, lp); ringView = nv }
            else { v.background = ringDrawable(); wm.updateViewLayout(v, lp) }
        } catch (e: Exception) { }
    }

    /** Every moment the hub is on screen: draw the frame, and nudge the Maps window onto the map pane exactly. */
    private val lockTick = object : Runnable {
        override fun run() {
            try {
                val pk = floatPkg; val want0 = paneRect; val want = if (want0 != null) target(want0) else null
                val b0 = if (pk.isNotEmpty()) MixService.inst?.floatBounds(pk) else null
                val b = if (b0 != null && want != null && b0.width() > want.width() * 0.6 && b0.height() > want.height() * 0.6) b0 else null
                updateRing(b)
                if (hubStarted && b != null && want != null) {
                    val dtop = Math.abs(b.top - want.top); val ex = Math.abs(b.left - want.left) + (if (dtop <= 40) 0 else dtop) + Math.abs(b.right - want.right) + Math.abs(b.bottom - want.bottom)
                    calLog = "want [" + want.left + "," + want.top + "," + want.right + "," + want.bottom + "] actual [" + b.left + "," + b.top + "," + b.right + "," + b.bottom + "] adj [" + adj.left + "," + adj.top + "," + adj.right + "," + adj.bottom + "]"
                    if (ex > 10 && !fitsPane(b, want)) {
                        if (++drift >= 2 && visible && !sheetOpen && tuckedPkg.isEmpty() && !handingOver()) {
                            drift = 0
                            val nowMs = SystemClock.elapsedRealtime()
                            if (nowMs - lastRelaunchAt > 2500) {
                                if (nudges >= 3) {
                                    if (!gaveUp) {
                                        gaveUp = true; adj.set(0, 0, 0, 0)
                                        // Maps would not get smaller than this: remember it, so next time the pane is asked for exactly that size and no more nudging is needed
                                        // v0.82: learn only the height (Maps really will not go shorter); a learned width pushed Maps over the right column
                                        minW = 0; minH = 0   // v0.82b: no learned sizes at all; Maps proved it fits the pane
                                        ev("Maps will not get smaller than [" + b.width() + " x " + b.height() + "], using that size from now on (wanted [" + want.width() + " x " + want.height() + "])")
                                    }
                                } else nudgeMaps(pk, b, want0!!)
                            }
                        }
                    } else { drift = 0; if (nudges > 0) { ev("Maps is on its pane, remembering the correction [" + adj.left + "," + adj.top + "," + adj.right + "," + adj.bottom + "]"); saveAdj() }; nudges = 0; gaveUp = false; lastNudgeFrom = null }
                }
            } catch (e: Exception) { }
            lockHandler.postDelayed(this, 600)
        }
    }
    /** Ask Maps for the pane again; when it landed somewhere else, learn the constant difference (window frame) and correct for it. */
    private val relaunchTimes = ArrayList<Long>()
    private var pausedUntil = 0L
    private var lastA11yNote = 0L
    /** Circuit breaker: never put Maps back more than 4 times a minute, and never blindly when the hub cannot see windows. */
    /** [count] false = a small position nudge: it is limited by its own 3-nudge cap per placement, so it must not use up the restore allowance (one normal return = 1 restore + up to 3 nudges used to trip the breaker by itself). */
    private fun mayRelaunch(why: String, count: Boolean = true): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now < pausedUntil) return false
        if (MixService.inst == null) {
            if (now - lastA11yNote > 60000) { lastA11yNote = now; ev("Maps placement paused: the Start mix helper (Accessibility) is off, so the hub cannot see the Maps window") }
            return false
        }
        if (!count) return true
        relaunchTimes.removeAll { now - it > 60000 }
        if (relaunchTimes.size >= 6) { pausedUntil = now + 120000; relaunchTimes.clear(); ev("Maps was put back 6 times in a minute (" + why + "): pausing automatic placement for 2 minutes"); return false }
        relaunchTimes.add(now); return true
    }
    private var retryQueued = false
    private fun nudgeMaps(pk: String, b: android.graphics.Rect?, want0: android.graphics.Rect) {
        if (Ops.sleeping()) return
        if (!mayRelaunch("nudge")) return   // v0.82: nudges count toward the limit again, so Maps can never be relaunched in a loop
        val tg = target(want0)
        if (b != null) {
            val dl = tg.left - b.left; val dt = tg.top - b.top; val dr = tg.right - b.right; val db = tg.bottom - b.bottom
            if (Math.abs(dl) < 45 && Math.abs(dt) < 45 && Math.abs(dr) < 45 && Math.abs(db) < 45) {
                adj.left = (adj.left + dl).coerceIn(-15, 15)
                adj.right = (adj.right + dr).coerceIn(-15, 15); adj.bottom = (adj.bottom + db).coerceIn(-15, 15)
            }
        }
        nudges++; lastNudgeFrom = b?.let { android.graphics.Rect(it) }; lastRelaunchAt = SystemClock.elapsedRealtime()
        relaunchFloat(pk, adjusted(want0), false)   // v0.82: move Maps without restarting it (restarting it again and again overloaded the tablet)
    }
    private fun relaunchFloat(pk: String, r: android.graphics.Rect, fresh: Boolean = false) {
        if (!hubStarted || !hasWindowFocus() || sheetOpen || handingOver()) return   // v0.89: never put Maps over another app
        ev("nudging Maps to [" + r.left + "," + r.top + "," + r.right + "," + r.bottom + "], it was at " + (MixService.inst?.floatBounds(pk)?.let { "[" + it.left + "," + it.top + "," + it.right + "," + it.bottom + "]" } ?: "not showing"))
        val i = packageManager.getLaunchIntentForPackage(pk) ?: return
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); if (fresh) i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val o = android.app.ActivityOptions.makeBasic(); o.setLaunchBounds(r)
        try { startActivity(i, o.toBundle()) } catch (e: Exception) { }
    }
    private var tuckedPkg = ""

    // v0.92: real Android freeform window for Maps on the navigation pane (needs enable_freeform_support=1 on the tablet)
    private var freeShown = false
    private var lastFree = 0L
    private fun freeOk(): Boolean = try { android.provider.Settings.Global.getInt(contentResolver, "enable_freeform_support", 0) == 1 } catch (e: Exception) { false }
    @Volatile private var asking = false   // the assistant is up: nothing may be launched over it
    private fun showFreeMaps(intent: Intent? = null): Boolean {
        if (asking || away()) return false
        val r = paneRect ?: return false
        // v0.95: idle = Maps' driving view (map only, no cards or links). If Maps already has a navigation notification, just bring it back.
        val guiding = guiding()
        val idle = if (guiding) packageManager.getLaunchIntentForPackage("com.google.android.apps.maps")
            else Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:/?free=1&mode=d&entry=fnls")).setPackage("com.google.android.apps.maps")
        val i = intent ?: idle ?: return false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            val o = android.app.ActivityOptions.makeBasic(); o.setLaunchBounds(r)
            try { android.app.ActivityOptions::class.java.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType).invoke(o, 5) } catch (e: Exception) { }
            if (MixService.inst?.floating(MAPS) == null) coverPane()
            startActivity(i, o.toBundle()); freeShown = true; lastFree = SystemClock.elapsedRealtime(); ev("Maps window on the pane")
            val at = android.graphics.Rect(r); main.postDelayed({ if (!away() && !sheetOpen && freeShown) MixService.inst?.showFrame(at, ringHue) }, 900L); true
        } catch (e: Exception) { ev("Maps window failed: " + e.javaClass.simpleName); false }
    }
    private val MAPS = "com.google.android.apps.maps"
    private fun guiding(): Boolean = NowPlayingService.inst?.mapsGuiding() == true
    /** Maps off the screen (closed, or minimized while a route is running), then go on with what he asked for. */
    private fun mapsAway(behind: Boolean = false, then: () -> Unit = {}) {
        val helper = MixService.inst
        freeShown = false
        // behind: the picture of the map stays up while the window is being closed, so nothing is seen of it
        if (behind) { helper?.hideCover(); (paneRect ?: lastPane)?.let { helper?.showCover(it, false) }; main.postDelayed({ helper?.hideCover() }, 5400L) } else helper?.hideCover()
        if (behind) main.postDelayed({ helper?.hideFrame() }, 260L) else helper?.hideFrame()
        if (helper == null || helper.floating(MAPS) == null) { then(); return }
        val route = guiding()
        lastFree = 0L
        helper.putAway(MAPS, !route) { ev("Maps put away" + (if (route) " (route goes on)" else "")); then() }
    }
    @Volatile private var leavingAt = 0L      // he just asked for another app: nothing of the map may come up now
    private val notApps = setOf("com.android.systemui", "android", "com.google.android.googlequicksearchbox", "com.google.android.apps.bard")
    /** v1.16: another app fills the screen. Android reports the hub's own stop seconds late on this tablet, so the hub looks for itself. */
    private fun otherInFront(): Boolean {
        val f = MixService.inst?.frontApp() ?: return false
        return f != packageName && f != MAPS && f !in notApps
    }
    private var lastPane: android.graphics.Rect? = null
    private fun snapJson(): String = try {
        val r = android.graphics.Rect.unflattenFromString(Ops.prefs(this).getString("map_snap", "") ?: "")
        val f = java.io.File(filesDir, "map.jpg"); val loc = IntArray(2); web.getLocationOnScreen(loc)
        if (r == null || !f.exists()) "" else org.json.JSONObject().put("l", r.left - loc[0]).put("t", r.top - loc[1]).put("w", r.width()).put("h", r.height())
            .put("d", "data:image/jpeg;base64," + android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP)).toString()
    } catch (e: Exception) { "" }
    fun pushSnap() { val j = snapJson(); if (j.isNotEmpty()) pushJs("window.hubMapSnap && hubMapSnap(" + org.json.JSONObject.quote(j) + ")") }
    private fun coverPane() { val p = paneRect ?: lastPane ?: return; if (freeOk() && !sheetOpen && !asking) MixService.inst?.showCover(p) }
    private fun away(): Boolean = !hubStarted || SystemClock.elapsedRealtime() - leavingAt < 8000 || otherInFront()
    /** The hub is not what he is looking at (the screen itself decides; Android's own word only when the screen cannot be read). */
    private fun gone(): Boolean = if (MixService.inst?.frontApp() != null) otherInFront() else !hubStarted
    private var strayAt = 0L
    /** Called for every window that comes forward: when the hub is not on screen, the Maps window may not be either. */
    fun mapsStray() {
        if (asking || !freeOk() || SystemClock.elapsedRealtime() - strayAt < 1500 || !gone()) return
        MixService.inst?.hideFrame(); MixService.inst?.hideCover()
        if (MixService.inst?.floating(MAPS) == null) return
        strayAt = SystemClock.elapsedRealtime()
        main.postDelayed({ if (gone() && !asking && (getSystemService(POWER_SERVICE) as android.os.PowerManager).isInteractive) mapsAway() }, 250)
    }
    private var offPane = 0
    fun backToDrive() { runOnUiThread { if (freeOk() && hubStarted && !sheetOpen) showFreeMaps() } }
    private fun askPageForMaps(delay: Long) { main.postDelayed({ try { if (hubStarted && !sheetOpen) pushJs("window.hubShowMaps && window.hubShowMaps()") } catch (e: Exception) { } }, delay) }
    private var restoreWaits = 0
    /** Leaving the hub: the floating Maps window steps back with it. */
    @Volatile var lastOutLaunch = 0L
    private var lastRestoreAt = 0L
    @Volatile private var ignoreHomeUntil = 0L
    private fun handingOver(): Boolean = folding || SystemClock.elapsedRealtime() - lastOutLaunch < 12000
    private fun ev(msg: String) { Ops.log(this, "[hub] " + msg); MixService.events = (listOf(java.text.SimpleDateFormat("h:mm:ss", java.util.Locale.US).format(java.util.Date()) + " " + msg) + MixService.events).take(6) }
    override fun onStop() { super.onStop(); MixService.inst?.hideFrame(); MixService.inst?.hideCover(); hubStarted = false; paneRect = null; lockHandler.removeCallbacks(lockTick); updateRing(null); val np = if (asking) "" else floatingNavPkg().ifEmpty { floatPkg }; ev("hub left view" + (if (np.isNotEmpty()) ", tucking Maps" else "")); for (d in longArrayOf(300L, 1800L, 3500L)) main.postDelayed({ mapsStray() }, d); if (np.isNotEmpty()) { floatPkg = np; tuckedPkg = np; MixService.inst?.minimizeFloating(np) } }
    private fun saveFloat() { try { val r = floatRect ?: return; Ops.prefs(this).edit().putString("float_pkg", floatPkg).putString("float_rect", r.left.toString() + "," + r.top + "," + r.right + "," + r.bottom).apply() } catch (e: Exception) { } }
    private fun saveMin() { try { Ops.prefs(this).edit().putString("maps_min", minW.toString() + "," + minH).apply() } catch (e: Exception) { } }
    private fun loadMin() { try { val q = (Ops.prefs(this).getString("maps_min", "") ?: "").split(","); if (q.size == 2) { minW = 0; minH = 0 } } catch (e: Exception) { } }
    private fun saveAdj() { try { Ops.prefs(this).edit().putString("float_adj3", adj.left.toString() + "," + adj.top + "," + adj.right + "," + adj.bottom).apply() } catch (e: Exception) { } }
    private fun loadAdj() { try { val q = (Ops.prefs(this).getString("float_adj3", "") ?: "").split(","); if (q.size == 4) { val v = q.map { it.toInt() }; if (v.all { Math.abs(it) <= 15 }) adj.set(v[0], v[1], v[2], v[3]) } } catch (e: Exception) { } }
    private fun loadFloat() { loadAdj(); loadMin(); try {
        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (e: Exception) { "" }
        if (Ops.prefs(this).getString("log_ver", "") != ver) { Ops.prefs(this).edit().remove("autolog").putString("log_ver", ver).apply(); MixService.events = emptyList() }
    } catch (e: Exception) { }
    try {
        val p = Ops.prefs(this); val pk = p.getString("float_pkg", "") ?: ""; val q = (p.getString("float_rect", "") ?: "").split(",")
        if (!MAPS_WINDOW) { try { p.edit().remove("float_pkg").remove("float_rect").apply() } catch (e: Exception) { }; return }
        if (pk.isNotEmpty() && q.size == 4) { floatPkg = pk; floatRect = android.graphics.Rect(q[0].toInt(), q[1].toInt(), q[2].toInt(), q[3].toInt()) }
    } catch (e: Exception) { } }

    private var folding = false
    /** Any app the hub opens: first fold the Maps pop-up (what Home does) so it cannot sit on top of that app. */
    override fun startActivity(intent: Intent?, options: Bundle?) {
        val i = intent
        val target = i?.component?.packageName ?: i?.`package`
        // v1.25: from the drawer the map is already away: it may not come back over the app that is just opening
        if (i != null && target != null && target != MAPS && target != packageName && i.action != Intent.ACTION_ASSIST) leavingAt = SystemClock.elapsedRealtime()
        // v0.98: the Maps window always sits on top, so put it away before any other app opens (not for the assistant pop-up)
        if (i != null && freeOk() && target != MAPS && target != packageName && i.action != Intent.ACTION_ASSIST && (freeShown || MixService.inst?.floating(MAPS) != null)) {
            lastOutLaunch = SystemClock.elapsedRealtime(); leavingAt = SystemClock.elapsedRealtime()
            // v1.20: close the map behind its picture (under a second), then the app: it never has the map on top of it
            var gone = false
            fun go() { if (gone) return; gone = true; leavingAt = SystemClock.elapsedRealtime(); lastOutLaunch = leavingAt; try { super@MainActivity.startActivity(i, options) } catch (e: Exception) { } }
            mapsAway(true) { MixService.inst?.hideCover(); go() }
            main.postDelayed({ go() }, 5000L)
            for (d in longArrayOf(1800L, 3200L, 5000L, 8000L)) main.postDelayed({ mapsStray() }, d)
            return
        }
        val np = if (!folding) floatingNavPkg() else ""
        if (i != null && !folding && np.isNotEmpty() && target != np && target != packageName) {
            folding = true
            floatPkg = np
            lastOutLaunch = SystemClock.elapsedRealtime()
            if (isDefaultHome()) MixService.inst?.goHome() else MixService.inst?.minimizeFloating(np); ev("Folded Maps, then opening an app" + (if (isDefaultHome()) "" else " (hub is not the home app: used the minimize button)"))
            // v0.89: open the app only once Maps is really out of the way (it used to open after a fixed 0.7 s, and Maps could still be floating over it)
            tuckedPkg = np
            fun openWhenClear(n: Int) {
                val still = floatingNavPkg().isNotEmpty()
                if (still && n == 8) { ev("Maps still showing, folding it with its minimize button before opening the app"); MixService.inst?.minimizeFloating(np) }
                if (still && n < 20) { main.postDelayed({ openWhenClear(n + 1) }, 150); return }
                folding = false
                if (still) ev("Maps did not fold in 3 s, opening the app anyway")
                lastOutLaunch = SystemClock.elapsedRealtime()
                try { super@MainActivity.startActivity(i, options) } catch (e: Exception) { }
                main.postDelayed({ if (floatingNavPkg().isNotEmpty()) { ev("Maps still showing over the app, folding it again"); MixService.inst?.minimizeFloating(np) } }, 1500)
            }
            main.postDelayed({ openWhenClear(0) }, 250)
            return
        }
        super.startActivity(i, options)
    }

    /** The Home-button trick only works when this hub IS the home app; otherwise Home would leave the hub for the other launcher. */
    private fun isDefaultHome(): Boolean = try {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        packageManager.resolveActivity(i, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName == packageName
    } catch (e: Exception) { false }

    private fun mapsOnTop(): Boolean = try { floatPkg.isNotEmpty() && (MixService.inst?.floatBounds(floatPkg)?.let { it.width() > 300 && it.height() > 150 } == true) } catch (e: Exception) { false }

    /** After an update Android sometimes leaves the now-playing listener unbound; ask it to reconnect. */
    private fun rebindListener() {
        try { if (NowPlayingService.inst == null) android.service.notification.NotificationListenerService.requestRebind(android.content.ComponentName(this, NowPlayingService::class.java)) } catch (e: Exception) { }
    }
    /** Back in the hub (Home pressed): bring the Maps window back into its pane. */
    override fun onStart() {
        super.onStart()
        leavingAt = 0L; coverPane()
        rebindListener()
        // Hide the bars first, then measure the pane: measuring while the status bar was still showing put the pane ~30 px too low (y 97/100 instead of 68), so Maps was placed wrong and nudged again and again.
        goImmersive()
        pushJs("window.hubReportPane && window.hubReportPane()")
        for (d in longArrayOf(350L, 900L)) main.postDelayed({ try { if (hubStarted) pushJs("window.hubReportPane && window.hubReportPane()") } catch (e: Exception) { } }, d)
        restoreWaits = 0
        hubStarted = true; lockHandler.removeCallbacks(lockTick); lockHandler.postDelayed(lockTick, 1500)
        if (MixService.inst == null) ev(if (helperSwitchedOn()) "helper is switched on in Accessibility but Android has not connected it" else "helper is switched OFF in Accessibility")
        val pk = tuckedPkg
        val justLaunched = SystemClock.elapsedRealtime() - lastOutLaunch < 5000
        if (freeOk()) askPageForMaps(if (MixService.inst?.coverUp() == true) 2600L else 1200L)      // the hub draws itself first; the picture of the map is already up
        ev("hub back in view" + (if (pk.isNotEmpty()) (if (justLaunched) ", skipped Maps (app just opened)" else ", bringing Maps back") else ""))
        if (pk.isNotEmpty() && !justLaunched && !sheetOpen) restoreMaps()
    }

    /** The hub is on screen and in front (Home, or back from Recents) but Maps is not on its pane: bring it back. */
    private fun recoverMaps() {
        if (!MAPS_WINDOW) return
        val now = SystemClock.elapsedRealtime()
        if (!hubStarted || sheetOpen || handingOver() || floatPkg.isEmpty() || tuckedPkg.isNotEmpty() || Ops.sleeping()) return
        if ( now - lastRestoreAt < 4000) return
        if (floatingNavPkg().isNotEmpty()) return
        ev("hub in front but Maps not on its pane, bringing it back")
        tuckedPkg = floatPkg; restoreMaps()
    }

    /** Puts the Maps window back on the map pane (the pane's current position, measured live). */
    private fun restoreMaps() {
        if (!MAPS_WINDOW) { tuckedPkg = ""; return }
        val pk = tuckedPkg; val r = paneRect
        if (pk.isEmpty() || Ops.sleeping()) return
        if (r == null) {
            // The page has not told us where the pane is yet (it re-measures after every return). Try again shortly instead of waiting for a Home press.
            if (restoreWaits++ < 12) main.postDelayed({ try { if (hubStarted && !sheetOpen && !handingOver() && tuckedPkg.isNotEmpty()) restoreMaps() } catch (e: Exception) { } }, 600)
            return
        }
        restoreWaits = 0
        if (SystemClock.elapsedRealtime() - lastRestoreAt < 3000) return   // v0.88: just placed it
        if (!mayRelaunch("restore", false)) {
            // Paused by the breaker: do NOT forget that Maps is tucked away. Try again when the pause ends, so Maps comes back by itself.
            val wait = pausedUntil - SystemClock.elapsedRealtime()
            if (wait > 0) {
                if (!retryQueued) {
                    retryQueued = true
                    main.postDelayed({ retryQueued = false; try { if (hubStarted && !sheetOpen && !handingOver() && tuckedPkg.isNotEmpty()) { restoreWaits = 0; restoreMaps() } } catch (e: Exception) { } }, wait + 500)
                }
            } else tuckedPkg = ""
            return
        }
        tuckedPkg = ""; lastRestoreAt = SystemClock.elapsedRealtime(); nudges = 0; gaveUp = false; lastNudgeFrom = null
        ev("placing Maps on pane [" + adjusted(r).left + "," + adjusted(r).top + "," + adjusted(r).right + "," + adjusted(r).bottom + "]")
        // wait for the page to measure the pane afresh (the saved rectangle can be stale after the hub was closed and reopened)
        main.postDelayed({ try {
            if (Ops.sleeping()) return@postDelayed
            if (!hubStarted || !hasWindowFocus() || sheetOpen || handingOver()) { ev("skipped placing Maps: another app or screen is in front"); tuckedPkg = pk; return@postDelayed }   // v0.89
            val i = packageManager.getLaunchIntentForPackage(pk)
            val rr = paneRect ?: r
            if (i != null) { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); val o = android.app.ActivityOptions.makeBasic(); o.setLaunchBounds(adjusted(rr)); startActivity(i, o.toBundle()) }
        } catch (e: Exception) { } }, if (paneRect == null) 1500L else 500L)
        // Make sure it really landed on the pane: check a few times and put it back if it is off
        for (d in longArrayOf(2200, 3800, 5600, 8000)) main.postDelayed({ try {
            if (!hubStarted || sheetOpen || tuckedPkg.isNotEmpty() || handingOver()) return@postDelayed
            val want = paneRect ?: return@postDelayed
            val tg = target(want); val b = MixService.inst?.floatBounds(pk)
            val dtp = if (b == null) 0 else Math.abs(b.top - tg.top)
            if (b != null && b.width() >= 300 && fitsPane(b, tg)) return@postDelayed
            if ((b == null || b.width() < 300) && d < 8000L) return@postDelayed   // give Maps time to appear; only the last check relaunches it
            if (b == null || b.width() < 300 || Math.abs(b.left - tg.left) + (if (dtp <= 40) 0 else dtp) + Math.abs(b.right - tg.right) + Math.abs(b.bottom - tg.bottom) > 10) {
                if (nudges >= 3) return@postDelayed
                ev("Maps not on its pane, putting it back"); nudgeMaps(pk, if (b != null && b.width() > 300) b else null, want)
            }
        } catch (e: Exception) { } }, d)
    }

    /** The navigation app that is floating over the hub right now (the one the hub opened, or Maps/Waze opened by any other way). */
    private fun floatingNavPkg(): String {
        if (!MAPS_WINDOW) return ""
        for (p in listOf(floatPkg, "com.google.android.apps.maps", "com.waze")) {
            if (p.isNotEmpty() && (MixService.inst?.floatBounds(p)?.let { it.width() > 300 && it.height() > 150 } == true)) return p
        }
        return ""
    }
    override fun onPause() { visible = false; if (leavingAt > 0) MixService.inst?.hideCover(); stopViz(); stopLoc(); super.onPause() }

    /** Tries three ways to get the hub back in front of the music app. */
    private fun bringHubToFront(id: Int) {
        val me = MainActivity.open(this)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try { startActivity(me) } catch (e: Exception) { }
        main.postDelayed({
            if (id != runId || visible) return@postDelayed
            try {
                val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                am.moveTaskToFront(taskId, android.app.ActivityManager.MOVE_TASK_WITH_HOME)
            } catch (e: Exception) { }
        }, 1200)
        main.postDelayed({
            if (id != runId || visible) return@postDelayed
            try {
                val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(home)   // the hub is the home app, so this lands on it
            } catch (e: Exception) { }
        }, 2600)
        main.postDelayed({
            if (id != runId || visible) return@postDelayed
            say("Could not return to the hub. Turn on Display over other apps in Setup.")
        }, 4000)
    }

    private var wifiPokes = 0
    private fun waitOnline(id: Int, maxMs: Long, then: () -> Unit) {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        var done = false
        val t0 = SystemClock.elapsedRealtime()
        fun go() {
            if (done) return
            done = true; clearNet()
            val s = (SystemClock.elapsedRealtime() - t0) / 1000
            val online = cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            Ops.log(this, if (online) "Internet ready after " + s + " s" else "Gave up waiting after " + s + " s, opening music anyway (offline)")
            if (online) main.postDelayed({ if (id == runId) then() }, 2000) else then()
        }
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) { go(); return }
        // Countdown on screen and a progress line in the log while the phone's routine brings the hotspot up.
        val tick = object : Runnable {
            override fun run() {
                if (done || id != runId) return
                val s = (SystemClock.elapsedRealtime() - t0) / 1000
                val wifiOn = try { (applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).isWifiEnabled } catch (e: Exception) { true }
                val c2 = cm.getNetworkCapabilities(cm.activeNetwork)
                val state = if (!wifiOn) "Wi-Fi is OFF on the tablet" else if (c2 == null) "Wi-Fi on, no network yet" else "network found, no internet yet"
                say(if (!wifiOn) "Turn Wi-Fi on. Waiting for the hotspot (" + s + " s)" else "Waiting for the hotspot (" + s + " s)")
                if (s % 15L < 5L) Ops.log(this@MainActivity, "Still waiting at " + s + " s: " + state)
                // Nudge Android to look for the hotspot again (it can sit on an old, failed scan for minutes).
                if (wifiOn && s % 20L < 5L) { try { @Suppress("DEPRECATION") val ok = (applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).startScan(); if (s % 40L < 5L) Ops.log(this@MainActivity, "Asked Wi-Fi to scan for the hotspot (" + (if (ok) "started" else "Android declined") + ")") } catch (e: Exception) { } }
                // What you did by hand: opening Android's Wi-Fi page makes it scan properly and join the saved hotspot. Do that for a few seconds, then come back.
                if (false && wifiOn && c2 == null && wifiPokes < 3 && s >= 20 + wifiPokes * 40L && MixService.inst != null) {   // v0.84: off, it switched windows
                    wifiPokes++
                    Ops.log(this@MainActivity, "Wi-Fi is not joining the hotspot yet (" + s + " s): opening Android's Wi-Fi page for 6 s to wake its scan (poke " + wifiPokes + ")")
                    try { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { }
                    main.postDelayed({ try { MixService.inst?.goBack() } catch (e: Exception) { } }, 6000)
                }
                main.postDelayed(this, 5000)
            }
        }
        wifiPokes = 0
        main.postDelayed(tick, 5000)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
                if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) main.post { if (id == runId) go() }
            }
        }
        netCb = cb
        try {
            cm.registerNetworkCallback(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb)
        } catch (e: Exception) { go(); return }
        main.postDelayed({ if (id == runId) go() }, maxMs)   // give up waiting; open the music app anyway
    }

    private fun clearNet() {
        val cb = netCb ?: return
        netCb = null
        try { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(cb) } catch (e: Exception) { }
    }

    /** Car disconnected: cancel any pending start and let the screen sleep normally. */
    fun autoStop(quiet: Boolean = false) {
        runId++
        main.removeCallbacksAndMessages(null)
        clearNet()
        if (!quiet) {
            autoStartedAt = -1_000_000L   // car turned off: the next car start is a real new one
            runOnUiThread { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            js("window.hub&&hub.setAwake&&hub.setAwake(false)")
            say("Car disconnected")
        }
    }

    /** Map tiles: fetched with an identifying User-Agent and kept on disk so the map is light on data and works for places you have seen. */
    private fun mapTile(url: String): WebResourceResponse? {
        return try {
            val dir = java.io.File(cacheDir, "tiles"); dir.mkdirs()
            val file = java.io.File(dir, url.removePrefix("https://tile.openstreetmap.org/").replace('/', '_'))
            val fresh = file.exists() && System.currentTimeMillis() - file.lastModified() < 14L * 24 * 3600 * 1000
            if (!fresh) {
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                c.setRequestProperty("User-Agent", "MazdaHub/0.7 (personal Android car dashboard)")
                c.connectTimeout = 8000; c.readTimeout = 8000
                if (c.responseCode == 200) {
                    val tmp = java.io.File(dir, file.name + ".tmp")
                    c.inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                    tmp.renameTo(file)
                } else if (!file.exists()) return null
                c.disconnect()
            }
            WebResourceResponse("image/png", null, file.inputStream())
        } catch (e: Exception) { null }
    }

    // ---- Song mix ----
    @Volatile private var mixing = false
    @Volatile private var resolvedSeed = ""
    @Volatile private var mixLog = "no mix tried yet"
    private val mixPool = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** When the music app does not reveal the video id, look the song up on YouTube search and take the first hit. */
    private fun resolveVideoId(artist: String, title: String): String = try {
        val q = java.net.URLEncoder.encode(("$artist $title").trim(), "UTF-8")
        val c = java.net.URL("https://www.youtube.com/results?search_query=$q").openConnection() as java.net.HttpURLConnection
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11; SM-T290) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36")
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        c.setRequestProperty("Cookie", "CONSENT=YES+1; SOCS=CAI")
        c.connectTimeout = 8000; c.readTimeout = 10000
        val body = c.inputStream.bufferedReader().use { it.readText() }
        c.disconnect()
        Regex("\"videoId\":\"([A-Za-z0-9_-]{11})\"").find(body)?.groupValues?.get(1) ?: ""
    } catch (e: Exception) { mixLog = "search failed: " + e.javaClass.simpleName; "" }

    private fun pushMix(on: Boolean) { js("window.hub&&hub.mixState&&hub.mixState(" + on + ")") }

    /** The YouTube video id of the playing song, taken from the session's media id or uri. Empty when unknown. */
    private fun trackId(c: android.media.session.MediaController): String {
        val m = c.metadata ?: return ""
        val plain = Regex("^[A-Za-z0-9_-]{11}$")
        for (x in listOf(m.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID), m.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_URI))) {
            if (x.isNullOrBlank()) continue
            if (plain.matches(x)) return x
            Regex("[?&]v=([A-Za-z0-9_-]{11})").find(x)?.let { return it.groupValues[1] }
            Regex("youtu\\.be/([A-Za-z0-9_-]{11})").find(x)?.let { return it.groupValues[1] }
        }
        return ""
    }

    private fun armMix(seedId: String, artist: String, title: String, seedTitle: String) {
        val c0 = NowPlayingService.controller ?: return
        val t0 = SystemClock.elapsedRealtime()
        mixing = true; pushMix(true)
        resolvedSeed = ""
        if (seedId.isEmpty()) mixPool.execute { val v = resolveVideoId(artist, title); if (v.isNotEmpty()) { resolvedSeed = v; mixLog = "looked up id $v" } }
        val r = object : Runnable {
            override fun run() {
                if (!mixing) return
                val c = NowPlayingService.controller
                if (c == null || SystemClock.elapsedRealtime() - t0 > 25 * 60_000L) { mixing = false; pushMix(false); return }
                val st = c.playbackState
                val dur = c.metadata?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                val playing = st?.state == android.media.session.PlaybackState.STATE_PLAYING
                var pos = st?.position ?: 0L
                if (st != null && playing) pos += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
                val idNow = trackId(c)
                val titleNow = c.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) ?: ""
                val changed = if (seedId.isNotEmpty() && idNow.isNotEmpty()) idNow != seedId else (seedTitle.isNotEmpty() && titleNow.isNotEmpty() && titleNow != seedTitle)
                val ending = playing && dur > 0 && dur - pos < 2500
                if (changed || ending) { mixing = false; pushMix(false); fireMix(c, seedId, artist, title); return }
                main.postDelayed(this, 700)
            }
        }
        main.postDelayed(r, 700)
    }

    private fun fireMix(c: android.media.session.MediaController, id0: String, artist: String, title: String) {
        val pkg = c.packageName
        val id = if (id0.isNotEmpty()) id0 else resolvedSeed
        try {
            if (id.isNotEmpty() && pkg.contains("youtube")) {
                val uri = Uri.parse("https://music.youtube.com/watch?v=$id&list=RDAMVM$id")
                val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(flags))
                    mixLog = "opened mix for $id in $pkg"
                } catch (e: ActivityNotFoundException) {
                    startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(flags))
                    mixLog = "app would not take the link; opened mix for $id with the system chooser"
                }
            } else {
                val q = (if (artist.isNotBlank()) artist else title).trim() + " radio"
                val focus = Bundle().apply { putString(android.provider.MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*") }
                if ((c.playbackState?.actions ?: 0L) and android.media.session.PlaybackState.ACTION_PLAY_FROM_SEARCH != 0L) { c.transportControls.playFromSearch(q, focus); mixLog = "asked $pkg to play \"$q\"" }
                else { startActivity(Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(pkg)
                    .putExtra(android.app.SearchManager.QUERY, q).putExtra(android.provider.MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); mixLog = "sent play-from-search \"$q\" to $pkg" }
            }
        } catch (e: Exception) {
            mixLog = "failed: " + e.javaClass.simpleName + " " + (e.message ?: "")
            js("window.hub&&hub.autoStatus&&hub.autoStatus(" + JSONObject.quote("Could not start the mix (" + e.javaClass.simpleName + ")") + ")")
        }
        main.postDelayed({ try { startActivity(MainActivity.open(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)) } catch (e: Exception) { } }, 3500)
    }

    /** Start the mix right now (long press). */
    private fun mixNow(artist: String, title: String): String {
        val c = NowPlayingService.controller ?: return "none"
        mixing = false; pushMix(false)
        val seed = trackId(c)
        if (seed.isNotEmpty() || !pkgIsYt(c)) { fireMix(c, seed, artist, title); return "now" }
        mixPool.execute { val v = resolveVideoId(artist, title); if (v.isNotEmpty()) resolvedSeed = v; runOnUiThread { fireMix(c, "", artist, title) } }
        return "now"
    }
    private fun pkgIsYt(c: android.media.session.MediaController) = c.packageName.contains("youtube")

    /** True when "Mazda Hub Start mix" is switched on in Android's Accessibility settings (even if Android has not connected it yet). */
    private fun helperSwitchedOn(): Boolean = try {
        val me = android.content.ComponentName(this, MixService::class.java)
        val on = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        on.split(':').any { it.equals(me.flattenToString(), true) || it.equals(me.flattenToShortString(), true) }
    } catch (e: Exception) { false }

    /** Waits up to about 8 s for Android to connect the helper, then runs [then]. Tells the hub screen if it never comes. */
    private fun waitForHelper(n: Int, then: (MixService) -> Unit) {
        main.postDelayed({
            val s = MixService.inst
            if (s != null) { Ops.log(this, "Helper connected after " + ((n + 1) * 400) + " ms"); try { then(s) } catch (e: Exception) { } }
            else if (n < 20) waitForHelper(n + 1, then)
            else {
                Ops.log(this, "Helper is switched on but Android never connected it")
                pushJs("window.hub&&hub.toast&&hub.toast('Android has not started the Start mix helper. In Accessibility, turn Mazda Hub Start mix off and on once.')")
            }
        }, 400)
    }

    /** Hides the status bar. The Android Back / Home / Recents bar stays visible unless "Full screen" is turned on in Settings. */
    private fun goImmersive() {
        val hideNav = Ops.prefs(this).getBoolean("hide_bars", false)
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(!hideNav)
                window.insetsController?.let {
                    it.hide(android.view.WindowInsets.Type.statusBars())
                    if (hideNav) it.hide(android.view.WindowInsets.Type.navigationBars()) else it.show(android.view.WindowInsets.Type.navigationBars())
                    it.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = if (hideNav) (android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
                else (android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN)
            }
        } catch (e: Exception) { }
    }

    // ---- housekeeping: keeps the hub light between drives ----
    private val houseHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val cachePool = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile private var lastClean = "not run yet"

    /** Trims the hub's own cache. [force] empties it; otherwise only files older than a day, or everything if over ~40 MB. */
    fun cleanCaches(force: Boolean) {
        try { if (force) web.clearCache(false) } catch (e: Exception) { }
        cachePool.execute {
            try {
                val files = ArrayList<java.io.File>()
                fun walk(f: java.io.File) { if (f.isDirectory) f.listFiles()?.forEach { walk(it) } else files.add(f) }
                walk(cacheDir); externalCacheDir?.let { walk(it) }
                var total = 0L
                for (f in files) total += f.length()
                val cutoff = System.currentTimeMillis() - 24L * 3600 * 1000
                var freed = 0L
                for (f in files.sortedBy { it.lastModified() }) {
                    if (force || total > 40L * 1024 * 1024 || f.lastModified() < cutoff) { freed += f.length(); f.delete() }
                }
                lastClean = "freed " + (freed / 1024) + " KB at " + java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).format(java.util.Date())
            } catch (e: Exception) { lastClean = "clean failed" }
        }
    }
    private val houseTick = object : Runnable { override fun run() { cleanCaches(false); houseHandler.postDelayed(this, 6L * 3600 * 1000) } }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) { try { web.clearCache(false) } catch (e: Exception) { }; cleanCaches(false) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goImmersive()
        if (hasFocus) main.postDelayed({ try { if (!asking) recoverMaps() } catch (e: Exception) { } }, 1200)
    }

    private fun audio() = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager

    // ---- Navigation helpers: allowlisted web requests, voice input, spoken guidance ----
    private val netPool = java.util.concurrent.Executors.newFixedThreadPool(2)
    private var tts: android.speech.tts.TextToSpeech? = null
    private var ttsReady = false
    private var ttsMuted = false
    private var focusReq: android.media.AudioFocusRequest? = null

    private fun allowedHost(u: String): Boolean = try {
        val x = Uri.parse(u)
        x.scheme == "https" && (x.host == "nominatim.openstreetmap.org" || x.host == "router.project-osrm.org" || x.host == "api.rainviewer.com")
    } catch (e: Exception) { false }

    private fun httpGet(id: Int, url: String) {
        if (!allowedHost(url)) { js("window.hub&&hub.httpDone&&hub.httpDone($id,0,'')"); return }
        netPool.execute {
            var status = 0; var body = ""
            try {
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                c.setRequestProperty("User-Agent", "MazdaHub/0.11 (personal Android car dashboard; ariangtr1973@gmail.com)")
                c.setRequestProperty("Accept-Language", "en")
                c.connectTimeout = 10000; c.readTimeout = 15000
                status = c.responseCode
                val st = if (status in 200..299) c.inputStream else c.errorStream
                body = st?.bufferedReader()?.use { it.readText() } ?: ""
                c.disconnect()
            } catch (e: Exception) { status = 0 }
            js("window.hub&&hub.httpDone&&hub.httpDone($id,$status," + JSONObject.quote(body) + ")")
        }
    }

    private fun ensureTts() {
        if (tts != null) return
        tts = android.speech.tts.TextToSpeech(applicationContext) { st ->
            ttsReady = st == android.speech.tts.TextToSpeech.SUCCESS
            if (ttsReady) {
                try {
                    tts?.language = java.util.Locale.US
                    tts?.setAudioAttributes(android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(u: String?) {}
                        override fun onDone(u: String?) { dropFocus() }
                        @Deprecated("Deprecated in Java") override fun onError(u: String?) { dropFocus() }
                    })
                } catch (e: Exception) { }
            }
        }
    }

    private fun takeFocus() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val r = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build()).build()
            focusReq = r; am.requestAudioFocus(r)
        } catch (e: Exception) { }
    }

    private fun dropFocus() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            focusReq?.let { am.abandonAudioFocusRequest(it) }; focusReq = null
        } catch (e: Exception) { }
    }

    private var pendingBackup: String? = null
    private var recognizer: android.speech.SpeechRecognizer? = null

    /** Tells the page exactly why voice did not work, and keeps a line in Settings > Advanced for troubleshooting. */
    private fun voiceErr(code: String) {
        Ops.log(this, "Voice: " + code)
        js("window.hub&&hub.voiceErr&&hub.voiceErr(" + JSONObject.quote(code) + ")")
    }

    /** The Google app provides the tablet's speech recognizer; report whether it is there and turned on. */
    private fun googleSpeechState(): String = try {
        if (packageManager.getApplicationInfo("com.google.android.googlequicksearchbox", 0).enabled) "on" else "DISABLED"
    } catch (e: Exception) { "not installed" }

    private var voiceCands: List<android.content.ComponentName?> = emptyList()
    private var voiceIdx = -1
    private var voiceReady = false
    private var voiceWd: Runnable? = null

    /** Starts listening with the next speech service in the list; if one fails, the next is tried. */
    private fun startNextRecognizer(lastErr: String?) {
        voiceIdx++
        voiceReady = false
        voiceWd?.let { main.removeCallbacks(it) }
        if (voiceIdx >= voiceCands.size) { voiceErr(if (googleSpeechState() != "on") "nogoogle" else (lastErr ?: "e5")); return }
        val comp = voiceCands[voiceIdx]
        Ops.log(this, "Voice: trying " + (comp?.flattenToShortString() ?: "system default"))
        try { recognizer?.destroy() } catch (e: Exception) { }
        val r: android.speech.SpeechRecognizer
        try {
            r = if (comp != null) android.speech.SpeechRecognizer.createSpeechRecognizer(this, comp) else android.speech.SpeechRecognizer.createSpeechRecognizer(this)
        } catch (e: Exception) { startNextRecognizer("x:" + e.javaClass.simpleName); return }
        recognizer = r
        r.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { voiceReady = true; voiceWd?.let { main.removeCallbacks(it) }; js("window.hub&&hub.voiceState&&hub.voiceState()") }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(e: Int) {
                if (recognizer !== r) return
                voiceWd?.let { main.removeCallbacks(it) }
                if (e == 5 || e == 9) startNextRecognizer("e" + e) else voiceErr("e" + e)
            }
            override fun onResults(res: Bundle?) {
                if (recognizer !== r) return
                val said = res?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                Ops.log(this@MainActivity, "Voice heard: " + said)
                if (said.isEmpty()) voiceErr("e7") else js("window.hub&&hub.voiceCmd&&hub.voiceCmd(" + JSONObject.quote(said) + ")")
            }
            override fun onPartialResults(p: Bundle?) {}
            override fun onEvent(t: Int, p: Bundle?) {}
        })
        val i = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            .putExtra(android.speech.RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        val wd = Runnable { if (recognizer === r && !voiceReady) { Ops.log(this, "Voice: no answer from " + (comp?.packageName ?: "default") + ", trying the next"); startNextRecognizer("e5") } }
        voiceWd = wd
        main.postDelayed(wd, 3500)
        try { r.startListening(i) } catch (e: Exception) { Ops.log(this, "Voice: " + e.javaClass.simpleName + " from " + (comp?.packageName ?: "default")); startNextRecognizer("x:" + e.javaClass.simpleName) }
    }

    /** Listens inside the hub (no pop-up) when the tablet has a speech service and the hub may use the microphone. */
    private fun startCommandListening() {
        val haveService = android.speech.SpeechRecognizer.isRecognitionAvailable(this)
        val legacy = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        val haveLegacy = legacy.resolveActivity(packageManager) != null
        Ops.log(this, "Voice: tapped. speech service " + (if (haveService) "yes" else "no") + ", pop-up listener " + (if (haveLegacy) "yes" else "no") +
            ", hub microphone " + (if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) "allowed" else "NOT allowed"))
        if (!haveService && !haveLegacy) { voiceErr("nospeech"); return }
        if (haveService) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                voiceErr("permission"); return
            }
            // Try every speech service on the tablet (Google first, the system default last): some tablets refuse the default one.
            val cands = ArrayList<android.content.ComponentName?>()
            try {
                for (ri in packageManager.queryIntentServices(Intent(android.speech.RecognitionService.SERVICE_INTERFACE), 0)) {
                    val si = ri.serviceInfo ?: continue
                    cands.add(android.content.ComponentName(si.packageName, si.name))
                }
            } catch (e: Exception) { }
            cands.sortBy { if (it?.packageName?.contains("google") == true) 0 else 1 }
            cands.add(0, null)
            Ops.log(this, "Voice: Google app is " + googleSpeechState())
            Ops.log(this, "Voice: speech services: " + cands.joinToString(", ") { it?.flattenToShortString() ?: "system default" })
            voiceCands = cands
            voiceIdx = -1
            startNextRecognizer(null)
            return
        }
        val i = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Say a command")
        @Suppress("DEPRECATION") startActivityForResult(i, REQ_CMD)
    }

    /** Everything the hub remembers (app settings plus the page's own saved settings) as one JSON text. */
    private fun buildBackup(local: String): String {
        val root = JSONObject()
        root.put("app", "mazda-hub")
        root.put("version", try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (e: Exception) { "?" })
        val prefs = JSONObject()
        for ((key, v) in Ops.prefs(this).all) {
            if (key == "autolog") continue
            val o = JSONObject()
            var ok = true
            when (v) {
                is Boolean -> { o.put("t", "b"); o.put("v", v) }
                is Int -> { o.put("t", "i"); o.put("v", v) }
                is Long -> { o.put("t", "l"); o.put("v", v) }
                is Float -> { o.put("t", "f"); o.put("v", v.toDouble()) }
                is String -> { o.put("t", "s"); o.put("v", v) }
                else -> ok = false
            }
            if (ok) prefs.put(key, o)
        }
        root.put("prefs", prefs)
        root.put("local", try { JSONObject(local) } catch (e: Exception) { JSONObject() })
        return root.toString(2)
    }

    private fun applyBackup(text: String): String {
        val root = JSONObject(text)
        if (root.optString("app") != "mazda-hub") return "That file is not a Mazda Hub backup"
        val ed = Ops.prefs(this).edit()
        var n = 0
        val pr = root.optJSONObject("prefs")
        if (pr != null) {
            val keys = pr.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val o = pr.getJSONObject(key)
                when (o.optString("t")) {
                    "b" -> ed.putBoolean(key, o.getBoolean("v"))
                    "i" -> ed.putInt(key, o.getInt("v"))
                    "l" -> ed.putLong(key, o.getLong("v"))
                    "f" -> ed.putFloat(key, o.getDouble("v").toFloat())
                    "s" -> ed.putString(key, o.getString("v"))
                    else -> n--
                }
                n++
            }
        }
        ed.apply()
        val loc = root.optJSONObject("local")
        js("window.hub&&hub.restoreLocal&&hub.restoreLocal(" + (loc?.toString() ?: "{}") + ")")
        return "Restored " + n + " settings"
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_VOICE) {
            val t = if (resultCode == Activity.RESULT_OK)
                data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: "" else ""
            js("window.hub&&hub.voiceResult&&hub.voiceResult(" + JSONObject.quote(t) + ")")
        } else if (requestCode == REQ_CMD) {
            val t = if (resultCode == Activity.RESULT_OK)
                data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: "" else ""
            Ops.log(this, "Voice pop-up result " + resultCode + ": " + t)
            if (t.isEmpty()) voiceErr(if (resultCode == Activity.RESULT_OK) "e7" else "cancelled")
            else js("window.hub&&hub.voiceCmd&&hub.voiceCmd(" + JSONObject.quote(t) + ")")
        } else if (requestCode == REQ_BACKUP) {
            val uri = data?.data
            val text = pendingBackup
            pendingBackup = null
            if (resultCode == Activity.RESULT_OK && uri != null && text != null) {
                Thread {
                    val msg = try {
                        contentResolver.openOutputStream(uri, "wt")?.use { it.write(buildBackup(text).toByteArray(Charsets.UTF_8)) }
                        "Settings saved. Keep this file somewhere safe."
                    } catch (e: Exception) { "Backup failed: " + e.javaClass.simpleName }
                    js("window.hub&&hub.backupDone&&hub.backupDone(" + JSONObject.quote(msg) + ")")
                }.start()
            }
        } else if (requestCode == REQ_RESTORE) {
            val uri = data?.data
            if (resultCode == Activity.RESULT_OK && uri != null) {
                Thread {
                    val msg = try {
                        val txt = contentResolver.openInputStream(uri)?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
                        applyBackup(txt)
                    } catch (e: Exception) { "Restore failed: " + e.javaClass.simpleName }
                    js("window.hub&&hub.backupDone&&hub.backupDone(" + JSONObject.quote(msg) + ")")
                }.start()
            }
        } else if (requestCode == REQ_FILE) {
            fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCallback = null
        } else {
            @Suppress("DEPRECATION")
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    // As a home screen, the Back button should not close the hub.
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Intentionally empty
    }

    override fun onDestroy() {
        try { recognizer?.destroy() } catch (e: Exception) { }
        if (live === this) live = null
        clearNet()
        try { tts?.shutdown() } catch (e: Exception) { }
        netPool.shutdown()
        web.destroy()
        super.onDestroy()
    }

    /** Called from the hub page. */
    inner class Bridge {
        @JavascriptInterface fun http(id: Int, url: String) { httpGet(id, url) }

        /** Media volume as 0..100 */
        @JavascriptInterface fun getVolume(): Int = try {
            val a = audio(); val mx = a.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            if (mx <= 0) 0 else Math.round(a.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) * 100f / mx)
        } catch (e: Exception) { 0 }

        @JavascriptInterface fun setVolume(pct: Int): Int {
            try {
                val a = audio(); val mx = a.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                a.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, Math.round(pct.coerceIn(0, 100) * mx / 100f), 0)
            } catch (e: Exception) { }
            return getVolume()
        }

        @JavascriptInterface fun stepVolume(dir: Int): Int {
            try {
                audio().adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                    if (dir > 0) android.media.AudioManager.ADJUST_RAISE else android.media.AudioManager.ADJUST_LOWER, 0)
            } catch (e: Exception) { }
            return getVolume()
        }

        @JavascriptInterface fun toggleMute(): Boolean = try {
            val a = audio(); val m = a.isStreamMute(android.media.AudioManager.STREAM_MUSIC)
            a.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, if (m) android.media.AudioManager.ADJUST_UNMUTE else android.media.AudioManager.ADJUST_MUTE, 0)
            !m
        } catch (e: Exception) { false }

        @JavascriptInterface fun isMuted(): Boolean = try { audio().isStreamMute(android.media.AudioManager.STREAM_MUSIC) } catch (e: Exception) { false }

        /** Voice commands ("next", "pause", "navigate home" ...): the page decides what to do with the words. */
        @JavascriptInterface fun listenCmd(): Boolean {
            runOnUiThread { try { startCommandListening() } catch (e: Exception) { voiceErr("x:" + e.javaClass.simpleName) } }
            return true
        }

        @JavascriptInterface fun backup(local: String) {
            pendingBackup = local
            runOnUiThread {
                try {
                    val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/json").putExtra(Intent.EXTRA_TITLE, "mazda-hub-settings.json")
                    @Suppress("DEPRECATION") startActivityForResult(i, REQ_BACKUP)
                } catch (e: Exception) { js("window.hub&&hub.backupDone&&hub.backupDone('Backup is not available on this tablet')") }
            }
        }

        @JavascriptInterface fun restore() {
            runOnUiThread {
                try {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    @Suppress("DEPRECATION") startActivityForResult(i, REQ_RESTORE)
                } catch (e: Exception) { js("window.hub&&hub.backupDone&&hub.backupDone('Restore is not available on this tablet')") }
            }
        }

        @JavascriptInterface fun listen(): Boolean {
            return try {
                val i = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Where to?")
                runOnUiThread {
                    try { @Suppress("DEPRECATION") startActivityForResult(i, REQ_VOICE) }
                    catch (e: Exception) { js("window.hub&&hub.voiceResult&&hub.voiceResult('')") }
                }
                true
            } catch (e: Exception) { false }
        }

        @JavascriptInterface fun speak(text: String) {
            if (ttsMuted) return
            runOnUiThread {
                ensureTts()
                if (ttsReady) { takeFocus(); tts?.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "nav" + System.nanoTime()) }
            }
        }
        @JavascriptInterface fun stopSpeak() { runOnUiThread { try { tts?.stop() } catch (e: Exception) { }; dropFocus() } }
        @JavascriptInterface fun setMute(m: Boolean) { ttsMuted = m; if (m) stopSpeak() }

        @JavascriptInterface
        fun setKeepAwake(on: Boolean) {
            runOnUiThread {
                if (on && !Ops.sleeping()) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        @JavascriptInterface fun getApps(all: Boolean): String = try { Ops.musicApps(this@MainActivity, all).toString() } catch (e: Exception) { "[]" }

        /** The newest sound for the wave: "capture time|48 levels", empty when there is nothing new. */
        @JavascriptInterface fun wave(lag: String): String {
            waveLag = lag
            synchronized(waveNow) {
                if (!waveFresh || viz == null) return ""
                waveFresh = false; waveTaken = true; waveShown++
                val sb = StringBuilder().append(waveWall).append('|')
                for (i in waveNow.indices) { if (i > 0) sb.append(','); sb.append((waveNow[i] * 100).toInt()) }
                return sb.toString()
            }
        }
        @JavascriptInterface fun launchApp(pkg: String): Boolean { lastOutLaunch = SystemClock.elapsedRealtime(); return Ops.launchApp(this@MainActivity, pkg) }
        /** Opens an app asking Android to size its window to this box (screen pixels). Honoured only when freeform windows are enabled. */
        @JavascriptInterface fun launchAppIn(pkg: String, l: Int, t: Int, r: Int, b: Int): Boolean {
            if (freeOk() && pkg == "com.google.android.apps.maps" && showFreeMaps()) return true
            if (!MAPS_WINDOW) { lastOutLaunch = SystemClock.elapsedRealtime(); return Ops.launchApp(this@MainActivity, pkg) }   // v0.90: full screen, never a window on the pane
            val i = packageManager.getLaunchIntentForPackage(pkg) ?: return false
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return try {
                val o = android.app.ActivityOptions.makeBasic()
                val want = paneRect ?: android.graphics.Rect(l, t, r, b); if (floatRect != want) { calib = 0 }
                o.setLaunchBounds(adjusted(want))
                startActivity(i, o.toBundle()); floatPkg = pkg; floatRect = want; saveFloat(); true
            } catch (e: Exception) { Ops.launchApp(this@MainActivity, pkg) }
        }
        @JavascriptInterface fun getAppInfo(json: String): String = try {
            val a = JSONArray(json); Ops.appInfo(this@MainActivity, (0 until a.length()).map { a.getString(it) }).toString()
        } catch (e: Exception) { "[]" }
        /** The user picked another music app: make the hub follow it and start it where it left off. */
        @JavascriptInterface fun switchApp(pkg: String) {
            Ops.prefs(this@MainActivity).edit().putString("music_pkg", pkg).apply()
            val svc = NowPlayingService.inst
            if (svc != null && svc.resume(pkg)) { say("Playing " + pkg.substringAfterLast('.')); return }
            if (!Ops.launchApp(this@MainActivity, pkg)) return
            val id = ++runId
            for (d in longArrayOf(2500, 6000)) main.postDelayed({
                if (id != runId || Ops.musicActive(this@MainActivity)) return@postDelayed
                if (NowPlayingService.inst?.resume(pkg) != true) Ops.mediaKey(this@MainActivity, android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
            }, d)
            main.postDelayed({ if (id == runId) bringHubToFront(id) }, 7500)
        }
        @JavascriptInterface fun getVersion(): String = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (e: Exception) { "?" }
        /** Starts turn-by-turn to a place in the navigation app, in the hub's map pane. */
        /** Spoken destination (address or place name): Maps/Waze find it themselves, which works far better for businesses than our own search. */
        /** The page tells us where the map pane is (in pixels inside the page); we add where the page sits on the screen. */
        /** The last picture of the settled map, for the page's own pane. */
        @JavascriptInterface fun mapSnap(): String = this@MainActivity.snapJson()
        @JavascriptInterface fun setPane(l: Int, t: Int, r: Int, b: Int) {
            runOnUiThread {
                try {
                    val loc = IntArray(2); web.getLocationOnScreen(loc)
                    val nr = android.graphics.Rect(l + loc[0], t + loc[1], r + loc[0], b + loc[1])
                    val moved = paneRect != null && paneRect != nr
                    paneRect = nr
                    // v1.06: the pane changed size: put the open Maps window back on it
                    if (moved && freeShown && freeOk() && hubStarted && !sheetOpen) showFreeMaps()
                    if (tuckedPkg.isNotEmpty() && hubStarted && !sheetOpen && !handingOver() && !retryQueued && SystemClock.elapsedRealtime() >= pausedUntil && SystemClock.elapsedRealtime() - lastRestoreAt >= 3000 && SystemClock.elapsedRealtime() - lastOutLaunch >= 5000) {
                        ev("pane measured, bringing Maps back"); restoreMaps()
                    }
                    if (floatPkg.isNotEmpty()) {
                        val fr = floatRect
                        val moved = if (fr == null) 999 else Math.abs(fr.left - nr.left) + Math.abs(fr.top - nr.top) + Math.abs(fr.right - nr.right) + Math.abs(fr.bottom - nr.bottom)
                        if (moved > 6) {
                            if (fr == null || moved > 120) { calib = 0; adj.set(0, 0, 0, 0) }
                            floatRect = nr; saveFloat()
                        }
                    }
                } catch (e: Exception) { }
            }
        }

        /** A hub screen (Settings, apps, themes, music picker) opened: fold the Maps window so it cannot cover it. */
        @JavascriptInterface fun foldMaps() {
            runOnUiThread {
                sheetOpen = true
                if (freeShown && freeOk()) {
                    // Home is this hub: going Home shrinks the Maps window to its bubble so it cannot cover the menu
                    mapsAway()
                    return@runOnUiThread
                }
                val np = floatingNavPkg()
                if (np.isNotEmpty()) {
                    floatPkg = np; tuckedPkg = np
                    ignoreHomeUntil = SystemClock.elapsedRealtime() + 3000
                    if (isDefaultHome()) MixService.inst?.goHome() else MixService.inst?.minimizeFloating(np); ev("Folded Maps for a hub screen" + (if (isDefaultHome()) " (same as Home)" else " (hub is not the home app: used the minimize button)"))
                    // if it is still showing a moment later, use the slower way
                    main.postDelayed({ if (sheetOpen && floatingNavPkg().isNotEmpty()) { ev("Maps still showing over the hub screen, folding it again"); MixService.inst?.minimizeFloating(np) } }, 1800)
                }
            }
        }

        /** The hub screen closed: put Maps back on the pane. */
        @JavascriptInterface fun unfoldMaps() { runOnUiThread { sheetOpen = false; if (freeOk()) askPageForMaps(500L) else restoreMaps() } }
        @JavascriptInterface fun freeMaps(): Boolean = freeOk()
        /** Opens the tablet's Google assistant (Gemini) so a question can be asked aloud. */
        /** Waits for the spoken answer to end, then closes the assistant so the hub is left clean. */
        private fun watchAnswer() {
            val turn = ++askTurn
            asking = true
            var gone = 0
            // Gemini speaks on its own "assistant" volume (stream 11), which the hub's volume buttons don't touch
            try { audio().setStreamVolume(11, audio().getStreamMaxVolume(11), 0) } catch (e: Exception) { ev("could not raise assistant volume: " + e.message) }
            val resume = audio().isMusicActive
            if (resume) mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE)
            val start = android.os.SystemClock.elapsedRealtime()
            var spoke = false
            var quiet = 0L
            fun talking(): Boolean = try {
                audio().activePlaybackConfigurations.any {
                    val u = it.audioAttributes.usage
                    u == android.media.AudioAttributes.USAGE_MEDIA || u == android.media.AudioAttributes.USAGE_ASSISTANT
                }
            } catch (e: Exception) { false }
            fun finish() {
                asking = false
                if (resume) mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
                lastFree = 0L
                if (hubStarted) keepMaps()
            }
            fun close(tries: Int) {
                if (turn != askTurn) return
                val s = MixService.inst ?: run { finish(); return }
                if (tries == 0) s.showCurtain()
                if (s.assistantUp() && tries < 3) { s.goBack(); main.postDelayed({ close(tries + 1) }, 600); return }
                try { startActivity(MainActivity.open(this@MainActivity).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)) } catch (e: Exception) { }
                main.postDelayed({ finish() }, 600)
                main.postDelayed({ s.hideCurtain() }, 2600)
            }
            fun tick() {
                if (turn != askTurn) return
                val now = android.os.SystemClock.elapsedRealtime()
                // closed by hand: stop waiting
                gone = if (now - start > 6000 && MixService.inst?.assistantUp() == false) gone + 1 else 0
                if (gone >= 4) { finish(); return }
                if (now - start > 4000 && talking()) {
                    // while it is speaking, the volume keys act on the assistant channel: push it to the top
                    if (!spoke) repeat(10) { try { audio().adjustSuggestedStreamVolume(android.media.AudioManager.ADJUST_RAISE, 11, 0) } catch (e: Exception) { } }
                    spoke = true; quiet = 0L
                } else if (spoke && quiet == 0L) quiet = now
                val finished = spoke && quiet != 0L && now - quiet > 6000
                if (finished || (!spoke && now - start > 35000) || now - start > 90000) {
                    ev("assistant closing, answer heard=" + spoke)
                    close(0)
                } else main.postDelayed({ tick() }, 500)
            }
            main.postDelayed({ tick() }, 500)
        }

        private fun mediaKey(code: Int) {
            audio().dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
            audio().dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
        }

        private var askTurn = 0

        @JavascriptInterface fun askGoogle(): Boolean {
            // same as the system assistant gesture: the Gemini pop-up over the hub, not the whole Google app
            runOnUiThread {
                val ok = try { showAssist(null) } catch (e: Exception) { false }
                if (!ok) { js("window.hub&&hub.voiceErr&&hub.voiceErr('e5')"); return@runOnUiThread }
                watchAnswer()
                var done = false
                for (d in longArrayOf(1500L, 2600L, 4000L)) main.postDelayed({ if (!done) done = MixService.inst?.tapAssistMic() == true; if (d == 4000L) ev(if (done) "assistant listening" else "assistant mic button not found") }, d)
            }
            return true
        }
        /** "Stop navigation" by voice: reopening the driving view ends the Maps route. */
        @JavascriptInterface fun driveView() { runOnUiThread { if (freeOk() && !sheetOpen) showFreeMaps(Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:/?free=1&mode=d&entry=fnls")).setPackage("com.google.android.apps.maps")) } }
        /** Darker (+) or lighter (-) tint over the Maps window; returns the new strength in percent. */
        @JavascriptInterface fun mapTint(delta: Int): Int {
            val p = Ops.prefs(this@MainActivity)
            val v = (p.getInt("map_tint", 25) + delta).coerceIn(0, 60)
            p.edit().putInt("map_tint", v).apply()
            runOnUiThread { val r = paneRect; if (r != null && freeShown && !sheetOpen) MixService.inst?.showFrame(r, ringHue) }
            return v
        }
        /** The page asks for Maps on the pane (only when navigation is set to the Maps app). */
        @JavascriptInterface fun showMaps() { runOnUiThread { if (freeOk() && hubStarted && !sheetOpen && SystemClock.elapsedRealtime() - lastFree > 4000) showFreeMaps() } }
        /** Keeps Maps on the pane: only acts when the helper can see that the window is gone (closed or shrunk to its bubble). */
        @JavascriptInterface fun keepMaps() {
            runOnUiThread {
                val helper = MixService.inst ?: return@runOnUiThread
                if (asking || !freeOk() || sheetOpen || Ops.sleeping() || SystemClock.elapsedRealtime() - lastFree < 8000) return@runOnUiThread
                if (away()) { mapsStray(); return@runOnUiThread }
                val b = helper.floatBounds("com.google.android.apps.maps")
                val pane = paneRect
                if (b == null || b.width() < 300) { offPane = 0; helper.hideFrame(); showFreeMaps() }
                else if (pane != null && (Math.abs(b.left - pane.left) > 14 || Math.abs(b.top - pane.top) > 14 || Math.abs(b.right - pane.right) > 14 || Math.abs(b.bottom - pane.bottom) > 24)) {
                    // v1.13: dragged or pushed off its place (it stayed there, half over the buttons): put it back, once seen twice in a row
                    helper.hideFrame()
                    if (++offPane >= 2) { offPane = 0; ev("Maps off its pane at [" + b.left + "," + b.top + "," + b.right + "," + b.bottom + "], putting it back"); if (guiding()) showFreeMaps() else mapsAway { if (hubStarted && !sheetOpen) showFreeMaps() } }
                }
                else pane?.let { offPane = 0; freeShown = true; lastPane = android.graphics.Rect(it); helper.showFrame(it, ringHue); if (SystemClock.elapsedRealtime() - lastFree > 12000) helper.takeSnap(it) }
            }
        }

        @JavascriptInterface fun navigateQuery(pkg: String, query: String, l: Int, t: Int, r: Int, b: Int): Boolean {
            return try {
                val q = Uri.encode(query)
                val uri = if (pkg == "com.waze") Uri.parse("waze://?q=$q&navigate=yes") else Uri.parse("google.navigation:q=$q&mode=d")
                val i = Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (freeOk() && pkg == "com.google.android.apps.maps" && showFreeMaps(i)) return true
                if (!MAPS_WINDOW) { lastOutLaunch = SystemClock.elapsedRealtime(); startActivity(i); return true }   // v0.90: full screen
                val o = android.app.ActivityOptions.makeBasic(); val want = paneRect ?: android.graphics.Rect(l, t, r, b); if (floatRect != want) { calib = 0 }; o.setLaunchBounds(adjusted(want))
                startActivity(i, o.toBundle()); floatPkg = pkg; floatRect = want; saveFloat(); true
            } catch (e: Exception) { false }
        }

        @JavascriptInterface fun navigateIn(pkg: String, lat: Double, lon: Double, name: String, l: Int, t: Int, r: Int, b: Int): Boolean {
            return try {
                val uri = if (pkg == "com.waze") Uri.parse("waze://?ll=$lat,$lon&navigate=yes") else Uri.parse("google.navigation:q=$lat,$lon&mode=d")
                val i = Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (freeOk() && pkg == "com.google.android.apps.maps" && showFreeMaps(i)) return true
                if (!MAPS_WINDOW) { lastOutLaunch = SystemClock.elapsedRealtime(); startActivity(i); return true }   // v0.90: full screen
                val o = android.app.ActivityOptions.makeBasic(); val want = paneRect ?: android.graphics.Rect(l, t, r, b); if (floatRect != want) { calib = 0 }; o.setLaunchBounds(adjusted(want))
                startActivity(i, o.toBundle()); floatPkg = pkg; floatRect = want; saveFloat(); true
            } catch (e: Exception) { false }
        }
        @JavascriptInterface fun setThemeHue(h: Int) { ringHue = h; }
        @JavascriptInterface fun copyText(s: String) { runOnUiThread { try { (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("Mazda Hub report", s)) } catch (e: Exception) { } } }
        @JavascriptInterface fun clearLog() { Ops.prefs(this@MainActivity).edit().remove("autolog").apply(); MixService.events = emptyList() }
        @JavascriptInterface fun getAutoLog(): String = Ops.prefs(this@MainActivity).getString("autolog", "") ?: ""
        @JavascriptInterface fun getFloatCal(): String = calLog
        @JavascriptInterface fun getHideBars(): Boolean = Ops.prefs(this@MainActivity).getBoolean("hide_bars", false)
        @JavascriptInterface fun setHideBars(on: Boolean) { Ops.prefs(this@MainActivity).edit().putBoolean("hide_bars", on).apply(); runOnUiThread { goImmersive() } }
        @JavascriptInterface fun cleanNow(): String { cleanCaches(true); return "Cleaning" }
        @JavascriptInterface fun getCleanStatus(): String = lastClean
        @JavascriptInterface fun getFavs(): String = Ops.prefs(this@MainActivity).getString("favs", "") ?: ""
        @JavascriptInterface fun setFavs(json: String) { Ops.prefs(this@MainActivity).edit().putString("favs", json).apply() }

        @JavascriptInterface fun mediaKey(name: String) {
            val c = NowPlayingService.controller
            // one press on Play must start music even when the music app has been closed (nothing loaded to "toggle")
            if ((name == "toggle" || name == "play") && !Ops.musicActive(this@MainActivity) &&
                (c == null || (c.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) ?: "").isBlank())) {
                runOnUiThread { playNow() }; return
            }
            if (c != null) {
                val t = c.transportControls
                val playing = c.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING
                when (name) {
                    "play" -> t.play(); "pause" -> t.pause()
                    "toggle" -> if (playing) t.pause() else t.play()
                    "next" -> t.skipToNext(); "prev" -> t.skipToPrevious()
                }
            } else Ops.mediaKeyByName(this@MainActivity, name)
        }

        @JavascriptInterface fun seekTo(ms: Long): Boolean {
            val c = NowPlayingService.controller ?: return false
            c.transportControls.seekTo(ms); return true
        }

        /** Thumbs up / down: uses the app's rating if it has one, otherwise its thumbs custom actions. */
        @JavascriptInterface fun rate(kind: String): Boolean {
            val c = NowPlayingService.controller ?: return false
            try {
                val r = c.metadata?.getRating(android.media.MediaMetadata.METADATA_KEY_USER_RATING)
                if (r != null && r.ratingStyle == android.media.Rating.RATING_THUMB_UP_DOWN) {
                    val up = kind == "like"
                    val cur = if (!r.isRated) 0 else if (r.isThumbUp) 1 else -1
                    val next = if (up && cur == 1 || !up && cur == -1) android.media.Rating.newUnratedRating(android.media.Rating.RATING_THUMB_UP_DOWN) else android.media.Rating.newThumbRating(up)
                    c.transportControls.setRating(next); return true
                }
            } catch (e: Exception) { }
            val acts = c.playbackState?.customActions ?: return false
            val want = if (kind == "like") listOf("thumb_up", "thumbs_up", "thumbup", "thumbsup", "like", "love", "heart", "favorite", "favourite") else listOf("thumb_down", "thumbs_down", "thumbdown", "thumbsdown", "dislike")
            val hit = acts.firstOrNull { a ->
                val ic = try { createPackageContext(c.packageName, 0).resources.getResourceEntryName(a.icon) } catch (e: Exception) { "" }
                val k = (a.action + " " + a.name + " " + ic).lowercase()
                want.any { k.contains(it) } && (kind == "dislike" || !k.contains("dislike"))
            } ?: return false
            c.transportControls.sendCustomAction(hit, null); return true
        }
        /** Start a mix: the accessibility helper opens the player menu in the music app and taps "Start mix". */
        @JavascriptInterface fun startMix(artist: String, title: String): String {
            val c = NowPlayingService.controller ?: return "none"
            val pkg = c.packageName
            if (pkg == Ops.METRO) {
                c.transportControls.sendCustomAction(Ops.METRO_START_MIX, null)
                Ops.log(this@MainActivity, "Start mix: asked Metrolist")
                return "started"
            }
            val svc = MixService.inst
            if (svc == null) {
                // v0.82: only open Accessibility when the helper is really switched off. When it is switched on but Android
                // has not connected it yet (after an update, or after Android closed the app), wait for it instead.
                if (!helperSwitchedOn()) { openSetup("a11y"); return "needs-access" }
                Ops.log(this@MainActivity, "Start mix: helper is switched on but not connected yet, waiting for it")
                waitForHelper(0) { s -> Ops.launchApp(this@MainActivity, pkg); s.begin(pkg) }
                return "waiting"
            }
            Ops.launchApp(this@MainActivity, pkg)
            svc.begin(pkg)
            return "started"
        }
        /** v0.82: the button that replaced Dislike. Opens Liked music in YouTube Music and has the helper tap Shuffle. */
        @JavascriptInterface fun shuffleLiked(): String {
            val now = NowPlayingService.controller?.packageName ?: ""
            val pref = Ops.prefs(this@MainActivity).getString("music_pkg", "") ?: ""
            if (now == Ops.METRO || (now.isEmpty() && pref == Ops.METRO)) {
                val svc = NowPlayingService.inst ?: return "no-link"
                svc.metro("shuffle Liked music") { it.transportControls.playFromMediaId(Ops.METRO_SHUFFLE_LIKED, null) }
                return "started"
            }
            val pkg = listOf(now, pref).firstOrNull { it.contains("youtube") && it.contains("music") }
                ?: listOf("app.morphe.android.apps.youtube.music", "com.google.android.apps.youtube.music").firstOrNull { p -> try { packageManager.getPackageInfo(p, 0); true } catch (e: Exception) { false } }
                ?: return "not-yt"
            val i = Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/playlist?list=LM")).setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (packageManager.queryIntentActivities(i, 0).isEmpty()) return "no-link"
            Ops.log(this@MainActivity, "Shuffle Liked music: opening the playlist in " + pkg)
            runOnUiThread {
                try { startActivity(i) } catch (e: Exception) { Ops.log(this@MainActivity, "Shuffle Liked music: could not open (" + e.javaClass.simpleName + ")") }
                val s = MixService.inst
                if (s != null) s.shuffleLiked(pkg)
                else if (helperSwitchedOn()) waitForHelper(0) { h -> h.shuffleLiked(pkg) }
            }
            return if (MixService.inst != null || helperSwitchedOn()) "started" else "opened"
        }
        @JavascriptInterface fun mixNow(artist: String, title: String): String = startMix(artist, title)
        @JavascriptInterface fun cancelMix() { }
        @JavascriptInterface fun mixPending(): Boolean = false
        @JavascriptInterface fun getStatus(): String {
            val c = this@MainActivity
            val o = JSONObject()
            try {
                val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                o.put("net", if (caps == null) "off" else if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "online" else "limited")
            } catch (e: Exception) { o.put("net", "off") }
            try {
                val i = c.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val lv = i?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val sc = i?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100) ?: 100
                val st = i?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
                o.put("bat", if (lv < 0) 0 else lv * 100 / sc)
                o.put("chg", st == android.os.BatteryManager.BATTERY_STATUS_CHARGING || st == android.os.BatteryManager.BATTERY_STATUS_FULL)
            } catch (e: Exception) { o.put("bat", 0); o.put("chg", false) }
            return o.toString()
        }
        @JavascriptInterface fun getMixStatus(): String = (if (MixService.inst == null) "helper off" else "helper on") + ": " + MixService.status + " | Maps window: " + MixService.floatLog + " | Events: " + MixService.events.joinToString(" ; ")
        @JavascriptInterface fun getTrackDebug(): String {
            val c = NowPlayingService.controller ?: return "no player"
            val m = c.metadata
            return c.packageName + " id=" + (m?.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID) ?: "-") + " uri=" + (m?.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_URI) ?: "-") + " video=" + trackId(c).ifEmpty { "none" } + " | mix: " + MixService.status
        }

        @JavascriptInterface fun getRateDebug(): String = NowPlayingService.rateDbg

        @JavascriptInterface fun getNow(): String = NowPlayingService.lastNow
        @JavascriptInterface fun getNav(): String = NowPlayingService.lastNav
        @JavascriptInterface fun getNavDebug(): String {
            if (NowPlayingService.inst == null) return "Notification access is OFF for Mazda Hub"
            val seen = if (NowPlayingService.seen.isEmpty()) "no notifications yet" else "apps seen: " + NowPlayingService.seen.joinToString(", ") + " (* = ongoing)"
            val nav = if (NowPlayingService.dbg.isEmpty()) "no Maps/Waze notification" else NowPlayingService.dbg.joinToString(" | ")
            return "Access is on. $seen. Navigation: $nav"
        }
        @JavascriptInterface fun getNavApps(): String = try { Ops.navApps(this@MainActivity).toString() } catch (e: Exception) { "[]" }

        @JavascriptInterface fun setMusic(pkg: String) { Ops.prefs(this@MainActivity).edit().putString("music_pkg", pkg).apply() }

        @JavascriptInterface fun getSetup(): String {
            val c = this@MainActivity
            val p = Ops.prefs(c)
            val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
            val mem = android.app.ActivityManager.MemoryInfo()
            (c.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(mem)
            val o = JSONObject()
            o.put("overlay", Settings.canDrawOverlays(c))
            o.put("write", Settings.System.canWrite(c))
            o.put("battery", pm.isIgnoringBatteryOptimizations(c.packageName))
            o.put("notif", NowPlayingService.inst != null || android.provider.Settings.Secure.getString(c.contentResolver, "enabled_notification_listeners")?.contains(c.packageName) == true)
            o.put("a11y", MixService.inst != null)
            o.put("loc", checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
            o.put("gps", packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS))
            o.put("mic", checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            o.put("btPerm", Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)
            o.put("carAddr", p.getString("car_addr", ""))
            o.put("carName", p.getString("car_name", ""))
            o.put("auto", p.getBoolean("auto", false))
            o.put("music", p.getString("music_pkg", ""))
            o.put("delay", p.getInt("delay_s", 8))
            o.put("lowRam", mem.totalMem < 3_500_000_000L)
            o.put("model", Build.MODEL)
            return o.toString()
        }

        @JavascriptInterface fun openSetup(which: String) {
            runOnUiThread {
                val c = this@MainActivity
                val pkg = Uri.parse("package:" + c.packageName)
                try {
                    when (which) {
                        "overlay" -> startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg))
                        "write" -> startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkg))
                        "battery" -> startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg))
                        "notif" -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        "a11y" -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        "android" -> startActivity(Intent(Settings.ACTION_SETTINGS))
                        "wifi" -> startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                        "pip" -> startActivity(Intent("android.settings.PICTURE_IN_PICTURE_SETTINGS"))
                        "loc" -> requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_LOC)
                        "mic" -> requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                        "bt" -> if (Build.VERSION.SDK_INT >= 31) requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT)
                        "home" -> startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
                    }
                } catch (e: Exception) {
                    try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)) } catch (e2: Exception) { }
                }
            }
        }

        @JavascriptInterface fun getBtDevices(): String {
            val arr = JSONArray()
            try {
                val ad: BluetoothAdapter? = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                ad?.bondedDevices?.forEach { d ->
                    arr.put(JSONObject().put("name", d.name ?: d.address).put("addr", d.address))
                }
            } catch (e: SecurityException) { }
            return arr.toString()
        }

        @JavascriptInterface fun setCar(addr: String, name: String) {
            Ops.prefs(this@MainActivity).edit().putString("car_addr", addr).putString("car_name", name).apply()
        }

        @JavascriptInterface fun setAuto(on: Boolean) { Ops.prefs(this@MainActivity).edit().putBoolean("auto", on).apply() }

        @JavascriptInterface fun setDelay(sec: Int) { Ops.prefs(this@MainActivity).edit().putInt("delay_s", sec.coerceIn(3, 30)).apply() }

        @JavascriptInterface fun testAuto() { runOnUiThread { autoStart(true) } }
    }

    companion object {
        /** The hub's own screen, always the same copy: as home screen when it is the home app. */
        fun open(c: Context): Intent {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val mine = try { c.packageManager.resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName == c.packageName } catch (e: Exception) { false }
            return if (mine) home.setComponent(android.content.ComponentName(c, MainActivity::class.java)) else Intent(c, MainActivity::class.java)
        }

        private const val REQ_FILE = 1001
        private const val REQ_BT = 1002
        private const val REQ_MIC = 1003
        private const val REQ_LOC = 1004
        private const val REQ_VOICE = 1005
        private const val REQ_CMD = 1006
        private const val REQ_BACKUP = 1007
        private const val REQ_RESTORE = 1008
        @Volatile var live: MainActivity? = null
        @Volatile var runIdShared = 0
        /** v0.90: maps now run on the car's own screen (Android Auto). The hub never puts a Google Maps / Waze window on the tablet's map pane. */
        const val MAPS_WINDOW = false
        @Volatile var autoStartedAt = -1_000_000L
    }
}
