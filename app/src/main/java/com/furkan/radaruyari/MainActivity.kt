package com.furkan.radaruyari

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.media.AudioAttributes
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var root: LinearLayout
    private lateinit var svcState: TextView
    private lateinit var status: TextView
    private lateinit var list: LinearLayout
    private lateinit var testRes: TextView
    private lateinit var diag: TextView
    private val h = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var dp = 1f

    private val refresher = object : Runnable {
        override fun run() { refreshStatus(); h.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dp = resources.displayMetrics.density
        val p = Prefs.get(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * dp).toInt()
            setPadding(pad, pad, pad, (40 * dp).toInt())
        }
        setContentView(ScrollView(this).apply { addView(root) })

        head("Radar Uyarı", 26f)
        text("Google Maps ekrandayken polis/radar simgesi göründüğü an sesli uyarır. Ekran görüntüleri sadece telefonda, bellekte işlenir; kaydedilmez, gönderilmez.")

        head("Durum")
        svcState = text("")
        status = text("")

        head("1. Erişilebilirlik iznini aç")
        text("Açılan listede \"Radar Uyarı\"ya girip aç. Xiaomi'de \"Yüklü uygulamalar\" altında olabilir.")
        btn("Erişilebilirlik ayarlarını aç") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        text("Xiaomi/Poco için şart: uygulama bilgisinde Otomatik başlatma AÇIK, Pil tasarrufu \"Kısıtlama yok\".")
        btn("Uygulama bilgisi (pil / otomatik başlatma)") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        head("Android Auto testi")
        text("Android Auto'ya bağlıyken (araç dururken) Google Maps arabada açıkken bu düğmeye bas, birkaç saniye sonra sonuç aşağıda çıkar. \"Ekran 1 görüntüsü: ALINDI\" gibi telefon dışında bir ekran görürsen araba ekranı okunabiliyor demektir.")
        btn("Tanılamayı çalıştır") { Prefs.get(this).edit().putBoolean("diag_req", true).apply() }
        diag = text("")
        btn("Araba ekranının görüntüsünü yakala") {
            Prefs.get(this).edit().putBoolean("frame_req", true).apply()
        }
        btn("Yakalanan görüntüden simge tanıt") {
            val f = java.io.File(filesDir, "frame.png")
            if (f.exists()) startActivity(Intent(this, CalibrateActivity::class.java).setData(Uri.fromFile(f)))
            else testRes.text = "Henüz yakalanan görüntü yok."
        }

        head("2. Simgeyi tanıt")
        text("Google Maps'te polis simgesi göründüğünde (araç dururken) telefonun ekran görüntüsünü al. Sonra buradan o görüntüyü seç ve simgeye dokun. Radar/kamera simgesi ve gece görünümü için ayrı ayrı tanıtabilirsin.")
        btn("Ekran görüntüsünden simge tanıt") { pick(REQ_CAL) }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list)

        head("3. Dene")
        text("Simgenin göründüğü başka bir ekran görüntüsü seç; uygulama bulabiliyor mu bak. Simgenin olmadığı bir görüntüde de dene, puan eşiğin altında kalmalı.")
        btn("Ekran görüntüsünde test et") { pick(REQ_TEST) }
        testRes = text("")
        btn("Sesi dene") { sayTest() }

        head("Ayarlar")
        switch("Uyarılar açık", p.getBoolean("enabled", true)) { p.edit().putBoolean("enabled", it).apply() }
        switch("Maps açıkken ekranı açık tut", p.getBoolean("keep_on", true)) { p.edit().putBoolean("keep_on", it).apply() }
        val thrTv = text("")
        fun thrText(v: Int) { thrTv.text = "Eşik: %.2f  (yanlış uyarı çok olursa artır, simgeyi kaçırırsa azalt)".format(v / 100f) }
        thrText(p.getInt("thr", 80))
        root.addView(SeekBar(this).apply {
            max = 35
            progress = p.getInt("thr", 80) - 60
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                    p.edit().putInt("thr", v + 60).apply(); thrText(v + 60)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })

        head("Nasıl kullanılır")
        text("Android Auto'ya bağlandıktan sonra telefonda da Google Maps'i aç ve navigasyonu başlat. Telefon ekranı açık kalmalı (uygulama Maps açıkken ekranın kapanmasını engeller). Telefonu şarja tak. Simge ekranda ilk göründüğünde araba hoparlöründen uyarı gelir.")
    }

    override fun onResume() {
        super.onResume()
        renderTemplates()
        h.post(refresher)
    }

    override fun onPause() {
        h.removeCallbacks(refresher)
        super.onPause()
    }

    override fun onDestroy() {
        tts?.shutdown()
        super.onDestroy()
    }

    private fun refreshStatus() {
        val on = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?.contains("$packageName/") == true
        svcState.text = if (on) "✓ Servis çalışıyor" else "✗ Servis kapalı: 1. adımdaki izni aç"
        svcState.setTextColor(if (on) 0xFF00A05A.toInt() else 0xFFE4002B.toInt())
        val p = Prefs.get(this)
        val st = p.getString("status", "") ?: ""
        val last = p.getString("last_alert", null)
        status.text = buildString {
            if (st.isNotEmpty()) append(st)
            if (last != null) append("\nSon uyarı: ").append(last)
        }
        val fi = p.getString("frame_info", null)
        diag.text = (p.getString("diag", "") ?: "") + (if (fi != null) "Yakalanan görüntü: $fi" else "")
    }

    private fun renderTemplates() {
        list.removeAllViews()
        val files = Prefs.tplDir(this).listFiles { f -> f.name.endsWith(".png") }?.sortedBy { it.name } ?: emptyList()
        if (files.isEmpty()) {
            list.addView(TextView(this).apply { text = "Henüz simge tanıtılmadı."; textSize = 15f; setTextColor(0xFFE4002B.toInt()) })
            return
        }
        for (f in files) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
            }
            row.addView(ImageView(this).apply {
                setImageBitmap(BitmapFactory.decodeFile(f.absolutePath))
                layoutParams = LinearLayout.LayoutParams((56 * dp).toInt(), (56 * dp).toInt())
                scaleType = ImageView.ScaleType.FIT_CENTER
            })
            row.addView(TextView(this).apply {
                text = "  " + Detector.labelOf(f)
                textSize = 17f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(Button(this).apply {
                text = "Sil"; isAllCaps = false
                setOnClickListener { f.delete(); Prefs.bump(this@MainActivity); renderTemplates() }
            })
            list.addView(row)
        }
    }

    private fun pick(req: Int) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(i, req)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        if (requestCode == REQ_CAL) {
            startActivity(Intent(this, CalibrateActivity::class.java).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } else if (requestCode == REQ_TEST) {
            testRes.text = "Aranıyor…"
            Thread {
                val msg = try {
                    val tpl = Detector.loadTemplates(Prefs.tplDir(this))
                    if (tpl.isEmpty()) "Önce simge tanıt."
                    else {
                        val bmp = loadBitmap(this, uri)
                        val t0 = System.currentTimeMillis()
                        val r = Detector.detect(bmp, tpl)
                        val ms = System.currentTimeMillis() - t0
                        val thr = Prefs.get(this).getInt("thr", 80) / 100f
                        val verdict = if (r.score >= thr) "→ UYARIR ✓" else "→ uyarmaz"
                        "En iyi eşleşme: ${r.label}  puan %.2f  (eşik %.2f) $verdict\nTarama süresi: $ms ms".format(r.score, thr)
                    }
                } catch (e: Throwable) { "Hata: ${e.message}" }
                runOnUiThread { testRes.text = msg }
            }.start()
        }
    }

    private fun sayTest() {
        val say = {
            tts?.speak("Dikkat, ileride polis", TextToSpeech.QUEUE_FLUSH, null, "test")
        }
        if (tts == null) {
            tts = TextToSpeech(this) { st ->
                if (st == TextToSpeech.SUCCESS) {
                    tts?.setLanguage(Locale("tr", "TR"))
                    tts?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                    )
                    say()
                }
            }
        } else say()
    }

    // --- küçük arayüz yardımcıları ---
    private fun head(t: String, size: Float = 19f): TextView = TextView(this).apply {
        text = t; textSize = size; setTypeface(null, Typeface.BOLD)
        setPadding(0, (18 * dp).toInt(), 0, (6 * dp).toInt())
    }.also { root.addView(it) }

    private fun text(t: String): TextView = TextView(this).apply {
        text = t; textSize = 15f; setPadding(0, (2 * dp).toInt(), 0, (4 * dp).toInt())
    }.also { root.addView(it) }

    private fun btn(t: String, on: () -> Unit): Button = Button(this).apply {
        text = t; isAllCaps = false; setOnClickListener { on() }
    }.also { root.addView(it) }

    private fun switch(t: String, v: Boolean, on: (Boolean) -> Unit): Switch = Switch(this).apply {
        text = t; textSize = 16f; isChecked = v
        setPadding(0, (10 * dp).toInt(), 0, (10 * dp).toInt())
        setOnCheckedChangeListener { _, c -> on(c) }
    }.also { root.addView(it) }

    companion object {
        const val REQ_CAL = 1
        const val REQ_TEST = 2
    }
}
