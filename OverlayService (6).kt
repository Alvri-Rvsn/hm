package com.example.overlaybutton

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as LP
import android.widget.ImageView
import android.widget.Toast
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Foreground service (tanpa Aksesibilitas):
 *  - Overlay gambar (tembus sentuh) lewat izin "Tampil di atas aplikasi lain".
 *  - MediaProjection membaca piksel layar HANYA di dalam dua kotak kecil (ROI). Sentuhan jari tidak disentuh sama sekali.
 *
 *  Mode otomatis (bawaan):
 *   1. ROI "ikon" menutupi ikon teropong di game. Bentuk ikon berubah saat zoom aktif
 *      (teropong kecil + dua lingkaran) vs tidak zoom (teropong besar + satu lingkaran).
 *      Dibedakan lewat persentase piksel putih di bagian tengah ikon.
 *   2. ROI "slider" menutupi separuh kiri lingkaran putih (bulb) di slider zoom game. Posisi bulb
 *      dibaca tiap frame, lalu ukuran overlay mengikuti (animasi halus, jadi saat bulb lompat karena
 *      di-tap, overlay ikut meluncur ke ukuran baru).
 *
 *  Mode manual (matikan "Deteksi otomatis"): perilaku lama (deteksi penurunan terang tombol + tombol zoom).
 */
