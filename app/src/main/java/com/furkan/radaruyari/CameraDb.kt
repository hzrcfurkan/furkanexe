package com.furkan.radaruyari

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/** Bir radar/polis noktası. src: osm = OpenStreetMap, mine = kullanıcının kaydı, auto = Google simgesinden öğrenilen */
data class Cam(
    val id: String,
    val lat: Double,
    val lon: Double,
    val type: String,      // maxspeed, average_start, average_end, traffic_signals, police, other
    val maxspeed: String = "",
    val dir: Float? = null, // denetlenen trafik yönü (derece), bilinmiyorsa null
    val src: String = "osm",
    val time: Long = 0L
) {
    fun spoken(): String = when (type) {
        "maxspeed" -> "radar" + (if (maxspeed.isNotBlank()) ", limit $maxspeed" else "")
        "average_start" -> "ortalama hız koridoru başlıyor" + (if (maxspeed.isNotBlank()) ", limit $maxspeed" else "")
        "average_end" -> "ortalama hız koridoru bitişi"
        "traffic_signals" -> "kırmızı ışık kamerası"
        "police" -> if (src == "auto") "polis noktası" else "kayıtlı polis noktası"
        "mobile" -> "seyyar radar noktası"
        else -> "denetim noktası"
    }

    /** Android Auto'daki kısa yazı için. */
    fun short(): String = when (type) {
        "maxspeed" -> "Radar" + (if (maxspeed.isNotBlank()) " $maxspeed" else "")
        "average_start" -> "Ortalama hız başlıyor" + (if (maxspeed.isNotBlank()) " $maxspeed" else "")
        "average_end" -> "Ortalama hız bitiyor"
        "traffic_signals" -> "Kırmızı ışık kamerası"
        "police" -> "Polis noktası"
        "mobile" -> "Seyyar radar noktası"
        else -> "Denetim"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("lat", lat); put("lon", lon); put("type", type)
        put("ms", maxspeed); if (dir != null) put("dir", dir.toDouble()); put("src", src); put("t", time)
    }

    companion object {
        fun fromJson(o: JSONObject) = Cam(
            o.getString("id"), o.getDouble("lat"), o.getDouble("lon"), o.getString("type"),
            o.optString("ms", ""), if (o.has("dir")) o.getDouble("dir").toFloat() else null,
            o.optString("src", "osm"), o.optLong("t", 0L)
        )
    }
}

object Geo {
    fun dist(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = Math.PI / 180
        val dLa = (lat2 - lat1) * r; val dLo = (lon2 - lon1) * r
        val h = sin(dLa / 2).let { it * it } + cos(lat1 * r) * cos(lat2 * r) * sin(dLo / 2).let { it * it }
        return 2 * 6371000.0 * asin(sqrt(h))
    }

    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = Math.PI / 180
        val y = sin((lon2 - lon1) * r) * cos(lat2 * r)
        val x = cos(lat1 * r) * sin(lat2 * r) - sin(lat1 * r) * cos(lat2 * r) * cos((lon2 - lon1) * r)
        return (atan2(y, x) / r + 360) % 360
    }

    fun angDiff(a: Double, b: Double): Double {
        val d = ((a - b) % 360 + 540) % 360 - 180
        return kotlin.math.abs(d)
    }

    private val CARD = mapOf(
        "N" to 0f, "NNE" to 22.5f, "NE" to 45f, "ENE" to 67.5f, "E" to 90f, "ESE" to 112.5f,
        "SE" to 135f, "SSE" to 157.5f, "S" to 180f, "SSW" to 202.5f, "SW" to 225f, "WSW" to 247.5f,
        "W" to 270f, "WNW" to 292.5f, "NW" to 315f, "NNW" to 337.5f
    )

    fun parseDir(s: String?): Float? {
        if (s.isNullOrBlank()) return null
        val v = s.split(';', '-')[0].trim().uppercase()
        return CARD[v] ?: v.toFloatOrNull()
    }
}

