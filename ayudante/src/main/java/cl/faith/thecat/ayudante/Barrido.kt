package cl.faith.thecat.ayudante

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.graphics.RectF
import java.io.File
import java.util.Locale

/**
 * Prueba amplia de la cámara sobre el tablero (unos 2–3 min, con el auto encendido y la cámara quieta):
 *  1. foco: autofoco continuo, autofoco fijado sobre el tablero y, si la cámara lo obedece, foco manual;
 *  2. exposición: con los 2 mejores focos, automática (EV 0 y −4) y manual de 2 a 30 ms con ISO 200–1600;
 *  3. repite el mejor 3 veces para ver si es estable.
 * En cada foto mide nitidez, quemado y qué lee (sin internet). Guarda recortes y resultados.csv en
 * files/barrido/<hora>/ y deja el mejor ajuste como el de todas las fotos (grabador y modo prueba).
 */
class Barrido(private val ctx: Context, private val cam: Cam, private val log: (String) -> Unit) {
    @Volatile var active = false; private set
    @Volatile var text = ""; private set
    @Volatile var crop: Bitmap? = null; private set
    @Volatile var finishedAt = 0L; private set

    class R(val a: Cam.Ajuste, val sharp: Double, val sat: Double, val mean: Double, val dash: Boolean, val tokens: Int,
            val digits: Int, val words: String, val shot: Cam.Shot) {
        // Leer manda; a igual lectura, más nítida, menos quemada y con exposición más corta (el auto vibra)
        val score get() = (if (dash) 100.0 else 0.0) + 12.0 * minOf(tokens, 8) + 2.0 * minOf(digits, 20) + 0.5 * minOf(sharp, 80.0) - 60 * sat -
            0.2 * minOf((shot.expNs ?: 0L) / 1e6, 100.0)
    }

    fun start(onDone: (String) -> Unit = {}) {
        if (active) return
        active = true; finishedAt = 0
        Thread {
            val summary = runCatching { run() }.getOrElse { "Error en el barrido: $it".also { e -> log(e) } }
            text = summary; active = false; finishedAt = System.currentTimeMillis(); onDone(summary)
        }.apply { isDaemon = true; name = "barrido" }.start()
    }

    fun stop() { active = false }

    private fun run(): String {
        val dir = File(ctx.getExternalFilesDir(null), "barrido/" +
            java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())).apply { mkdirs() }
        log("barrido: empezando, fotos en ${dir.name}")
        text = "PRUEBA DE CÁMARA: buscando el tablero…  (no muevas el teléfono)"
        cam.releaseFocus()   // la prueba compara los modos de foco desde cero
        val first = cam.shootSync(Cam.Ajuste("auto")) ?: return "La cámara no responde."
        File(dir, "00_completa.jpg").writeBytes(first.jpg)
        val z = Tablero.find(first.jpg).firstOrNull()
            ?: return "No veo el tablero encendido: enciende el auto y apunta la cámara al hueco del volante; después repite la prueba."
        cam.setZone(RectF(z.r)); Thread.sleep(1_500)
        val m = Tablero.margin(z.r, 0.15f)
        val csv = File(dir, "resultados.csv")
        csv.writeText("n,ajuste,foco_pedido_m,foco_real_m,af,exp_ms,iso,ev,quemado,brillo,nitidez,es_tablero,claves,digitos,texto\n")
        val all = mutableListOf<R>()
        var n = 0
        fun test(a: Cam.Ajuste, stage: String, total: Int): R? {
            if (!active) return null
            n++
            text = "PRUEBA DE CÁMARA  ($stage)\nFoto $n de ~$total: ${a.label}\n" + best(all)
            val s = cam.shootSync(a) ?: return null
            val dec = BitmapRegionDecoder.newInstance(s.jpg, 0, s.jpg.size, false)
            val W = dec.width; val H = dec.height
            val rect = Rect((m.left * W).toInt(), (m.top * H).toInt(), (m.right * W).toInt(), (m.bottom * H).toInt())
            val bmp = dec.decodeRegion(rect, BitmapFactory.Options().apply { inSampleSize = if (rect.width() > 2400) 2 else 1 }); dec.recycle()
            val (sat, mean, sharp) = Prueba.stats(bmp)
            val (w, _) = Vision.readEitherWay(bmp)
            val joined = w.joinToString(" ")
            val tokens = Regex("""km\s*/?\s*h|ODO|Power|Charg|\d\s*%|\d+\s*km|READY|Eco|Batt""", RegexOption.IGNORE_CASE).findAll(joined).count()
            val r = R(a, sharp, sat, mean, Vision.isDashboard(w), tokens, joined.count(Char::isDigit), joined, s)
            File(dir, String.format(Locale.US, "%02d_%s.jpg", n, a.label.replace(Regex("[^A-Za-z0-9.,-]+"), "_")))
                .outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            crop?.recycle(); crop = bmp
            val fReal = s.focusD?.let { if (it > 0) String.format(Locale.US, "%.2f", 1 / it) else "inf" } ?: ""
            csv.appendText(listOf(n, a.label, a.focusM ?: "", fReal, s.afState ?: "", s.expNs?.let { String.format(Locale.US, "%.2f", it / 1e6) } ?: "",
                s.iso ?: "", a.ev ?: cam.ev, String.format(Locale.US, "%.3f", sat), mean.toInt(), sharp.toInt(), r.dash, tokens, r.digits,
                "\"" + joined.replace("\"", "'").take(200) + "\"").joinToString(",") + "\n")
            log("barrido $n ${a.label}: nitidez ${sharp.toInt()}, quemado ${(sat * 100).toInt()} %, lee \"${joined.take(60)}\"")
            all += r
            return r
        }

