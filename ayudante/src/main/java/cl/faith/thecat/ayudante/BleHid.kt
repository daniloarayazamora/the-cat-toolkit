package cl.faith.thecat.ayudante

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.ParcelUuid
import java.util.UUID

/**
 * Teclado + mouse por Bluetooth de bajo consumo (HID sobre GATT, "HOGP"). A diferencia del perfil HID clásico
 * (que Motorola deja apagado), esto solo usa un servidor GATT y anuncios BLE, disponibles en cualquier Android.
 * El otro teléfono lo ve en Ajustes → Bluetooth como un dispositivo de entrada y se vincula tocándolo.
 */
@SuppressLint("MissingPermission")
class BleHid(private val ctx: Context, private val log: (String) -> Unit) : Input {
    private val mgr = ctx.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private var host: BluetoothDevice? = null
    private val notifying = mutableSetOf<UUID>()   // reportes con notificaciones activadas (por instancia)
    private lateinit var kbd: BluetoothGattCharacteristic
    private lateinit var mouse: BluetoothGattCharacteristic

    private fun u(short: Int) = UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", short))
    private val CCCD = u(0x2902)
    private val REPORT_REF = u(0x2908)

    fun start() {
        if (server != null) { advertise(); return }
        server = mgr.openGattServer(ctx, cb)
        // Los servicios se agregan de a uno (cada uno espera onServiceAdded)
        pending.addAll(listOf(deviceInfo(), battery(), hidService()))
        addNext()
    }

    private val pending = ArrayDeque<BluetoothGattService>()
    private fun addNext() {
        val s = pending.removeFirstOrNull() ?: return advertise()
        server?.addService(s)
    }

    private fun deviceInfo() = BluetoothGattService(u(0x180A), BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
        addCharacteristic(BluetoothGattCharacteristic(u(0x2A50), PROPERTY_READ, PERMISSION_READ_ENCRYPTED).apply {
            value = byteArrayOf(0x02, 0x6B, 0x1D, 0x46, 0x02, 0x00, 0x01)   // PnP ID (USB, vendor/product genéricos)
        })
    }

    private fun battery() = BluetoothGattService(u(0x180F), BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
        addCharacteristic(BluetoothGattCharacteristic(u(0x2A19), PROPERTY_READ or PROPERTY_NOTIFY, PERMISSION_READ_ENCRYPTED).apply {
            value = byteArrayOf(100)
            addDescriptor(cccd())
        })
    }

