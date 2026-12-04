package cl.faith.thecat.ayudante

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Enlace en vivo con el Moto por Bluetooth (3-dic, pedido del usuario: todo lo relevante en vivo por Bluetooth y por
 * internet solo si no hay conexión). Servicio GATT propio (aparte del de la cámara JAC-Cam): el Moto se conecta y se
 * suscribe; el Sidekick le empuja mensajes firmados (los mismos de Firebase) en trozos: 1 byte (1 = sigue, 0 = último)
 * + datos. [connected] dice si hay un Moto suscrito: entonces no hace falta internet.
 */
@SuppressLint("MissingPermission")
class LiveLink(private val ctx: Context, private val log: (String) -> Unit) {
    private val mgr = ctx.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private var ch: BluetoothGattCharacteristic? = null
    private val subs = java.util.concurrent.ConcurrentHashMap<String, BluetoothDevice>()
    private val mtu = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val sent = Semaphore(0)
    private val sendLock = Any()

    val connected get() = subs.isNotEmpty()

    /** Llamar seguido: abre el servidor (o lo rearma si el Bluetooth se apagó). */
    fun ensure() {
        val ad = mgr.adapter ?: return
        if (!ad.isEnabled) { if (server != null) { runCatching { server?.close() }; server = null; subs.clear() }; return }
        if (server != null) return
        val s = mgr.openGattServer(ctx, cb) ?: return
        val c = BluetoothGattCharacteristic(CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ)
        c.addDescriptor(BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        val svc = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply { addCharacteristic(c) }
        s.addService(svc)
        server = s; ch = c
        log("enlace en vivo: listo")
    }

    private val cb = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(d: BluetoothDevice, status: Int, state: Int) {
            if (state != BluetoothProfile.STATE_CONNECTED && subs.remove(d.address) != null) log("enlace en vivo: el Moto se desconectó")
        }
        override fun onMtuChanged(d: BluetoothDevice, m: Int) { mtu[d.address] = m }
        override fun onDescriptorWriteRequest(d: BluetoothDevice, req: Int, desc: BluetoothGattDescriptor, prepared: Boolean,
                                              needRsp: Boolean, offset: Int, value: ByteArray) {
            if (desc.uuid == CCCD) {
                if (value.isNotEmpty() && value[0].toInt() != 0) { if (subs.put(d.address, d) == null) log("enlace en vivo: Moto conectado") }
                else subs.remove(d.address)
            }
            if (needRsp) server?.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, 0, null)
        }
        override fun onDescriptorReadRequest(d: BluetoothDevice, req: Int, offset: Int, desc: BluetoothGattDescriptor) {
            server?.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, 0,
                if (subs.containsKey(d.address)) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
        }
        override fun onCharacteristicReadRequest(d: BluetoothDevice, req: Int, offset: Int, c: BluetoothGattCharacteristic) {
            server?.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, 0, ByteArray(0))
        }
        override fun onNotificationSent(d: BluetoothDevice, status: Int) { sent.release() }
    }

    /** Manda un mensaje firmado (Fcm.pack) a los Motos suscritos; true si salió al menos a uno. */
    fun send(msg: Map<String, String>): Boolean {
        val s = server ?: return false; val c = ch ?: return false
        if (subs.isEmpty()) return false
        val bytes = JSONObject(msg).toString().toByteArray()
        var ok = false
        synchronized(sendLock) {
            for (d in subs.values) {
                val size = ((mtu[d.address] ?: 23) - 4).coerceAtLeast(19)
                var i = 0; var good = true
                while (i < bytes.size && good) {
                    val n = minOf(size, bytes.size - i)
                    val chunk = ByteArray(n + 1).also { it[0] = if (i + n < bytes.size) 1 else 0; System.arraycopy(bytes, i, it, 1, n) }
                    sent.drainPermits()
                    good = if (android.os.Build.VERSION.SDK_INT >= 33) s.notifyCharacteristicChanged(d, c, false, chunk) == 0
                        else @Suppress("DEPRECATION") run { c.value = chunk; s.notifyCharacteristicChanged(d, c, false) }
                    if (good) good = sent.tryAcquire(2, TimeUnit.SECONDS)
                    i += n
                }
                if (good) ok = true else { subs.remove(d.address); log("enlace en vivo: no llegó al Moto, se suelta") }
            }
        }
        return ok
    }

    fun stop() { runCatching { server?.close() }; server = null; subs.clear() }

    companion object {
        val SERVICE: UUID = UUID.fromString("6a1c0010-5c2e-4a8e-9d1f-0e5f2a7c3b10")
        val CHAR: UUID = UUID.fromString("6a1c0011-5c2e-4a8e-9d1f-0e5f2a7c3b10")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
