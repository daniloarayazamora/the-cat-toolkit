package cl.faith.thecat.toolkit

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import org.json.JSONArray
import org.json.JSONObject

/**
 * Avisos del teléfono cámara que queda en el auto (por Firebase):
 *  "alarma"  sonó la alarma del auto → alerta a pantalla completa con sonido de alarma (suena aunque esté en silencio)
 *  "golpe"   movimiento o golpe con el auto estacionado → notificación
 *  "info"    respuestas del modo robo: ubicación, fotos y audio (con enlace a Drive) → notificación
 *  "prueba"  prueba de punta a punta → alerta como la de alarma, para comprobar que despierta
 * Órdenes hacia el auto (tema de órdenes): robo on/off, fotos, ubicacion, audio, prueba, estado.
 */
object Vigilancia {
    private const val CH_ALARM = "auto_alarma"
    private const val CH_INFO = "auto_info"

    fun start(c: Context) = run { Events.init(c); Fcm.init(c, Fcm.TOPIC_ALERTS) { Events.add(it) } }

    /** Manda una orden al teléfono del auto (bloqueante; llamar fuera del hilo principal). */
    fun command(cmd: String, extra: JSONObject = JSONObject()) = Fcm.send(Fcm.TOPIC_COMMANDS, Fcm.pack(cmd, extra))

    /**
     * Orden al Sidekick (3-dic, pedido del usuario: siempre por Bluetooth): el mismo mensaje firmado que va por Firebase
     * se manda primero por Bluetooth ("orden {…}"); si no lo encuentra o no la acepta, por internet. El Sidekick descarta
     * la misma orden repetida. Devuelve por dónde salió; lanza si no salió por ninguno. Bloquea (≤ ~20 s): fuera del hilo principal.
     */
    fun order(c: Context, cmd: String, extra: JSONObject = JSONObject()): String {
        val m = Fcm.pack(cmd, JSONObject(extra.toString()))
        // 10-dic: primero por el enlace en vivo (ya conectado); después la conexión aparte; al final internet
        if (runCatching { SidekickLive.sendOrder(JSONObject(m).toString(), cmd) }.getOrDefault(false)) { CarPhoneWatch.markSeen(c.applicationContext); return "Bluetooth" }
        val ble = runCatching { CamLink(c.applicationContext).use { it.connect(8_000); it.request("orden " + JSONObject(m).toString()).text } }
        if (ble.getOrNull()?.startsWith("orden recibida") == true) { CarPhoneWatch.markSeen(c.applicationContext); return "Bluetooth" }
        Events.init(c); Events.add("orden '$cmd' al Sidekick: sin Bluetooth (${ble.exceptionOrNull()?.message ?: ble.getOrNull()}), va por internet. " +
            SidekickLive.diag().replace("\n", " · "))
        Fcm.send(Fcm.TOPIC_COMMANDS, m)
        return "internet"
    }

    /** Separa el texto de los enlaces ("Trasera: https://…" en líneas propias): el texto queda corto y los enlaces como botones. */
    fun split(j: JSONObject): Pair<String, List<Pair<String, String>>> {
        val links = mutableListOf<Pair<String, String>>()
        val text = j.optString("texto").lines().filter { line ->
            val m = Regex("""^\s*([^:]{1,20}):\s*(https?://\S+)\s*$""").find(line)
            if (m != null) { links += label(m.groupValues[1]) to m.groupValues[2]; false } else true
        }.joinToString("\n").trim()
        if (j.has("lat")) links += "📍 Mapa" to "https://maps.google.com/?q=${j.optDouble("lat")},${j.optDouble("lon")}"
        return text to links
    }

    private fun label(k: String) = when (k.lowercase()) {
        "trasera" -> "📷 Tablero"; "delantera" -> "📷 Conductor"; "audio" -> "🎙 Audio"; else -> k
    }

    fun history(c: Context): JSONArray = runCatching {
        JSONArray(c.getSharedPreferences("vigilancia", 0).getString("historial", "[]"))
    }.getOrDefault(JSONArray())

