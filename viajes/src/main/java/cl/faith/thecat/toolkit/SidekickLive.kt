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
        if (gatt != null) { Events.init(c); Events.add("enlace en vivo con el Sidekick: sin su estado hace 30 s, se reconecta") }
        this.device = device
        close()
        since = now
        val app = c.applicationContext
        gatt = device.connectGatt(app, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
                if (state == BluetoothProfile.STATE_CONNECTED) g.requestMtu(247)
                else { if (connected) { Events.init(app); Events.add("enlace en vivo con el Sidekick: desconectado") }; connected = false; runCatching { g.close() }; if (gatt === g) gatt = null }
            }
            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { g.discoverServices() }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                val ch = g.getService(SERVICE)?.getCharacteristic(CHAR) ?: run { close(); return }   // Sidekick sin enlace en vivo (versión vieja)
                g.setCharacteristicNotification(ch, true)
                val d = ch.getDescriptor(CCCD) ?: return
                if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                else @Suppress("DEPRECATION") run { d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(d) }
            }
            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    connected = true; lastMsgAt = System.currentTimeMillis()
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
            lastStatusAt = System.currentTimeMillis()
            val b = android.util.Base64.decode(j.optString("b"), android.util.Base64.DEFAULT)
            runCatching { CarPhoneWatch.onStatus(c, b, System.currentTimeMillis()) }
        } else runCatching { Vigilancia.onMessage(c, j) }
    }

    @Synchronized fun close() { connected = false; runCatching { gatt?.disconnect(); gatt?.close() }; gatt = null; synchronized(buf) { buf.reset() } }
}
