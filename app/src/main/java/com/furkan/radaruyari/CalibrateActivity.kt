package com.furkan.radaruyari

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

/** Ekran görüntüsünde simgeyi seçip kare içine alma ekranı. */
class CalibrateActivity : Activity() {

    private lateinit var crop: CropView
    private lateinit var preview: ImageView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        if (uri == null) { finish(); return }
        val bmp = try { loadBitmap(this, uri) } catch (e: Throwable) {
            Toast.makeText(this, "Görüntü açılamadı: ${e.message}", Toast.LENGTH_LONG).show()
            finish(); return
        }
        val dp = resources.displayMetrics.density
        val pad = (12 * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "Simgeye dokun, sonra \"Yakınlaştır\" ile resmi kaydırıp kırmızı kareyi simgeye tam oturt. Kare simgeyi sarsın ama çok fazla harita almasın."
            textSize = 14f
        })

        crop = CropView(this, bmp) { updatePreview() }
        root.addView(crop, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        preview = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(0xFF808080.toInt()) }
        row1.addView(preview, LinearLayout.LayoutParams((110 * dp).toInt(), (110 * dp).toInt()))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, 0, 0, 0) }
        val sizeTv = TextView(this).apply { textSize = 14f }
        col.addView(sizeTv)
        col.addView(SeekBar(this).apply {
            max = 280
            progress = crop.box - 20
            sizeTv.text = "Kare boyutu: ${crop.box} px"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                    crop.box = v + 20; sizeTv.text = "Kare boyutu: ${crop.box} px"
                    crop.invalidate(); updatePreview()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
        val label = EditText(this).apply { setText("polis"); hint = "Ne söylensin? (polis, radar…)"; textSize = 16f; setSingleLine() }
        col.addView(label)
        row1.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row1)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val zoomBtn = Button(this).apply { text = "Yakınlaştır"; isAllCaps = false }
        zoomBtn.setOnClickListener {
            crop.zoom = if (crop.zoom > 1f) 1f else 4f
            zoomBtn.text = if (crop.zoom > 1f) "Uzaklaştır" else "Yakınlaştır"
            crop.invalidate()
        }
        row2.addView(zoomBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row2.addView(Button(this).apply {
            text = "Kaydet"; isAllCaps = false
            setOnClickListener {
                val name = label.text.toString().trim().filter { it.isLetterOrDigit() || it == ' ' }.ifBlank { "polis" }
                val f = File(Prefs.tplDir(this@CalibrateActivity), "${System.currentTimeMillis()}__$name.png")
                try {
                    FileOutputStream(f).use { crop.cropped().compress(Bitmap.CompressFormat.PNG, 100, it) }
                    Prefs.bump(this@CalibrateActivity)
                    Toast.makeText(this@CalibrateActivity, "Simge kaydedildi", Toast.LENGTH_SHORT).show()
                    finish()
                } catch (e: Throwable) {
                    Toast.makeText(this@CalibrateActivity, "Kaydedilemedi: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row2)

        setContentView(root)
        updatePreview()
    }

    private fun updatePreview() {
        if (!::preview.isInitialized) return
        val d = BitmapDrawable(resources, crop.cropped())
        d.paint.isFilterBitmap = false
        preview.setImageDrawable(d)
    }
}

class CropView(c: Context, private val bmp: Bitmap, private val onChange: () -> Unit) : View(c) {
    var cx = bmp.width / 2f
    var cy = bmp.height / 2f
    var box = min(110, min(bmp.width, bmp.height))
    var zoom = 1f
    private val m = Matrix()
    private val inv = Matrix()
    private var scale = 1f
    private var lastX = 0f
    private var lastY = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 5f; color = Color.RED
    }

    override fun onDraw(cv: Canvas) {
        if (width == 0 || height == 0) return
        val fit = min(width / bmp.width.toFloat(), height / bmp.height.toFloat())
        scale = fit * zoom
        val dx: Float; val dy: Float
        if (zoom <= 1f) {
            dx = (width - bmp.width * scale) / 2f
            dy = (height - bmp.height * scale) / 2f
        } else {
            dx = width / 2f - cx * scale
            dy = height / 2f - cy * scale
        }
        m.reset(); m.postScale(scale, scale); m.postTranslate(dx, dy); m.invert(inv)
        cv.save()
        cv.clipRect(0f, 0f, width.toFloat(), height.toFloat())
        cv.drawBitmap(bmp, m, null)
        val half = box / 2f
        val r = RectF(cx - half, cy - half, cx + half, cy + half)
        m.mapRect(r)
        cv.drawRect(r, paint)
        cv.restore()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x; lastY = e.y
                if (zoom <= 1f) setCenterFromTouch(e.x, e.y)
            }
            MotionEvent.ACTION_MOVE -> {
                if (zoom <= 1f) setCenterFromTouch(e.x, e.y)
                else {
                    cx = (cx - (e.x - lastX) / scale).coerceIn(0f, bmp.width.toFloat())
                    cy = (cy - (e.y - lastY) / scale).coerceIn(0f, bmp.height.toFloat())
                    lastX = e.x; lastY = e.y
                    invalidate(); onChange()
                }
            }
        }
        return true
    }

    private fun setCenterFromTouch(x: Float, y: Float) {
        val p = floatArrayOf(x, y)
        inv.mapPoints(p)
        cx = p[0].coerceIn(0f, bmp.width.toFloat())
        cy = p[1].coerceIn(0f, bmp.height.toFloat())
        invalidate(); onChange()
    }

    fun cropped(): Bitmap {
        val half = box / 2
        val l = (cx.toInt() - half).coerceIn(0, max(0, bmp.width - 2))
        val t = (cy.toInt() - half).coerceIn(0, max(0, bmp.height - 2))
        val w = max(2, min(box, bmp.width - l))
        val h = max(2, min(box, bmp.height - t))
        return Bitmap.createBitmap(bmp, l, t, w, h)
    }
}
