package com.furkan.radaruyari

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.UiModeManager
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Uygulamanın kalbi. Erişilebilirlik servisi olarak sürekli açık durur.
 *  1) Konum bazlı uyarı: araba Bluetooth'una bağlanınca (veya elle) GPS'i açar,
 *     önündeki radar/polis noktalarını 1 km ve 300 m kala sesli söyler.
 *  2) Simge takibi (deneme): Google Maps hangi ekrandaysa (Android Auto dahil) okumayı dener,
 *     tanıtılan polis simgesi göründüğü an uyarır ve o konumu kaydeder.
 */
class RadarService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var busy = false

    lateinit var db: CameraDb
        private set

    // --- ses ---
    private var tts: TextToSpeech? = null
    private var ttsOk = false
    private var focusReq: AudioFocusRequest? = null
    private val navAttrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    // --- konum ---
    private var gpsOn = false
    @Volatile var lastLoc: Location? = null
        private set
    private var heading: Double? = null
    private val stage = HashMap<String, Int>() // nokta id -> 1 ilk uyarı, 2 yakın uyarı, 3 geçildi
    private var carBt = false
    private var carBtOffAt = 0L

    // --- simge takibi ---
    private var templates: List<Template> = emptyList()
    private var tplVer = -1L
    private var alerted = false
    private var lastSeen = 0L
    private var pendingLearn = false
    private var overlay: View? = null

    private var lastStatus = ""
    private var lastStatusAt = 0L
    private var notifShown = false

    private val tick = object : Runnable {
        override fun run() {
            try { step() } catch (e: Throwable) { status("Hata: ${e.message}") }
            main.postDelayed(this, 900)
        }
    }

    private val locListener = LocationListener { onLocation(it) }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            @Suppress("DEPRECATION")
            val dev: BluetoothDevice? = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            val addr = dev?.address ?: return
            val cars = Prefs.get(c).getStringSet("car_bt", emptySet()) ?: emptySet()
            if (addr !in cars) return
            when (i.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> { carBt = true; carBtOffAt = 0 }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> { carBt = false; carBtOffAt = SystemClock.elapsedRealtime() }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        db = CameraDb(this)
        io.execute {
            db.load()
            // İlk açılışta ya da 7 günde bir radar verisini tazele
            val p = Prefs.get(this)
            if (db.osm.isEmpty() || System.currentTimeMillis() - p.getLong("osm_at", 0) > 7 * 86400000L) {
                try {
                    val n = db.downloadOsm()
                    p.edit().putLong("osm_at", System.currentTimeMillis()).putInt("osm_n", n)
                        .putString("osm_msg", "$n nokta indirildi").apply()
                } catch (e: Throwable) {
                    p.edit().putString("osm_msg", e.message ?: "indirilemedi").apply()
                }
            }
        }
        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale("tr", "TR")) ?: TextToSpeech.LANG_NOT_SUPPORTED
                ttsOk = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
                tts?.setAudioAttributes(navAttrs)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { releaseFocus() }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) { releaseFocus() }
                })
                if (!ttsOk) status("Türkçe ses paketi yok: Ayarlar > Metin okuma çıkışı'ndan Türkçe'yi indir", true)
            }
        }
        val f = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        registerReceiver(btReceiver, f)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Radar Uyarı", NotificationManager.IMPORTANCE_LOW))
        main.post(tick)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        main.removeCallbacksAndMessages(null)
        try { unregisterReceiver(btReceiver) } catch (_: Throwable) {}
        setGps(false)
        keepScreen(false)
        showNotif(false)
        tts?.shutdown()
        exec.shutdownNow(); io.shutdownNow()
        super.onDestroy()
    }

    // ================= ana döngü =================

    private fun step() {
        val p = Prefs.get(this)
        if (p.getBoolean("diag_req", false)) { p.edit().putBoolean("diag_req", false).apply(); runDiag() }
        if (p.getBoolean("osm_req", false)) {
            p.edit().putBoolean("osm_req", false).putString("osm_msg", "İndiriliyor…").apply()
            io.execute {
                val msg = try {
                    val n = db.downloadOsm()
                    p.edit().putLong("osm_at", System.currentTimeMillis()).putInt("osm_n", n).apply()
                    "$n nokta indirildi"
                } catch (e: Throwable) { e.message ?: "hata" }
                p.edit().putString("osm_msg", msg).apply()
            }
        }

        val enabled = p.getBoolean("enabled", true)
        val disp = if (enabled) mapsDisplay() else -1
        val pm = getSystemService(PowerManager::class.java)

        // Konum bazlı uyarı ne zaman açık?
        val uim = getSystemService(UiModeManager::class.java)
        val carMode = uim.currentModeType == Configuration.UI_MODE_TYPE_CAR
        val btGrace = !carBt && carBtOffAt > 0 && SystemClock.elapsedRealtime() - carBtOffAt < 60000
        val active = enabled && !paused && (p.getBoolean("manual", false) || carBt || btGrace || carMode ||
            disp > Display.DEFAULT_DISPLAY)
        if (paused && !carBt && !carMode) paused = false // durdurma, bir sonraki bağlantıya kadar geçerli
        setGps(active)
        showNotif(active)

        // Simge takibi
        val mapsOn = disp >= 0 && (disp != Display.DEFAULT_DISPLAY || pm.isInteractive)
        keepScreen(mapsOn && disp == Display.DEFAULT_DISPLAY && p.getBoolean("keep_on", true))

        if (!enabled) { status("Uyarılar kapalı"); return }
        if (!mapsOn) {
            if (alerted && SystemClock.elapsedRealtime() - lastSeen > REARM_MS) alerted = false
            status(if (active) gpsStatus() else "Bekliyor: araba Bluetooth'u bağlı değil")
            return
        }
        val ver = p.getLong("tpl_ver", 0)
        if (ver != tplVer) { tplVer = ver; templates = Detector.loadTemplates(Prefs.tplDir(this)) }
        val saveFrame = p.getBoolean("frame_req", false)
        if (templates.isEmpty() && !saveFrame) {
            status(if (active) gpsStatus() else "Maps ekran $disp'de; simge tanıtılmadı"); return
        }
        if (busy) return
        busy = true
        try {
            takeScreenshot(disp, exec, object : TakeScreenshotCallback {
                override fun onSuccess(res: ScreenshotResult) {
                    try {
                        val hb = res.hardwareBuffer
                        val hw = Bitmap.wrapHardwareBuffer(hb, res.colorSpace)
                        val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        hw?.recycle(); hb.close()
                        if (bmp != null) {
                            if (saveFrame) saveFrameFile(bmp, disp)
                            val r = Detector.detect(bmp, templates)
                            bmp.recycle()
                            main.post { onIcon(r, disp) }
                        }
                    } catch (e: Throwable) { status("Hata: ${e.message}") } finally { busy = false }
                }
                override fun onFailure(code: Int) {
                    busy = false
                    status((if (active) gpsStatus() + " · " else "") + "Ekran $disp okunamadı (kod $code)")
                }
            })
        } catch (e: Throwable) {
            busy = false
            status("Ekran okunamadı: ${e.message}")
        }
    }

    private var paused = false

    /** Bildirimdeki "Durdur": bir sonraki araba bağlantısına kadar sustur. */
    fun pause() {
        paused = true
        Prefs.get(this).edit().putBoolean("manual", false).apply()
    }

    private fun gpsStatus(): String {
        val l = lastLoc ?: return "Aktif · GPS bekleniyor"
        val age = (System.currentTimeMillis() - l.time) / 1000
        return "Aktif · ${db.osm.size + db.mine.size} nokta · hız ${(l.speed * 3.6).toInt()} km/s" +
            (if (age > 10) " · konum ${age} sn önce" else "")
    }

    // ================= konum bazlı uyarı =================

    @SuppressLint("MissingPermission")
    private fun setGps(on: Boolean) {
        if (on == gpsOn) return
        val lm = getSystemService(LocationManager::class.java)
        if (on) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                status("Konum izni yok: uygulamadan izin ver", true); return
            }
            try {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locListener, Looper.getMainLooper())
                gpsOn = true
            } catch (e: Throwable) { status("GPS açılamadı: ${e.message}", true) }
        } else {
            try { lm.removeUpdates(locListener) } catch (_: Throwable) {}
            gpsOn = false
            stage.clear()
        }
    }

    private fun onLocation(l: Location) {
        val prev = lastLoc
        lastLoc = l
        if (l.hasBearing() && l.speed > 3f) heading = l.bearing.toDouble()
        else if (prev != null && Geo.dist(prev.latitude, prev.longitude, l.latitude, l.longitude) > 15)
            heading = Geo.bearing(prev.latitude, prev.longitude, l.latitude, l.longitude)
        val h = heading ?: return
        if (l.speed < 2f) return // duruyoruz
        val far = Prefs.get(this).getInt("far_m", 1000).toDouble()
        val r = Alerts.pick(db.near(l.latitude, l.longitude), l.latitude, l.longitude, h, far, stage) ?: return
        speak(r)
        Prefs.get(this).edit().putString("last_alert", "${DateFormat.getTimeInstance().format(Date())} · $r").apply()
    }

    /** Bildirimdeki düğmeden ya da Google simgesinden: bulunduğun yeri polis noktası olarak kaydet. */
    fun saveHere(src: String): String {
        val l = lastLoc
        if (l == null || System.currentTimeMillis() - l.time > 60000) return "Konum yok, GPS açık mı?"
        val added = db.addMine(l.latitude, l.longitude, src, heading?.toFloat())
        return if (added) "Polis noktası kaydedildi" else "Bu nokta zaten kayıtlı"
    }

    // ================= simge takibi =================

    private fun onIcon(r: Detector.Result, disp: Int) {
        val p = Prefs.get(this)
        val thr = p.getInt("thr", 80) / 100f
        val now = SystemClock.elapsedRealtime()
        if (r.score >= thr) {
            lastSeen = now
            if (!alerted) {
                alerted = true
                speak(p.getString("phrase", "Dikkat, ileride %s")!!.replace("%s", r.label))
                p.edit().putString("last_alert",
                    "${DateFormat.getTimeInstance().format(Date())} · ekranda ${r.label} (%.2f, ekran $disp)".format(r.score)).apply()
                pendingLearn = true
            }
        } else {
            // Simge ekrandan çıktı: büyük ihtimalle noktanın yanından geçtik, konumu kaydet
            if (pendingLearn && now - lastSeen > 2500) {
                pendingLearn = false
                if (p.getBoolean("learn", true)) saveHere("auto")
            }
            if (alerted && now - lastSeen > REARM_MS) alerted = false
        }
        status((if (gpsOn) gpsStatus() + " · " else "") + "Maps ekran $disp · eşleşme ${r.label} %.2f".format(r.score), r.score >= thr)
    }

    private fun mapsDisplay(): Int {
        var phone = false
        try {
            val all = windowsOnAllDisplays
            for (i in 0 until all.size()) {
                val id = all.keyAt(i)
                for (w in all.valueAt(i)) {
                    val pkg = try { w.root?.packageName?.toString() } catch (_: Throwable) { null }
                    if (pkg == Prefs.MAPS) {
                        if (id != Display.DEFAULT_DISPLAY) return id
                        if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) phone = true
                    }
                }
            }
        } catch (_: Throwable) {}
        if (phone) return Display.DEFAULT_DISPLAY
        return try {
            if (rootInActiveWindow?.packageName == Prefs.MAPS) Display.DEFAULT_DISPLAY else -1
        } catch (_: Throwable) { -1 }
    }

    private fun runDiag() {
        val sb = StringBuilder()
        sb.append(DateFormat.getTimeInstance().format(Date())).append("\n")
        val dm = getSystemService(android.hardware.display.DisplayManager::class.java)
        val displays = dm.displays
        for (d in displays) sb.append("Ekran ${d.displayId}: ${d.name} ${d.mode.physicalWidth}x${d.mode.physicalHeight}\n")
        try {
            val all = windowsOnAllDisplays
            for (i in 0 until all.size()) {
                val pkgs = all.valueAt(i).mapNotNull { w ->
                    try { w.root?.packageName?.toString() } catch (_: Throwable) { null }
                }.distinct()
                sb.append("Ekran ${all.keyAt(i)} uygulamaları: ${pkgs.joinToString().ifEmpty { "(görünmüyor)" }}\n")
            }
        } catch (e: Throwable) { sb.append("Pencere listesi alınamadı: ${e.message}\n") }
        val uim = getSystemService(UiModeManager::class.java)
        sb.append("Araç modu: ${if (uim.currentModeType == Configuration.UI_MODE_TYPE_CAR) "evet" else "hayır"} · ")
        sb.append("Araba BT: ${if (carBt) "bağlı" else "yok"} · GPS: ${if (gpsOn) "açık" else "kapalı"}\n")
        Prefs.get(this).edit().putString("diag", sb.toString()).apply()
        for (d in displays) {
            val id = d.displayId
            try {
                takeScreenshot(id, exec, object : TakeScreenshotCallback {
                    override fun onSuccess(res: ScreenshotResult) {
                        res.hardwareBuffer.close(); appendDiag("Ekran $id görüntüsü: ALINDI ✓")
                    }
                    override fun onFailure(code: Int) { appendDiag("Ekran $id görüntüsü: alınamadı (kod $code)") }
                })
            } catch (e: Throwable) { appendDiag("Ekran $id görüntüsü: hata ${e.message}") }
        }
    }

    @Synchronized private fun appendDiag(line: String) {
        val p = Prefs.get(this)
        p.edit().putString("diag", (p.getString("diag", "") ?: "") + line + "\n").apply()
    }

    private fun saveFrameFile(bmp: Bitmap, disp: Int) {
        try {
            java.io.FileOutputStream(java.io.File(filesDir, "frame.png")).use {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            Prefs.get(this).edit().putBoolean("frame_req", false)
                .putString("frame_info", "Ekran $disp, ${bmp.width}x${bmp.height}, ${DateFormat.getTimeInstance().format(Date())}")
                .apply()
        } catch (_: Throwable) {}
    }

    // ================= ses, ekran, bildirim =================

    fun speak(text: String) {
        val am = getSystemService(AudioManager::class.java)
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(navAttrs).build()
        am.requestAudioFocus(req)
        focusReq = req
        if (ttsOk) tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "alert") else releaseFocus()
        try {
            getSystemService(Vibrator::class.java)
                ?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 250, 120, 250), -1))
        } catch (_: Throwable) {}
    }

    private fun releaseFocus() {
        val r = focusReq ?: return
        getSystemService(AudioManager::class.java).abandonAudioFocusRequest(r)
        focusReq = null
    }

    private fun keepScreen(on: Boolean) {
        val wm = getSystemService(WindowManager::class.java)
        if (on && overlay == null) {
            val v = View(this)
            val lp = WindowManager.LayoutParams(
                1, 1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.TOP or Gravity.START
            // Okuma parlaklıktan etkilenmez: pil ve ısınma için ekranı en düşüğe indir
            if (Prefs.get(this).getBoolean("dim", true)) lp.screenBrightness = 0.01f
            try { wm.addView(v, lp); overlay = v } catch (_: Throwable) {}
        } else if (!on && overlay != null) {
            try { wm.removeView(overlay) } catch (_: Throwable) {}
            overlay = null
        }
    }

    private fun showNotif(on: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        if (!on) { if (notifShown) { nm.cancel(NOTIF_ID); notifShown = false }; return }
        if (notifShown) return
        val save = PendingIntent.getBroadcast(this, 1,
            Intent(this, ActionReceiver::class.java).setAction(ActionReceiver.SAVE), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getBroadcast(this, 2,
            Intent(this, ActionReceiver::class.java).setAction(ActionReceiver.STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("Radar Uyarı aktif")
            .setContentText("Radarları önceden sesli söyleyeceğim")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Polis noktası kaydet", save).build())
            .addAction(Notification.Action.Builder(null, "Durdur", stop).build())
            .build()
        try { nm.notify(NOTIF_ID, n); notifShown = true } catch (_: Throwable) {}
    }

    private fun status(s: String, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && s == lastStatus && now - lastStatusAt < 3000) return
        lastStatus = s; lastStatusAt = now
        Prefs.get(this).edit().putString("status", s).apply()
    }

    companion object {
        const val REARM_MS = 8000L
        const val CH = "radar"
        const val NOTIF_ID = 7
        @Volatile var instance: RadarService? = null
    }
}

/**
 * Hangi noktanın ne zaman söyleneceği (Android'den bağımsız, test edilebilir).
 * stage: id -> 1 uzak uyarı yapıldı, 2 yakın uyarı yapıldı, 3 geçildi.
 */
object Alerts {
    fun pick(near: List<Cam>, lat: Double, lon: Double, h: Double, far: Double, stage: HashMap<String, Int>): String? {
        var best: Cam? = null
        var bestD = Double.MAX_VALUE
        var bestNear = false
        val seen = HashSet<String>()
        for (c in near) {
            val d = Geo.dist(lat, lon, c.lat, c.lon)
            if (d > far + 500) continue
            seen.add(c.id)
            if (c.dir != null && Geo.angDiff(c.dir.toDouble(), h) > 70) continue // karşı yönü denetliyor
            val ang = Geo.angDiff(Geo.bearing(lat, lon, c.lat, c.lon), h)
            val st = stage[c.id] ?: 0
            if (ang > 100 && d > 60) { if (st > 0) stage[c.id] = 3; continue } // geride kaldı
            if (st == 0) {
                // Uzakta dar açı (paralel yollara uyarmasın), yaklaştıkça geniş açı
                val ok = (d <= far && ang <= 18) || (d <= 450 && ang <= 35)
                if (ok && d < bestD) { best = c; bestD = d; bestNear = d <= 350 }
            } else if (st == 1 && d <= 300 && ang <= 40) {
                if (d < bestD) { best = c; bestD = d; bestNear = true }
            }
        }
        stage.keys.retainAll(seen) // uzaklaşılan noktaları unut
        val c = best ?: return null
        stage[c.id] = if (bestNear) 2 else 1
        return when {
            bestD < 150 -> "Dikkat, hemen ileride ${c.spoken()}"
            bestD >= 950 -> "1 kilometre sonra ${c.spoken()}"
            else -> "${((bestD + 50) / 100).toInt() * 100} metre sonra ${c.spoken()}"
        }
    }
}

/** Bildirim düğmeleri. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val svc = RadarService.instance
        when (i.action) {
            SAVE -> {
                val msg = svc?.saveHere("mine") ?: "Servis kapalı"
                svc?.speak(if (msg.startsWith("Polis")) "Kaydedildi" else msg)
                android.widget.Toast.makeText(c, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
            STOP -> {
                svc?.pause()
                android.widget.Toast.makeText(c, "Bir sonraki araba bağlantısına kadar durdu", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        const val SAVE = "com.furkan.radaruyari.SAVE"
        const val STOP = "com.furkan.radaruyari.STOP"
    }
}