/** Radar veritabanı: OSM verisi + kullanıcının kayıtları, ızgara indeksli. */
class CameraDb(private val ctx: Context) {
    @Volatile var osm: List<Cam> = emptyList(); private set
    @Volatile var mine: List<Cam> = emptyList(); private set
    @Volatile private var grid: HashMap<Long, MutableList<Cam>> = HashMap()

    private val osmFile get() = File(ctx.filesDir, "osm_cams.json")
    private val mineFile get() = File(ctx.filesDir, "my_cams.json")

    fun load() {
        osm = read(osmFile)
        mine = read(mineFile)
        rebuild()
    }

    private fun read(f: File): List<Cam> = try {
        if (!f.exists()) emptyList() else {
            val a = JSONArray(f.readText())
            List(a.length()) { Cam.fromJson(a.getJSONObject(it)) }
        }
    } catch (_: Throwable) { emptyList() }

    private fun write(f: File, list: List<Cam>) {
        val a = JSONArray(); list.forEach { a.put(it.toJson()) }
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(a.toString()); tmp.renameTo(f)
    }

    @Synchronized private fun rebuild() {
        val g = HashMap<Long, MutableList<Cam>>()
        for (c in osm + mine) g.getOrPut(key(c.lat, c.lon)) { ArrayList() }.add(c)
        grid = g
    }

    private fun key(lat: Double, lon: Double): Long {
        val a = floor(lat / CELL).toLong(); val b = floor(lon / CELL).toLong()
        return (a shl 32) xor (b and 0xffffffffL)
    }

    /** Konuma ~1.7 km içindeki noktalar. */
    fun near(lat: Double, lon: Double): List<Cam> {
        val out = ArrayList<Cam>()
        val a = floor(lat / CELL).toLong(); val b = floor(lon / CELL).toLong()
        val g = grid
        for (da in -1..1) for (db in -1..1) {
            val k = ((a + da) shl 32) xor ((b + db) and 0xffffffffL)
            g[k]?.let { out.addAll(it) }
        }
        return out
    }

    /** Kullanıcı ya da Google simgesi bir polis noktası bildirdi. 80 m içinde kayıt varsa eklemez. */
    @Synchronized fun addMine(lat: Double, lon: Double, src: String, heading: Float?): Boolean {
        if (mine.any { Geo.dist(it.lat, it.lon, lat, lon) < 80 }) return false
        val c = Cam("m${System.currentTimeMillis()}", lat, lon, "police", "", heading, src, System.currentTimeMillis())
        mine = mine + c
        write(mineFile, mine); rebuild()
        return true
    }

    @Synchronized fun removeMine(id: String) {
        mine = mine.filter { it.id != id }
        write(mineFile, mine); rebuild()
    }

    @Synchronized fun clearMine() {
        mine = emptyList(); write(mineFile, mine); rebuild()
    }

