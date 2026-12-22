package cl.faith.thecat.toolkit

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Bips de los resaltos generados en el teléfono (22-dic, pedido del usuario: "que se genere", en vez de las grabaciones
 * .wav de antes, donde la ráfaga grabada tenía 3 bips y el primero se perdía).
 *  - [par]: 2 bips de 130 ms separados 110 ms; medio (880 Hz) para el aviso lejano, agudo (1320 Hz) donde hay que frenar.
 *  - [corto]: 1 bip de 60 ms, de 1500 a 2100 Hz según [nivel] (0–5): los que se van acercando.
 * Por el canal de navegación (baja la música un momento, como las indicaciones de Maps).
 */
object Bips {
    private const val SR = 22050
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    private val pistas = HashMap<String, AudioTrack>()

    private fun tono(hz: Double, ms: Int): ShortArray {
        val n = SR * ms / 1000; val f = SR * 6 / 1000            // 6 ms de subida y bajada: sin chasquido
        return ShortArray(n) { i ->
            val env = min(1.0, min(i, n - 1 - i).toDouble() / f)
            (sin(2 * PI * hz * i / SR) * env * 0.8 * Short.MAX_VALUE).toInt().toShort()
        }
    }
    private fun silencio(ms: Int) = ShortArray(SR * ms / 1000)

    private fun pista(clave: String, pcm: () -> ShortArray): AudioTrack? = synchronized(pistas) {
        pistas[clave] ?: runCatching {
            val d = pcm()
            AudioTrack.Builder().setAudioAttributes(attrs)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(SR).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(d.size * 2).build()
                .also { it.write(d, 0, d.size); pistas[clave] = it }
        }.getOrNull()
    }

    private fun tocar(t: AudioTrack?) {
        t ?: return
        runCatching { if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.stop(); t.reloadStaticData(); t.play() }
    }

    fun par(agudo: Boolean) {
        val hz = if (agudo) 1320.0 else 880.0
        tocar(pista("par$hz") { tono(hz, 130) + silencio(110) + tono(hz, 130) + silencio(20) })
    }

    fun corto(nivel: Int) {
        val k = nivel.coerceIn(0, 5); val hz = 1500.0 + 120 * k
        tocar(pista("corto$k") { tono(hz, 60) + silencio(10) })
    }
}
