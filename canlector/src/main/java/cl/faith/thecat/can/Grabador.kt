package cl.faith.thecat.can

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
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
import android.os.ParcelUuid
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.io.File
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

/**
 * Grabación (18-dic, pedido del usuario): por Bluetooth LE con la sonda "CAT-CAN" (antes "JAC-CAN") (manejando, el wifi del Moto lo usa
 * Android Auto). Guarda las tramas con el GPS en files/can/can_AAAAMMDD_HHMMSS.csv.gz:
 *   C,ms_teléfono,ms_sonda,ID,dlc,bytes_hex      (cada trama)
 *   G,ms_teléfono,lat,lon,km/h,alt_m,precisión_m (cada segundo)
 *   P,ms_teléfono,tramas_perdidas                (si hubo un hueco que el resguardo no alcanzó a cubrir)
 * Resguardo (pedido del usuario: "por si se cae el enlace"): si el Bluetooth se corta, reintenta cada 3 s; al volver le
 * dice a la sonda la última secuencia recibida y ella manda lo que faltó (guarda ~8 min en su PSRAM).
 * Servicio en primer plano: graba con la pantalla apagada.
 */
class Grabador : Service() {
    class Id(val id: String) { var n = 0L; var bytes = ""; var antes = ""; var cambio = LongArray(8); var t0 = 0L }
    companion object {
        @Volatile var activo = false
        @Volatile private var yo: Grabador? = null
        /** Marca de la prueba de controles (19-dic): línea "M,ms_tel,etiqueta" en la grabación. false si no está grabando. */
        fun marca(texto: String): Boolean {
            val g = yo ?: return false
            g.escribir("M," + System.currentTimeMillis() + "," + texto.replace(',', ' ')); anotar("marca: $texto"); return true
        }
        /** Grabar siempre (se recuerda): el arranque y las actualizaciones la vuelven a iniciar sola. */
        fun siempre(c: Context) = c.getSharedPreferences("can", 0).getBoolean("siempre", false)
        fun siempre(c: Context, v: Boolean) = c.getSharedPreferences("can", 0).edit().putBoolean("siempre", v).apply()
        @Volatile var estado = "detenido"
        @Volatile var tramas = 0L
        @Volatile var gps: Location? = null
        @Volatile var archivo: File? = null
        @Volatile var perdidas = 0L
        @Volatile var cortes = 0
        const val SVC = "6a1c0201-5c2e-4a8e-9d1f-0e5f2a7c3b10"
        const val DAT = "6a1c0202-5c2e-4a8e-9d1f-0e5f2a7c3b10"
        const val CMD = "6a1c0203-5c2e-4a8e-9d1f-0e5f2a7c3b10"
        val ids = ConcurrentHashMap<String, Id>()
        /** Registro de la conexión (18-dic, falló el Bluetooth en el auto): en pantalla y en files/can/conexion.log. */
        val registro = java.util.concurrent.ConcurrentLinkedDeque<String>()
        @Volatile var logFile: File? = null
        fun anotar(m: String) {
            val l = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + " " + m
            registro.addLast(l); while (registro.size > 14) registro.pollFirst()
            runCatching { logFile?.appendText(l + "\n") }
        }
    }

