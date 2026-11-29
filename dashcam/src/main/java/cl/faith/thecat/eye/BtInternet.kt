package cl.faith.thecat.eye

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.net.ConnectivityManager

/**
 * Reconecta el "internet por Bluetooth" (perfil PAN) con el celular personal.
 * Android 9 no lo reconecta solo después de reiniciar; la función connect() del perfil PAN
 * no es pública, así que se llama por reflexión. Si falla, no pasa nada: queda la conexión manual.
 */
@SuppressLint("MissingPermission")
class BtInternet(private val context: Context, private val log: (String) -> Unit) {
    private var pan: BluetoothProfile? = null
    private val prefs = context.getSharedPreferences("abrp", Context.MODE_PRIVATE)

    fun start() {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) { pan = proxy }
            override fun onServiceDisconnected(profile: Int) { pan = null }
        }, PAN)
    }

    fun hasInternet(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return cm.activeNetworkInfo?.isConnected == true
    }

    /** Llamar cada cierto tiempo: si no hay internet, intenta conectar con el celular. */
    fun ensure() {
        val p = pan ?: return
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        if (!adapter.isEnabled) return
        val connected = p.connectedDevices
        if (connected.isNotEmpty()) {
            // Recordar el celular que comparte internet, para preferirlo después
            prefs.edit().putString("pan_device", connected.first().address).apply()
            return
        }
        if (hasInternet()) return
        val remembered = prefs.getString("pan_device", null)
        val candidates = adapter.bondedDevices
            .filter { it.address == remembered || it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE }
            .sortedWith(compareByDescending<BluetoothDevice> { it.address == remembered }.thenBy { it.address })
        if (candidates.isEmpty()) return
        // Primero el celular recordado (2 intentos); si no responde, se prueban los demás teléfonos por turno
        val target = candidates[(attempt / 2) % candidates.size]
        attempt++
        val ok = runCatching {
            p.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(p, target) as Boolean
        }.getOrElse { log("Bluetooth: no se pudo pedir conexión (${it.cause?.message ?: it.message})"); false }
        log("Bluetooth: pidiendo internet a ${target.name} → ${if (ok) "solicitado" else "rechazado"}")
    }

    private var attempt = 0

    fun stop() {
        pan?.let { BluetoothAdapter.getDefaultAdapter()?.closeProfileProxy(PAN, it) }
    }

    companion object {
        const val PAN = 5 // BluetoothProfile.PAN (constante oculta)
    }
}
