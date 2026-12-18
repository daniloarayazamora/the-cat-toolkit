package cl.faith.thecat.toolkit

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONObject
import java.io.File
import java.util.Calendar

/**
 * Resumen del día (8-dic, pedido del usuario): el copiloto del PC deja aquí un "guion" por día (resumenes/AAAAMMDD.json:
 * frases de la IA local + datos para dibujar) y esta parte decide cuándo avisar: a la hora elegida, salvo que estés
 * manejando (entonces se espera a que termines), o nunca ("lo voy a buscar": el resumen te espera en Viajes).
 * Es la segunda notificación permitida además de la batería: llega con el auto estacionado, nunca manejando.
 */
object Resumen {
    private const val CH = "resumen_dia"
    private const val ID = 7301
    const val ACCION = "cl.faith.thecat.toolkit.RESUMEN_LISTO"

    fun prefs(c: Context) = c.getSharedPreferences("resumen", Context.MODE_PRIVATE)
    fun avisar(c: Context) = prefs(c).getBoolean("avisar", true)
    /** Minutos desde medianoche (por omisión 21:00). */
    fun hora(c: Context) = prefs(c).getInt("hora", 21 * 60)
    /** gato · luces · visor */
    // ------------------------------------------------------------ estado del resumen de cada viaje (pantalla de viajes)
    enum class Estado { NO_APLICA, SIN_PEDIR, PENDIENTE, PREPARANDO, NO_LLEGO, NUEVO, VISTO }

    /** Antes del 24-nov-2026 el Moto no grababa el registro por segundo: esos viajes no pueden tener resumen. */
    const val DESDE_MS = 1795489200000L

    fun marcarVisto(c: Context, clave: String) = prefs(c).edit().putBoolean("visto_$clave", true).apply()
    fun marcarPedido(c: Context, inicioMs: Long) = prefs(c).edit().putLong("pedido_$inicioMs", System.currentTimeMillis()).apply()
    fun pedidoMs(c: Context, inicioMs: Long) = prefs(c).getLong("pedido_$inicioMs", 0L)

    /** El PC dijo que ese viaje no puede tener resumen (muy corto, sin registro): no se vuelve a ofrecer. */
    fun marcarSinResumen(c: Context, inicioMs: Long) = prefs(c).edit().putBoolean("sin_$inicioMs", true).remove("pedido_$inicioMs").apply()

    /** Igual que en el PC: desde 2 km hay resumen completo; entre 0,3 y 2 km (o sin registro del Moto), uno breve. */
    const val KM_MIN = 2.0
    const val KM_BREVE = 0.3
    fun breve(inicioMs: Long, km: Double) = inicioMs < DESDE_MS || km < KM_MIN
    /** Los que no tienen registro del Moto mandan lo que guardó la app (también los de la Cronología y Mini Cat). */
    fun sinRegistro(t: JSONObject) = t.optLong("inicio") < DESDE_MS || Store.imported(t) || t.optString("origen") == "minicat"

    fun estado(c: Context, inicioMs: Long, clave: String?, km: Double = 99.0): Estado {
        if (clave != null) return if (prefs(c).getBoolean("visto_$clave", false)) Estado.VISTO else Estado.NUEVO
        if (km < KM_BREVE || prefs(c).getBoolean("sin_$inicioMs", false)) return Estado.NO_APLICA
        val p = pedidoMs(c, inicioMs)
        return when {
            p == 0L && enCola(c, inicioMs) -> Estado.PENDIENTE
            p == 0L -> Estado.SIN_PEDIR
            System.currentTimeMillis() - p < 40 * 60_000L -> Estado.PREPARANDO
            else -> Estado.NO_LLEGO
        }
    }

    /** Viajes que el PC tiene en cola (files/resumenes/pendientes.json, lo deja el copiloto en cada pasada). */
    @Volatile var cola: List<Long>? = null
    fun enCola(c: Context, inicioMs: Long): Boolean {
        val l = cola ?: runCatching {
            val a = JSONObject(File(carpeta(c), "pendientes.json").readText()).getJSONArray("inicios")
            (0 until a.length()).map { a.getLong(it) }
        }.getOrDefault(emptyList()).also { cola = it }
        return l.any { kotlin.math.abs(it - inicioMs) < 15 * 60_000L }
    }

