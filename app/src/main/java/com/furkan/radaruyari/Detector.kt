package com.furkan.radaruyari

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

object Prefs {
    const val MAPS = "com.google.android.apps.maps"

    fun get(c: Context): SharedPreferences =
        c.getSharedPreferences("radar", Context.MODE_PRIVATE)

    fun tplDir(c: Context): File = File(c.filesDir, "templates").apply { mkdirs() }

    /** Simge listesi değişti: servis yeniden yüklesin. */
    fun bump(c: Context) {
        val p = get(c)
        p.edit().putLong("tpl_ver", p.getLong("tpl_ver", 0) + 1).apply()
    }
}

fun loadBitmap(c: Context, uri: Uri): Bitmap {
    val src = ImageDecoder.createSource(c.contentResolver, uri)
    val b = ImageDecoder.decodeBitmap(src) { d, _, _ ->
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
    return if (b.config == Bitmap.Config.ARGB_8888) b else b.copy(Bitmap.Config.ARGB_8888, false)
}

private fun r(c: Int) = (c shr 16) and 255
private fun g(c: Int) = (c shr 8) and 255
private fun b(c: Int) = c and 255

/** Simgenin belirli bir küçültme oranındaki hâli (arka plan maskeli, kanal başına normalize). */
class Level(src: Bitmap, target: Float) {
    val f: Int = max(1, (min(src.width, src.height) / target).roundToInt())
    val w: Int = max(4, src.width / f)
    val h: Int = max(4, src.height / f)
    val px: IntArray
    val tx: IntArray
    val ty: IntArray
    val tv: FloatArray

    init {
        val small = Bitmap.createScaledBitmap(src, w, h, true)
        px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== src) small.recycle()

        // Kenar piksellerinin medyanı = arka plan (harita) rengi
        val br = ArrayList<Int>(); val bg = ArrayList<Int>(); val bb = ArrayList<Int>()
        fun addB(c: Int) { br.add(r(c)); bg.add(g(c)); bb.add(b(c)) }
        for (x in 0 until w) { addB(px[x]); addB(px[(h - 1) * w + x]) }
        for (y in 1 until h - 1) { addB(px[y * w]); addB(px[y * w + w - 1]) }
        br.sort(); bg.sort(); bb.sort()
        val mr = br[br.size / 2]; val mg = bg[bg.size / 2]; val mb = bb[bb.size / 2]

        val sel = ArrayList<Int>()
        for (i in px.indices) {
            val c = px[i]
            val dr = r(c) - mr; val dg = g(c) - mg; val db = b(c) - mb
            if (dr * dr + dg * dg + db * db > 45 * 45) sel.add(i)
        }
        if (sel.size < w * h * 0.12) { sel.clear(); for (i in px.indices) sel.add(i) }
        tx = IntArray(sel.size) { sel[it] % w }
        ty = IntArray(sel.size) { sel[it] / w }

        // Her kanal kendi ortalamasından çıkarılır: renk tonu değil şekil karşılaştırılır
        val n = sel.size
        var mR = 0.0; var mG = 0.0; var mB = 0.0
        for (i in sel) { val c = px[i]; mR += r(c); mG += g(c); mB += b(c) }
        mR /= n; mG /= n; mB /= n
        val v = FloatArray(n * 3)
        var ss = 0.0
        for ((k, i) in sel.withIndex()) {
            val c = px[i]
            val a = r(c) - mR; val e = g(c) - mG; val d = b(c) - mB
            v[k * 3] = a.toFloat(); v[k * 3 + 1] = e.toFloat(); v[k * 3 + 2] = d.toFloat()
            ss += a * a + e * e + d * d
        }
        val norm = sqrt(ss).toFloat().coerceAtLeast(1e-3f)
        for (k in v.indices) v[k] /= norm
        tv = v
    }

    /** (x,y) konumundaki pencere ile normalize çapraz korelasyon. */
    fun ncc(spx: IntArray, sw: Int, x: Int, y: Int, off: IntArray): Float {
        val base = y * sw + x
        var sR = 0.0; var sG = 0.0; var sB = 0.0; var ss = 0.0; var dot = 0.0
        var k = 0
        for (i in off.indices) {
            val c = spx[base + off[i]]
            val rr = r(c).toDouble(); val gg = g(c).toDouble(); val bb = b(c).toDouble()
            sR += rr; sG += gg; sB += bb
            ss += rr * rr + gg * gg + bb * bb
            dot += rr * tv[k] + gg * tv[k + 1] + bb * tv[k + 2]
            k += 3
        }
        val n = off.size
        val varW = ss - (sR * sR + sG * sG + sB * sB) / n
        if (varW < 60.0 * n) return 0f // düz renkli alan
        return (dot / sqrt(varW)).toFloat()
    }

    fun offsets(sw: Int) = IntArray(tx.size) { ty[it] * sw + tx[it] }
}

