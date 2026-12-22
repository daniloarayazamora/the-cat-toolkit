package cl.faith.thecat.ayudante

import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager

/**
 * Modo estacionado (4-dic, pedido del usuario: no tener prendido más de lo necesario). Con el auto quieto, sin enchufe,
 * sin el Moto conectado y sin órdenes recientes: cámara cerrada y Bluetooth apagado. Despierta con movimiento, con una
 * orden (llega por Firebase, por los datos, que nunca se apagan), al enchufarlo o al pedir una foto.
 *
 * Wi-Fi: si lleva 10 min prendido sin conectarse a nada, se apaga (busca redes todo el viaje); se vuelve a prender al
 * detenerse después de moverse (llegar a la casa), con una orden o al enchufarlo. Conectado nunca se apaga (adb por
 * Wi-Fi en la casa).
 *
 * Para no quedar sin poder darle órdenes: los datos móviles no se tocan (Android no deja, y por ahí llegan las
 * órdenes), en modo robo no se ahorra nada, y cualquier orden despierta todo por 10 min.
 */
class Ahorro(private val ctx: Context, private val log: (String) -> Unit) {
    private val bt = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    private val wifi = ctx.getApplicationContext().getSystemService(WifiManager::class.java)
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private val prefs = ctx.getSharedPreferences("ahorro", 0)

    @Volatile var parked = false; private set
    @Volatile private var wokeAt = System.currentTimeMillis()
    @Volatile private var linkedAt = System.currentTimeMillis()
    private var wifiIdleSince = 0L

    @Volatile private var forcedUntil = 0L
    /** Prueba (orden "estacionar <min>"): estacionado ya, aunque esté enchufado; una orden lo despierta igual. */
    fun forcePark(min: Int) {
        forcedUntil = System.currentTimeMillis() + min * 60_000L
        parked = true; log("ahorro: estacionado a la fuerza por $min min (prueba)")
    }

    /**
     * Hibernar (22-dic, pedido del usuario: "para una emergencia, apagar el Sidekick desde internet"; Android no deja
     * apagarlo): Bluetooth, Wi-Fi, cámara, GPS, sensores y voz apagados; solo quedan los datos móviles para recibir
     * órdenes. No despierta con movimiento ni con otras órdenes: solo con la orden "despertar" o al enchufarlo.
     * Queda guardado: sigue hibernado aunque se reinicie.
     */
    val hibernado get() = prefs.getBoolean("hibernado", false)
    fun hibernar() {
        prefs.edit().putBoolean("hibernado", true).apply()
        parked = true; btOff()
        @Suppress("DEPRECATION") runCatching { wifi?.setWifiEnabled(false) }
        log("ahorro: HIBERNADO (solo datos móviles; despierta con la orden despertar o al enchufarlo)")
    }
    fun despertar(why: String) {
        if (!hibernado) return
        prefs.edit().putBoolean("hibernado", false).apply()
        log("ahorro: sale de la hibernación ($why)")
        wokeAt = 0L; wake(why)
        wifiOn(why)
    }

    /** Orden, foto pedida, alarma: todo despierto por 10 min. */
    fun wake(why: String) {
        if (hibernado) return
        wokeAt = System.currentTimeMillis(); forcedUntil = 0L
        if (parked) { parked = false; log("ahorro: despierto ($why)"); btOn() }
        if (prefs.getBoolean("wifi_apagado", false)) wifiOn(why)
    }

    /** Cada ~15 s desde la pantalla. */
    fun tick(motionAt: Long, plugged: Boolean, linked: Boolean, recording: Boolean, robbery: Boolean) {
        val now = System.currentTimeMillis()
        if (hibernado) { if (plugged) despertar("enchufado") else { parked = true; btOff(); return } }
        if (now < forcedUntil) return
        if (linked) linkedAt = now
        if (plugged || robbery || recording) wokeAt = maxOf(wokeAt, now - 9 * 60_000L)   // nada de ahorro mientras tanto
        val still = now - motionAt > 15 * 60_000L
        val shouldPark = still && !plugged && !robbery && !recording && !linked &&
            now - wokeAt > 10 * 60_000L && now - linkedAt > 15 * 60_000L
        // 22-dic: estacionado ya no apaga el Bluetooth: queda solo el escaneo filtrado de la sonda CAN (en el chip, casi
        // no gasta) para que el Sidekick tome su lugar sin el Moto; el servidor de la cámara del tablero sí se cierra.
        // Hibernado sí lo apaga.
        if (shouldPark && !parked) {
            parked = true
            log("ahorro: estacionado (cámara cerrada; Bluetooth solo para escuchar la sonda)")
        } else if (!shouldPark && parked) {
            parked = false
            log("ahorro: despierto (" + when { !still -> "movimiento"; plugged -> "enchufado"; robbery -> "modo robo"; else -> "actividad" } + ")")
            btOn()
        }
        tickWifi(now, motionAt, plugged)
    }

