package cl.faith.thecat.ayudante

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import java.util.concurrent.Executors

/**
 * El teléfono se presenta como teclado + mouse Bluetooth (perfil HID) ante otro teléfono, y opcionalmente
 * como pantalla táctil (toques en posición absoluta). Todo se maneja por adb desde el PC.
 */
@SuppressLint("MissingPermission")
class Hid(private val ctx: Context, private val log: (String) -> Unit) : Input {
    private val adapter: BluetoothAdapter = ctx.getSystemService(BluetoothManager::class.java).adapter
    private val exec = Executors.newSingleThreadExecutor()
    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private var mode = "mouse"

    fun start(m: String = mode) {
        mode = m
        val p = hid
        if (p != null) { p.unregisterApp(); register(p); return }
        adapter.getProfileProxy(ctx, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                (proxy as BluetoothHidDevice).also { hid = it; register(it) }
            }
            override fun onServiceDisconnected(profile: Int) { hid = null; log("HID desconectado del sistema") }
        }, BluetoothProfile.HID_DEVICE)
    }

    private fun register(p: BluetoothHidDevice) {
        val desc = when (mode) { "toque" -> KEYBOARD + TOUCH; "todo" -> KEYBOARD + MOUSE + TOUCH; else -> KEYBOARD + MOUSE }
        val sdp = BluetoothHidDeviceAppSdpSettings("The Cat Sidekick", "Teclado y mouse", "The Cat",
            BluetoothHidDevice.SUBCLASS1_COMBO, desc)
        val ok = p.registerApp(sdp, null, null, exec, object : BluetoothHidDevice.Callback() {
            override fun onAppStatusChanged(d: BluetoothDevice?, registered: Boolean) {
                log("HID registrada=$registered modo=$mode ${d?.let { "${it.name} ${it.address}" } ?: ""}")
                if (registered && d != null) host = d
            }
            override fun onConnectionStateChanged(d: BluetoothDevice, state: Int) {
                log("HID ${d.name} ${d.address} " + when (state) {
                    BluetoothProfile.STATE_CONNECTED -> "CONECTADO"; BluetoothProfile.STATE_CONNECTING -> "conectando"
                    BluetoothProfile.STATE_DISCONNECTED -> "desconectado"; else -> "estado $state" })
                if (state == BluetoothProfile.STATE_CONNECTED) host = d
                else if (state == BluetoothProfile.STATE_DISCONNECTED && host == d) host = null
            }
            override fun onGetReport(d: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
                p.replyReport(d, type, id, ByteArray(when (id.toInt()) { 1 -> 8; 2 -> 4; else -> 5 }))
            }
        })
        log("registrando HID ($mode): $ok")
    }

    // --- Vinculación ---
    private val found = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
                    log("visto: ${d.name ?: "?"} ${d.address} clase=${d.bluetoothClass?.majorDeviceClass}")
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    log("vínculo ${d?.name} ${d?.address}: ${i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)} (12 = vinculado)")
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> log("búsqueda terminada")
            }
        }
    }
    init {
        ctx.registerReceiver(found, IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND); addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }, Context.RECEIVER_EXPORTED)
    }

    fun scan() { adapter.cancelDiscovery(); log("buscando: ${adapter.startDiscovery()}") }
    fun bonded() = adapter.bondedDevices.forEach { log("vinculado: ${it.name} ${it.address}") }
    fun pair(mac: String) { adapter.cancelDiscovery(); log("vincular $mac: ${adapter.getRemoteDevice(mac).createBond()}") }
    fun connect(mac: String) { log("conectar $mac: ${hid?.connect(adapter.getRemoteDevice(mac))}") }
    fun disconnect() { host?.let { log("desconectar: ${hid?.disconnect(it)}") } }

    // --- Reportes ---
    private fun send(id: Int, data: ByteArray): Boolean {
        val h = host ?: run { log("sin teléfono conectado"); return false }
        return hid?.sendReport(h, id, data) == true
    }
    private fun pause(ms: Long) = Thread.sleep(ms)

    override fun mouse(buttons: Int, dx: Int, dy: Int, wheel: Int) =
        send(2, byteArrayOf(buttons.toByte(), dx.toByte(), dy.toByte(), wheel.toByte()))
    override fun keyboard(mod: Int, code: Int) = send(1, byteArrayOf(mod.toByte(), 0, code.toByte(), 0, 0, 0, 0, 0))

    /** Toque en posición absoluta: x e y como fracción de la pantalla (0..1). Requiere modo "toque" o "todo". */
    fun tap(x: Double, y: Double, holdMs: Long = 70) { touch(x, y, true); pause(holdMs); touch(x, y, false) }
    private fun touch(x: Double, y: Double, down: Boolean) {
        val X = (x.coerceIn(0.0, 1.0) * 32767).toInt(); val Y = (y.coerceIn(0.0, 1.0) * 32767).toInt()
        send(3, byteArrayOf((if (down) 3 else 2).toByte(), X.toByte(), (X shr 8).toByte(), Y.toByte(), (Y shr 8).toByte()))
        if (!down) { pause(20); send(3, byteArrayOf(0, X.toByte(), (X shr 8).toByte(), Y.toByte(), (Y shr 8).toByte())) }
    }

    companion object {
        private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
        val KEYBOARD = b(
            0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, 0x01,
            0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
            0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
            0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
            0xC0)
        val MOUSE = b(
            0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, 0x02, 0x09, 0x01, 0xA1, 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01, 0x95, 0x03, 0x75, 0x01, 0x81, 0x02,
            0x95, 0x01, 0x75, 0x05, 0x81, 0x03,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x03, 0x81, 0x06,
            0xC0, 0xC0)
        val TOUCH = b(
            0x05, 0x0D, 0x09, 0x04, 0xA1, 0x01, 0x85, 0x03, 0x09, 0x22, 0xA1, 0x02,
            0x09, 0x42, 0x09, 0x32, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x02, 0x81, 0x02,
            0x95, 0x06, 0x81, 0x03,
            0x05, 0x01, 0x09, 0x30, 0x15, 0x00, 0x26, 0xFF, 0x7F, 0x75, 0x10, 0x95, 0x01, 0x81, 0x02,
            0x09, 0x31, 0x81, 0x02,
            0xC0, 0xC0)
    }
}
