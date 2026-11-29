package cl.faith.thecat.toolkit

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Paso único tras el cambio de paquete (com.example.viajes → cl.faith.thecat.toolkit): los archivos externos
 * (alturas, velocidades, fotos…) se dejan por adb en files/migrar (interno) y la app los copia a su carpeta
 * externa, para que queden a nombre de esta app (si los mueve adb quedan con el dueño de la app vieja).
 */
object Migration {
    fun run(c: Context) {
        val src = File(c.filesDir, "migrar")
        if (!src.isDirectory) return
        val dst = c.getExternalFilesDir(null) ?: return
        var n = 0
        src.walkTopDown().filter { it.isFile }.forEach { f ->
            val out = File(dst, f.relativeTo(src).path)
            runCatching {
                out.parentFile?.mkdirs()
                f.copyTo(out, overwrite = true)
                f.delete(); n++
            }.onFailure { Log.w("Viajes", "migrar ${f.path}: ${it.message}") }
        }
        val left = src.walkTopDown().count { it.isFile }
        if (left == 0) src.deleteRecursively()
        Events.add("migración de archivos al paquete nuevo: $n copiados" + if (left > 0) ", $left con error" else "")
    }
}