    private fun tickWifi(now: Long, motionAt: Long, plugged: Boolean) {
        val off = prefs.getBoolean("wifi_apagado", false)
        if (off) {
            val offAt = prefs.getLong("wifi_apagado_ms", 0L)
            // Se detuvo después de moverse (llegó a algún lado, quizás la casa), o lo enchufaron
            if (plugged) wifiOn("enchufado")
            else if (motionAt > offAt && now - motionAt in 2 * 60_000L..30 * 60_000L) wifiOn("se detuvo")
            return
        }
        if (wifi?.isWifiEnabled != true || plugged) { wifiIdleSince = 0L; return }
        if (wifiConnected()) { wifiIdleSince = 0L; return }
        if (wifiIdleSince == 0L) wifiIdleSince = now
        if (now - wifiIdleSince > 10 * 60_000L && now - wokeAt > 10 * 60_000L) {
            @Suppress("DEPRECATION")
            val ok = runCatching { wifi.setWifiEnabled(false) }.getOrDefault(false)
            if (ok) { prefs.edit().putBoolean("wifi_apagado", true).putLong("wifi_apagado_ms", now).apply(); log("ahorro: Wi-Fi apagado (10 min sin red)") }
            wifiIdleSince = 0L
        }
    }

    private fun wifiOn(why: String) {
        @Suppress("DEPRECATION")
        val ok = runCatching { wifi?.setWifiEnabled(true) }.getOrNull() == true
        prefs.edit().putBoolean("wifi_apagado", false).apply()
        log("ahorro: Wi-Fi prendido ($why)" + if (ok) "" else " — no respondió")
    }

    private fun wifiConnected(): Boolean = runCatching {
        cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }.getOrDefault(true)

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun btOff() { if (bt?.isEnabled == true) runCatching { bt?.disable() }.onFailure { log("ahorro: no pude apagar el Bluetooth ($it)") } }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun btOn() { if (bt?.isEnabled == false) runCatching { bt?.enable() }.onFailure { log("ahorro: no pude prender el Bluetooth ($it)") } }

    /** Hay Wi-Fi u otra red sin cobro: para lo que puede esperar (informes, actualizaciones). */
    fun unmetered(): Boolean = runCatching { !cm.isActiveNetworkMetered }.getOrDefault(false)

    /**
     * Sin datos móviles para las apps de Google que no hacen falta (Play Store y sus actualizaciones, YouTube, Chrome…):
     * las actualizaciones grandes esperan al Wi-Fi. Google Play services queda libre (por ahí llegan las órdenes). Las
     * demás apps de fábrica nunca se han abierto (están detenidas): no gastan, no se tocan. Reversible desde el PC.
     */
    fun trimApps() {
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java) ?: return
        if (!dpm.isDeviceOwnerApp(ctx.packageName)) return
        val admin = ComponentName(ctx, Admin::class.java)
        val noData = listOf("com.android.vending", "com.google.android.youtube", "com.android.chrome", "com.google.android.apps.photos",
            "com.google.android.gm", "com.google.android.apps.maps", "com.google.android.apps.youtube.music", "com.google.android.videos",
            "com.google.android.apps.docs", "com.google.android.googlequicksearchbox", "com.zhiliaoapp.musically", "com.linkedin.android",
            "com.amazon.mp3", "com.google.android.apps.fitness", "com.google.android.apps.magazines", "com.google.android.apps.chromecast.app")
        val left = dpm.setMeteredDataDisabledPackages(admin, noData)
        log("ahorro: sin datos móviles ${noData.size - left.size} apps" + if (left.isEmpty()) "" else " (no se pudo: ${left.size})")
    }
}
