package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.util.UUID

/**
 * Enlace en vivo con el Sidekick por Bluetooth (3-dic, pedido del usuario: todo lo relevante en vivo por Bluetooth, internet
 * solo de respaldo). Con el Sidekick cerca el Moto queda conectado y suscrito; el Sidekick empuja su estado (cada 10 s y al
 * cambiar: batería y velocidad del tablero, si lo ve, si anda…) y todos sus avisos, firmados como por Firebase. Mientras
 * esté conectado el Sidekick no usa internet para avisar.
 */
@SuppressLint("MissingPermission")
object SidekickLive {
    private val SERVICE: UUID = UUID.fromString("6a1c0010-5c2e-4a8e-9d1f-0e5f2a7c3b10")
    private val CHAR: UUID = UUID.fromString("6a1c0011-5c2e-4a8e-9d1f-0e5f2a7c3b10")
    private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile var connected = false; private set
    @Volatile private var since = 0L
    @Volatile private var lastMsgAt = 0L
    @Volatile private var lastStatusAt = 0L
    @Volatile private var device: BluetoothDevice? = null
    private val buf = java.io.ByteArrayOutputStream()
    private val ORDER: UUID = UUID.fromString("6a1c0012-5c2e-4a8e-9d1f-0e5f2a7c3b10")
    @Volatile private var mtu = 23
    private val writes = java.util.concurrent.LinkedBlockingQueue<Int>()
    // Para el diagnóstico (10-dic)
    @Volatile private var connectedAt = 0L
    @Volatile private var reconnects = 0
    @Volatile private var statusCount = 0
    @Volatile private var lastOrder: String? = null

    /** Estado del enlace en palabras, para el diagnóstico. */
    fun diag(): String {
        val now = System.currentTimeMillis()
        fun ago(t: Long) = if (t <= 0) "nunca" else ((now - t) / 1000).let { if (it < 120) "hace $it s" else "hace ${it / 60} min" }
        return "enlace en vivo: " + (if (connected) "conectado desde ${ago(connectedAt)}" else if (gatt != null) "conectando (${ago(since)})" else "sin conexión") +
            (if (alive) ", vivo" else ", SIN estado reciente") + "\nestado del Sidekick: ${ago(lastStatusAt)} ($statusCount recibidos)" +
            "\núltimo mensaje cualquiera: ${ago(lastMsgAt)}\nreconexiones por silencio: $reconnects" +
            "\nórdenes por el enlace: " + (if (gatt?.getService(SERVICE)?.getCharacteristic(ORDER) != null) "el Sidekick las acepta" else "el Sidekick no las acepta aún (versión vieja)") +
            (lastOrder?.let { "\núltima orden: $it" } ?: "")
    }