class OverlayService : Service() {
    private lateinit var windowManager: WindowManager
    private lateinit var imageView: ImageView
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }
    private val density by lazy { resources.displayMetrics.density }
    private var loadedUri: String? = null
    private var overlaysReady = false

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> applySettings() }

    private inner class Btn(
        val key: String, val kind: Int, val fx: Float, val fy: Float,
        val defW: Int, val defH: Int, val defAlpha: Int, val res: Int
    ) {
        lateinit var view: ImageView
        lateinit var params: LP
        var dragging = false
        var dragDownX = 0f
        var dragDownY = 0f
        var dragStartX = 0
        var dragStartY = 0
        val isZoom: Boolean get() = kind == K_ZOOM
        /** Bingkai penanda ROI digambar di LUAR area ROI supaya tidak mengganggu pembacaan piksel. */
        val margin: Int get() = if (isZoom) 0 else dp(MARK_DP)
    }

    private val buttons = mutableListOf<Btn>()
    private var roiBtn: Btn? = null      // kotak ikon teropong
    private var sliderBtn: Btn? = null   // kotak slider zoom
    private var lastToggle = 0L

    // ---- zoom manual (mode lama) ----
    private var zoomActive = false
    private var zoomP = 0.5f
    private var zoomBase = 1f
    private var zoomFactor = 1f
    private var zoomLastFrame = 0L

    // ---- zoom otomatis (ikut slider game) ----
    @Volatile private var scoped = false
    private var scopeVotes = 0
    private var followCur = 1f
    private var followTarget = 1f
    private var followRunning = false

    // ---- deteksi piksel ----
    private var projection: MediaProjection? = null
    private var vDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var capThread: HandlerThread? = null
    private var capHandler: Handler? = null
    @Volatile private var roiL = 0
    @Volatile private var roiT = 0
    @Volatile private var roiR = 0
    @Volatile private var roiB = 0
    @Volatile private var sL = 0
    @Volatile private var sT = 0
    @Volatile private var sR = 0
    @Volatile private var sB = 0
    @Volatile private var screenW = 1
    @Volatile private var screenH = 1
    @Volatile private var baseline = -1f
    private var pressed = false
    private var pressedSince = 0L
    private var lastFrameAt = 0L
    private val hist = IntArray(256)

    // ------------------------------------------------------------------ siklus hidup

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Wajib: startForeground (tipe mediaProjection) SEBELUM MediaProjection dibuat.
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        prefs.edit().putBoolean("running", true).apply()

        try {
            if (!overlaysReady) setupOverlays()
            @Suppress("DEPRECATION")
            val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
            val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
            if (data != null && projection == null) startCapture(code, data)
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal memulai: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "WTM Custom Sight", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("WTM Custom Sight aktif")
            .setContentText("Ketuk untuk membuka pengaturan")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_tile), "Berhenti", stop).build())
            .setOngoing(true)
            .build()
    }

    // ------------------------------------------------------------------ ukuran layar & jendela overlay

    private fun dp(v: Int) = (v * density).toInt()

    /**
     * Ukuran layar NYATA saat ini. Sengaja lewat Display (bukan currentWindowMetrics milik Service):
     * metrik Service bisa tertinggal di orientasi tegak sehingga tombol tidak bisa digeser melewati
     * ~1080 px (bug "bentol di tengah layar" saat landscape).
     */
    private fun realSize(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        val d = (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)
        if (d != null) {
            @Suppress("DEPRECATION")
            d.getRealMetrics(dm)
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
        }
        return dm.widthPixels to dm.heightPixels
    }

    private fun orient(): String {
        val (w, h) = realSize()
        return if (w > h) "l" else "p"
    }

    private fun posKey(b: Btn, axis: String) = "${b.key}_${axis}_${orient()}"
    private fun moveMode() = prefs.getBoolean("move_mode", false)
    private fun autoMode() = prefs.getBoolean("auto_mode", true)

    /** Posisi bawaan (pecahan layar) bila belum pernah digeser untuk orientasi ini. */
    private fun defPos(b: Btn, axis: String): Int {
        val (sw, sh) = realSize()
        return if (axis == "x") (b.fx * sw).toInt() - b.margin else (b.fy * sh).toInt() - b.margin
    }

    private fun lp(w: Int, h: Int, extraFlags: Int): LP =
        LP(
            w, h, LP.TYPE_APPLICATION_OVERLAY,
            extraFlags or LP.FLAG_NOT_FOCUSABLE or LP.FLAG_LAYOUT_IN_SCREEN or LP.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = LP.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

    private fun setupOverlays() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val (w, h) = realSize()
        screenW = w
        screenH = h
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        // Android 12+: jendela overlay yang tembus sentuh WAJIB berupa NOT_TOUCHABLE dan alpha jendela <= 0.8,
        // kalau tidak sentuhan ke game di belakangnya diblokir sistem.
        windowManager.addView(
            imageView,
            lp(LP.MATCH_PARENT, LP.MATCH_PARENT, LP.FLAG_NOT_TOUCHABLE).apply { alpha = PASS_THROUGH_ALPHA }
        )
        // Posisi/ukuran bawaan diambil dari screenshot referensi 2400x1080 (bisa digeser di mode atur posisi).
        createButton(Btn("roi", K_SCOPE, 533f / 2400f, 697f / 1080f,
            Defaults.refDp(this, 145f), Defaults.refDp(this, 145f), 35, R.drawable.ic_roi))
        createButton(Btn("slider", K_SLIDER, 1544f / 2400f, 200f / 1080f,
            Defaults.refDp(this, 44f), Defaults.refDp(this, 290f), 35, R.drawable.ic_roi))
        createButton(Btn("zoom", K_ZOOM, 0.04f, 0.5f, 56, 140, 12, R.drawable.ic_zoom))

        if (autoMode() && prefs.getBoolean("only_scoped", true)) {
            prefs.edit().putBoolean("visible", false).apply()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        overlaysReady = true
        applySettings()
        handler.postDelayed(sizeWatcher, SIZE_WATCH_MS)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createButton(b: Btn) {
        b.view = ImageView(this).apply {
            setImageResource(b.res)
            scaleType = ImageView.ScaleType.FIT_XY
            if (!b.isZoom) setColorFilter(if (b.kind == K_SLIDER) COLOR_SLIDER else COLOR_IDLE)
        }
        b.params = lp(
            dp(prefs.getInt("${b.key}_w", b.defW).coerceIn(MIN_DP, MAX_DP)) + 2 * b.margin,
            dp(prefs.getInt("${b.key}_h", b.defH).coerceIn(MIN_DP, MAX_DP)) + 2 * b.margin,
            LP.FLAG_NOT_TOUCHABLE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt(posKey(b, "x"), defPos(b, "x"))
            y = prefs.getInt(posKey(b, "y"), defPos(b, "y"))
            alpha = PASS_THROUGH_ALPHA
        }
        b.view.setOnTouchListener { _, e -> onButtonTouch(b, e) }
        windowManager.addView(b.view, b.params)
        buttons += b
        if (b.kind == K_SCOPE) roiBtn = b
        if (b.kind == K_SLIDER) sliderBtn = b
    }

    private fun onButtonTouch(b: Btn, e: MotionEvent): Boolean {
        try {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (moveMode()) {
                        b.dragging = true
                        b.dragDownX = e.rawX
                        b.dragDownY = e.rawY
                        b.dragStartX = b.params.x
                        b.dragStartY = b.params.y
                    } else if (b.isZoom && !autoMode()) {
                        startZoom(fractionY(b, e))
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (b.dragging) {
                        val (sw, sh) = realSize()
                        b.params.x = (b.dragStartX + (e.rawX - b.dragDownX).toInt())
                            .coerceIn(0, (sw - b.params.width).coerceAtLeast(0))
                        b.params.y = (b.dragStartY + (e.rawY - b.dragDownY).toInt())
                            .coerceIn(0, (sh - b.params.height).coerceAtLeast(0))
                        runCatching { windowManager.updateViewLayout(b.view, b.params) }
                    } else if (b.isZoom && zoomActive) {
                        zoomP = fractionY(b, e)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (b.dragging) {
                        b.dragging = false
                        prefs.edit()
                            .putInt(posKey(b, "x"), b.params.x)
                            .putInt(posKey(b, "y"), b.params.y)
                            .apply()
                    } else if (b.isZoom && zoomActive) {
                        stopZoom()
                    }
                }
            }
        } catch (_: Exception) {
        }
        return true
    }

    private fun fractionY(b: Btn, e: MotionEvent): Float {
        val h = if (b.view.height > 0) b.view.height else b.params.height
        return (e.y / h).coerceIn(0f, 1f)
    }

    private fun toggleOverlay() {
        val now = SystemClock.uptimeMillis()
        if (now - lastToggle < 250) return
        lastToggle = now
        prefs.edit().putBoolean("visible", !prefs.getBoolean("visible", false)).apply()
    }

    /** Pantau rotasi layar (cadangan untuk onConfigurationChanged yang kadang telat/tidak datang). */
    private val sizeWatcher = object : Runnable {
        override fun run() {
            if (!overlaysReady) return
            val (w, h) = realSize()
            if (w != screenW || h != screenH) onScreenChanged()
            handler.postDelayed(this, SIZE_WATCH_MS)
        }
    }

    private fun onScreenChanged() {
        val (w, h) = realSize()
        screenW = w
        screenH = h
        runCatching { resizeCapture() }
        applySettings()
    }

    // ------------------------------------------------------------------ zoom manual (mode lama, 100%..200%)

    private fun startZoom(fraction: Float) {
        if (zoomActive) return
        zoomActive = true
        zoomBase = prefs.getInt("scale", 100).coerceIn(20, 300) / 100f
        zoomFactor = prefs.getInt("zoom", 100).coerceIn(100, 200) / 100f
        zoomP = fraction
        zoomLastFrame = SystemClock.uptimeMillis()
        handler.post(zoomTick)
    }

    private fun stopZoom() {
        handler.removeCallbacks(zoomTick)
        zoomActive = false
        prefs.edit().putInt("zoom", (zoomFactor * 100).roundToInt().coerceIn(100, 200)).apply()
    }

    private val zoomTick = object : Runnable {
        override fun run() {
            if (!zoomActive) return
            val now = SystemClock.uptimeMillis()
            val dt = (now - zoomLastFrame).coerceAtMost(50L) / 1000f
            zoomLastFrame = now
            var d = (0.5f - zoomP) * 2f          // atas = +, bawah = -
            if (abs(d) < DEADZONE) d = 0f
            if (d != 0f) {
                zoomFactor = (zoomFactor * exp(d * ZOOM_RATE * dt)).coerceIn(1f, 2f)
                val s = zoomBase * zoomFactor
                imageView.scaleX = s
                imageView.scaleY = s
            }
            handler.postDelayed(this, FRAME_MS)
        }
    }

    // ------------------------------------------------------------------ zoom otomatis (ikut slider game)

    private fun applyScale() {
        if (!overlaysReady) return
        val base = prefs.getInt("scale", 100).coerceIn(20, 300) / 100f
        val z = if (autoMode()) followCur else prefs.getInt("zoom", 100).coerceIn(100, 200) / 100f
        imageView.scaleX = base * z
        imageView.scaleY = base * z
    }

    private val followTick = object : Runnable {
        override fun run() {
            val d = followTarget - followCur
            if (abs(d) < 0.002f) {
                followCur = followTarget
                applyScale()
                followRunning = false
                return
            }
            followCur += d * FOLLOW_EASE   // meluncur halus ke ukuran baru
            applyScale()
            handler.postDelayed(this, FRAME_MS)
        }
    }

    private fun setFollowTarget(t: Float) {
        if (abs(t - followTarget) < 0.01f) return
        followTarget = t
        if (!followRunning) {
            followRunning = true
            handler.post(followTick)
        }
    }

    /** Main thread. top = 1 bila bulb di paling atas slider, 0 bila di paling bawah. */
    private fun onSlider(top: Float) {
        if (!scoped || !autoMode()) return
        val p = if (prefs.getBoolean("slider_inv", false)) 1f - top else top
        val zmax = prefs.getInt("zmax", 300).coerceIn(110, 1000) / 100f
        setFollowTarget(exp(p * ln(zmax)))   // zoom geometris: terasa rata di sepanjang slider
    }

    /** Main thread. Dipanggil saat ikon teropong berubah antara "zoom" dan "tidak zoom". */
    private fun onScopeChanged(on: Boolean) {
        roiBtn?.view?.setColorFilter(if (on) COLOR_PRESSED else COLOR_IDLE)
        followCur = 1f
        followTarget = 1f
        if (prefs.getBoolean("only_scoped", true)) {
            prefs.edit().putBoolean("visible", on).apply()
        }
        applySettings()
    }

    // ------------------------------------------------------------------ MediaProjection + deteksi

    private fun even(v: Float) = (v.toInt() and 1.inv()).coerceAtLeast(2)

    private fun startCapture(code: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(code, data) ?: return
        projection = proj

        val thread = HandlerThread("sight-capture").also { it.start() }
        capThread = thread
        val ch = Handler(thread.looper)
        capHandler = ch

        // Android 14+: callback wajib didaftarkan sebelum createVirtualDisplay.
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { stopSelf() }
            }
        }, ch)

        val (w, h) = realSize()
        screenW = w
        screenH = h
        val cw = even(w * CAPTURE_SCALE)
        val chh = even(h * CAPTURE_SCALE)
        val r = ImageReader.newInstance(cw, chh, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ onFrame(it) }, ch)
        reader = r
        vDisplay = proj.createVirtualDisplay(
            "wtm-sight", cw, chh, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, ch
        )
    }

    /** Putar layar: ubah ukuran VirtualDisplay yang sama (createVirtualDisplay hanya boleh sekali per izin di Android 14+). */
    private fun resizeCapture() {
        val vd = vDisplay ?: return
        val ch = capHandler ?: return
        val (w, h) = realSize()
        screenW = w
        screenH = h
        val cw = even(w * CAPTURE_SCALE)
        val chh = even(h * CAPTURE_SCALE)
        val nr = ImageReader.newInstance(cw, chh, PixelFormat.RGBA_8888, 2)
        nr.setOnImageAvailableListener({ onFrame(it) }, ch)
        vd.resize(cw, chh, resources.displayMetrics.densityDpi)
        vd.surface = nr.surface
        reader?.close()
        reader = nr
        baseline = -1f
    }

    private fun updateRoiRect() {
        roiBtn?.let { b ->
            val p = b.params
            roiL = p.x + b.margin
            roiT = p.y + b.margin
            roiR = p.x + p.width - b.margin
            roiB = p.y + p.height - b.margin
        }
        sliderBtn?.let { b ->
            val p = b.params
            sL = p.x + b.margin
            sT = p.y + b.margin
            sR = p.x + p.width - b.margin
            sB = p.y + p.height - b.margin
        }
    }

    /** Berjalan di thread capture. Hanya membaca piksel di dalam ROI. */
    private fun onFrame(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return
        try {
            val now = SystemClock.uptimeMillis()
            if (now - lastFrameAt < FRAME_GAP_MS) return
            lastFrameAt = now
            if (moveMode()) return

            val sx = img.width.toFloat() / screenW
            val sy = img.height.toFloat() / screenH
            val x0 = (roiL * sx).toInt().coerceIn(0, img.width - 1)
            val x1 = (roiR * sx).toInt().coerceIn(x0 + 1, img.width)
            val y0 = (roiT * sy).toInt().coerceIn(0, img.height - 1)
            val y1 = (roiB * sy).toInt().coerceIn(y0 + 1, img.height)

            // Kotak tengah ROI (35%..65%): di sini bentuk ikon paling berbeda antara "zoom" dan "tidak zoom".
            val cx0 = x0 + (x1 - x0) * 35 / 100
            val cx1 = x0 + (x1 - x0) * 65 / 100
            val cy0 = y0 + (y1 - y0) * 35 / 100
            val cy1 = y0 + (y1 - y0) * 65 / 100

            val plane = img.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixStride = plane.pixelStride
            java.util.Arrays.fill(hist, 0)
            var count = 0
            var cCount = 0
            var cWhite = 0
            var zWhite = 0   // mode zona: piksel putih murni di seluruh ROI
            var zDark = 0    // mode zona: piksel gelap di seluruh ROI
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val i = y * rowStride + x * pixStride
                    val rr = buf.get(i).toInt() and 0xFF
                    val gg = buf.get(i + 1).toInt() and 0xFF
                    val bb = buf.get(i + 2).toInt() and 0xFF
                    val lum = (rr * 77 + gg * 150 + bb * 29) shr 8
                    hist[lum]++
                    count++
                    if (rr > ZONE_WHITE && gg > ZONE_WHITE && bb > ZONE_WHITE) zWhite++
                    else if (rr < ZONE_DARK && gg < ZONE_DARK && bb < ZONE_DARK) zDark++
                    if (x >= cx0 && x < cx1 && y >= cy0 && y < cy1) {
                        cCount++
                        if (lum >= WHITE_LUM) cWhite++
                    }
                    x += 2
                }
                y += 2
            }
            if (count == 0) return

            if (autoMode()) {
                if (prefs.getBoolean("zone_mode", false)) {
                    evaluateZone(zWhite, zDark, count)
                } else if (cCount > 0) {
                    evaluateScope(cWhite.toFloat() / cCount)
                }
                if (scoped) scanSlider(buf, rowStride, pixStride, img.width, img.height, sx, sy)
            } else {
                // Mode manual (lama): rata-rata kecerahan 15% piksel paling terang (= outline putih tombol).
                val take = (count * 0.15f).toInt().coerceAtLeast(1)
                var left = take
                var sum = 0L
                var level = 255
                while (level >= 0 && left > 0) {
                    val n = minOf(hist[level], left)
                    sum += n.toLong() * level
                    left -= n
                    level--
                }
                evaluate(sum.toFloat() / take, now)
            }
        } catch (_: Exception) {
        } finally {
            img.close()
        }
    }

    /** Thread capture. ratio = porsi piksel putih di tengah ikon: kecil = ikon zoom, besar = ikon biasa. */
    private fun evaluateScope(ratio: Float) {
        val thr = prefs.getInt("scope_thr", 60).coerceIn(20, 95) / 100f
        val want = when {
            ratio < thr - SCOPE_HYST -> true
            ratio > thr + SCOPE_HYST -> false
            else -> scoped
        }
        if (want == scoped) {
            scopeVotes = 0
            return
        }
        scopeVotes++
        if (scopeVotes >= SCOPE_VOTES) {   // harus konsisten beberapa frame berturut-turut
            scopeVotes = 0
            scoped = want
            handler.post { onScopeChanged(want) }
        }
    }

    /**
     * Thread capture. Mode zona (diadaptasi dari APK lama): zoom dianggap aktif bila di dalam kotak ikon
     * ada cukup piksel putih murni DAN cukup piksel gelap (tampilan scope biasanya campuran keduanya).
     * Ambang = persen dari jumlah piksel yang dibaca; bawaan lama 4% putih dan 3% gelap.
     */
    private fun evaluateZone(white: Int, dark: Int, total: Int) {
        if (total <= 0) return
        val needW = (total * prefs.getInt("zone_white", 4).coerceIn(1, 90) / 100).coerceAtLeast(2)
        val needD = (total * prefs.getInt("zone_dark", 3).coerceIn(1, 90) / 100).coerceAtLeast(2)
        val want = white >= needW && dark >= needD
        if (want == scoped) {
            scopeVotes = 0
            return
        }
        scopeVotes++
        if (scopeVotes >= SCOPE_VOTES) {   // konsisten beberapa frame berturut-turut, anti kedip
            scopeVotes = 0
            scoped = want
            handler.post { onScopeChanged(want) }
        }
    }

    /**
     * Thread capture. ROI slider menutupi separuh kiri lingkaran putih (bulb) sampai tengah batang.
     * Baris yang >= 35% putih terang = bulb. Tengah bulb dipetakan ke 0..1 sepanjang tinggi ROI.
     */
    private fun scanSlider(buf: ByteBuffer, rs: Int, ps: Int, iw: Int, ih: Int, sx: Float, sy: Float) {
        val l = (sL * sx).toInt().coerceIn(0, iw - 1)
        val r = (sR * sx).toInt().coerceIn(l + 1, iw)
        val t = (sT * sy).toInt().coerceIn(0, ih - 1)
        val b = (sB * sy).toInt().coerceIn(t + 1, ih)
        val w = r - l
        var runStart = -1
        var bestStart = -1
        var bestLen = 0
        var y = t
        while (y <= b) {
            var isRow = false
            if (y < b) {
                var white = 0
                var x = l
                while (x < r) {
                    val i = y * rs + x * ps
                    val lum = ((buf.get(i).toInt() and 0xFF) * 77 +
                        (buf.get(i + 1).toInt() and 0xFF) * 150 +
                        (buf.get(i + 2).toInt() and 0xFF) * 29) shr 8
                    if (lum >= BULB_LUM) white++
                    x++
                }
                isRow = white * 100 >= w * BULB_ROW_PCT
            }
            if (isRow) {
                if (runStart < 0) runStart = y
            } else if (runStart >= 0) {
                val len = y - runStart
                if (len > bestLen) {
                    bestLen = len
                    bestStart = runStart
                }
                runStart = -1
            }
            y++
        }
        if (bestLen < MIN_BULB_ROWS) return
        val rad = bestLen / 2f
        val span = (b - t) - 2f * rad
        if (span < 2f) return
        val cy = bestStart + rad
        val top = (1f - (cy - t - rad) / span).coerceIn(0f, 1f)   // 1 = bulb di paling atas
        handler.post { onSlider(top) }
    }

    // Mode manual (lama)
    private fun evaluate(f: Float, now: Long) {
        if (baseline < 0f) baseline = f
        val sens = prefs.getInt("sens", 15).coerceIn(3, 80) / 100f
        val threshold = baseline * sens
        val drop = baseline - f
        if (!pressed) {
            if (drop >= threshold && baseline > MIN_BASELINE) {
                pressed = true
                pressedSince = now
                handler.post { onPressChanged(true) }
            } else {
                // Baseline naik cepat, turun pelan, dan hanya belajar saat tombol dalam keadaan lepas.
                baseline = if (f > baseline) f else baseline * 0.97f + f * 0.03f
            }
        } else if (drop < threshold * 0.5f || now - pressedSince > MAX_PRESS_MS) {
            if (now - pressedSince > MAX_PRESS_MS) baseline = f
            pressed = false
            handler.post { onPressChanged(false) }
        }
    }

    private fun onPressChanged(on: Boolean) {
        roiBtn?.view?.setColorFilter(if (on) COLOR_PRESSED else COLOR_IDLE)
        if (prefs.getBoolean("hold_mode", false)) {
            prefs.edit().putBoolean("visible", on).apply()
        } else if (on) {
            toggleOverlay()
        }
    }

    private fun stopCapture() {
        runCatching { reader?.setOnImageAvailableListener(null, null) }
        runCatching { vDisplay?.release() }
        runCatching { reader?.close() }
        runCatching { projection?.stop() }
        runCatching { capThread?.quitSafely() }
        vDisplay = null
        reader = null
        projection = null
        capThread = null
        capHandler = null
    }

    // ------------------------------------------------------------------ pengaturan

    private fun applySettings() {
        if (!overlaysReady) return
        try {
            applyButtons()
            applyImage()
        } catch (_: Exception) {
        }
    }

    private fun applyButtons() {
        val (sw, sh) = realSize()
        val editing = moveMode()
        val auto = autoMode()
        for (b in buttons) {
            val p = b.params
            val w = dp(prefs.getInt("${b.key}_w", b.defW).coerceIn(MIN_DP, MAX_DP)) + 2 * b.margin
            val h = dp(prefs.getInt("${b.key}_h", b.defH).coerceIn(MIN_DP, MAX_DP)) + 2 * b.margin
            var changed = false
            if (!b.dragging) {
                val x = prefs.getInt(posKey(b, "x"), defPos(b, "x")).coerceIn(0, (sw - w).coerceAtLeast(0))
                val y = prefs.getInt(posKey(b, "y"), defPos(b, "y")).coerceIn(0, (sh - h).coerceAtLeast(0))
                if (p.width != w || p.height != h || p.x != x || p.y != y) {
                    p.width = w; p.height = h; p.x = x; p.y = y
                    changed = true
                }
            }
            // Tombol zoom manual hanya aktif di mode manual. ROI hanya bisa disentuh saat mode atur posisi;
            // di luar itu tembus sentuh (alpha jendela <= 0.8).
            val touchable = (b.isZoom && !auto) || editing
            val newFlags = if (touchable) p.flags and LP.FLAG_NOT_TOUCHABLE.inv() else p.flags or LP.FLAG_NOT_TOUCHABLE
            val newAlpha = if (touchable) 1f else PASS_THROUGH_ALPHA
            if (newFlags != p.flags || newAlpha != p.alpha) {
                p.flags = newFlags
                p.alpha = newAlpha
                changed = true
            }
            b.view.alpha = if (editing) 1f else prefs.getInt("${b.key}_alpha", b.defAlpha).coerceIn(0, 100) / 100f
            val vis = if (b.isZoom && auto && !editing) View.GONE else View.VISIBLE
            if (b.view.visibility != vis) b.view.visibility = vis
            if (changed) runCatching { windowManager.updateViewLayout(b.view, p) }
        }
        updateRoiRect()
    }

    private fun applyImage() {
        val imageUri = prefs.getString("uri", null)
        if (imageUri.isNullOrBlank()) {
            loadedUri = null
            imageView.setImageDrawable(null)
            imageView.visibility = View.GONE
            return
        }
        if (imageUri != loadedUri) loadImage(imageUri)

        if (!zoomActive) applyScale()
        imageView.alpha = prefs.getInt("alpha", 100).coerceIn(5, 100) / 100f
        imageView.translationX = prefs.getInt("offset_x", 0).coerceIn(-1000, 1000).toFloat()
        imageView.translationY = prefs.getInt("offset_y", 0).coerceIn(-1000, 1000).toFloat()
        imageView.visibility = if (prefs.getBoolean("visible", false)) View.VISIBLE else View.GONE
    }

    private fun loadImage(uriString: String) {
        loadedUri = uriString
        Thread {
            val bmp = try { decode(Uri.parse(uriString)) } catch (_: Throwable) { null }
            handler.post {
                if (loadedUri == uriString && overlaysReady) {
                    if (bmp != null) imageView.setImageBitmap(bmp) else imageView.setImageDrawable(null)
                }
            }
        }.start()
    }

    private fun decode(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val dm = resources.displayMetrics
        val limit = maxOf(dm.widthPixels, dm.heightPixels) * 2
        var sample = 1
        while (bounds.outWidth / sample > limit || bounds.outHeight / sample > limit) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (overlaysReady) onScreenChanged()
    }

    override fun onDestroy() {
        prefs.edit().putBoolean("running", false).apply()
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        handler.removeCallbacksAndMessages(null)
        zoomActive = false
        stopCapture()
        if (overlaysReady) {
            buttons.forEach { b -> runCatching { windowManager.removeView(b.view) } }
            runCatching { windowManager.removeView(imageView) }
            overlaysReady = false
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.example.overlaybutton.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"

        private const val K_SCOPE = 0
        private const val K_SLIDER = 1
        private const val K_ZOOM = 2

        private const val CHANNEL_ID = "wtm_sight"
        private const val NOTIF_ID = 17
        private const val PASS_THROUGH_ALPHA = 0.8f   // batas Android 12+ agar sentuhan tembus overlay
        private const val CAPTURE_SCALE = 0.5f        // tangkap layar setengah resolusi supaya ringan
        private const val FRAME_GAP_MS = 33L          // ~30x per detik
        private const val MAX_PRESS_MS = 15_000L
        private const val MIN_BASELINE = 40f
        private const val FRAME_MS = 16L
        private const val SIZE_WATCH_MS = 500L
        private const val ZOOM_RATE = 0.7f
        private const val DEADZONE = 0.04f
        private const val MIN_DP = 8
        private const val MAX_DP = 400
        private const val MARK_DP = 4

        private const val WHITE_LUM = 220             // piksel "putih" pada ikon
        private const val ZONE_WHITE = 235            // mode zona: R,G,B semuanya di atas ini = putih
        private const val ZONE_DARK = 45              // mode zona: R,G,B semuanya di bawah ini = gelap
        private const val SCOPE_HYST = 0.05f          // histeresis ambang ikon
        private const val SCOPE_VOTES = 3             // frame berturut-turut sebelum status berganti
        private const val BULB_LUM = 238              // putih terang lingkaran slider
        private const val BULB_ROW_PCT = 35           // % piksel putih per baris agar dianggap bulb
        private const val MIN_BULB_ROWS = 4           // tinggi minimum bulb (piksel hasil tangkap 0.5x)
        private const val FOLLOW_EASE = 0.35f         // kecepatan overlay menyusul slider (0..1)

        private val COLOR_IDLE = 0xFF00E676.toInt()
        private val COLOR_PRESSED = 0xFFFF1744.toInt()
        private val COLOR_SLIDER = 0xFF00B0FF.toInt()
    }
}
