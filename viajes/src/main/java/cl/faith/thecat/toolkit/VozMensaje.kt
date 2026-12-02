package cl.faith.thecat.toolkit

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.util.Base64
import org.json.JSONObject
import java.io.File

/**
 * Mensaje a los ladrones grabado con la voz del dueño: se graba aquí (hasta 15 s, Opus a 12 kbps: ~20 KB) y se manda al
 * teléfono del auto en pedazos por Firebase (cada mensaje admite ~4 KB), firmados como las demás órdenes. Allá se arma
 * y, al sonar la alarma, se reproduce en vez de la voz sintética.
 */
object VozMensaje {
    const val MAX_MS = 15_000
    private const val CHUNK = 2_800
    private var rec: MediaRecorder? = null
    private var player: MediaPlayer? = null
    @Volatile var recordingSince = 0L; private set

    fun file(c: Context) = File(c.filesDir, "voz_ladrones.ogg")

    fun start(c: Context) {
        stopPlay()
        val f = file(c); f.delete()
        rec = MediaRecorder(c).apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.OGG); setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            setAudioChannels(1); setAudioSamplingRate(16_000); setAudioEncodingBitRate(12_000)
            setMaxDuration(MAX_MS); setOutputFile(f.path)
            setOnInfoListener { _, what, _ -> if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) stop() }
            prepare(); start()
        }
        recordingSince = System.currentTimeMillis()
    }

    /** Termina la grabación; devuelve los segundos grabados (0 si no había). */
    fun stop(): Int {
        val r = rec ?: return 0
        rec = null
        val s = ((System.currentTimeMillis() - recordingSince) / 1000).toInt().coerceAtMost(MAX_MS / 1000)
        recordingSince = 0
        runCatching { r.stop() }; r.release()
        return s
    }

    val recording get() = rec != null

    fun play(c: Context) {
        stopPlay()
        val f = file(c); if (!f.exists()) return
        player = MediaPlayer().apply { setDataSource(f.path); setOnCompletionListener { stopPlay() }; prepare(); start() }
    }

    fun stopPlay() { runCatching { player?.stop(); player?.release() }; player = null }

    /** Manda la grabación al auto en pedazos (bloqueante, fuera del hilo principal). Devuelve cuántos pedazos. */
    fun send(c: Context): Int {
        val b64 = Base64.encodeToString(file(c).readBytes(), Base64.NO_WRAP)
        val parts = b64.chunked(CHUNK)
        val id = System.currentTimeMillis().toString(36)
        parts.forEachIndexed { i, p ->
            Vigilancia.command("voz", JSONObject().put("id", id).put("i", i).put("n", parts.size).put("d", p))
            Thread.sleep(300)
        }
        return parts.size
    }
}
