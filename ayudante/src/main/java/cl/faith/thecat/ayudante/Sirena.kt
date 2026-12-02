package cl.faith.thecat.ayudante

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.sin

/**
 * Sirena para espantar ladrones, pedida desde el Moto: onda cuadrada (áspera, llena de armónicos) en la zona donde el
 * parlante del teléfono suena más fuerte (1,8–3,6 kHz), alternando cada pocos segundos entre un barrido rápido ("yelp"),
 * dos tonos que chocan y pulsos cortados. Sale como ALARMA a todo volumen y cada segundo vuelve a subir el volumen
 * (por si alguien lo baja). Al terminar deja el volumen como estaba.
 */
object Sirena {
    private const val RATE = 22_050
    @Volatile private var until = 0L
    @Volatile private var thread: Thread? = null
    val sonando get() = thread?.isAlive == true

    fun start(c: Context, seconds: Int, log: (String) -> Unit) {
        until = System.currentTimeMillis() + seconds.coerceIn(5, 600) * 1000L
        if (sonando) return
        thread = Thread { play(c.applicationContext, log) }.apply { isDaemon = true; name = "sirena"; start() }
    }

    fun stop() { until = 0L }

    private fun play(c: Context, log: (String) -> Unit) {
        val am = c.getSystemService(AudioManager::class.java)
        val st = AudioManager.STREAM_ALARM
        val before = am.getStreamVolume(st)
        val max = am.getStreamMaxVolume(st)
        val buf = ShortArray(RATE / 10)   // 100 ms por vuelta
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(buf.size * 4).setTransferMode(AudioTrack.MODE_STREAM).build()
        log("sirena: suena")
        var n = 0L; var ph1 = 0.0; var ph2 = 0.0; var lastVol = 0L
        try {
            track.play()
            while (System.currentTimeMillis() < until) {
                val now = System.currentTimeMillis()
                if (now - lastVol > 1000) { lastVol = now; runCatching { am.setStreamVolume(st, max, 0) } }
                for (i in buf.indices) {
                    val t = n.toDouble() / RATE
                    val mode = ((t / 4).toInt()) % 3                         // cambia cada 4 s: no deja acostumbrarse
                    val v = when (mode) {
                        0 -> { val f = 1800 + 1800 * ((t * 6) % 1.0); ph1 += 2 * PI * f / RATE; sq(ph1) }          // yelp
                        1 -> { ph1 += 2 * PI * 2900 / RATE; ph2 += 2 * PI * 3170 / RATE; (sq(ph1) + sq(ph2)) / 2 }  // choque
                        else -> { ph1 += 2 * PI * (if ((t * 16).toInt() % 2 == 0) 3300 else 2400) / RATE
                            if ((t * 8 % 1.0) < 0.7) sq(ph1) else 0.0 }                                              // pulsos
                    }
                    buf[i] = (v * 32_000).toInt().toShort()
                    n++
                }
                track.write(buf, 0, buf.size)
            }
        } finally {
            runCatching { track.stop() }; track.release()
            runCatching { am.setStreamVolume(st, before, 0) }
            log("sirena: apagada")
        }
    }

    private fun sq(ph: Double) = if (sin(ph) >= 0) 1.0 else -1.0
}
