package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Enlace Bluetooth LE con la cámara del tablero (XIAO "JAC-Cam"). Va por Bluetooth y no por Wi‑Fi porque el Wi‑Fi
 * del Moto lo ocupa el dongle de Android Auto y el Moto no puede estar en dos redes (probado el 27-nov:
 * "STA + AP Concurrency Supported: false").
 * GATT: los comandos de texto se escriben en CMD y las respuestas llegan como notificaciones de DATA:
 * 'J'/'T' + largo (4 bytes LE) + datos, repartidas en paquetes de hasta MTU−3 bytes. Ver xiao_cam/JacCam.
 * (Un canal L2CAP se probó antes y la cámara se quedaba sin búferes a mitad de un mensaje.)
 */
@SuppressLint("MissingPermission")
class CamLink(private val context: Context) : Closeable {
    private var gatt: BluetoothGatt? = null
    private var cmd: BluetoothGattCharacteristic? = null
    private val incoming = LinkedBlockingQueue<ByteArray>()
    private var leftover = ByteArray(0)
    @Volatile private var ready = false
    var mtu = 23; private set

    val connected get() = ready && gatt != null

    /** Busca la cámara y se suscribe a las respuestas. Bloquea; llamar fuera del hilo principal. */
    fun connect(timeoutMs: Long = 10_000) {
        close()
        val bt = context.getSystemService(BluetoothManager::class.java).adapter ?: throw IOException("sin Bluetooth")
        if (!bt.isEnabled) throw IOException("Bluetooth apagado")
        val device = scan(timeoutMs) ?: throw IOException("no se encontró la cámara JAC-Cam")
        val step = LinkedBlockingQueue<String>()
        gatt = device.connectGatt(context, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
                if (state == BluetoothProfile.STATE_CONNECTED) step.add("conectado")
                else { ready = false; step.add("desconectado") }
            }
            override fun onMtuChanged(g: BluetoothGatt, m: Int, status: Int) { mtu = m; step.add("mtu") }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { step.add("servicios") }
            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { step.add("suscrito") }
            @Deprecated("Android < 13")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) { incoming.add(c.value.clone()) }
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) { incoming.add(value) }
        }, BluetoothDevice.TRANSPORT_LE)
        fun await(what: String) {
            val got = step.poll(10, TimeUnit.SECONDS)
            if (got != what) { close(); throw IOException(if (got == null) "la cámara no respondió ($what)" else "se cortó la conexión ($what)") }
        }
        await("conectado")
        val g = gatt!!
        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        g.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
        g.requestMtu(517); await("mtu")
        // Android guarda la lista de servicios de cada equipo: si cambió el firmware hay que olvidarla
        runCatching { g.javaClass.getMethod("refresh").invoke(g) }
        g.discoverServices(); await("servicios")
        val svc = g.getService(UUID.fromString(SERVICE)) ?: run { close(); throw IOException("la cámara no tiene el servicio") }
        val data = svc.getCharacteristic(UUID.fromString(DATA))
        cmd = svc.getCharacteristic(UUID.fromString(CMD))
        if (data == null || cmd == null) { close(); throw IOException("la cámara tiene otro firmware (faltan características)") }
        g.setCharacteristicNotification(data, true)
        val cccd = data.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
        if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        else @Suppress("DEPRECATION") run { cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(cccd) }
        await("suscrito")
        ready = true
    }

    private fun scan(timeoutMs: Long): BluetoothDevice? {
        val scanner = context.getSystemService(BluetoothManager::class.java).adapter.bluetoothLeScanner ?: return null
        var found: BluetoothDevice? = null
        val done = CountDownLatch(1)
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) { found = r.device; done.countDown() }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid.fromString(SERVICE)).build()
        scanner.startScan(listOf(filter), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
        done.await(timeoutMs, TimeUnit.MILLISECONDS)
        runCatching { scanner.stopScan(cb) }
        return found
    }

    class Reply(val type: Char, val data: ByteArray) { val text get() = String(data) }

    /** Envía un comando ("snap", "crop 100 200 300 150 12", "set size 10", "wifi 0", "status") y espera la respuesta. */
    @Synchronized fun request(command: String): Reply {
        val g = gatt; val c = cmd
        if (!connected || g == null || c == null) throw IOException("sin conexión")
        incoming.clear(); leftover = ByteArray(0)
        val bytes = command.toByteArray()
        val ok = if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0
            else @Suppress("DEPRECATION") run { c.value = bytes; c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; g.writeCharacteristic(c) }
        if (!ok) throw IOException("no se pudo enviar '$command'")
        val deadline = System.currentTimeMillis() + if (command.startsWith("paquete")) 60_000L else if (command.startsWith("snap") || command.startsWith("crop")) 30_000L else 8_000L
        val head = take(5, deadline, command)
        val len = (head[1].toInt() and 255) or ((head[2].toInt() and 255) shl 8) or ((head[3].toInt() and 255) shl 16) or ((head[4].toInt() and 255) shl 24)
        if (len < 0 || len > 8_000_000) throw IOException("respuesta inválida ($len)")
        return Reply(head[0].toInt().toChar(), take(len, deadline, command))
    }

    /** Descarta lo que quedó en camino de una respuesta anterior (tras un error). */
    fun drain() { Thread.sleep(400); incoming.clear(); leftover = ByteArray(0) }

    /** Junta [n] bytes de las notificaciones que van llegando. */
    private fun take(n: Int, deadline: Long, command: String): ByteArray {
        val out = java.io.ByteArrayOutputStream(n)
        out.write(leftover, 0, minOf(n, leftover.size))
        leftover = if (leftover.size > n) leftover.copyOfRange(n, leftover.size) else ByteArray(0)
        while (out.size() < n) {
            val left = deadline - System.currentTimeMillis()
            val p = (if (left > 0) incoming.poll(left, TimeUnit.MILLISECONDS) else null)
                ?: throw IOException("la cámara no respondió a '$command' (${out.size()}/$n bytes)")
            val need = n - out.size()
            out.write(p, 0, minOf(need, p.size))
            if (p.size > need) leftover = p.copyOfRange(need, p.size)
        }
        return out.toByteArray()
    }

    override fun close() {
        ready = false
        runCatching { gatt?.disconnect(); gatt?.close() }; gatt = null; cmd = null
    }

    companion object {
        const val SERVICE = "6a1c0001-5c2e-4a8e-9d1f-0e5f2a7c3b10"
        const val CMD = "6a1c0002-5c2e-4a8e-9d1f-0e5f2a7c3b10"
        const val DATA = "6a1c0003-5c2e-4a8e-9d1f-0e5f2a7c3b10"
    }
}
