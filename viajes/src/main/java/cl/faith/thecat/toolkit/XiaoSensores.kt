package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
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
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Sensores de la XIAO ("JAC-Sensores", 10-dic) por Bluetooth LE: presión y temperatura (BMP280), aceleración y giro
 * (MPU6050), fijos al auto. La XIAO notifica cada 200 ms una línea de texto "S,<ms>,<hPa>,<°C>,<ax>,<ay>,<az>,<gx>,<gy>,<gz>"
 * (m/s², °/s; vacío lo que no tenga), y desde el 10-dic noche ",<cm>" del HC-SR04. Ver xiao_sensores/Sensores. Se reconecta sola mientras esté encendida ([start]).
 */
@SuppressLint("MissingPermission")
object XiaoSensores {
    private const val SERVICE = "6a1c0101-5c2e-4a8e-9d1f-0e5f2a7c3b10"
    private const val DATA = "6a1c0102-5c2e-4a8e-9d1f-0e5f2a7c3b10"

    class Lectura(val hpa: Double?, val tempC: Double?, val acel: DoubleArray?, val giro: DoubleArray?, val cm: Double? = null, val wall: Long = System.currentTimeMillis()) {
        /** Inclinación hacia adelante y hacia el lado, en grados (con la placa quieta; la aceleración del auto la mueve). */
        val inclinacion: Pair<Double, Double>? get() = acel?.let { (x, y, z) ->
            Math.toDegrees(Math.atan2(x, Math.hypot(y, z))) to Math.toDegrees(Math.atan2(y, z))
        }
    }

    @Volatile var ultima: Lectura? = null; private set
    @Volatile var estado = "apagado"; private set
    @Volatile private var activo = false
    private var hilo: Thread? = null
    private var gatt: BluetoothGatt? = null

    fun parse(linea: String): Lectura? {
        val p = linea.trim().split(',')
        if (p.size < 10 || p[0] != "S") return null
        fun d(i: Int) = p[i].toDoubleOrNull()
        val a = listOf(d(4), d(5), d(6)); val g = listOf(d(7), d(8), d(9))
        return Lectura(d(2), d(3), if (a.all { it != null }) a.map { it!! }.toDoubleArray() else null,
            if (g.all { it != null }) g.map { it!! }.toDoubleArray() else null, if (p.size > 10) d(10) else null)
    }

    private val duenos = HashSet<String>()
    /** Lo usan la pantalla de prueba y el viaje: se conecta mientras alguno lo pida. */
    @Synchronized fun usar(c: Context, quien: String, si: Boolean) {
        if (si) duenos += quien else duenos -= quien
        if (duenos.isEmpty()) { stop(); Proximidad.detener() } else start(c)
    }

    @Synchronized fun start(c: Context) {
        if (activo) return
        activo = true
        val app = c.applicationContext
        ctx = app
        hilo = Thread({
            while (activo) {
                runCatching { sesion(app) }.onFailure { estado = it.message ?: "error"; android.util.Log.w("XiaoSensores", "sesión: $estado", it) }
                cerrar()
                if (activo) Thread.sleep(3_000)
            }
            estado = "apagado"
        }, "xiao-sensores").apply { isDaemon = true; start() }
    }

    @Synchronized fun stop() { activo = false; cerrar(); hilo?.interrupt(); hilo = null }

    private fun cerrar() { runCatching { gatt?.disconnect(); gatt?.close() }; gatt = null }

    /** Busca la XIAO, se suscribe y se queda recibiendo hasta que se corte. */
    private fun sesion(c: Context) {
        val bt = c.getSystemService(BluetoothManager::class.java).adapter ?: error("sin Bluetooth")
        if (!bt.isEnabled) error("Bluetooth apagado")
        estado = "buscando JAC-Sensores…"
        val scanner = bt.bluetoothLeScanner ?: error("sin escáner Bluetooth")
        var dev: BluetoothDevice? = null
        val visto = CountDownLatch(1)
        val cb = object : ScanCallback() { override fun onScanResult(t: Int, r: ScanResult) { dev = r.device; visto.countDown() } }
        scanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid.fromString(SERVICE)).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
        visto.await(10, TimeUnit.SECONDS)
        runCatching { scanner.stopScan(cb) }
        val d = dev ?: error("no se encontró JAC-Sensores")
        estado = "conectando…"
        val paso = LinkedBlockingQueue<String>()
        gatt = d.connectGatt(c, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
                paso.add(if (state == BluetoothProfile.STATE_CONNECTED) "conectado" else "desconectado")
            }
            override fun onMtuChanged(g: BluetoothGatt, m: Int, status: Int) { paso.add("mtu") }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { paso.add("servicios") }
            override fun onDescriptorWrite(g: BluetoothGatt, dd: BluetoothGattDescriptor, status: Int) { paso.add("suscrito") }
            @Deprecated("Android < 13")
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) { llego(String(ch.value)) }
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) { llego(String(value)) }
        }, BluetoothDevice.TRANSPORT_LE)
        // Se ignoran pasos repetidos (la XIAO también pide cambiar el MTU y llega un segundo "mtu")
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
        g.requestMtu(185); esperar("mtu")
        // Android guarda los servicios de cada equipo: esta XIAO antes fue la cámara (JAC-Cam), hay que olvidarlos
        runCatching { g.javaClass.getMethod("refresh").invoke(g) }
        g.discoverServices(); esperar("servicios")
        val ch = g.getService(UUID.fromString(SERVICE))?.getCharacteristic(UUID.fromString(DATA)) ?: error("la XIAO tiene otro firmware")
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
        if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        else @Suppress("DEPRECATION") run { cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(cccd) }
        esperar("suscrito")
        estado = "conectado"
        // Se queda hasta que se corte (o se apague): sin datos por 5 s también cuenta como corte
        while (activo) {
            val p = paso.poll(1, TimeUnit.SECONDS)
            if (p == "desconectado") error("se cortó la conexión")
            val u = ultima
            if (u == null || System.currentTimeMillis() - u.wall > 5_000) { if (u != null) error("sin datos hace 5 s") }
        }
    }

    private var ctx: Context? = null
    private fun llego(texto: String) { parse(texto)?.let { ultima = it; ctx?.let { c -> Proximidad.lectura(c, it.cm) } } }
}