    fun onMessage(c: Context, j: JSONObject) {
        // "hora" = cuándo pasó (el Sidekick la pone; "ts" es la hora de la firma, que en un aviso guardado es más tarde)
        if (j.has("hora")) j.put("ts", j.optLong("hora"))
        if (Casa.onMessage(c, j)) return                                     // teléfono de la casa: estado y fotos sin aviso
        if (j.optString("t") == "casa_mov" || j.optString("t") == "casa_robo") { info(c, j); return }          // movimiento en la casa: aviso (no al historial del auto)
        if (j.optString("anular").isNotBlank()) { info(c, j); return }      // 20-dic: solo borra un aviso anterior
        if (j.optString("t") == "bateria") { tripBattery(c, j); return }
        if (j.optString("t") == "sonda_carga") { runCatching { Sonda.cargaDelSidekick(c, j) }; return }   // 22-dic: carga vista por el Sidekick
        if (j.optString("t") == "sonda_soc") { runCatching { Sonda.socDelSidekick(c, j) }; return }      // 25-dic: % en línea vía Sidekick
        if (j.optString("t") == "bateria_viaje") {
            // Lectura del tablero durante el viaje (o "--": bajo 10 %), para la batería en vivo. Una lectura que llegó
            // tarde (guardada en el Sidekick sin internet) de antes de este viaje no sirve.
            if (!Drive.active) {
                // Sin viaje (auto detenido con el tablero encendido): es el % actual, como cualquier lectura (3-dic)
                val s = j.optInt("soc", -1)
                if (s in 0..100) tripBattery(c, JSONObject().put("t", "bateria").put("soc", s).put("lectura_ts", j.optLong("ts")))
                return
            }
            if (j.optLong("ts") in 1 until Drive.startedAt - 5 * 60_000L) return
            Drive.onDashBattery(j.optInt("soc", -1).takeIf { it in 0..100 }, j.optBoolean("bajo10"))
            return
        }
        if (j.optString("t") == "fin_viaje") {
            // Sacaste el Sidekick del soporte con el auto detenido: el viaje terminó (no hay que esperar que camines)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                Events.init(c)
                val at = j.optLong("ts").takeIf { it > 0 } ?: System.currentTimeMillis()
                if (Drive.active && at - Drive.startedAt > 60_000L && System.currentTimeMillis() - at < 15 * 60_000L) {
                    // 9-dic: también cuando el Sidekick terminó su grabación por estacionado; entonces solo si el Moto
                    // también lleva 1 min detenido (en un taco largo sin leer el tablero el Sidekick podría equivocarse)
                    if (j.optString("motivo") == "estacionado") {
                        if (Drive.stoppedMs() > 60_000L) { Events.add("fin del viaje: el Sidekick ve el auto estacionado"); Drive.stop(c) }
                        else Events.add("el Sidekick ve el auto estacionado, pero el Moto aún se mueve: el viaje sigue")
                    } else { Events.add("fin del viaje: sacaste el Sidekick del soporte"); Drive.stop(c) }
                }
            }
            return
        }
        // Consola remota del Sidekick (4-dic): el PC manda la orden firmada también aquí, y el Moto se la pasa por
        // Bluetooth (el Sidekick sin internet en el auto); la respuesta, si el Sidekick no pudo subirla, la sube el Moto
        if (j.optString("t") == "reenviar") {
            val m = j.optString("m"); val sg = j.optString("s")
            if (m.isNotEmpty() && sg.isNotEmpty()) kotlin.concurrent.thread {
                val o = JSONObject().put("m", m).put("s", sg).toString()
                val r = if (runCatching { SidekickLive.sendOrder(o, "consola") }.getOrDefault(false)) Result.success("aceptada por el enlace en vivo")
                    else runCatching { CamLink(c.applicationContext).use { it.connect(8_000); it.request("orden $o").text } }
                Events.init(c); Events.add("consola: orden reenviada al Sidekick por Bluetooth: " + (r.getOrNull() ?: r.exceptionOrNull()?.message))
            }
            return
        }
        if (j.optString("t") == "resumenes") { ResumenDrive.recibido(c, j.optString("i")); return }
        if (j.optString("t") == "consola") {
            val id = j.optString("id").takeIf { it.matches(Regex("[A-Za-z0-9_-]{4,40}")) } ?: return
            kotlin.concurrent.thread {
                val f = java.io.File(c.cacheDir, "consola_$id.txt").apply { writeText(j.optString("texto")) }
                val err = CloudSync.uploadNow(c.applicationContext, f.name, f, "text/plain")
                Events.init(c); Events.add("consola: respuesta del Sidekick " + (err?.let { "no se pudo subir ($it)" } ?: "subida a Drive"))
                f.delete()
            }
            return
        }
        // Historial (últimos 40)
        val h = history(c); h.put(j)
        val keep = JSONArray(); for (i in maxOf(0, h.length() - 40) until h.length()) keep.put(h.get(i))
        c.getSharedPreferences("vigilancia", 0).edit().putString("historial", keep.toString()).apply()
        Events.init(c); Events.add("Auto: ${j.optString("t")} ${j.optString("texto")}")
        when (j.optString("t")) {
            "alarma", "prueba" -> alarm(c, j)
            "actualizacion" -> updateOffer(c, j)
            else -> info(c, j)
        }
    }

    /**
     * El teléfono del auto leyó la batería en el tablero al final del viaje: es el % de llegada del último viaje (manda
     * sobre la estimación y sobre lo que se tocó en el panel, que suele ser la sugerencia). Solo si la lectura es de ese
     * viaje (entre su inicio y 12 min después de su fin: el teléfono sigue leyendo mientras el tablero esté encendido) y no hay otro viaje en curso.
     */
    private fun tripBattery(c: Context, j: JSONObject, tries: Int = 0) {
        Events.init(c)
        // Toda lectura queda guardada: aunque no calce con el viaje, sirve para "Batería según el Sidekick" (menú)
        if (tries == 0) j.optInt("soc", -1).takeIf { it in 0..100 }?.let { s ->
            val at = j.optLong("lectura_ts").takeIf { it > 0 } ?: System.currentTimeMillis()
            val p = Drive.prefs(c)
            if (at > p.getLong("sidekick_ms", 0L)) p.edit().putInt("sidekick_soc", s).putLong("sidekick_ms", at).apply()
        }
        if (j.optBoolean("salida")) { departureBattery(c, j); return }
        // Llega justo al bajarse, a veces antes de que el Moto cierre el viaje: se espera a que termine (hasta 20 min)
        if (Drive.active && tries < 20) {
            if (tries == 0) Events.add("batería del tablero ${j.optInt("soc")} % (teléfono del auto): se aplica al terminar el viaje")
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ tripBattery(c, j, tries + 1) }, 60_000L); return
        }
        val soc = j.optInt("soc", -1).takeIf { it in 0..100 } ?: return
        val at = j.optLong("lectura_ts")
        val trip = runCatching { Store(c).latest() }.getOrNull()
        val id = trip?.optLong("id") ?: 0L
        val ok = !Drive.active && trip != null && at >= trip.optLong("inicio") && at <= trip.optLong("fin") + 12 * 60_000L
        if (!ok) { applyAsCurrent(c, soc, at, "no corresponde al último viaje"); return }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            Charger.setArrival(c, soc, id)
            Events.add("llegada: $soc % leído en el tablero por el teléfono del auto" + (if (j.has("odo")) " (ODO ${j.optInt("odo")} km)" else ""))
        }
    }

    /**
     * Lectura del tablero que no calza con un viaje (viaje no detectado, auto detenido con el tablero encendido): igual es
     * el % del auto en ese momento. Se usa como % actual si es de las últimas 12 h, más nueva que el último % confirmado y
     * sin carga desde entonces (3-dic).
     */
    private fun applyAsCurrent(c: Context, soc: Int, at0: Long, why: String) {
        val at = at0.takeIf { it > 0 } ?: System.currentTimeMillis()
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            Events.init(c)
            if (!Drive.active && System.currentTimeMillis() - at < 12 * 3600_000L && Charger.readingStillValid(c, at)) {
                val id = runCatching { Store(c).latest()?.optLong("id") }.getOrNull()?.takeIf { it > 0 } ?: System.currentTimeMillis()
                Charger.setArrival(c, soc, id)
                Events.add("batería: $soc % leído en el tablero por el Sidekick ($why): se usa como % actual")
            } else Events.add("batería del tablero $soc % (Sidekick, $why): más vieja que el % actual o hubo carga después, no se usa")
        }
    }

    /**
     * Menú "Batería según el Sidekick" (3-dic): toma la última lectura del tablero que mandó el Sidekick (en vivo o la
     * final, aunque no haya calzado con el viaje) como % actual. Con un viaje en curso no: ahí ya se usa sola.
     */
    fun syncFromSidekick(c: Context): String {
        if (Drive.active) return "Hay un viaje en curso: la lectura del Sidekick se usa sola al terminar."
        // La más nueva entre la guardada en los viajes (sidekick_soc) y la última recibida por Bluetooth (ultima_soc)
        val dp = Drive.prefs(c); val vp = c.getSharedPreferences("vigilancia", 0)
        val (at, soc) = listOf(dp.getLong("sidekick_ms", 0L) to dp.getInt("sidekick_soc", -1),
            vp.getLong("ultima_soc_ms", 0L) to vp.getInt("ultima_soc", -1)).filter { it.second in 0..100 }.maxByOrNull { it.first } ?: (0L to -1)
        if (soc !in 0..100 || at == 0L) return "Aún no llega ninguna lectura del tablero desde el Sidekick."
        val min = (System.currentTimeMillis() - at) / 60_000
        val ago = if (min >= 120) "hace ${min / 60} h" else "hace $min min"
        if (min > 12 * 60) return "La última lectura del Sidekick ($soc %) es de $ago: muy vieja, usa \"Indicar %\"."
        val id = runCatching { Store(c).latest()?.optLong("id") }.getOrNull() ?: System.currentTimeMillis()
        Charger.setArrival(c, soc, id)
        Events.init(c); Events.add("batería según el Sidekick (menú): $soc %, leída $ago")
        return "Batería: $soc % (leída por el Sidekick $ago)."
    }

    /**
     * 10-dic (pedido del usuario: el diagrama grande mostraba ≈ 100 % con la barrita en 89 %): sin viaje en curso, la
     * última lectura del tablero que llegó del Sidekick se usa sola como % actual si es más nueva que la base del % y
     * no hubo carga después (p. ej. si el viaje se cortó al instalar una versión y nunca "terminó").
     */
    fun autoSyncFromSidekick(c: Context) {
        if (Drive.active) return
        val dp = Drive.prefs(c); val vp = c.getSharedPreferences("vigilancia", 0)
        val (at, soc) = listOf(dp.getLong("sidekick_ms", 0L) to dp.getInt("sidekick_soc", -1),
            vp.getLong("ultima_soc_ms", 0L) to vp.getInt("ultima_soc", -1)).filter { it.second in 0..100 }.maxByOrNull { it.first } ?: return
        if (System.currentTimeMillis() - at > 12 * 3600_000L) return
        val problem = Charger.readingProblem(c, at)
        if (problem != null) {
            if (vp.getLong("autosync_avisado", 0L) != at) { vp.edit().putLong("autosync_avisado", at).apply()
                Events.init(c); Events.add("batería: la lectura del Sidekick ($soc %) no se usa como % actual: $problem") }
            return
        }
        val id = runCatching { Store(c).latest()?.optLong("id") }.getOrNull()?.takeIf { it > 0 } ?: System.currentTimeMillis()
        android.os.Handler(android.os.Looper.getMainLooper()).post { Charger.setArrival(c, soc, id) }
        Events.init(c); Events.add("batería: $soc % leído por el Sidekick a las ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(at))}: se usa como % actual")
    }

    /** Primera lectura del tablero del viaje: es el % de salida (reemplaza la estimación; no hace falta el panel). */
    private fun departureBattery(c: Context, j: JSONObject, tries: Int = 0) {
        val soc = j.optInt("soc", -1).takeIf { it in 0..100 } ?: return
        val at = j.optLong("lectura_ts")
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        h.post {
            // Puede llegar antes de que el Moto note el viaje: se espera hasta 5 min
            if (!Drive.active && tries < 5) { h.postDelayed({ departureBattery(c, j, tries + 1) }, 60_000L); return@post }
            if (Drive.sidekickStart) return@post   // ya llegó (por internet o Bluetooth)
            if (!Drive.active) { applyAsCurrent(c, soc, at, "salida sin viaje en curso"); return@post }
            if (at < Drive.startedAt - 5 * 60_000L) { Events.add("salida $soc % (Sidekick): es de antes del viaje, no se usa"); return@post }
            Drive.setStartSoc(soc)
            runCatching { Charger.detectCharge(c, soc, at.takeIf { it > 0 } ?: System.currentTimeMillis()) }
            if (ArrivalPanel.departure) ArrivalPanel.hide()
            Events.add("salida: $soc % leído en el tablero por el Sidekick")
        }
    }

    private fun channels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH_ALARM) == null) nm.createNotificationChannel(
            NotificationChannel(CH_ALARM, "Alarma del auto", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Sonó la alarma del auto (o una prueba)"
                setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
                enableVibration(true); vibrationPattern = longArrayOf(0, 800, 400, 800, 400, 800)
                setBypassDnd(true)
            })
        if (nm.getNotificationChannel(CH_INFO) == null) nm.createNotificationChannel(
            NotificationChannel(CH_INFO, "Avisos del auto", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun alarm(c: Context, j: JSONObject) {
        channels(c)
        val open = Intent(c, AlertActivity::class.java).putExtra("aviso", j.toString())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(c, 7, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val title = if (j.optString("t") == "prueba") "Prueba: aviso del auto" else "🚨 ¡Sonó la alarma del auto!"
        val n = Notification.Builder(c, CH_ALARM).setSmallIcon(R.drawable.ic_stat_cat)
            .setContentTitle(title).setContentText(j.optString("texto"))
            .setCategory(Notification.CATEGORY_ALARM).setFullScreenIntent(pi, true).setContentIntent(pi)
            // Queda fija (no se borra al tocarla ni deslizándola) hasta apagarla con su botón o con Detener en la alerta
            .setOngoing(true).setAutoCancel(false)
            .addAction(Notification.Action.Builder(null, "Silenciar", PendingIntent.getBroadcast(c, 71,
                Intent(c, AlarmOff::class.java), PendingIntent.FLAG_IMMUTABLE)).build())
            .build()
        c.getSystemService(NotificationManager::class.java).notify(70, n)
        RelojAviso.start(c, j)   // el reloj vibra cada 20 s hasta que revises la alarma
        runCatching { c.startActivity(open) }   // si Android lo permite, la alerta aparece directo
    }

    const val UPDATE_NOTIF = 77

    /**
     * El Sidekick bajó una versión nueva (3-dic): notificación con Instalar / Seguir con la actual, que le responden por
     * Firebase (orden "camactualizar"). Así se decide desde el Moto sin tocar el G100.
     */
    private fun updateOffer(c: Context, j: JSONObject) {
        channels(c)
        val text = j.optString("texto")
        fun action(label: String, arg: String, rc: Int) = Notification.Action.Builder(null, label, PendingIntent.getBroadcast(c, rc,
            Intent(c, SidekickUpdateAction::class.java).putExtra("arg", arg), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
        val n = Notification.Builder(c, CH_INFO).setSmallIcon(R.drawable.ic_stat_cat)
            .setContentTitle("⬇ Versión nueva del Sidekick").setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(PendingIntent.getActivity(c, 9, Intent(c, VigilanciaActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE))
            .addAction(action("⬇ Instalar", "instalar", 301)).addAction(action("Seguir con la actual", "seguir", 302))
            .build()
        c.getSystemService(NotificationManager::class.java).notify(UPDATE_NOTIF, n)
    }

    private fun info(c: Context, j: JSONObject) {
        channels(c)
        // 20-dic (pedido del usuario): un aviso puede anular otro ("anular": etiqueta) y los de una misma etiqueta se
        // reemplazan en vez de amontonarse (p. ej. "Conéctame" de la pila de la casa se borra solo al enchufarla)
        val nm = c.getSystemService(NotificationManager::class.java)
        j.optString("anular").takeIf { it.isNotBlank() }?.let { nm.cancel(it, ETIQUETADA); return }
        val txt0 = j.optString("texto")
        // 27-dic (pedido del usuario): los avisos de versión del Sidekick se reemplazan entre sí y, al llegar "Sidekick
        // actualizado", se borra también el "⬇ Versión nueva del Sidekick"
        val etiqueta = j.optString("etiqueta").takeIf { it.isNotBlank() }
            ?: "sidekick_version".takeIf { Regex("^Sidekick( actualizado|: instalando|: sigue con|, actualización)|^Android pide confirmar la instalación").containsMatchIn(txt0) }
        if (txt0.startsWith("Sidekick actualizado")) nm.cancel(UPDATE_NOTIF)
        val (text, links) = split(j)
        // Sin texto no hay nada que decir (4-dic: órdenes internas llegaban como "Auto" vacío)
        if (text.isBlank() && links.isEmpty()) return
        val open = PendingIntent.getActivity(c, 9, Intent(c, VigilanciaActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(c, CH_INFO).setSmallIcon(R.drawable.ic_stat_cat)
            // 17-dic: la casa puede mandar su propio título (p. ej. "Conéctame"), en negrita
            .setContentTitle(j.optString("titulo").takeIf { it.isNotBlank() }?.let { t -> android.text.SpannableString(t).apply {
                setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, t.length, 0) } } ?: when (j.optString("t")) { "golpe" -> "Movimiento en el auto"; "tablero" -> "⚠ Tablero del auto"; "autohold" -> "⚠ Auto Hold"; "casa" -> "🏠 The Cat Casa"; "casa_mov" -> "🏠 Movimiento en la casa"; "casa_robo" -> "🚨 Robo en la casa"; else -> "Auto" })
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open).setAutoCancel(true)
        // Los enlaces como botones de la notificación (fotos, audio, mapa), no como texto largo
        links.take(3).forEachIndexed { i, (name, url) ->
            b.addAction(Notification.Action.Builder(null, name, PendingIntent.getActivity(c, 200 + i,
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)).build())
        }
        if (etiqueta != null) nm.notify(etiqueta, ETIQUETADA, b.build())
        else nm.notify((System.currentTimeMillis() % 100000).toInt() + 100, b.build())
    }
    private const val ETIQUETADA = 4242
}

/**
 * Botón "Silenciar" de la notificación de alarma: solo calla el teléfono. NO reconoce la alarma (el reloj sigue y vienen
 * SMS y llamadas): para eso hay que abrir la alerta y apretar Detener, o contestar la llamada del auto.
 */
class AlarmOff : android.content.BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { AlertActivity.silence(); Events.init(c); Events.add("alarma silenciada en el teléfono (sigue sin reconocer)") }
}

/** Recibe los mensajes de Firebase (firmados) y se los pasa a Vigilancia. */
class FcmService : FirebaseMessagingService() {
    override fun onMessageReceived(m: RemoteMessage) {
        val j = Fcm.unpack(m.data) ?: run { Events.init(this); Events.add("Firebase: mensaje sin firma válida (ignorado)"); return }
        Vigilancia.onMessage(this, j)
    }
    override fun onNewToken(token: String) { Vigilancia.start(this) }
}

/** Botones de la notificación "Versión nueva del Sidekick": manda la decisión al Sidekick por Firebase. */
class SidekickUpdateAction : android.content.BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val arg = i.getStringExtra("arg") ?: return
        c.getSystemService(NotificationManager::class.java).cancel(Vigilancia.UPDATE_NOTIF)
        val app = c.applicationContext
        val done = goAsync()
        Thread {
            val via = runCatching { Vigilancia.order(app, "camactualizar", JSONObject().put("arg", arg)) }.getOrNull()
            Events.init(app); Events.add("Sidekick, actualización: \"$arg\" ${via?.let { "enviado por $it" } ?: "no se pudo enviar (sin Bluetooth ni internet)"}")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(app, if (via != null) (if (arg == "instalar") "Sidekick: instalar (por $via)" else "Sidekick sigue con su versión (por $via)")
                    else "No se pudo avisar al Sidekick (sin Bluetooth ni internet)", android.widget.Toast.LENGTH_LONG).show()
            }
            done.finish()
        }.start()
    }
}
