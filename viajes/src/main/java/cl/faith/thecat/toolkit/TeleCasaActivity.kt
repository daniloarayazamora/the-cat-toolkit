package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import java.io.File

/**
 * Compartir → "Ver en la tele" (16-dic, pedido del usuario): un video o un enlace (YouTube u otro) a la tele de la
 * casa, desde cualquier parte. Va por Drive ([CloudSync.teleCasa]); el teléfono de la casa lo ve en ~1 min, prende la
 * tele si está apagada y lo reproduce (casa/tele_casa.py), y te avisa.
 */
class TeleCasaActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val i = intent
        @Suppress("DEPRECATION") val video = i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        val texto = i.getStringExtra(Intent.EXTRA_TEXT)
        val url = texto?.let { Regex("https?://\\S+").find(it)?.value }
        if (video == null && url == null) { Toast.makeText(this, "No veo un video ni un enlace", Toast.LENGTH_LONG).show(); finish(); return }
        val dlg = AlertDialog.Builder(this).setTitle("📺 Tele de la casa")
            .setMessage(if (video != null) "Subiendo el video…" else "Enviando el enlace…").setCancelable(false).show()
        kotlin.concurrent.thread {
            val err = runCatching {
                if (video != null) {
                    val tipo = contentResolver.getType(video) ?: "video/mp4"
                    val f = File(cacheDir, "tele_video").apply { delete() }
                    contentResolver.openInputStream(video)!!.use { s -> f.outputStream().use { s.copyTo(it, 256 * 1024) } }
                    CloudSync.teleCasa(this, f, tipo, null).also { f.delete() }
                } else CloudSync.teleCasa(this, null, "", url)
            }.getOrElse { it.message ?: it.toString() }
            runOnUiThread {
                dlg.dismiss()
                Toast.makeText(this, err?.let { "No se pudo: $it" } ?: "Enviado. En ~1 min se ve en la tele (la prende si está apagada).", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }
}