    /** La pantalla de viajes se redibuja cuando llega un guion (lo llama [ResumenAviso]). */
    @Volatile var alLlegar: (() -> Unit)? = null

    fun personaje(c: Context) = prefs(c).getString("personaje", "visor")!!

    /** La crea la app (si la crea adb queda de "shell" y la app no puede leerla). */
    fun carpeta(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "resumenes").also { it.mkdirs() }
    /** Guiones de un tipo (viaje · dia · semana · mes · anio), el más nuevo primero. */
    fun guiones(c: Context, tipo: String? = null): List<File> = carpeta(c).listFiles { f ->
        f.name.endsWith(".json") && f.name != "pendientes.json" && (tipo == null || f.name.startsWith(tipo + "_"))
    }?.sortedByDescending { it.name } ?: emptyList()

    /** El guion del viaje que empezó en [inicioMs] (el del Moto parte al mismo tiempo, ± 15 min). */
    fun claveViaje(c: Context, inicioMs: Long): String? {
        val cache = indiceViajes ?: guiones(c, "viaje").filterNot { it.name.endsWith("_largo.json") }.mapNotNull { f -> leer(f)?.let { it.optLong("inicio_ms") to f.nameWithoutExtension } }.also { indiceViajes = it }
        return cache.filter { kotlin.math.abs(it.first - inicioMs) < 15 * 60_000L }.minByOrNull { kotlin.math.abs(it.first - inicioMs) }?.second
    }
    @Volatile var indiceViajes: List<Pair<Long, String>>? = null

    /** "Villa X → Caserío Y · Comuna" o "Barrio, Cerro → Comuna": de dónde a dónde según el guion del viaje (lo pone el PC). */
    fun lugaresViaje(c: Context, clave: String): String? = lugaresCache.getOrPut(clave) {
        val l = leer(File(carpeta(c), "$clave.json"))?.optJSONArray("lugares")?.optJSONArray(0) ?: return@getOrPut null
        val a = l.optString(0).trim(); val b = l.optString(1).trim()
        if (a.isEmpty() || b.isEmpty() || a == "?" || b == "?") return@getOrPut null
        val sa = a.substringAfterLast(", ", ""); val sb = b.substringAfterLast(", ", "")
        if (sa.isNotEmpty() && sa == sb) "${a.substringBeforeLast(", ")} → ${b.substringBeforeLast(", ")} · $sa" else "$a → $b"
    }
    val lugaresCache = java.util.concurrent.ConcurrentHashMap<String, String?>()

    fun nombreTipo(clave: String) = when (clave.substringBefore("_")) {
        "viaje" -> "del viaje"; "semana" -> "de la semana"; "mes" -> "del mes"; "anio" -> "del año"; else -> "del día"
    }
    fun leer(f: File): JSONObject? = runCatching { JSONObject(f.readText()) }.getOrNull()

    /** Manejando = el registro por segundo del viaje se escribió hace menos de 5 min. */
    fun manejando(c: Context): Boolean {
        if (Drive.active) return true
        val d = File(c.getExternalFilesDir(null) ?: c.filesDir, "viajes_moto")
        val ultimo = d.listFiles()?.maxOfOrNull { it.lastModified() } ?: return false
        return System.currentTimeMillis() - ultimo < 5 * 60_000L
    }