/**
 * Kullanıcının ekran görüntüsünden kestiği simge.
 * Kaba seviye (~22 px) tüm ekranı hızla tarar, ince seviye (~64 px) adayları doğrular.
 */
class Template(val label: String, val file: File, src: Bitmap) {
    val coarse = Level(src, 22f)
    val fine = Level(src, 64f)
    val hasKey: Boolean
    val keyR: Int
    val keyG: Int
    val keyB: Int
    val keyCount: Int

    init {
        // Simgenin baskın canlı rengi: ekranda hızlı ön eleme için
        val px = coarse.px
        val hsv = FloatArray(3)
        val cnt = IntArray(12); val sr = LongArray(12); val sg = LongArray(12); val sb = LongArray(12)
        for (k in coarse.tx.indices) {
            val c = px[coarse.ty[k] * coarse.w + coarse.tx[k]]
            android.graphics.Color.colorToHSV(c, hsv)
            if (hsv[1] > 0.45f && hsv[2] > 0.35f) {
                val bin = (hsv[0] / 30f).toInt().coerceIn(0, 11)
                cnt[bin]++; sr[bin] += r(c).toLong(); sg[bin] += g(c).toLong(); sb[bin] += b(c).toLong()
            }
        }
        var bi = 0
        for (k in 1 until 12) if (cnt[k] > cnt[bi]) bi = k
        if (cnt[bi] >= max(3, (coarse.tx.size * 0.1).toInt())) {
            hasKey = true
            keyR = (sr[bi] / cnt[bi]).toInt(); keyG = (sg[bi] / cnt[bi]).toInt(); keyB = (sb[bi] / cnt[bi]).toInt()
            var kc = 0
            for (c in px) {
                val dr = r(c) - keyR; val dg = g(c) - keyG; val db = b(c) - keyB
                if (dr * dr + dg * dg + db * db < Detector.KEY_TOL2) kc++
            }
            keyCount = kc
        } else {
            hasKey = false; keyR = 0; keyG = 0; keyB = 0; keyCount = 0
        }
    }
}

object Detector {
    const val KEY_TOL2 = 55 * 55
    private const val COARSE_MIN = 0.55f
    private const val MAX_CANDS = 6

    class Scaled(val w: Int, val h: Int, val px: IntArray)
    data class Result(val label: String, val score: Float)

    fun loadTemplates(dir: File): List<Template> {
        val out = ArrayList<Template>()
        val files = dir.listFiles { f -> f.name.endsWith(".png") } ?: return out
        for (f in files.sortedBy { it.name }) {
            val o = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val bmp = BitmapFactory.decodeFile(f.absolutePath, o) ?: continue
            out.add(Template(labelOf(f), f, bmp))
            bmp.recycle()
        }
        return out
    }

    fun labelOf(f: File): String =
        f.name.substringAfter("__", "polis").substringBeforeLast(".").ifBlank { "polis" }

    /** Ekranda en iyi eşleşen simge ve benzerlik puanı (0..1). */
    fun detect(screen: Bitmap, templates: List<Template>): Result {
        val cache = HashMap<Int, Scaled>()
        var best = Result("", 0f)
        for (t in templates) {
            val s = score(screen, t, cache)
            if (s > best.score) best = Result(t.label, s)
        }
        return best
    }