    private var salida: OutputStreamWriter? = null
    private var gatt: BluetoothGatt? = null
    private var hilo: Thread? = null
    private var ultimaSec = -1L          // secuencia de la última trama guardada (-1: ninguna)
    private lateinit var wake: PowerManager.WakeLock
    private val lm by lazy { getSystemService(LocationManager::class.java) }
    private val gpsL = LocationListener { l -> gps = l; escribir("G,${System.currentTimeMillis()},${l.latitude},${l.longitude},${"%.1f".format(Locale.US, l.speed * 3.6f)},${"%.0f".format(Locale.US, l.altitude)},${"%.0f".format(Locale.US, l.accuracy)}") }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        yo = this
        if (i?.action == "parar") { siempre(this, false); stopSelf(); return START_NOT_STICKY }
        siempre(this, true)   // 19-dic: queda grabando siempre (también tras reiniciar o actualizar) hasta que la detengan
        if (activo) return START_STICKY
        activo = true; tramas = 0; perdidas = 0; cortes = 0; ultimaSec = -1; ids.clear()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("can", "Grabación CAN", NotificationManager.IMPORTANCE_LOW))
        val abrir = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "can").setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("The Cat CAN grabando")
            .setContentIntent(abrir).setOngoing(true).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "thecat:can").apply { acquire(24 * 3600_000L) }
        val dir = File(getExternalFilesDir(null), "can").apply { mkdirs() }
        logFile = File(dir, "conexion.log"); registro.clear(); anotar("grabación iniciada (v${packageManager.getPackageInfo(packageName, 0).versionName})")
        carpeta = dir; abrir()
        subidor = thread(name = "can-drive", isDaemon = true) {
            var k = 0
            while (activo) {
                runCatching { estadoEnVivo() }                       // cada minuto
                if (k++ % 2 == 0) runCatching { subir() }            // cada 2 min, los archivos terminados
                runCatching { Thread.sleep(60_000) }
            }
        }
        runCatching { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsL, Looper.getMainLooper()) }
        hilo = thread(name = "can-ble") {
            while (activo) {
                runCatching { sesion() }.onFailure { if (activo) { estado = "Bluetooth: ${it.message}; reintento…"; cortes++; anotar("falla: ${it.message}") } }
                runCatching { gatt?.disconnect(); gatt?.close() }; gatt = null
                if (activo) runCatching { Thread.sleep(3000) }
            }
        }
        return START_STICKY
    }

    @Synchronized fun escribir(l: String) {
        // 19-dic: un archivo cada 5 min, para ir subiendo a Drive los terminados (y no perder todo si algo se cae)
        if (System.currentTimeMillis() - abiertoMs > 5 * 60_000L) { runCatching { salida?.close() }; abrir() }
        runCatching { salida?.write(l); salida?.write("\n") }
    }
    private var carpeta: File? = null
    private var abiertoMs = 0L
    private var subidor: Thread? = null
    @Synchronized private fun abrir() {
        archivo = File(carpeta, "can_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".csv.gz")
        salida = OutputStreamWriter(GZIPOutputStream(archivo!!.outputStream(), 65536), Charsets.US_ASCII)
        abiertoMs = System.currentTimeMillis()
    }

    /** Bytes de un ID como enteros (null si no ha llegado). */
    private fun b(id: String): IntArray? = ids[id]?.bytes?.takeIf { it.length >= 16 }?.let { h -> IntArray(8) { h.substring(it * 2, it * 2 + 2).toInt(16) } }

    /**
     * Estado en vivo (19-dic, pedido del usuario): cada minuto reemplaza "<equipo>-can-estado.txt" en Drive ("The Cat CAN")
     * con la conexión y las señales ya descifradas, para mirarlo desde el PC mientras el auto carga o anda.
     */
    private fun estadoEnVivo() {
        if (BuildConfig.WEBAPP_URL.isEmpty()) return
        val quien = if (Build.MODEL.contains("100")) "sidekick" else "moto"
        val t = StringBuilder()
        t.append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())).append("  The Cat CAN ")
            .append(packageManager.getPackageInfo(packageName, 0).versionName).append(" en ").append(quien).append('\n')
        t.append("estado: ").append(estado).append(" · tramas ").append(tramas).append(" · IDs ").append(ids.size)
            .append(" · cortes ").append(cortes).append(" · perdidas ").append(perdidas).append('\n')
        b("44A")?.let { t.append("SOC: ").append(it[0] / 2.0).append(" %\n") }
        b("013")?.let { t.append("voltaje: ").append((it[4] * 256 + it[5]) / 10.0).append(" V · 0x013 b0-1 (¿corriente?): ").append(it[0] * 256 + it[1]).append('\n') }
        b("200")?.let { t.append("0x200 b0-1: ").append(it[0] * 256 + it[1]).append('\n') }
        b("212")?.let { t.append("velocidad: ").append("%.1f".format(Locale.US, (it[5] * 256 + it[6]) * 0.00289)).append(" km/h\n") }
        b("235")?.let { t.append("0x235 b3 (¿tiempo restante?): ").append(it[3]).append(" · bytes ").append(ids["235"]?.bytes).append('\n') }
        b("618")?.let { t.append("0x618 b7 (¿energía?): ").append(it[7]).append('\n') }
        gps?.let { t.append("GPS: %.5f,%.5f ±%.0f m\n".format(Locale.US, it.latitude, it.longitude, it.accuracy)) }
        t.append("\nÚltimos bytes por ID:\n")
        ids.values.sortedBy { it.id }.forEach { t.append(it.id).append(' ').append(it.bytes).append('\n') }
        t.append("\nConexión:\n"); registro.forEach { t.append(it).append('\n') }
        val body = org.json.JSONObject().put("clave", BuildConfig.WEBAPP_CLAVE).put("archivo", org.json.JSONObject()
            .put("nombre", "$quien-can-estado.txt").put("carpeta", "The Cat CAN").put("tipo", "text/plain")
            .put("base64", android.util.Base64.encodeToString(t.toString().toByteArray(), android.util.Base64.NO_WRAP))).toString()
        var c = java.net.URL(BuildConfig.WEBAPP_URL).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 20_000; c.readTimeout = 60_000; c.instanceFollowRedirects = false
        c.requestMethod = "POST"; c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toByteArray()) }
        if (c.responseCode in 300..399) { val to = c.getHeaderField("Location"); c.disconnect(); c = java.net.URL(to).openConnection() as java.net.HttpURLConnection }
        c.inputStream.bufferedReader().readText(); c.disconnect()
    }

    /** Sube a Drive ("The Cat CAN") los archivos terminados que falten, cuando hay internet (19-dic, pedido del usuario). */
    private fun subir() {
        if (BuildConfig.WEBAPP_URL.isEmpty()) return
        synchronized(this) { if (System.currentTimeMillis() - abiertoMs > 5 * 60_000L && archivo?.length() ?: 0 > 10) { runCatching { salida?.close() }; abrir() } }
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val red = cm.getNetworkCapabilities(cm.activeNetwork) ?: return
        if (!red.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return
        val p = getSharedPreferences("can", 0)
        val quien = if (Build.MODEL.contains("100")) "sidekick" else "moto"
        val actual = archivo
        carpeta?.listFiles { f -> f.name.startsWith("can_") && f.name.endsWith(".csv.gz") && f.length() > 0 }?.sortedBy { it.name }?.forEach { f ->
            if (f == actual || p.getBoolean("subido_" + f.name, false) || f.length() > 30_000_000) return@forEach
            val body = org.json.JSONObject().put("clave", BuildConfig.WEBAPP_CLAVE).put("archivo", org.json.JSONObject()
                .put("nombre", "$quien-" + f.name).put("carpeta", "The Cat CAN").put("tipo", "application/gzip")
                .put("base64", android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP))).toString()
            var c = java.net.URL(BuildConfig.WEBAPP_URL).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 20_000; c.readTimeout = 180_000; c.instanceFollowRedirects = false
            c.requestMethod = "POST"; c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
            if (c.responseCode in 300..399) { val to = c.getHeaderField("Location"); c.disconnect(); c = java.net.URL(to).openConnection() as java.net.HttpURLConnection }
            val r = c.inputStream.bufferedReader().readText(); c.disconnect()
            if (r.contains("\"error\"")) { anotar("Drive: ${r.take(120)}"); return }
            p.edit().putBoolean("subido_" + f.name, true).apply(); anotar("subido a Drive: ${f.name}")
        }
    }

    /** Busca la sonda, se suscribe, le dice desde dónde retomar y recibe hasta que se corte. */
    private fun sesion() {
        val bt = getSystemService(BluetoothManager::class.java).adapter ?: error("sin Bluetooth")
        if (!bt.isEnabled) error("Bluetooth apagado")
        estado = "buscando la sonda JAC-CAN…"; anotar("buscando la sonda")
        val sc = bt.bluetoothLeScanner ?: error("sin escáner")
        var dev: BluetoothDevice? = null
        val visto = CountDownLatch(1)
        // Dos filtros (uno u otro): por el servicio o por el nombre (algunos teléfonos no filtran bien por UUID de 128 bits);
        // con filtro, Android sigue buscando con la pantalla apagada
        val scb = object : ScanCallback() {
            override fun onScanResult(t: Int, r: ScanResult) {
                val uuids = r.scanRecord?.serviceUuids.orEmpty().map { it.toString() }
                val nombre = r.scanRecord?.deviceName ?: runCatching { r.device.name }.getOrNull()
                if (SVC in uuids || (nombre == "CAT-CAN" || nombre == "JAC-CAN")) { if (dev == null) anotar("vista: $nombre ${r.rssi} dBm"); dev = r.device; visto.countDown() }
            }
            override fun onScanFailed(code: Int) { anotar("el escaneo falló (código $code)"); visto.countDown() }
        }
        sc.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid.fromString(SVC)).build(), ScanFilter.Builder().setDeviceName("CAT-CAN").build(), ScanFilter.Builder().setDeviceName("JAC-CAN").build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scb)
        visto.await(20, TimeUnit.SECONDS); runCatching { sc.stopScan(scb) }
        val d = dev ?: error("no encuentro la sonda (¿prendida? ¿LED parpadeando?)")
        val paso = LinkedBlockingQueue<String>()
        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, st: Int, s: Int) {
                anotar("estado de conexión: ${if (s == BluetoothProfile.STATE_CONNECTED) "conectado" else "desconectado"} (código $st)")
                paso.add(if (s == BluetoothProfile.STATE_CONNECTED && st == BluetoothGatt.GATT_SUCCESS) "conectado" else "desconectado")
            }
            override fun onMtuChanged(g: BluetoothGatt, m: Int, st: Int) { anotar("MTU $m (código $st)"); paso.add("mtu") }
            override fun onServicesDiscovered(g: BluetoothGatt, st: Int) { anotar("servicios (código $st)"); paso.add("servicios") }
            override fun onDescriptorWrite(g: BluetoothGatt, dd: BluetoothGattDescriptor, st: Int) { anotar("suscripción (código $st)"); paso.add("suscrito") }
            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) { paso.add("escrito") }
            @Deprecated("Android < 13")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) { paquete(c.value) }
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, v: ByteArray) { paquete(v) }
        }
        fun esperar(que: String, ms: Long = 15_000) {
            val fin = System.currentTimeMillis() + ms
            while (true) {
                val p = paso.poll(maxOf(1, fin - System.currentTimeMillis()), TimeUnit.MILLISECONDS) ?: error("sin respuesta ($que)")
                if (p == que) return
                if (p == "desconectado") error("se cortó ($que)")
            }
        }
        // Conectar: hasta 3 intentos (el error 133 de Android suele pasar al primer intento)
        var g: BluetoothGatt? = null
        for (intento in 1..3) {
            estado = "conectando (intento $intento)…"; anotar("conectando, intento $intento")
            paso.clear()
            g = d.connectGatt(this, false, cb, BluetoothDevice.TRANSPORT_LE)
            gatt = g
            val ok = runCatching { esperar("conectado", 12_000) }.isSuccess
            if (ok) break
            runCatching { g?.close() }; g = null; gatt = null
            Thread.sleep(1500)
        }
        g ?: error("no se pudo conectar (3 intentos)")
        Thread.sleep(600)                                             // Android necesita un respiro antes de seguir
        g.requestMtu(247); runCatching { esperar("mtu", 8_000) }.onFailure { anotar("sin respuesta al MTU: sigo") }
        runCatching { g.javaClass.getMethod("refresh").invoke(g) }     // olvidar servicios de firmwares viejos
        Thread.sleep(300)
        g.discoverServices(); esperar("servicios")
        val svc = g.getService(UUID.fromString(SVC)) ?: error("la sonda no tiene el servicio CAN (¿otro firmware?)")
        val ch = svc.getCharacteristic(UUID.fromString(DAT)) ?: error("la sonda tiene otro firmware")
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")) ?: error("sin descriptor de suscripción")
        // 19-dic: el Sidekick tiene Android 12 y writeDescriptor(d, bytes) existe recién desde Android 13
        if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        else @Suppress("DEPRECATION") { cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(cccd) }
        esperar("suscrito")
        svc.getCharacteristic(UUID.fromString(CMD))?.let { c ->
            val v = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(if (ultimaSec < 0) -1 else ultimaSec.toInt()).array()
            if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, v, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            else @Suppress("DEPRECATION") { c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; c.value = v; g.writeCharacteristic(c) }
            runCatching { esperar("escrito", 5_000) }
        }
        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        estado = "conectado a la sonda"; anotar("conectado; esperando tramas")
        ultimoPaquete = System.currentTimeMillis()
        var avisado = false
        while (activo) {
            val p = paso.poll(1, TimeUnit.SECONDS)
            if (p == "desconectado") error("se cortó la conexión")
            if (!avisado && tramas > 0) { avisado = true; anotar("llegan tramas") }
            if (System.currentTimeMillis() - ultimoPaquete > 15_000) error("sin datos de la sonda hace 15 s")
        }
    }

    @Volatile private var ultimoPaquete = System.currentTimeMillis()

    /** Paquete 'T' (tramas) o 'E' (estado de la sonda mientras busca el bus). */
    private fun paquete(v: ByteArray) {
        ultimoPaquete = System.currentTimeMillis()
        if (v.isEmpty()) return
        if (v[0] == 'E'.code.toByte()) { estado = "sonda: " + String(v, 1, v.size - 1); return }
        if (v[0] != 'T'.code.toByte() || v.size < 9) return
        val b = ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN)
        val sec0 = b.getInt(1).toLong() and 0xFFFFFFFFL
        val base = b.getInt(5).toLong() and 0xFFFFFFFFL
        val ahora = System.currentTimeMillis()
        if (ultimaSec >= 0 && sec0 + 600_000 < ultimaSec) ultimaSec = -1           // la sonda se reinició: secuencia desde 0
        if (ultimaSec >= 0 && sec0 > ultimaSec + 1) { val n = sec0 - ultimaSec - 1; perdidas += n; escribir("P,$ahora,$n") }
        val sb = StringBuilder(32)
        var i = 9; var sec = sec0
        while (i + 12 <= v.size) {
            if (sec > ultimaSec) {
                val dt = b.getShort(i).toInt() and 0xFFFF
                val idd = b.getShort(i + 2).toInt() and 0xFFFF
                val id = "%03X".format(idd and 0x7FF); val dlc = (idd shr 11).coerceAtMost(8)
                sb.setLength(0); for (k in 0 until dlc) sb.append("%02X".format(v[i + 4 + k].toInt() and 0xFF))
                val hex = sb.toString()
                escribir("C,$ahora,${base + dt},$id,$dlc,$hex")
                tramas++; ultimaSec = sec
                val e = ids.getOrPut(id) { Id(id).also { it.t0 = ahora } }
                e.n++
                if (e.bytes != hex) {
                    for (k in 0 until minOf(8, hex.length / 2)) if (e.bytes.length < 2 * k + 2 || e.bytes.substring(2 * k, 2 * k + 2) != hex.substring(2 * k, 2 * k + 2)) e.cambio[k] = ahora
                    e.antes = e.bytes; e.bytes = hex
                }
            }
            i += 12; sec++
        }
    }

    override fun onDestroy() {
        yo = null
        activo = false; estado = "detenido"
        runCatching { lm.removeUpdates(gpsL) }
        subidor?.interrupt(); hilo?.interrupt(); runCatching { gatt?.disconnect(); gatt?.close() }; gatt = null
        synchronized(this) { runCatching { salida?.close() }; salida = null }
        if (::wake.isInitialized && wake.isHeld) wake.release()
        super.onDestroy()
    }
}