    /** Türkiye'nin tüm radar/denetim kayıtlarını OpenStreetMap'ten indirir. */
    fun downloadOsm(): Int {
        val bb = "35.8,25.6,42.2,44.9"
        val q = """
            [out:json][timeout:120];
            node["highway"="speed_camera"]($bb)->.c;
            rel["type"="enforcement"]($bb)->.r;
            node(r.r)->.d;
            (.c;.r;.d;);
            out body;
        """.trimIndent()
        val urls = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.private.coffee/api/interpreter",
            "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter"
        )
        var last: Throwable? = null
        for (u in urls) {
            try {
                val conn = URL(u).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 20000; conn.readTimeout = 150000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                conn.setRequestProperty("User-Agent", "RadarUyari/1.0 (Android)")
                conn.outputStream.use { it.write(("data=" + URLEncoder.encode(q, "UTF-8")).toByteArray()) }
                if (conn.responseCode != 200) { last = Exception("HTTP ${conn.responseCode}"); conn.disconnect(); continue }
                val txt = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val list = parse(JSONObject(txt))
                if (list.isEmpty()) { last = Exception("boş cevap"); continue }
                write(osmFile, list)
                osm = list; rebuild()
                return list.size
            } catch (e: Throwable) { last = e }
        }
        throw Exception("Radar verisi indirilemedi: ${last?.message}")
    }

    private fun parse(j: JSONObject): List<Cam> {
        val els = j.getJSONArray("elements")
        val nodes = HashMap<Long, JSONObject>()
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            if (e.getString("type") == "node") nodes[e.getLong("id")] = e
        }
        val out = ArrayList<Cam>()
        val used = HashSet<Long>()
        fun tags(o: JSONObject?) = o?.optJSONObject("tags") ?: JSONObject()
        fun node(ref: Long, type: String, ms: String) {
            val n = nodes[ref] ?: return
            val t = tags(n)
            out.add(Cam("n$ref-$type", n.getDouble("lat"), n.getDouble("lon"), type,
                ms.ifBlank { t.optString("maxspeed", "") },
                Geo.parseDir(t.optString("direction", t.optString("camera:direction", "")))))
            used.add(ref)
        }
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            if (e.getString("type") != "relation") continue
            val t = tags(e)
            val en = t.optString("enforcement", "")
            val ms = t.optString("maxspeed", "")
            val mem = e.optJSONArray("members") ?: continue
            val dev = ArrayList<Long>(); val from = ArrayList<Long>(); val to = ArrayList<Long>()
            for (k in 0 until mem.length()) {
                val m = mem.getJSONObject(k)
                if (m.getString("type") != "node") continue
                when (m.optString("role")) {
                    "device" -> dev.add(m.getLong("ref"))
                    "from" -> from.add(m.getLong("ref"))
                    "to" -> to.add(m.getLong("ref"))
                }
            }
            when (en) {
                "average_speed" -> {
                    from.forEach { node(it, "average_start", ms) }
                    to.forEach { node(it, "average_end", ms) }
                    dev.forEach { used.add(it) }
                }
                "maxspeed", "traffic_signals" -> (if (dev.isNotEmpty()) dev else from).forEach { node(it, en, ms) }
                else -> (if (dev.isNotEmpty()) dev else from).forEach { node(it, "other", ms) }
            }
        }
        for ((id, n) in nodes) {
            if (id in used) continue
            val t = tags(n)
            if (t.optString("highway") == "speed_camera") {
                val txt = listOf("name", "description", "note", "fixme", "camera:type").joinToString(" ") { t.optString(it, "") }.lowercase()
                val isMobile = Regex("mobil|seyyar|gezici|her zaman burada değil|temporary").containsMatchIn(txt)
                out.add(Cam("n$id", n.getDouble("lat"), n.getDouble("lon"), if (isMobile) "mobile" else "maxspeed",
                    t.optString("maxspeed", ""),
                    Geo.parseDir(t.optString("direction", t.optString("camera:direction", "")))))
            }
        }
        // Aynı türden 25 m içindeki kopyaları ayıkla
        val dedup = ArrayList<Cam>()
        val buckets = HashMap<Long, MutableList<Cam>>()
        fun bk(la: Long, lo: Long) = (la shl 32) xor (lo and 0xffffffffL)
        for (c in out) {
            val la = floor(c.lat / 0.0005).toLong(); val lo = floor(c.lon / 0.0005).toLong()
            var dup = false
            loop@ for (da in -1..1) for (db in -1..1) {
                val l = buckets[bk(la + da, lo + db)] ?: continue
                if (l.any { it.type == c.type && Geo.dist(it.lat, it.lon, c.lat, c.lon) < 25 }) { dup = true; break@loop }
            }
            if (!dup) { dedup.add(c); buckets.getOrPut(bk(la, lo)) { ArrayList() }.add(c) }
        }
        return dedup
    }

    companion object {
        const val CELL = 0.02
    }
}