    private fun hoy(): String = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())

    /** Revisa si toca avisar ahora; deja programada la próxima revisión. */
    fun revisar(c: Context) {
        val p = prefs(c)
        val ahora = Calendar.getInstance()
        val minutos = ahora.get(Calendar.HOUR_OF_DAY) * 60 + ahora.get(Calendar.MINUTE)
        if (!avisar(c)) { programar(c, null); return }
        if (minutos < hora(c)) { programar(c, null); return }
        // El del día de hoy y los de semana/mes/año recién llegados (de los últimos 3 días) que no se han avisado
        val candidatos = listOf(File(carpeta(c), "dia_${hoy()}.json")) +
            listOf("semana", "mes", "anio").flatMap { guiones(c, it).take(1) }
        val pendiente = candidatos.filter { it.exists() }.mapNotNull { f -> leer(f)?.let { f.nameWithoutExtension to it } }
            .firstOrNull { (k, g) ->
                val v = g.optLong("version")
                p.getLong("avisado_$k", 0L) != v && (k.startsWith("dia_") || System.currentTimeMillis() / 1000 - v < 3 * 86400)
            }
        if (pendiente == null) { programar(c, null); return }
        if (manejando(c)) {
            Events.init(c); Events.add("resumen ${nombreTipo(pendiente.first)}: listo, se avisa al terminar de manejar")
            programar(c, System.currentTimeMillis() + 10 * 60_000L); return
        }
        notificar(c, pendiente.second, pendiente.first)
        p.edit().putLong("avisado_${pendiente.first}", pendiente.second.optLong("version")).apply()
        programar(c, System.currentTimeMillis() + 2 * 60_000L)      // por si hay otro pendiente (semana y mes el mismo día)
    }

    /** Avisar ya el resumen de [dia] (prueba desde el PC: am broadcast … --es dia AAAAMMDD), salvo manejando. */
    fun avisarYa(c: Context, clave0: String) {
        val clave = if (clave0.all { it.isDigit() }) "dia_$clave0" else clave0
        val f = File(carpeta(c), "$clave.json")
        val g = (if (f.exists()) leer(f) else null) ?: return
        if (manejando(c)) { Events.init(c); Events.add("resumen $clave: no se avisa, estás manejando"); return }
        notificar(c, g, clave)
    }

    private fun notificar(c: Context, g: JSONObject, clave: String) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null)
            nm.createNotificationChannel(NotificationChannel(CH, "Resumen del día", NotificationManager.IMPORTANCE_DEFAULT))
        val abrir = PendingIntent.getActivity(c, 7301, Intent(c, ResumenActivity::class.java).putExtra(ResumenActivity.EXTRA_CLAVE, clave)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(ID, Notification.Builder(c, CH)
            .setSmallIcon(R.drawable.ic_stat_cat)
            .setContentTitle("Tu resumen ${nombreTipo(clave)} está listo")
            .setContentText(g.optString("resumen") + " · tócalo para verlo")
            .setContentIntent(abrir).setAutoCancel(true).build())
        Events.init(c); Events.add("resumen $clave: avisado (${g.optString("resumen")})")
    }

    /** Próxima revisión: [en] si se pide (esperando que termines de manejar), si no a la hora elegida (hoy o mañana). */
    fun programar(c: Context, en: Long?) {
        val am = c.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(c, 7302, Intent(c, ResumenAviso::class.java).setAction(ACCION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if (!avisar(c)) { am.cancel(pi); return }
        val cuando = en ?: Calendar.getInstance().run {
            set(Calendar.HOUR_OF_DAY, hora(c) / 60); set(Calendar.MINUTE, hora(c) % 60); set(Calendar.SECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 30_000L) add(Calendar.DAY_OF_YEAR, 1)
            timeInMillis
        }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cuando, pi)
    }
}

/** La alarma de la hora elegida y el aviso del PC ("adb shell am broadcast …") al dejar un guion nuevo. */
class ResumenAviso : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (Edition.amigos) return
        i.getStringExtra("video")?.let { v -> val pr = goAsync(); Thread { runCatching { VideoListo.publicar(c, v) }; pr.finish() }.start(); return }
        Resumen.indiceViajes = null                       // pudo llegar un guion nuevo
        Resumen.cola = null                               // o cambiar la cola del PC
        Resumen.alLlegar?.let { f -> android.os.Handler(android.os.Looper.getMainLooper()).post { f() } }
        if (i.hasExtra("pendientes")) return              // solo cambió la cola: basta con redibujar
        val clave = i.getStringExtra("clave") ?: i.getStringExtra("dia")
        runCatching { if (clave != null) Resumen.avisarYa(c, clave) else Resumen.revisar(c) }
    }
}

/**
 * Video de un resumen que grabó el PC (9-dic, botón 🎬 Video): llega por adb a files/videos/<clave>.mp4; se copia a
 * Películas/The Cat (queda en Fotos y se comparte desde ahí) y se avisa con una notificación que lo abre o lo comparte.
 */
