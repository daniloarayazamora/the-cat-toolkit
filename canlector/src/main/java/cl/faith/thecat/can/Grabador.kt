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
 * Grabación (18-dic, pedido del usuario): por Bluetooth LE con la sonda "JAC-CAN" (manejando, el wifi del Moto lo usa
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
        if (i?.action == "parar") { stopSelf(); return START_NOT_STICKY }
        if (activo) return START_STICKY
        activo = true; tramas = 0; perdidas = 0; cortes = 0; ultimaSec = -1; ids.clear()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("can", "Grabación CAN", NotificationManager.IMPORTANCE_LOW))
        val abrir = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "can").setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("The Cat CAN grabando")
            .setContentIntent(abrir).setOngoing(true).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "thecat:can").apply { acquire(6 * 3600_000L) }
        val dir = File(getExternalFilesDir(null), "can").apply { mkdirs() }
        archivo = File(dir, "can_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".csv.gz")
        salida = OutputStreamWriter(GZIPOutputStream(archivo!!.outputStream(), 65536), Charsets.US_ASCII)
        runCatching { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsL, Looper.getMainLooper()) }
        hilo = thread(name = "can-ble") {
            while (activo) {
                runCatching { sesion() }.onFailure { if (activo) { estado = "Bluetooth: ${it.message}; reintento…"; cortes++ } }
                runCatching { gatt?.disconnect(); gatt?.close() }; gatt = null
                if (activo) runCatching { Thread.sleep(3000) }
            }
        }
        return START_STICKY
    }

    @Synchronized private fun escribir(l: String) { runCatching { salida?.write(l); salida?.write("\n") } }

    /** Busca la sonda, se suscribe, le dice desde dónde retomar y recibe hasta que se corte. */
    private fun sesion() {
        val bt = getSystemService(BluetoothManager::class.java).adapter ?: error("sin Bluetooth")
        if (!bt.isEnabled) error("apagado")
        estado = "buscando la sonda JAC-CAN…"
        val sc = bt.bluetoothLeScanner ?: error("sin escáner")
        var dev: BluetoothDevice? = null
        val visto = CountDownLatch(1)
        val scb = object : ScanCallback() { override fun onScanResult(t: Int, r: ScanResult) { dev = r.device; visto.countDown() } }
        sc.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid.fromString(SVC)).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scb)
        visto.await(15, TimeUnit.SECONDS); runCatching { sc.stopScan(scb) }
        val d = dev ?: error("no encuentro la sonda (¿prendida?)")
        estado = "conectando…"
        val paso = LinkedBlockingQueue<String>()
        gatt = d.connectGatt(this, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, st: Int, s: Int) { paso.add(if (s == BluetoothProfile.STATE_CONNECTED) "conectado" else "desconectado") }
            override fun onMtuChanged(g: BluetoothGatt, m: Int, st: Int) { paso.add("mtu") }
            override fun onServicesDiscovered(g: BluetoothGatt, st: Int) { paso.add("servicios") }
            override fun onDescriptorWrite(g: BluetoothGatt, dd: BluetoothGattDescriptor, st: Int) { paso.add("suscrito") }
            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) { paso.add("escrito") }
            @Deprecated("Android < 13")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) { paquete(c.value) }
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, v: ByteArray) { paquete(v) }
        }, BluetoothDevice.TRANSPORT_LE)
        fun esperar(que: String) {
            val fin = System.currentTimeMillis() + 10_000
            while (true) {
                val p = paso.poll(maxOf(1, fin - System.currentTimeMillis()), TimeUnit.MILLISECONDS) ?: error("sin respuesta ($que)")
                if (p == que) return
                if (p == "desconectado") error("se cortó ($que)")
            }
        }
        esperar("conectado")
        val g = gatt ?: error("sin conexión")
        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        g.requestMtu(247); esperar("mtu")
        runCatching { g.javaClass.getMethod("refresh").invoke(g) }   // la XIAO tuvo otros firmwares: olvidar servicios viejos
        g.discoverServices(); esperar("servicios")
        val svc = g.getService(UUID.fromString(SVC)) ?: error("la sonda tiene otro firmware")
        val ch = svc.getCharacteristic(UUID.fromString(DAT)) ?: error("la sonda tiene otro firmware")
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
        g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE); esperar("suscrito")
        // Retomar: última secuencia guardada (0xFFFFFFFF = desde ahora)
        svc.getCharacteristic(UUID.fromString(CMD))?.let { c ->
            val v = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(if (ultimaSec < 0) -1 else ultimaSec.toInt()).array()
            g.writeCharacteristic(c, v, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT); runCatching { esperar("escrito") }
        }
        estado = "conectado a la sonda"
        var ultimo = System.currentTimeMillis()
        val t0 = tramas
        while (activo) {
            val p = paso.poll(1, TimeUnit.SECONDS)
            if (p == "desconectado") error("se cortó la conexión")
            if (tramas != t0) ultimo = ultimoPaquete
            if (System.currentTimeMillis() - ultimoPaquete > 15_000 && System.currentTimeMillis() - ultimo > 15_000) error("sin datos hace 15 s")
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
        activo = false; estado = "detenido"
        runCatching { lm.removeUpdates(gpsL) }
        hilo?.interrupt(); runCatching { gatt?.disconnect(); gatt?.close() }; gatt = null
        synchronized(this) { runCatching { salida?.close() }; salida = null }
        if (::wake.isInitialized && wake.isHeld) wake.release()
        super.onDestroy()
    }
}
