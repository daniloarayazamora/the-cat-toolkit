package cl.faith.thecat.toolkit

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.os.PowerManager
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

/**
 * Sonda CAN del auto (19-dic, pedido del usuario: "The Cat CAN fue solo para encontrar los valores; esto lo debe manejar
 * el Toolkit"). Se conecta por Bluetooth LE a la sonda "CAT-CAN" (antes "JAC-CAN") (XIAO ESP32-S3 en el bus 6/14, solo escucha), decodifica
 * las señales ya descifradas y las deja para ABRP y el resto de la app. Además guarda todas las tramas
 * (files/can/can_*.csv.gz, mismo formato que The Cat CAN) y sube a Drive los archivos terminados, para seguir aprendiendo.
 *
 * Señales (bus 6/14, ver tools/can_analizar.py): SOC 0x44A b0/2 · velocidad 0x212 b5-6 × 0,00289 · batería 0x236:
 * voltaje b4-5/10, corriente (b6-7 − 3000)/10 A (+ descarga) · cargador a bordo 0x013 b6-7 × 0,01 A · red 0x012 b5/16 A.
 */
object Sonda {
    private const val TAG = "Sonda"
    private const val SVC = "6a1c0201-5c2e-4a8e-9d1f-0e5f2a7c3b10"
    private const val DAT = "6a1c0202-5c2e-4a8e-9d1f-0e5f2a7c3b10"
    private const val CMD = "6a1c0203-5c2e-4a8e-9d1f-0e5f2a7c3b10"
    private const val FRESCO_MS = 120_000L     // un dato vale si llegó hace menos de 2 min (regla de la batería)

    @Volatile var estado = "detenida"
        private set(v) { if (field != v) nota("estado: $v"); field = v }

    // 25-dic (pedido del usuario: "no veo los datos", diagnóstico que corra en el Moto y llegue a Drive): bitácora de lo
    // que pasa con la sonda (estados, avisos 'E' de la sonda, escaneo) y contadores de paquetes/tramas por ID
    private val bitacora = java.util.ArrayDeque<String>()
    private val hora = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
    fun nota(t: String) = synchronized(bitacora) {
        val l = hora.format(java.util.Date()) + " " + t
        if (bitacora.peekLast()?.substring(9) == t) return
        bitacora.addLast(l); while (bitacora.size > 400) bitacora.removeFirst()
    }
    @Volatile private var paqT = 0L
    @Volatile private var tramasN = 0L
    private val porId = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    @Volatile private var activo = false
    @Volatile private var ultimo = 0L
    @Volatile private var socV = 0.0; @Volatile private var socAt = 0L; private var socGuardado = 0L
    @Volatile private var velV = 0.0
    @Volatile private var voltV = 0.0; @Volatile private var ampV = 0.0; @Volatile private var batAt = 0L
    @Volatile private var cargaA = 0.0; @Volatile private var cargaAt = 0L

    private fun fresco(t: Long) = t > 0 && System.currentTimeMillis() - t < FRESCO_MS
    /** % de batería leído del CAN (paso de 0,5), o null si no hay dato reciente. */
    val soc: Double? get() = socV.takeIf { fresco(socAt) }
    val velocidadKmh: Double? get() = velV.takeIf { fresco(ultimo) }
    val voltaje: Double? get() = voltV.takeIf { fresco(batAt) }
    /** A de la batería, positiva gastando. */
    val corriente: Double? get() = ampV.takeIf { fresco(batAt) }
    /** kW de la batería, positivo gastando y negativo regenerando o cargando. */
    val potenciaKw: Double? get() = if (fresco(batAt)) voltV * ampV / 1000 else null
    /** Cargando: el cargador a bordo entrega corriente. */
    // AC: corriente del cargador a bordo (0x013). DC (carga rápida, no pasa por él): entra corriente a la batería detenido
    val cargando: Boolean? get() = if (!fresco(ultimo)) null else
        (fresco(cargaAt) && cargaA > 0.5) || (fresco(batAt) && ampV < -3 && velV < 1)
    val conectada get() = fresco(ultimo)
    /** % de la sonda en vivo o, con el auto recién apagado, el último guardado de hace < 30 min. */
    fun reciente(c: Context): Double? = soc ?: c.getSharedPreferences("sonda", 0)
        .takeIf { System.currentTimeMillis() - it.getLong("soc_ms", 0L) < 30 * 60_000L }?.getFloat("soc", 0f)?.toDouble()