    private fun cccd() = BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED)

    private fun report(id: Int, type: Int, props: Int, perms: Int) = BluetoothGattCharacteristic(u(0x2A4D), props, perms).apply {
        addDescriptor(BluetoothGattDescriptor(REPORT_REF, BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED).apply {
            value = byteArrayOf(id.toByte(), type.toByte())
        })
    }

    private fun hidService() = BluetoothGattService(u(0x1812), BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
        addCharacteristic(BluetoothGattCharacteristic(u(0x2A4A), PROPERTY_READ, PERMISSION_READ_ENCRYPTED).apply {
            value = byteArrayOf(0x11, 0x01, 0x00, 0x02)   // HID 1.11, sin país, normalmente conectable
        })
        addCharacteristic(BluetoothGattCharacteristic(u(0x2A4B), PROPERTY_READ, PERMISSION_READ_ENCRYPTED).apply {
            value = Hid.KEYBOARD + Hid.MOUSE
        })
        addCharacteristic(BluetoothGattCharacteristic(u(0x2A4C), PROPERTY_WRITE_NO_RESPONSE, PERMISSION_WRITE_ENCRYPTED))
        addCharacteristic(BluetoothGattCharacteristic(u(0x2A4E), PROPERTY_READ or PROPERTY_WRITE_NO_RESPONSE,
            PERMISSION_READ_ENCRYPTED or PERMISSION_WRITE_ENCRYPTED).apply { value = byteArrayOf(1) })   // modo reporte
        kbd = report(1, 1, PROPERTY_READ or PROPERTY_NOTIFY, PERMISSION_READ_ENCRYPTED).apply {
            value = ByteArray(8); addDescriptor(cccd())
        }
        mouse = report(2, 1, PROPERTY_READ or PROPERTY_NOTIFY, PERMISSION_READ_ENCRYPTED).apply {
            value = ByteArray(4); addDescriptor(cccd())
        }
        addCharacteristic(kbd)
        addCharacteristic(mouse)
        // Reporte de salida del teclado (luces): el host lo escribe, se ignora
        addCharacteristic(report(1, 2, PROPERTY_READ or PROPERTY_WRITE or PROPERTY_WRITE_NO_RESPONSE,
            PERMISSION_READ_ENCRYPTED or PERMISSION_WRITE_ENCRYPTED).apply { value = ByteArray(1) })
    }

    private val cb = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            log("servicio ${service.uuid.toString().substring(4, 8)} agregado: $status"); addNext()
        }
        override fun onConnectionStateChange(d: BluetoothDevice, status: Int, state: Int) {
            log("BLE ${d.name ?: "?"} ${d.address} " + if (state == BluetoothProfile.STATE_CONNECTED) "CONECTADO" else "desconectado")
            // Otros aparatos ya conectados al Moto (el reloj) también aparecen aquí: el "host" es solo quien
            // activa las notificaciones de los reportes (lo hace el teléfono que se vincula como mouse).
            if (state != BluetoothProfile.STATE_CONNECTED && host == d) { host = null; notifying.clear(); advertise() }
        }
        override fun onCharacteristicReadRequest(d: BluetoothDevice, req: Int, off: Int, c: BluetoothGattCharacteristic) {
            val v = c.value ?: ByteArray(0)
            server?.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, off, if (off < v.size) v.copyOfRange(off, v.size) else ByteArray(0))
        }
        override fun onDescriptorReadRequest(d: BluetoothDevice, req: Int, off: Int, desc: BluetoothGattDescriptor) {
            val v = desc.value ?: byteArrayOf(0, 0)
            server?.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, off, if (off < v.size) v.copyOfRange(off, v.size) else ByteArray(0))
        }
        override fun onCharacteristicWriteRequest(d: BluetoothDevice, req: Int, c: BluetoothGattCharacteristic,
                                                  prep: Boolean, resp: Boolean, off: Int, v: ByteArray?) {
            if (resp) server?.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, off, v)
        }
        override fun onDescriptorWriteRequest(d: BluetoothDevice, req: Int, desc: BluetoothGattDescriptor,
                                              prep: Boolean, resp: Boolean, off: Int, v: ByteArray?) {
            desc.value = v
            if (desc.uuid == CCCD) {
                val on = v != null && v.isNotEmpty() && v[0].toInt() != 0
                val which = when (desc.characteristic) { kbd -> "teclado"; mouse -> "mouse"; else -> "otro" }
                log("notificaciones $which: $on")
                if (on) host = d
            }
            if (resp) server?.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, off, v)
        }
    }

    private val adv = object : AdvertiseCallback() {
        override fun onStartSuccess(s: AdvertiseSettings) = log("anunciando como mouse/teclado BLE (${mgr.adapter.name})")
        override fun onStartFailure(e: Int) = log("no se pudo anunciar: $e")
    }

    private fun advertise() {
        val a = mgr.adapter.bluetoothLeAdvertiser ?: return log("este teléfono no anuncia BLE")
        a.stopAdvertising(adv)
        a.startAdvertising(
            AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH).setConnectable(true).setTimeout(0).build(),
            AdvertiseData.Builder().addServiceUuid(ParcelUuid(u(0x1812))).setIncludeDeviceName(false).build(),
            AdvertiseData.Builder().setIncludeDeviceName(true).build(),
            adv)
    }

    fun stop() { mgr.adapter.bluetoothLeAdvertiser?.stopAdvertising(adv); server?.close(); server = null }

    private fun notify(c: BluetoothGattCharacteristic, data: ByteArray): Boolean {
        val h = host ?: run { log("sin teléfono conectado por BLE"); return false }
        c.value = data
        val r = server?.notifyCharacteristicChanged(h, c, false, data)
        return r == BluetoothGatt.GATT_SUCCESS || r == 0
    }

    override fun mouse(buttons: Int, dx: Int, dy: Int, wheel: Int) =
        notify(mouse, byteArrayOf(buttons.toByte(), dx.toByte(), dy.toByte(), wheel.toByte()))
    override fun keyboard(mod: Int, code: Int) = notify(kbd, byteArrayOf(mod.toByte(), 0, code.toByte(), 0, 0, 0, 0, 0))
}
