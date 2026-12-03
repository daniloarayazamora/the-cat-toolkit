package cl.faith.thecat.toolkit

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Registro de eventos para diagnosticar desde el teléfono (☰ → Registro): Android Auto, inicio y fin de viajes,
 * ventanita. Guarda las últimas [MAX] líneas en files/eventos.txt.
 */
object Events {
    private const val MAX = 2000
    private var file: File? = null
    private val fmt = SimpleDateFormat("dd/MM HH:mm:ss", Locale.US)

    fun init(c: Context) { if (file == null) file = File(c.applicationContext.filesDir, "eventos.txt") }

    @Synchronized fun add(msg: String) {
        Log.i("Eventos", msg)
        val f = file ?: return
        runCatching {
            val lines = (if (f.exists()) f.readLines() else emptyList()) + "${fmt.format(Date())}  $msg"
            f.writeText(lines.takeLast(MAX).joinToString("\n"))
        }
    }

    fun text(): String = runCatching { file?.readLines()?.reversed()?.joinToString("\n") }.getOrNull() ?: ""
    @Synchronized fun clear() { file?.delete() }
}