    private var ctx: Context? = null
    // 20-dic (detenido en READY no llegaba nada; manejando sí): sin viaje, el Moto dormía la CPU y el lector se quedaba
    // parado. Se mantiene despierta mientras busca (20 s) y mientras está conectada a la sonda (auto encendido o cargando).
    private var wake: PowerManager.WakeLock? = null
    private var gatt: BluetoothGatt? = null
    private var ultimaSec = -1L
    private var salida: OutputStreamWriter? = null
    private var archivo: File? = null
    private var abiertoMs = 0L
    private var carpeta: File? = null

    fun start(c: Context) {
        if (activo) return
        activo = true; ctx = c.applicationContext
        carpeta = File(c.getExternalFilesDir(null), "can").apply { mkdirs() }
        wake = c.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "thecat:sonda").apply { setReferenceCounted(false) }
        thread(name = "sonda-ble", isDaemon = true) {
            while (activo) {
                runCatching { wake?.acquire(6 * 3600_000L) }
                runCatching { sesion() }.onFailure { estado = "sin sonda: ${it.message}" }
                runCatching { if (wake?.isHeld == true) wake?.release() }
                runCatching { gatt?.disconnect(); gatt?.close() }; gatt = null
                cerrar()
                // Sin sonda a la vista se busca cada 30 s (no gastar batería buscando seguido fuera del auto)
                runCatching { Thread.sleep(if (conectada) 3_000 else 30_000) }
            }
        }
        thread(name = "sonda-carga", isDaemon = true) {
            while (activo) { runCatching { Thread.sleep(30_000) }; runCatching { revisarCarga() }; runCatching { revisar12V() } }
        }
        thread(name = "sonda-drive", isDaemon = true) {
            while (activo) { runCatching { Thread.sleep(120_000) }; runCatching { subir() } }
        }
    }

    // 26-dic (sin USB a la sonda): órdenes de texto "#…" por Bluetooth; la sonda responde con avisos 'E'
    val respuestas = java.util.ArrayDeque<String>()
    /** Manda una orden a la sonda (autoprueba, simular, diagnostico, buscar, i2c, ota, estado). false si no está conectada. */
    fun orden(txt: String): Boolean {
        val g = gatt ?: return false
        if (!conectada) return false
        val k = g.getService(UUID.fromString(SVC))?.getCharacteristic(UUID.fromString(CMD)) ?: return false
        val v = ("#" + txt).toByteArray()
        nota("orden: $txt")
        return runCatching {
            if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(k, v, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0
            else @Suppress("DEPRECATION") { k.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; k.value = v; g.writeCharacteristic(k) }
        }.getOrDefault(false)
    }

    /** Diagnóstico (25-dic): mira la sonda [segundos] s y deja un informe en files/diag y en Drive. [listo] en el hilo principal. */
    fun diagnostico(c: Context, segundos: Int = 90, listo: (String) -> Unit) {
        val app = c.applicationContext
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        thread(name = "sonda-diag") {
            val t0 = System.currentTimeMillis(); val p0 = paqT; val n0 = tramasN; val ids0 = HashMap(porId)
            nota("diagnóstico: inicio")
            Thread.sleep(segundos * 1000L)
            val sb = StringBuilder()
            val f = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            sb.append("Diagnóstico de la sonda CAN · ${f.format(java.util.Date(t0))} · $segundos s\n")
            sb.append("Teléfono: ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, Toolkit ${runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull()}\n")
            val bt = runCatching { app.getSystemService(BluetoothManager::class.java).adapter }.getOrNull()
            sb.append("Bluetooth: ${if (bt == null) "no hay" else if (bt.isEnabled) "prendido" else "APAGADO"}\n")
            for (perm in listOf("android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT", "android.permission.ACCESS_FINE_LOCATION"))
                sb.append("Permiso ${perm.substringAfterLast('.')}: ${if (app.checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED) "sí" else "NO"}\n")
            sb.append("Servicio de la sonda activo: $activo · estado ahora: $estado · conectada: $conectada\n")
            sb.append("En estos $segundos s: ${paqT - p0} paquetes T, ${tramasN - n0} tramas\n")
            sb.append("Valores: SOC ${soc ?: "--"} · kW ${potenciaKw?.let { "%.1f".format(it) } ?: "--"} · V ${if (fresco(batAt)) voltV else "--"} · A ${if (fresco(batAt)) ampV else "--"} · 12 V ${v12} · vel ${velV}\n")
            val ids = porId.entries.map { it.key to (it.value - (ids0[it.key] ?: 0L)) }.filter { it.second > 0 }.sortedByDescending { it.second }
            sb.append("IDs vistos (${ids.size}): " + ids.take(40).joinToString(" ") { "%03X:%d".format(it.first, it.second) } + "\n")
            sb.append("\nBitácora:\n")
            synchronized(bitacora) { bitacora.forEach { sb.append(it).append('\n') } }
            val txt = sb.toString()
            val dir = File(app.getExternalFilesDir(null), "diag").apply { mkdirs() }
            val nombre = "diag_sonda_" + java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.US).format(java.util.Date(t0)) + ".txt"
            val arch = File(dir, nombre).apply { writeText(txt) }
            val err = runCatching { CloudSync.uploadNow(app, nombre, arch, "text/plain") }.getOrElse { it.message }
            val res = (if (err == null) "✔ Subido a Drive como $nombre\n\n" else "⚠ No se pudo subir a Drive ($err); queda en el teléfono: diag/$nombre\n\n") + txt
            main.post { listo(res) }
        }
    }

    // ------------------------------------------------------------ batería de 12 V (22-dic, pedido del usuario)
    // 0x210 b7 ÷10 = voltaje de la batería de 12 V (0x618 b3 lo repite; en las capturas 12,7–13,4 V con el auto despierto,
    // el DC-DC la carga). Bajo 12,2 V en promedio por 1 min con el auto despierto = el DC-DC no la está cargando y está
    // baja: aviso insistente (no se puede descartar, vuelve a sonar cada 5 min) hasta que pase de 12,8 V por 2 min.
    // Manejando suena una sola vez (nada que distraiga); al detenerse vuelve a insistir.
    // Con el auto apagado la sonda duerme y no ve nada: para eso falta el divisor de 12 V en D0 de la sonda.
    @Volatile var v12 = 0.0; private set
    @Volatile private var v12At = 0L
    @Volatile private var v12Suma = 0.0; @Volatile private var v12N = 0
    private var bajaDesde = 0L; private var okDesde = 0L; private var avisadoMs = 0L; private var avisando = false
    private const val CH_12V = "bateria12v"; private const val TAG_12V = "bateria_12v"

    private fun revisar12V() {
        val c = ctx ?: return
        val ahora = System.currentTimeMillis()
        val n = v12N; val prom = if (n > 0) v12Suma / n else 0.0
        v12Suma = 0.0; v12N = 0
        if (n == 0 || !fresco(v12At)) { bajaDesde = 0L; okDesde = 0L; return }
        c.getSharedPreferences("sonda", 0).edit().putFloat("v12", prom.toFloat()).putLong("v12_ms", ahora).apply()
        if (prom < 12.2) { okDesde = 0L; if (bajaDesde == 0L) bajaDesde = ahora } else bajaDesde = 0L
        if (prom >= 12.8) { if (okDesde == 0L) okDesde = ahora } else okDesde = 0L
        if (bajaDesde > 0 && ahora - bajaDesde >= 60_000) {
            val repetir = !avisando || (!Drive.active && ahora - avisadoMs >= 5 * 60_000L)
            if (repetir) {
                aviso12V(c, prom, sonar = !avisando || !Drive.active)
                if (!avisando) runCatching { Events.init(c); Events.add("batería de 12 V baja: %.1f V".format(prom)) }
                avisando = true; avisadoMs = ahora
            }
        }
        if (avisando && okDesde > 0 && ahora - okDesde >= 120_000) {
            avisando = false
            c.getSystemService(android.app.NotificationManager::class.java).cancel(TAG_12V, 4243)
            runCatching { Events.init(c); Events.add("batería de 12 V recuperada: %.1f V".format(prom)) }
        }
    }

    private fun aviso12V(c: Context, v: Double, sonar: Boolean) {
        val nm = c.getSystemService(android.app.NotificationManager::class.java)
        if (nm.getNotificationChannel(CH_12V) == null) nm.createNotificationChannel(
            android.app.NotificationChannel(CH_12V, "Batería de 12 V baja", android.app.NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true); vibrationPattern = longArrayOf(0, 600, 300, 600, 300, 600) })
        val t = "🔋 Batería de 12 V baja: %.1f V".format(v)
        val txt = "El auto no la está cargando. Déjalo encendido (READY) o enchúfalo para que el DC-DC la cargue; " +
            "si sigue bajando, revisa la batería de 12 V. El aviso se borra solo cuando pase de 12,8 V."
        val n = android.app.Notification.Builder(c, CH_12V).setSmallIcon(R.drawable.ic_stat_cat)
            .setContentTitle(t).setContentText(txt).setStyle(android.app.Notification.BigTextStyle().bigText(txt))
            .setOngoing(true).setOnlyAlertOnce(!sonar).setCategory(android.app.Notification.CATEGORY_ALARM).build()
        nm.notify(TAG_12V, 4243, n)
    }

    // ------------------------------------------------------------ cargas (20-dic, pedido del usuario)
    // Con la sonda, cada carga fuera de la casa queda registrada sola: inicio y fin, % de entrada y salida, kWh que entraron
    // a la batería (integrando voltaje × corriente de 0x236) y lugar. Las de la casa ya las registra el cargador (Tuya).
    // El de la Municipalidad de Casablanca es gratis; el resto se cruza con las boletas (pestaña Cargas).
    private val GRATIS = listOf(Triple(-33.3199, -71.41049, "Municipalidad de Casablanca (gratis)"))
    @Volatile private var cargaIni = 0L
    @Volatile private var cargaKwh = 0.0
    private var cargaSoc0 = 0.0; private var cargaFinVisto = 0L; private var cargaLat: Double? = null; private var cargaLon: Double? = null

    /** Cada 30 s: abre, actualiza y cierra la carga según lo que dice la sonda. */
    private fun revisarCarga() {
        val c = ctx ?: return
        val ahora = System.currentTimeMillis()
        val carga = cargando == true
        if (cargando == false || Drive.active || (velocidadKmh ?: 0.0) > 5) anularLlena(c)   // 27-dic
        if (carga && cargaIni == 0L) {
            val l = Places.lastKnown(c)
            val casa = Charger.home(c)?.let { h -> l != null && Charger.distanceM(h.first, h.second, l.latitude, l.longitude) < 300 } ?: false
            if (casa || soc == null) return               // en la casa la registra el cargador
            cargaIni = ahora; cargaKwh = 0.0; cargaSoc0 = soc!!; cargaLat = l?.latitude; cargaLon = l?.longitude
            Events.add("carga fuera detectada por la sonda: %.1f %%".format(cargaSoc0))
        }
        if (cargaIni == 0L) return
        if (carga) cargaFinVisto = ahora
        // Termina: 2 min sin corriente del cargador, o 15 min sin sonda (auto apagado: el bus calla al terminar)
        val fin = (!carga && conectada && ahora - cargaFinVisto > 120_000) || (!conectada && ahora - cargaFinVisto > 15 * 60_000)
        val socFin = soc ?: reciente(c) ?: cargaSoc0
        val gratis = GRATIS.firstOrNull { g -> cargaLat != null && Charger.distanceM(g.first, g.second, cargaLat!!, cargaLon!!) < 300 }?.third
        val j = ChargeLog.record(cargaIni, cargaIni, if (fin) cargaFinVisto else ahora, "fuera", cargaKwh, socFin - cargaSoc0, socFin, !fin, cargaLat, cargaLon)
            .put("fuente", "sonda").put("kw", ((cargaKwh / maxOf(1.0, (cargaFinVisto - cargaIni) / 3_600_000.0)) * 100).toLong() / 100.0)
        if (gratis != null) j.put("gratis", gratis)
        runCatching { ChargeLog(c).save(j) }
        if (fin) { Events.add("carga fuera terminada: %.1f → %.1f %%, %.2f kWh".format(cargaSoc0, socFin, cargaKwh)); cargaIni = 0L }
    }

    /**
     * Carga que el Sidekick vio terminar sin el Moto (22-dic): la sonda midió toda la sesión (kWh, minutos, % de entrada).
     * Si el Moto ya registró parte de esa carga (se fue a mitad), se completa la misma en vez de duplicarla. En la casa
     * no se registra (la anota el cargador).
     */
    /** 25-dic (pedido del usuario: "ver el SOC en línea transmitiéndolo por Sidekick"): el Sidekick lee el anuncio de la
     *  sonda sin conectarse y, si el Moto no está conectado a ella, manda el % al cambiar o cada 5 min (auto andando o
     *  cargando). Es lectura real del CAN: entra como el último % de la sonda (vale 30 min, ver [reciente]). */
    fun socDelSidekick(c: Context, j: JSONObject) {
        val s = j.optDouble("soc").takeIf { !it.isNaN() && it in 0.0..100.0 } ?: return
        val ms = j.optLong("ms").takeIf { it > 0 } ?: return
        val p = c.getSharedPreferences("sonda", 0)
        if (soc != null || ms <= p.getLong("soc_ms", 0L)) return          // el Moto tiene su propia lectura, o esta es más vieja
        llena(c, s)
        p.edit().putFloat("soc", s.toFloat()).putLong("soc_ms", ms).putBoolean("soc_sk", true)
            .putFloat("sk_kw", j.optDouble("kw", 0.0).toFloat()).putBoolean("sk_cargando", j.optBoolean("cargando")).apply()
    }

    /** 25-dic (pedido del usuario): aviso cuando la batería llega a 100 % (lectura de la sonda, propia o vía Sidekick).
     *  Una vez por carga: vuelve a avisar solo después de haber bajado de 97 %. */
    /** 27-dic: borra "Batería al 100 %" (desenchufado, viaje o el % ya bajó). */
    fun anularLlena(c: Context) {
        if (!c.getSharedPreferences("sonda", 0).getBoolean("llena_avisada", false)) return
        runCatching { c.getSystemService(android.app.NotificationManager::class.java).cancel(4244) }
    }
    private fun llena(c: Context, s: Double) {
        val p = c.getSharedPreferences("sonda", 0)
        if (s < 97) { if (p.getBoolean("llena_avisada", false)) { anularLlena(c); p.edit().putBoolean("llena_avisada", false).apply() }; return }
        if (s < 100 || p.getBoolean("llena_avisada", false)) return
        p.edit().putBoolean("llena_avisada", true).apply()
        Events.init(c); Events.add("sonda: batería al 100 %")
        val nm = c.getSystemService(android.app.NotificationManager::class.java)
        if (nm.getNotificationChannel("bateria_llena") == null)
            nm.createNotificationChannel(android.app.NotificationChannel("bateria_llena", "Batería del auto llena", android.app.NotificationManager.IMPORTANCE_HIGH))
        val abrir = android.app.PendingIntent.getActivity(c, 0, android.content.Intent(c, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(4244, android.app.Notification.Builder(c, "bateria_llena").setSmallIcon(R.drawable.ic_stat_cat)
            .setContentTitle("🔋 Batería al 100 %").setContentText("El auto terminó de cargar (lectura del CAN).")
            .setContentIntent(abrir).setAutoCancel(true).build())
    }

    /** "sonda vía Sidekick · 21:10 · cargando 3,4 kW" si el % que se muestra llegó por el Sidekick; null si no. */
    fun etiquetaSidekick(c: Context): String? {
        val p = c.getSharedPreferences("sonda", 0)
        if (soc != null || !p.getBoolean("soc_sk", false) || reciente(c) == null) return null
        val h = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(p.getLong("soc_ms", 0L)))
        return "sonda vía Sidekick · $h" + if (p.getBoolean("sk_cargando", false)) String.format(java.util.Locale("es", "CL"), " · cargando %.1f kW", -p.getFloat("sk_kw", 0f)) else ""
    }

    fun cargaDelSidekick(c: Context, j: JSONObject) {
        Events.init(c)
        val ini = j.optLong("inicio"); val fin = j.optLong("fin"); val kwh = j.optDouble("kwh", 0.0)
        val lat = j.optDouble("lat").takeUnless { it.isNaN() }; val lon = j.optDouble("lon").takeUnless { it.isNaN() }
        val soc0 = j.optDouble("soc0").takeUnless { it.isNaN() }; val soc1 = j.optDouble("soc1").takeUnless { it.isNaN() }
        if (ini <= 0 || fin <= ini) return
        val casa = Charger.home(c)?.let { h -> lat != null && lon != null && Charger.distanceM(h.first, h.second, lat, lon) < 300 } ?: false
        if (casa) { Events.add("carga del Sidekick en la casa: la registra el cargador"); return }
        val log = ChargeLog(c)
        val previa = log.all().firstOrNull { it.optString("fuente") == "sonda" && kotlin.math.abs(it.optLong("inicio") - ini) < 20 * 60_000L }
        val id = previa?.optLong("id") ?: ini
        val inicio = minOf(ini, previa?.optLong("inicio") ?: ini)
        val k = maxOf(kwh, previa?.optDouble("kwh", 0.0) ?: 0.0)
        val p0 = soc0 ?: previa?.optDouble("pct_inicio")?.takeUnless { it.isNaN() }
        val p1 = soc1 ?: previa?.optDouble("pct_fin")?.takeUnless { it.isNaN() }
        val la = lat ?: previa?.optDouble("lat")?.takeUnless { it.isNaN() }; val lo = lon ?: previa?.optDouble("lon")?.takeUnless { it.isNaN() }
        val r = ChargeLog.record(id, inicio, maxOf(fin, previa?.optLong("fin") ?: fin), "fuera", k, if (p0 != null && p1 != null) p1 - p0 else 0.0, p1, false, la, lo)
            .put("fuente", "sonda").put("via", "sidekick")
            .put("kw", ((k / maxOf(1.0 / 60, (fin - inicio) / 3_600_000.0)) * 100).toLong() / 100.0)
        GRATIS.firstOrNull { g -> la != null && lo != null && Charger.distanceM(g.first, g.second, la, lo) < 300 }?.let { r.put("gratis", it.third) }
        runCatching { log.save(r) }
        if (cargaIni > 0 && kotlin.math.abs(cargaIni - inicio) < 20 * 60_000L) cargaIni = 0L   // la propia queda cerrada
        Events.add("carga registrada por el Sidekick: %.2f kWh, %s → %s %%".format(k, p0, p1) + if (previa != null) " (completa la que empezó el Moto)" else "")
    }

    // 22-dic (pedido del usuario): a ABRP solo manejando (Drive); detenido o cargando ya no se manda nada.

    @Synchronized private fun escribir(l: String) {
        val ahora = System.currentTimeMillis()
        if (salida == null || ahora - abiertoMs > 5 * 60_000L) {
            cerrar()
            archivo = File(carpeta, "can_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".csv.gz")
            salida = OutputStreamWriter(GZIPOutputStream(archivo!!.outputStream(), 65536), Charsets.US_ASCII); abiertoMs = ahora
        }
        runCatching { salida?.write(l); salida?.write("\n") }
    }
    @Synchronized private fun cerrar() { runCatching { salida?.close() }; salida = null }

    /** Sube a Drive (carpeta de la app) los archivos terminados; marca cada uno para no repetirlo. */
    private fun subir() {
        val c = ctx ?: return
        val p = c.getSharedPreferences("sonda", 0)
        val actual = synchronized(this) { archivo.takeIf { salida != null } }
        carpeta?.listFiles { f -> f.name.startsWith("can_") && f.name.endsWith(".csv.gz") && f.length() > 0 }?.sortedBy { it.name }?.forEach { f ->
            if (f == actual || p.getBoolean("subido_" + f.name, false)) return@forEach
            val err = CloudSync.uploadNow(c, "sonda-" + f.name, f, "application/gzip")
            if (err != null) { Log.w(TAG, "Drive: $err"); return }
            p.edit().putBoolean("subido_" + f.name, true).apply()
        }
    }

    private fun sesion() {
        val c = ctx ?: return
        val bt = c.getSystemService(BluetoothManager::class.java).adapter ?: error("sin Bluetooth")
        if (!bt.isEnabled) error("Bluetooth apagado")
        estado = "buscando"
        val sc = bt.bluetoothLeScanner ?: error("sin escáner")
        var dev: BluetoothDevice? = null
        val visto = CountDownLatch(1)
        val scb = object : ScanCallback() {
            override fun onScanResult(t: Int, r: ScanResult) {
                val uuids = r.scanRecord?.serviceUuids.orEmpty().map { it.toString() }
                val nombre = r.scanRecord?.deviceName ?: runCatching { r.device.name }.getOrNull()
                val anuncio = r.scanRecord?.getManufacturerSpecificData(0xFFFF)?.let { it.size >= 2 && it[0] == 'J'.code.toByte() } == true
                if (SVC in uuids || nombre == "CAT-CAN" || nombre == "JAC-CAN") nota("escaneo: vista $nombre")
                if (SVC in uuids || (nombre == "CAT-CAN" || nombre == "JAC-CAN") || anuncio) { dev = r.device; visto.countDown() }
            }
            override fun onScanFailed(code: Int) { visto.countDown() }
        }
        // 22-dic: el firmware nuevo anuncia su resumen (datos de fabricante 0xFFFF 'J' 1) y deja nombre y servicio en la
        // respuesta al escaneo: se busca por cualquiera de los tres
        sc.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid.fromString(SVC)).build(), ScanFilter.Builder().setDeviceName("CAT-CAN").build(), ScanFilter.Builder().setDeviceName("JAC-CAN").build(),
            ScanFilter.Builder().setManufacturerData(0xFFFF, byteArrayOf('J'.code.toByte(), 1), byteArrayOf(-1, -1)).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scb)
        visto.await(20, TimeUnit.SECONDS); runCatching { sc.stopScan(scb) }
        val d = dev ?: error("no está a la vista")
        val paso = LinkedBlockingQueue<String>()
        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, st: Int, s: Int) {
                paso.add(if (s == BluetoothProfile.STATE_CONNECTED && st == BluetoothGatt.GATT_SUCCESS) "conectado" else "desconectado")
            }
            override fun onMtuChanged(g: BluetoothGatt, m: Int, st: Int) { paso.add("mtu") }
            override fun onServicesDiscovered(g: BluetoothGatt, st: Int) { paso.add("servicios") }
            override fun onDescriptorWrite(g: BluetoothGatt, dd: BluetoothGattDescriptor, st: Int) { paso.add("suscrito") }
            override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, st: Int) { paso.add("escrito") }
            @Deprecated("Android < 13")
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) { paquete(ch.value) }
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, v: ByteArray) { paquete(v) }
        }
        fun esperar(que: String, ms: Long = 15_000) {
            val fin = System.currentTimeMillis() + ms
            while (true) {
                val p = paso.poll(maxOf(1, fin - System.currentTimeMillis()), TimeUnit.MILLISECONDS) ?: error("sin respuesta ($que)")
                if (p == que) return
                if (p == "desconectado") error("se cortó ($que)")
            }
        }
        var g: BluetoothGatt? = null
        for (intento in 1..3) {   // el error 133 de Android suele pasar al primer intento
            estado = "conectando"; paso.clear()
            g = d.connectGatt(c, false, cb, BluetoothDevice.TRANSPORT_LE); gatt = g
            if (runCatching { esperar("conectado", 12_000) }.isSuccess) break
            runCatching { g?.close() }; g = null; gatt = null; Thread.sleep(1500)
        }
        g ?: error("no se pudo conectar")
        Thread.sleep(600)
        g.requestMtu(247); runCatching { esperar("mtu", 8_000) }
        Thread.sleep(300)
        g.discoverServices(); esperar("servicios")
        val svc = g.getService(UUID.fromString(SVC)) ?: error("otro firmware")
        val ch = svc.getCharacteristic(UUID.fromString(DAT)) ?: error("otro firmware")
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")) ?: error("sin descriptor")
        if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        else @Suppress("DEPRECATION") { cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(cccd) }
        esperar("suscrito")
        svc.getCharacteristic(UUID.fromString(CMD))?.let { k ->   // desde dónde retomar (la sonda guarda lo que faltó)
            val v = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(if (ultimaSec < 0) -1 else ultimaSec.toInt()).array()
            if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(k, v, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            else @Suppress("DEPRECATION") { k.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; k.value = v; g.writeCharacteristic(k) }
            runCatching { esperar("escrito", 5_000) }
        }
        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        estado = "conectada"; ultimo = System.currentTimeMillis()
        while (activo) {
            if (paso.poll(1, TimeUnit.SECONDS) == "desconectado") error("se cortó")
            if (System.currentTimeMillis() - ultimo > 15_000) error("sin datos hace 15 s")
        }
    }

    /** Paquete 'T': [T][sec u32][base ms u32] y tramas de 12 bytes (dt u16, id+dlc u16, 8 datos). 'E': estado de la sonda. */
    private fun paquete(v: ByteArray) {
        if (v.isEmpty()) return
        if (v[0] == 'E'.code.toByte()) {
            ultimo = System.currentTimeMillis(); val t = String(v, 1, v.size - 1); estado = "sonda: $t"
            synchronized(respuestas) { respuestas.addLast(hora.format(java.util.Date()) + " " + t); while (respuestas.size > 60) respuestas.removeFirst() }
            return
        }
        if (v[0] != 'T'.code.toByte() || v.size < 9) return
        val ahora = System.currentTimeMillis(); ultimo = ahora; paqT++
        val b = ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN)
        val sec0 = b.getInt(1).toLong() and 0xFFFFFFFFL
        val base = b.getInt(5).toLong() and 0xFFFFFFFFL
        if (ultimaSec >= 0 && sec0 + 600_000 < ultimaSec) ultimaSec = -1           // la sonda se reinició
        if (ultimaSec >= 0 && sec0 > ultimaSec + 1) escribir("P,$ahora,${sec0 - ultimaSec - 1}")
        val sb = StringBuilder(16)
        var i = 9; var sec = sec0
        while (i + 12 <= v.size) {
            if (sec > ultimaSec) {
                val dt = b.getShort(i).toInt() and 0xFFFF
                val idd = b.getShort(i + 2).toInt() and 0xFFFF
                val id = idd and 0x7FF; val dlc = (idd shr 11).coerceAtMost(8)
                tramasN++; porId.merge(id, 1L, Long::plus)
                fun u(k: Int) = v[i + 4 + k].toInt() and 0xFF
                sb.setLength(0); for (k in 0 until dlc) sb.append("%02X".format(u(k)))
                escribir("C,$ahora,${base + dt},${"%03X".format(id)},$dlc,$sb")
                if (dlc == 8) when (id) {
                    0x44A -> { val nuevo = u(0) / 2.0
                        if (nuevo != socV || ahora - socGuardado > 60_000) { socGuardado = ahora   // el último % queda guardado
                            ctx?.getSharedPreferences("sonda", 0)?.edit()?.putFloat("soc", nuevo.toFloat())?.putLong("soc_ms", ahora)?.putBoolean("soc_sk", false)?.apply() }
                        socV = nuevo; socAt = ahora; ctx?.let { llena(it, nuevo) } }
                    0x212 -> velV = (u(5) * 256 + u(6)) * 0.00289
                    0x236 -> { voltV = (u(4) * 256 + u(5)) / 10.0; ampV = (u(6) * 256 + u(7) - 3000) / 10.0
                        if (cargaIni > 0 && batAt > 0 && ahora - batAt < 5_000 && ampV < 0) cargaKwh += -voltV * ampV / 1000 * (ahora - batAt) / 3_600_000.0
                        batAt = ahora }
                    0x210 -> { val x = u(7) / 10.0; if (x > 5) { v12 = x; v12At = ahora; v12Suma += x; v12N++ } }
                    0x013 -> { cargaA = (u(6) * 256 + u(7)) * 0.01; cargaAt = ahora }
                }
                ultimaSec = sec
            }
            i += 12; sec++
        }
    }
}