        // 1. Foco. ¿Obedece el foco manual? (el J6 no: el lente se queda donde estaba). Si obedece, se barre entero.
        val exps = listOf(Cam.Ajuste("EV 0", ev = 0), Cam.Ajuste("EV -4", ev = -4)) +
            listOf(2.0 to 1600, 4.0 to 800, 4.0 to 1600, 8.0 to 400, 8.0 to 800, 15.0 to 200, 15.0 to 400, 30.0 to 200)
                .map { (e, i) -> Cam.Ajuste("${e.toInt()} ms ISO $i", expMs = e, iso = i) }
        var total = 2 + 3 + 2 * exps.size + 3
        val fr = listOf(Cam.Ajuste("AF continuo"), Cam.Ajuste("AF fijado", afLock = true), Cam.Ajuste("AF fijado", afLock = true))
            .mapNotNull { test(it, "1/3 enfoque", total) }.toMutableList()
        val probe = listOf(0.3, 1.5).mapNotNull { test(Cam.Ajuste("foco $it m", focusM = it), "1/3 enfoque", total) }
        val manualOk = probe.size == 2 && probe.mapNotNull { it.shot.focusD }.let { d -> d.size == 2 && kotlin.math.abs(d[0] - d[1]) > 0.5f }
        fr += probe
        if (manualOk) {
            total += 7
            fr += listOf(0.4, 0.5, 0.6, 0.7, 0.85, 1.0, 1.2).mapNotNull { test(Cam.Ajuste("foco $it m", focusM = it), "1/3 enfoque", total) }
        }
        if (!active) return "Prueba de cámara detenida."
        // 2. Exposición (automática con compensación y manual corta) con los 2 mejores modos de foco
        val top = fr.filter { manualOk || it.a.focusM == null }.sortedByDescending { it.score }.map { it.a.copy(label = it.a.label) }
            .distinctBy { it.label }.take(2)
        for (f in top) {
            exps.forEach { e -> test(f.copy(label = "${f.label}, ${e.label}", ev = e.ev, expMs = e.expMs, iso = e.iso), "2/3 exposición", total) }
            if (!active) return "Prueba de cámara detenida."
        }
        // 3. Repetir el mejor
        val b = all.filter { manualOk || it.a.focusM == null }.maxBy { it.score }
        val rep = (1..3).mapNotNull { test(b.a.copy(label = b.a.label + " (repite)"), "3/3 repetir el mejor", total) }
        val stable = rep.count { it.dash }
        // Elegir y guardar
        val keep = b.dash && stable >= 2
        if (keep) {
            cam.profile = b.a
            ctx.getSharedPreferences("camara", 0).edit().putString("perfil", b.a.toJson()).apply()
        }
        val lines = mutableListOf<String>()
        lines += "PRUEBA DE CÁMARA TERMINADA ($n fotos, en ${dir.name})"
        lines += if (b.dash) "✔ Mejor ajuste: ${b.a.label} → lee \"${b.words.take(60)}\"" else "✘ Ningún ajuste leyó el tablero. El mejor en nitidez: ${b.a.label}"
        lines += "Repetido 3 veces: lo leyó $stable de 3." + if (b.dash && stable < 2) " Inestable (¿se mueve el soporte?)." else ""
        lines += "Foco manual: " + if (manualOk) "la cámara lo obedece." else "la cámara lo ignora (solo sirve el autofoco)."
        val maxSharp = all.maxOf { it.sharp }
        val autoExp = all.filter { it.a.expMs == null }.mapNotNull { it.shot.expNs }.maxOrNull()
        if (autoExp != null && autoExp > 20_000_000) lines += "En automático expone ${autoExp / 1_000_000} ms: con el auto andando eso sale movido."
        if (!b.dash) lines += when {
            maxSharp < 20 -> "Todas salen borrosas: la cámara no logra enfocar a esta distancia, o el soporte vibra."
            all.minOf { it.sat } > 0.15 -> "Todas salen quemadas: la pantalla es demasiado brillante para la cámara."
            else -> "Nítidas pero sin leer: el texto se ve muy chico. Hay que acercar la cámara (el tablero debería ocupar 1/3 del ancho)."
        }
        lines += "Las 5 mejores:"
        all.sortedByDescending { it.score }.take(5).forEach {
            lines += "  ${it.a.label}: nitidez ${it.sharp.toInt()}, quemado ${(it.sat * 100).toInt()} %, " + (if (it.dash) "lee" else "no lee") + " \"${it.words.take(40)}\""
        }
        lines += if (keep) "Quedó como ajuste de las fotos: ${b.a.label}." else "No cambié el ajuste de las fotos (" + (cam.profile?.label ?: "automático") + ")."
        File(dir, "resumen.txt").writeText(lines.joinToString("\n"))
        log("barrido: " + lines.take(4).joinToString(" | "))
        return lines.joinToString("\n")
    }

    private fun best(all: List<R>) = all.maxByOrNull { it.score }?.let {
        "Mejor hasta ahora: ${it.a.label} (nitidez ${it.sharp.toInt()}" + (if (it.dash) ", lee \"${it.words.take(40)}\")" else ", no lee)")
    } ?: ""
}