    /**
     * Orden firmada ({"m","s"}) por el mismo enlace (10-dic: antes iba por una segunda conexión aparte, que fallaba con
     * el enlace conectado y la orden se iba por internet, que en el auto no le llega). true = el Sidekick la aceptó.
     */
    fun sendOrder(text: String, what: String): Boolean {
        val g = gatt ?: return false
        if (!connected) return false
        val ch = g.getService(SERVICE)?.getCharacteristic(ORDER) ?: return false
        val bytes = text.toByteArray()
        val size = (mtu - 4).coerceAtLeast(19)
        var i = 0
        val ok = synchronized(writes) {
            var good = true
            while (i < bytes.size && good) {
                val n = minOf(size, bytes.size - i)
                val chunk = ByteArray(n + 1).also { it[0] = if (i + n < bytes.size) 1 else 0; System.arraycopy(bytes, i, it, 1, n) }
                writes.clear()
                val started = if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(ch, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0
                    else @Suppress("DEPRECATION") run { ch.value = chunk; ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; g.writeCharacteristic(ch) }
                good = started && writes.poll(3, java.util.concurrent.TimeUnit.SECONDS) == BluetoothGatt.GATT_SUCCESS
                i += n
            }
            good
        }
        lastOrder = "'$what' " + (if (ok) "aceptada" else "falló") + " a las " + java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        return ok
    }

    /**
     * Hay enlace y llegó el ESTADO hace poco (el Sidekick lo manda cada 10 s). 10-dic: antes valía cualquier mensaje, y
     * si el Sidekick soltaba al Moto (un envío lento) y seguía avisando por internet, el Moto creía el enlace vivo, no
     * volvía a buscarlo y la barrita quedaba en "--" con el verboso sonando.
     */
    val alive get() = connected && System.currentTimeMillis() - maxOf(lastStatusAt, since) < 30_000

    /** Llamado seguido: con el enlace conectado pero sin estado hace 30 s, se reconecta al mismo Sidekick. */
    fun watchdog(c: Context) {
        val d = device ?: return
        if (gatt == null || alive || System.currentTimeMillis() - since < 40_000) return
        runCatching { ensure(c, d) }
    }

    /** Con el Sidekick visto por Bluetooth: conectarse si no lo está (o si el enlace quedó mudo). */
    @Synchronized fun ensure(c: Context, device: BluetoothDevice) {
        val now = System.currentTimeMillis()
        if (gatt != null && (alive || now - since < 20_000)) return
        if (gatt != null) { reconnects++; Events.init(c); Events.add("enlace en vivo con el Sidekick: sin su estado hace 30 s, se reconecta") }
        this.device = device
        close()
        since = now
        val app = c.applicationContext
        gatt = device.connectGatt(app, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
                if (state == BluetoothProfile.STATE_CONNECTED) g.requestMtu(247)
                else { if (connected) { Events.init(app); Events.add("enlace en vivo con el Sidekick: desconectado") }; connected = false; runCatching { g.close() }; if (gatt === g) gatt = null }
            }
            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { if (status == BluetoothGatt.GATT_SUCCESS) this@SidekickLive.mtu = mtu; g.discoverServices() }
            override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) { writes.offer(status) }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                val ch = g.getService(SERVICE)?.getCharacteristic(CHAR) ?: run { close(); return }   // Sidekick sin enlace en vivo (versión vieja)
                g.setCharacteristicNotification(ch, true)
                val d = ch.getDescriptor(CCCD) ?: return
                if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                else @Suppress("DEPRECATION") run { d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(d) }
            }
            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    connected = true; lastMsgAt = System.currentTimeMillis(); connectedAt = lastMsgAt
                    Events.init(app); Events.add("enlace en vivo con el Sidekick: conectado")
                }
            }
            @Deprecated("Android < 13")
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) { @Suppress("DEPRECATION") chunk(app, ch.value) }
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) { chunk(app, value) }
        }, BluetoothDevice.TRANSPORT_LE)
    }

    /** Trozos: 1 byte (1 = sigue, 0 = último) + datos; el mensaje completo es {"m":…, "s":…} firmado. */
    private fun chunk(c: Context, v: ByteArray) {
        if (v.isEmpty()) return
        lastMsgAt = System.currentTimeMillis()
        val text: String
        synchronized(buf) {
            buf.write(v, 1, v.size - 1)
            if (v[0].toInt() != 0) return
            text = buf.toString(); buf.reset()
        }
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return
        val j = Fcm.unpack(mapOf("m" to o.optString("m"), "s" to o.optString("s"))) ?: return   // firma u hora inválida
        if (j.optString("t") == "vivo") {
            lastStatusAt = System.currentTimeMillis(); statusCount++
            val b = android.util.Base64.decode(j.optString("b"), android.util.Base64.DEFAULT)
            runCatching { CarPhoneWatch.onStatus(c, b, System.currentTimeMillis()) }
        } else runCatching { Vigilancia.onMessage(c, j) }
    }

    @Synchronized fun close() { connected = false; runCatching { gatt?.disconnect(); gatt?.close() }; gatt = null; synchronized(buf) { buf.reset() } }
}
