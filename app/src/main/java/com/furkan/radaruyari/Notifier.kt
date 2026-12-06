package com.furkan.radaruyari

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import kotlin.math.PI
import kotlin.math.sin

/**
 * Android Auto ekranında görünen kısa yazılı uyarılar ve bip sesi.
 * Android Auto, telefon uygulamalarının bildirimlerini sadece mesaj biçiminde (MessagingStyle,
 * yanıtla + okundu düğmeli) gösterdiği için uyarılar bu biçimde gönderilir.
 */
object Notifier {
    const val CH_FIXED = "fixed_v3"
    const val CH_MOBILE = "mobile_v3"
    const val FIXED_MS = 5_000L
    const val MOBILE_MS = 15_000L
    private var nextId = 100

    /**
     * Android Auto, hiç ses çıkarmayan bildirimleri sadece listeye atıyor, ekranda göstermiyor.
     * Bu yüzden kanala boş (sessiz) bir ses dosyası veriyoruz: "sesli" sayılıyor ama hiçbir şey duyulmuyor.
     */
    private fun silentSound(c: Context): android.net.Uri =
        android.net.Uri.parse("android.resource://${c.packageName}/raw/sessiz")

    private val soundAttrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()

    fun channels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        for (old in listOf("fixed_v1", "mobile_v1", "fixed_v2", "mobile_v2")) try { nm.deleteNotificationChannel(old) } catch (_: Throwable) {}
        nm.createNotificationChannel(NotificationChannel(CH_FIXED, "Sabit radar (sessiz)", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(silentSound(c), soundAttrs); enableVibration(false)
            description = "Sabit radarlar: 5 saniyelik sessiz yazı"
        })
        nm.createNotificationChannel(NotificationChannel(CH_MOBILE, "Seyyar radar / polis", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(silentSound(c), soundAttrs); enableVibration(false)
            enableLights(true); lightColor = Color.RED
            description = "Seyyar radar ve polis noktaları: 15 saniyelik sessiz kırmızı uyarı"
        })
    }

    fun fixed(c: Context, text: String) = post(c, text, mobile = false)

    fun mobile(c: Context, text: String) = post(c, "🔴 $text", mobile = true)

    private fun post(c: Context, text: String, mobile: Boolean) {
        val nm = c.getSystemService(NotificationManager::class.java)
        channels(c)
        val id = nextId++
        if (nextId > 160) nextId = 100
        val me = Person.Builder().setName("Ben").build()
        val sender = Person.Builder().setName(if (mobile) "SEYYAR RADAR" else "Radar").build()
        val style = Notification.MessagingStyle(me)
            .addMessage(text, System.currentTimeMillis(), sender)

        // Android Auto'nun mesaj bildirimi saymak için istediği iki düğme (işlevleri: bildirimi kapatmak)
        val readPi = PendingIntent.getBroadcast(c, id,
            Intent(c, ActionReceiver::class.java).setAction(ActionReceiver.DISMISS).putExtra("id", id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val replyPi = PendingIntent.getBroadcast(c, id + 1000,
            Intent(c, ActionReceiver::class.java).setAction(ActionReceiver.DISMISS).putExtra("id", id),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val read = Notification.Action.Builder(null, "Tamam", readPi)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .addExtras(compatExtras(Notification.Action.SEMANTIC_ACTION_MARK_AS_READ)).build()
        val reply = Notification.Action.Builder(null, "Yanıtla", replyPi)
            .addRemoteInput(RemoteInput.Builder("reply").setLabel("Yanıt").build())
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addExtras(compatExtras(Notification.Action.SEMANTIC_ACTION_REPLY)).build()

        val n = Notification.Builder(c, if (mobile) CH_MOBILE else CH_FIXED)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setStyle(style)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setColor(if (mobile) Color.RED else Color.DKGRAY)
            .setTimeoutAfter(if (mobile) MOBILE_MS else FIXED_MS)
            .setAutoCancel(true)
            .addAction(reply)
            .addAction(read)
            .build()
        try { nm.notify(id, n) } catch (_: Throwable) {}
        // Bazı sistemler setTimeoutAfter'ı geciktirebilir: kendimiz de kaldıralım
        Handler(Looper.getMainLooper()).postDelayed({ nm.cancel(id) }, if (mobile) MOBILE_MS else FIXED_MS)
    }

    /** Android Auto bu bilgileri AndroidX'in kullandığı anahtarlardan okur. */
    private fun compatExtras(semantic: Int) = android.os.Bundle().apply {
        putBoolean("android.support.action.showsUserInterface", false)
        putInt("android.support.action.semanticAction", semantic)
    }

    /** Navigasyon sesi olarak (araba hoparlöründen) üç kısa bip. */
    fun beep(c: Context, count: Int = 3) {
        Thread {
            try {
                val rate = 22050
                val toneMs = 160; val gapMs = 110
                val toneN = rate * toneMs / 1000; val gapN = rate * gapMs / 1000
                val total = (toneN + gapN) * count
                val buf = ShortArray(total)
                var k = 0
                repeat(count) {
                    for (i in 0 until toneN) {
                        val env = minOf(1.0, i / 200.0, (toneN - i) / 200.0) // tık sesini önlemek için yumuşak kenar
                        buf[k++] = (sin(2 * PI * 1250 * i / rate) * 26000 * env).toInt().toShort()
                    }
                    k += gapN
                }
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                val am = c.getSystemService(AudioManager::class.java)
                val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs).build()
                am.requestAudioFocus(focus)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(total * 2)
                    .build()
                track.write(buf, 0, total)
                track.play()
                Thread.sleep((toneMs + gapMs) * count + 150L)
                track.release()
                am.abandonAudioFocusRequest(focus)
            } catch (_: Throwable) {}
        }.start()
    }
}