    private fun scale(bm: Bitmap, f: Int): Scaled {
        val w = bm.width / f; val h = bm.height / f
        val s = if (f == 1) bm else Bitmap.createScaledBitmap(bm, w, h, true)
        val px = IntArray(w * h)
        s.getPixels(px, 0, w, 0, 0, w, h)
        if (s !== bm) s.recycle()
        return Scaled(w, h, px)
    }

    private fun score(screen: Bitmap, t: Template, cache: HashMap<Int, Scaled>): Float {
        val c = t.coarse
        val sc = cache.getOrPut(c.f) { scale(screen, c.f) }
        val W = sc.w; val H = sc.h; val px = sc.px
        if (W < c.w || H < c.h) return 0f
        val off = c.offsets(W)
        val y0 = (screen.height * 0.04f / c.f).toInt() // durum çubuğunu atla

        // Anahtar renge yakın piksellerin integral görüntüsü (hızlı ön eleme)
        val W1 = W + 1
        var integ: IntArray? = null
        if (t.hasKey) {
            val ig = IntArray(W1 * (H + 1))
            for (y in 0 until H) {
                var row = 0
                val base = y * W
                for (x in 0 until W) {
                    val p = px[base + x]
                    val dr = r(p) - t.keyR; val dg = g(p) - t.keyG; val db = b(p) - t.keyB
                    if (dr * dr + dg * dg + db * db < KEY_TOL2) row++
                    ig[(y + 1) * W1 + x + 1] = ig[y * W1 + x + 1] + row
                }
            }
            integ = ig
        }
        val need = max(2, (t.keyCount * 0.5f).toInt())

        // 1) Kaba tarama: birbirinden uzak en iyi adaylar
        val cs = FloatArray(MAX_CANDS); val cx = IntArray(MAX_CANDS); val cy = IntArray(MAX_CANDS)
        var nc = 0
        for (y in max(0, y0)..(H - c.h)) {
            for (x in 0..(W - c.w)) {
                if (integ != null) {
                    val k = integ[(y + c.h) * W1 + x + c.w] - integ[y * W1 + x + c.w] -
                        integ[(y + c.h) * W1 + x] + integ[y * W1 + x]
                    if (k < need) continue
                }
                val s = c.ncc(px, W, x, y, off)
                if (s < COARSE_MIN) continue
                var merged = false
                for (i in 0 until nc) {
                    if (abs(cx[i] - x) < c.w && abs(cy[i] - y) < c.h) {
                        if (s > cs[i]) { cs[i] = s; cx[i] = x; cy[i] = y }
                        merged = true; break
                    }
                }
                if (!merged) {
                    if (nc < MAX_CANDS) { cs[nc] = s; cx[nc] = x; cy[nc] = y; nc++ }
                    else {
                        var mi = 0
                        for (i in 1 until nc) if (cs[i] < cs[mi]) mi = i
                        if (s > cs[mi]) { cs[mi] = s; cx[mi] = x; cy[mi] = y }
                    }
                }
            }
        }
        if (nc == 0) return 0f

        // 2) İnce doğrulama: adayların çevresinde ayrıntılı karşılaştırma
        val fl = t.fine
        val fs = cache.getOrPut(fl.f) { scale(screen, fl.f) }
        val foff = fl.offsets(fs.w)
        val rad = c.f / fl.f + 1
        var best = 0f
        for (i in 0 until nc) {
            val bx = cx[i] * c.f / fl.f
            val by = cy[i] * c.f / fl.f
            for (yy in max(0, by - rad)..min(fs.h - fl.h, by + rad)) {
                for (xx in max(0, bx - rad)..min(fs.w - fl.w, bx + rad)) {
                    val s = fl.ncc(fs.px, fs.w, xx, yy, foff)
                    if (s > best) best = s
                }
            }
        }
        return best
    }
}