object VideoListo {
    private const val CH = "videos"
    fun publicar(c: Context, clave0: String) {
        val clave = clave0.replace(Regex("[^\\w-]"), "")
        val src = File(File(c.getExternalFilesDir(null) ?: c.filesDir, "videos"), "$clave.mp4")
        if (!src.exists()) return
        val cr = c.contentResolver
        val nombre = "The Cat - $clave.mp4"
        // si ya estaba (otro video del mismo resumen), se reemplaza
        cr.delete(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${android.provider.MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf(nombre, "Movies/The Cat%"))
        val uri = cr.insert(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, nombre)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Movies/The Cat")
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: return
        cr.openOutputStream(uri)?.use { o -> src.inputStream().use { it.copyTo(o) } }
        cr.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        src.delete()
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(NotificationChannel(CH, "Videos de resúmenes", NotificationManager.IMPORTANCE_DEFAULT))
        val ver = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val compartir = Intent.createChooser(Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Compartir el video").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val n = clave.hashCode()
        nm.notify(n, Notification.Builder(c, CH)
            .setSmallIcon(R.drawable.ic_stat_cat)
            .setContentTitle("🎬 Tu video está listo")
            .setContentText("Quedó en Fotos, en Películas/The Cat · tócalo para verlo")
            .setContentIntent(PendingIntent.getActivity(c, n, ver, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .addAction(Notification.Action.Builder(null, "Compartir", PendingIntent.getActivity(c, n + 1, compartir, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
            .setAutoCancel(true).build())
        Events.init(c); Events.add("video $clave listo en Películas/The Cat")
    }
}

/**
 * Resúmenes por Drive (10-dic, pedido del usuario: que se vayan actualizando siempre, no solo en el Wi-Fi de la casa).
 * El PC deja cada guion y sus imágenes cifrados (AES-GCM con la clave compartida) en archivos públicos por enlace, más
 * un índice; por Firebase avisa el id del índice ("resumenes"). El Moto lo guarda y revisa el índice al recibir el
 * aviso y al abrir la app (a lo más cada 10 min): baja lo que le falta, las imágenes antes que el guion.
 */
object ResumenDrive {
    private fun prefs(c: Context) = c.getSharedPreferences("resumen_drive", Context.MODE_PRIVATE)

    fun recibido(c: Context, indice: String) {
        if (!indice.matches(Regex("[A-Za-z0-9_-]{10,80}"))) return
        prefs(c).edit().putString("indice", indice).putLong("revisado", 0L).apply()
        kotlin.concurrent.thread { sincronizar(c.applicationContext) }
    }

    private fun bajar(id: String): String {
        val conn = java.net.URL("https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t").openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 20_000; conn.readTimeout = 60_000
        try {
            if (conn.responseCode !in 200..299) throw IllegalStateException("Drive respondió ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally { conn.disconnect() }
    }

    @Synchronized fun sincronizar(c: Context, forzar: Boolean = true) {
        if (Edition.amigos || ShareCrypto.keyB64.isEmpty()) return
        val p = prefs(c)
        val indice = p.getString("indice", null) ?: return
        if (!forzar && System.currentTimeMillis() - p.getLong("revisado", 0L) < 10 * 60_000L) return
        val r = runCatching {
            val arr = JSONObject(ShareCrypto.decrypt(bajar(indice))).getJSONArray("archivos")
            val todos = (0 until arr.length()).map { arr.getJSONObject(it) }
            val faltan = todos.filter { p.getLong("v_" + it.getString("n"), -1L) != it.optLong("v") }
                .sortedBy { it.getString("n").endsWith(".json") }          // las imágenes primero
            val dir = Resumen.carpeta(c)
            var guiones = 0
            for (f in faltan) {
                val n = f.getString("n")
                if (n.contains('/') || n.startsWith(".")) continue
                val tmp = File(dir, "$n.parte")
                tmp.writeBytes(ShareCrypto.decryptBytes(bajar(f.getString("id"))))
                tmp.renameTo(File(dir, n))
                p.edit().putLong("v_$n", f.optLong("v")).apply()
                if (n.endsWith(".json")) guiones++
            }
            guiones
        }
        p.edit().putLong("revisado", System.currentTimeMillis()).apply()
        Events.init(c)
        r.exceptionOrNull()?.let { Events.add("resúmenes por Drive: no se pudo revisar (${it.message})"); return }
        val n = r.getOrDefault(0)
        if (n == 0) return
        Events.add("resúmenes por Drive: $n guion(es) nuevo(s)")
        Resumen.indiceViajes = null
        Resumen.alLlegar?.let { f -> android.os.Handler(android.os.Looper.getMainLooper()).post { f() } }
        runCatching { Resumen.revisar(c) }
    }
}
