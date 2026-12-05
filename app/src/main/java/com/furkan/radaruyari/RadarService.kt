package com.furkan.radaruyari

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.PixelFormat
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
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Google Maps ekrandayken saniyede bir ekran görüntüsü alır (sadece bellekte),
 * tanıtılan polis/radar simgesini arar, ilk göründüğü an sesli uyarır.
 */
class RadarService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    @Volatile private var busy = false

    private var tts: TextToSpeech? = null
    private var ttsOk = false
    private var focusReq: AudioFocusRequest? = null

    private var templates: List<Template> = emptyList()
    private var tplVer = -1L

    private var alerted = false
    private var lastSeen = 0L
    private var overlay: View? = null
    private var lastStatus = ""
    private var lastStatusAt = 0L

    private val navAttrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val tick = object : Runnable {
        override fun run() {
            try { step() } catch (e: Throwable) { status("Hata: ${e.message}") }
            main.postDelayed(this, 900)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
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
                if (!ttsOk) status("Türkçe ses paketi yok: Ayarlar > Metin okuma'dan Türkçe'yi indir")
            }
        }
        main.post(tick)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        keepScreen(false)
        tts?.shutdown()
        exec.shutdownNow()
        super.onDestroy()
    }

    private fun step() {
        val p = Prefs.get(this)
        val pm = getSystemService(PowerManager::class.java)
        val enabled = p.getBoolean("enabled", true)
        if (p.getBoolean("diag_req", false)) { p.edit().putBoolean("diag_req", false).apply(); runDiag() }
        val disp = if (enabled) mapsDisplay() else -1
        // Telefonun kendi ekranı kapalıyken sadece araba (Android Auto) ekranı okunabilir
        val mapsOn = disp >= 0 && (disp != Display.DEFAULT_DISPLAY || pm.isInteractive)
        keepScreen(mapsOn && disp == Display.DEFAULT_DISPLAY && p.getBoolean("keep_on", true))

        if (!enabled) { status("Uyarılar kapalı"); return }
        if (!mapsOn) {
            status("Bekliyor: Google Maps ekranda değil")
            if (alerted && SystemClock.elapsedRealtime() - lastSeen > REARM_MS) alerted = false
            return
        }
        val ver = p.getLong("tpl_ver", 0)
        if (ver != tplVer) {
            tplVer = ver
            templates = Detector.loadTemplates(Prefs.tplDir(this))
        }
        if (templates.isEmpty() && !p.getBoolean("frame_req", false)) {
            status("Önce simge tanıt (Maps ekran $disp'de görünüyor)"); return
        }
        if (busy) return
        busy = true
        val saveFrame = p.getBoolean("frame_req", false)
        try {
            takeScreenshot(disp, exec, object : TakeScreenshotCallback {
                override fun onSuccess(res: ScreenshotResult) {
                    try {
                        val hb = res.hardwareBuffer
                        val hw = Bitmap.wrapHardwareBuffer(hb, res.colorSpace)
                        val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        hw?.recycle()
                        hb.close()
                        if (bmp != null && saveFrame) {
                            saveFrameFile(bmp, disp)
                        }
                        if (bmp != null) {
                            val r = Detector.detect(bmp, templates)
                            bmp.recycle()
                            main.post { onResult(r) }
                        }
                    } catch (e: Throwable) {
                        status("Hata: ${e.message}")
                    } finally {
                        busy = false
                    }
                }

                override fun onFailure(code: Int) {
                    busy = false
                    status("Ekran $disp okunamadı (kod $code)")
                }
            })
        } catch (e: Throwable) {
            busy = false
            status("Ekran okunamadı: ${e.message}")
        }
    }

    private fun onResult(r: Detector.Result) {
        val p = Prefs.get(this)
        val thr = p.getInt("thr", 80) / 100f
        val now = SystemClock.elapsedRealtime()
        if (r.score >= thr) {
            lastSeen = now
            if (!alerted) {
                alerted = true
                speak(r.label)
                p.edit().putString("last_alert", "${java.text.DateFormat.getTimeInstance().format(java.util.Date())} · ${r.label} (%.2f)".format(r.score)).apply()
            }
        } else if (alerted && now - lastSeen > REARM_MS) {
            alerted = false
        }
        status("Maps izleniyor · en yakın eşleşme: ${r.label} %.2f".format(r.score), force = r.score >= thr)
    }

    private fun speak(label: String) {
        val am = getSystemService(AudioManager::class.java)
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(navAttrs)
            .build()
        am.requestAudioFocus(req)
        focusReq = req
        val text = Prefs.get(this).getString("phrase", "Dikkat, ileride %s")!!.replace("%s", label)
        if (ttsOk) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "alert")
        } else {
            releaseFocus()
        }
        try {
            getSystemService(Vibrator::class.java)
                ?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 300, 150, 300), -1))
        } catch (_: Throwable) {}
    }

    private fun releaseFocus() {
        val r = focusReq ?: return
        getSystemService(AudioManager::class.java).abandonAudioFocusRequest(r)
        focusReq = null
    }

    /** Google Maps'in göründüğü ekran: önce araba (Android Auto) ekranı, yoksa telefon. Yoksa -1. */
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

    /** Tanılama: tüm ekranları, her ekrandaki uygulamaları ve ekran görüntüsü alınıp alınamadığını kaydeder. */
    private fun runDiag() {
        val sb = StringBuilder()
        sb.append(java.text.DateFormat.getTimeInstance().format(java.util.Date())).append("\n")
        val dm = getSystemService(android.hardware.display.DisplayManager::class.java)
        val displays = dm.displays
        for (d in displays) {
            sb.append("Ekran ${d.displayId}: ${d.name} ${d.mode.physicalWidth}x${d.mode.physicalHeight}\n")
        }
        try {
            val all = windowsOnAllDisplays
            for (i in 0 until all.size()) {
                val pkgs = all.valueAt(i).mapNotNull { w ->
                    try { w.root?.packageName?.toString() } catch (_: Throwable) { null }
                }.distinct()
                sb.append("Ekran ${all.keyAt(i)} uygulamaları: ${pkgs.joinToString().ifEmpty { "(görünmüyor)" }}\n")
            }
        } catch (e: Throwable) { sb.append("Pencere listesi alınamadı: ${e.message}\n") }
        val p = Prefs.get(this)
        p.edit().putString("diag", sb.toString()).apply()
        for (d in displays) {
            val id = d.displayId
            try {
                takeScreenshot(id, exec, object : TakeScreenshotCallback {
                    override fun onSuccess(res: ScreenshotResult) {
                        res.hardwareBuffer.close()
                        appendDiag("Ekran $id görüntüsü: ALINDI ✓")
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
                .putString("frame_info", "Ekran $disp, ${bmp.width}x${bmp.height}, " +
                    java.text.DateFormat.getTimeInstance().format(java.util.Date())).apply()
        } catch (_: Throwable) {}
    }

    /** Maps açıkken ekranın kendiliğinden kapanmasını engelleyen görünmez 1 piksellik katman. */
    private fun keepScreen(on: Boolean) {
        val wm = getSystemService(WindowManager::class.java)
        if (on && overlay == null) {
            val v = View(this)
            val lp = WindowManager.LayoutParams(
                1, 1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.TOP or Gravity.START
            try { wm.addView(v, lp); overlay = v } catch (_: Throwable) {}
        } else if (!on && overlay != null) {
            try { wm.removeView(overlay) } catch (_: Throwable) {}
            overlay = null
        }
    }

    private fun status(s: String, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && s == lastStatus && now - lastStatusAt < 3000) return
        lastStatus = s; lastStatusAt = now
        Prefs.get(this).edit().putString("status", s).putLong("status_at", System.currentTimeMillis()).apply()
    }

    companion object {
        /** Simge bu kadar süre görünmezse bir sonraki simge için tekrar uyarır. */
        const val REARM_MS = 8000L
    }
}
