package com.furkan.radaruyari

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.io.File
import java.text.DateFormat
import java.util.Date

class MainActivity : Activity() {

    private lateinit var root: LinearLayout
    private lateinit var svcState: TextView
    private lateinit var status: TextView
    private lateinit var permState: TextView
    private lateinit var dataState: TextView
    private lateinit var btList: LinearLayout
    private lateinit var mineList: LinearLayout
    private lateinit var tplList: LinearLayout
    private lateinit var testRes: TextView
    private lateinit var diag: TextView
    private lateinit var manualSw: Switch
    private val h = Handler(Looper.getMainLooper())
    private var dp = 1f
    private var localDb: CameraDb? = null

    private val refresher = object : Runnable {
        override fun run() { refreshStatus(); h.postDelayed(this, 1000) }
    }

    private fun db(): CameraDb = RadarService.instance?.db
        ?: localDb ?: CameraDb(this).also { it.load(); localDb = it }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dp = resources.displayMetrics.density
        val p = Prefs.get(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * dp).toInt()
            setPadding(pad, pad, pad, (48 * dp).toInt())
        }
        setContentView(ScrollView(this).apply { addView(root) })

        head("Radar Uyarı", 26f)
        text("Android Auto'da Google Maps açıkken arka planda çalışır. Sabit radarları Android Auto ekranında 5 saniye sessiz yazıyla, seyyar radar/polis noktalarını bip sesi ve 15 saniyelik uyarıyla gösterir.")
        svcState = text("")
        status = text("")
        manualSw = switch("Şimdi başlat (Bluetooth beklemeden)", p.getBoolean("manual", false)) {
            p.edit().putBoolean("manual", it).apply()
        }

        head("Kurulum")
        permState = text("")
        btn("1) Erişilebilirlik iznini aç") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        text("Listede \"Radar Uyarı\"yı bul ve aç (Xiaomi'de \"Yüklü uygulamalar\" altında).")
        btn("2) Konum, Bluetooth ve bildirim izni ver") { askBasicPerms() }
        btn("3) Konum: \"Her zaman izin ver\" seç") { askBackground() }
        text("Açılan ekranda \"Her zaman izin ver\"i seç; yoksa telefon kilitliyken uyarı gelmez.")
        btn("4) Pil: kısıtlama yok + otomatik başlatma") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        text("Xiaomi/Poco için şart: Pil tasarrufu → \"Kısıtlama yok\", Otomatik başlatma → açık.")
        btn("5) Android Auto ayarlarını aç") {
            try { startActivity(Intent("com.google.android.projection.gearhead.SETTINGS").setPackage("com.google.android.projection.gearhead")) }
            catch (_: Throwable) {
                try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:com.google.android.projection.gearhead"))) } catch (_: Throwable) {}
            }
        }
        text("Uygulama Play Store'dan gelmediği için Android Auto yazılarını göstermez, bunu bir kez açman lazım: Android Auto ayarlarında en alttaki \"Sürüm\" yazısına 10 kez dokun → sağ üst ⋮ → Geliştirici ayarları → \"Bilinmeyen kaynaklar\"ı aç. Ayrıca Android Auto ayarlarında \"Bildirimleri göster\" açık olsun.")

        head("Arabanın Bluetooth'u")
        text("Arabaya bağlanınca kendiliğinden başlaması için arabanın Bluetooth adını işaretle (Android Auto da bu bağlantıyı kullanır).")
        btList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(btList)

        head("Uyarı mesafesi")
        val rg = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val cur = p.getInt("far_m", 1000)
        for (m in listOf(500, 800, 1000, 1500)) {
            rg.addView(RadioButton(this).apply {
                text = when (m) { 1000 -> "1 km"; 1500 -> "1,5 km"; else -> "$m m" }
                id = m; isChecked = m == cur
            })
        }
        rg.setOnCheckedChangeListener { _, id -> p.edit().putInt("far_m", id).apply() }
        root.addView(rg)
        text("İlk uyarı bu mesafede, ikinci uyarı 300 m kala gelir.")

        head("Radar verisi")
        dataState = text("")
        btn("Şimdi güncelle") {
            if (RadarService.instance != null) {
                p.edit().putBoolean("osm_req", true).apply()
            } else {
                p.edit().putString("osm_msg", "İndiriliyor…").apply()
                Thread {
                    val msg = try {
                        val n = db().downloadOsm()
                        p.edit().putLong("osm_at", System.currentTimeMillis()).putInt("osm_n", n).apply()
                        "$n nokta indirildi"
                    } catch (e: Throwable) { e.message ?: "hata" }
                    p.edit().putString("osm_msg", msg).apply()
                }.start()
            }
        }

        head("Kaydettiğim noktalar")
        text("Seyyar radar/polis gördüğün yeri, bildirimdeki \"Polis noktası kaydet\" düğmesiyle (güvenli olduğunda) kaydedebilirsin. Bir dahaki geçişte önceden uyarır.")
        mineList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(mineList)

        head("Uyarıları dene")
        text("Sabit radar: Android Auto'da 5 saniyelik sessiz yazı. Seyyar radar/polis: bip sesi + 15 saniyelik uyarı.")
        btn("Sabit radar uyarısını dene") { Notifier.channels(this); Notifier.fixed(this, "Radar 70 · 1 km") }
        btn("Seyyar radar uyarısını dene") { Notifier.channels(this); Notifier.mobile(this, "SEYYAR RADAR · 1 km") }
        switch("Uyarılar açık", p.getBoolean("enabled", true)) { p.edit().putBoolean("enabled", it).apply() }

        head("Google simgesi takibi (deneme)")
        text("İsteğe bağlı. Telefonun izin verirse Google Maps'teki polis simgesini Android Auto ekranından okur, göründüğü an uyarır ve o yeri kendiliğinden kaydeder. İzin vermezse konum bazlı uyarı yine çalışır.")
        text("Önce test: Android Auto'ya bağlıyken (araç dururken) Maps açıkken bas. Telefon dışında bir ekran için \"ALINDI ✓\" görürsen çalışıyor demektir.")
        btn("Tanılamayı çalıştır") { p.edit().putBoolean("diag_req", true).apply() }
        diag = text("")
        btn("Araba ekranının görüntüsünü yakala") { p.edit().putBoolean("frame_req", true).apply() }
        btn("Yakalanan görüntüden simge tanıt") {
            val f = File(filesDir, "frame.png")
            if (f.exists()) startActivity(Intent(this, CalibrateActivity::class.java).setData(Uri.fromFile(f)))
            else testRes.text = "Henüz yakalanan görüntü yok."
        }
        btn("Telefon ekran görüntüsünden simge tanıt") { pick(REQ_CAL) }
        tplList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(tplList)
        btn("Bir ekran görüntüsünde test et") { pick(REQ_TEST) }
        testRes = text("")
        val thrTv = text("")
        fun thrText(v: Int) { thrTv.text = "Simge eşiği: %.2f (yanlış uyarı olursa artır, kaçırırsa azalt)".format(v / 100f) }
        thrText(p.getInt("thr", 80))
        root.addView(SeekBar(this).apply {
            max = 35; progress = p.getInt("thr", 80) - 60
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                    p.edit().putInt("thr", v + 60).apply(); thrText(v + 60)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
        switch("Görülen polis simgelerini noktalarıma ekle", p.getBoolean("learn", true)) { p.edit().putBoolean("learn", it).apply() }
        switch("Telefonda Maps açıkken ekranı açık tut", p.getBoolean("keep_on", true)) { p.edit().putBoolean("keep_on", it).apply() }
        switch("O sırada ekran parlaklığını en düşüğe indir", p.getBoolean("dim", true)) { p.edit().putBoolean("dim", it).apply() }
    }

    override fun onResume() {
        super.onResume()
        manualSw.isChecked = Prefs.get(this).getBoolean("manual", false)
        renderBt(); renderMine(); renderTemplates()
        h.post(refresher)
    }

    override fun onPause() { h.removeCallbacks(refresher); super.onPause() }

    // ---------- durum ----------

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun refreshStatus() {
        val on = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?.contains("$packageName/") == true
        svcState.text = if (on) "✓ Servis çalışıyor" else "✗ Servis kapalı: Kurulum 1. adım"
        svcState.setTextColor(if (on) 0xFF00A05A.toInt() else 0xFFE4002B.toInt())
        val p = Prefs.get(this)
        val last = p.getString("last_alert", null)
        status.text = (p.getString("status", "") ?: "") + (if (last != null) "\nSon uyarı: $last" else "")

        fun mark(b: Boolean) = if (b) "✓" else "✗"
        val bt = Build.VERSION.SDK_INT < 31 || granted(Manifest.permission.BLUETOOTH_CONNECT)
        val nt = Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)
        permState.text = "${mark(on)} Erişilebilirlik   ${mark(granted(Manifest.permission.ACCESS_FINE_LOCATION))} Konum   " +
            "${mark(granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION))} Her zaman   ${mark(bt)} Bluetooth   ${mark(nt)} Bildirim"

        val d = db()
        val at = p.getLong("osm_at", 0)
        dataState.text = "OpenStreetMap: ${d.osm.size} nokta" +
            (if (at > 0) " (güncelleme: ${DateFormat.getDateInstance().format(Date(at))})" else "") +
            "\nKaydettiğim: ${d.mine.count { it.src == "mine" }} · Google simgesinden öğrenilen: ${d.mine.count { it.src == "auto" }}" +
            (p.getString("osm_msg", null)?.let { "\n$it" } ?: "")

        val fi = p.getString("frame_info", null)
        diag.text = (p.getString("diag", "") ?: "") + (if (fi != null) "Yakalanan görüntü: $fi" else "")
        if (d.mine.size != mineCount) renderMine()
    }

    // ---------- izinler ----------

    private fun askBasicPerms() {
        val list = arrayListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) list.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) list.add(Manifest.permission.POST_NOTIFICATIONS)
        requestPermissions(list.toTypedArray(), 10)
    }

    private fun askBackground() {
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) { askBasicPerms(); return }
        requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 11)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        renderBt(); refreshStatus()
    }

    // ---------- bluetooth ----------

    @SuppressLint("MissingPermission")
    private fun renderBt() {
        btList.removeAllViews()
        if (Build.VERSION.SDK_INT >= 31 && !granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            btList.addView(TextView(this).apply { text = "Önce Kurulum 2. adımdaki izni ver."; textSize = 15f })
            return
        }
        val p = Prefs.get(this)
        val sel = p.getStringSet("car_bt", emptySet()) ?: emptySet()
        val devs = try {
            getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices?.toList() ?: emptyList()
        } catch (_: Throwable) { emptyList() }
        if (devs.isEmpty()) {
            btList.addView(TextView(this).apply { text = "Eşleşmiş Bluetooth cihazı bulunamadı (Bluetooth açık mı?)."; textSize = 15f })
            return
        }
        for (d in devs.sortedBy { it.name ?: "" }) {
            btList.addView(CheckBox(this).apply {
                text = d.name ?: d.address; textSize = 16f
                isChecked = d.address in sel
                setOnCheckedChangeListener { _, c ->
                    val s = HashSet(p.getStringSet("car_bt", emptySet()) ?: emptySet())
                    if (c) s.add(d.address) else s.remove(d.address)
                    p.edit().putStringSet("car_bt", s).apply()
                }
            })
        }
    }

    // ---------- kayıtlı noktalar ----------

    private var mineCount = -1

    private fun renderMine() {
        mineList.removeAllViews()
        val d = db()
        val list = d.mine.sortedByDescending { it.time }
        mineCount = d.mine.size
        if (list.isEmpty()) {
            mineList.addView(TextView(this).apply { text = "Henüz kayıt yok."; textSize = 15f }); return
        }
        val fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        for (c in list.take(30)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this).apply {
                text = (if (c.src == "auto") "Google simgesi · " else "Elle · ") + fmt.format(Date(c.time)) +
                    "\n%.5f, %.5f".format(c.lat, c.lon)
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(Button(this).apply {
                text = "Haritada"; isAllCaps = false
                setOnClickListener {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:${c.lat},${c.lon}?q=${c.lat},${c.lon}"))) } catch (_: Throwable) {}
                }
            })
            row.addView(Button(this).apply {
                text = "Sil"; isAllCaps = false
                setOnClickListener { d.removeMine(c.id); renderMine() }
            })
            mineList.addView(row)
        }
    }

    // ---------- simgeler ----------

    private fun renderTemplates() {
        tplList.removeAllViews()
        val files = Prefs.tplDir(this).listFiles { f -> f.name.endsWith(".png") }?.sortedBy { it.name } ?: emptyList()
        if (files.isEmpty()) {
            tplList.addView(TextView(this).apply { text = "Tanıtılmış simge yok."; textSize = 15f }); return
        }
        for (f in files) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
            }
            row.addView(ImageView(this).apply {
                setImageBitmap(BitmapFactory.decodeFile(f.absolutePath))
                layoutParams = LinearLayout.LayoutParams((56 * dp).toInt(), (56 * dp).toInt())
                scaleType = ImageView.ScaleType.FIT_CENTER
            })
            row.addView(TextView(this).apply {
                text = "  " + Detector.labelOf(f); textSize = 17f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(Button(this).apply {
                text = "Sil"; isAllCaps = false
                setOnClickListener { f.delete(); Prefs.bump(this@MainActivity); renderTemplates() }
            })
            tplList.addView(row)
        }
    }

    private fun pick(req: Int) {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"
        }, req)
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
                        "En iyi eşleşme: ${r.label}  puan %.2f  (eşik %.2f) $verdict\nTarama: $ms ms".format(r.score, thr)
                    }
                } catch (e: Throwable) { "Hata: ${e.message}" }
                runOnUiThread { testRes.text = msg }
            }.start()
        }
    }

    // ---------- arayüz yardımcıları ----------

    private fun head(t: String, size: Float = 19f): TextView = TextView(this).apply {
        text = t; textSize = size; setTypeface(null, Typeface.BOLD)
        setPadding(0, (20 * dp).toInt(), 0, (6 * dp).toInt())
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
