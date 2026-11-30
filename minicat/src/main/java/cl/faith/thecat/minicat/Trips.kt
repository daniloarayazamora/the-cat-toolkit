package cl.faith.thecat.minicat

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.cos
import kotlin.math.hypot

/** Un viaje en vehículo visto por este teléfono. */
data class Trip(val startMs: Long, val endMs: Long, val km: Double, val startLat: Double, val startLon: Double,
                val endLat: Double, val endLon: Double)

/**
 * Lógica pura (probada): qué viajes se mandan al Moto. Solo los que terminan en la casa (el cargador respondió poco
 * después de llegar) y los anteriores encadenados con él (el auto queda donde se estacionó: cada viaje empieza a
 * menos de [CHAIN_M] de donde terminó el anterior, con menos de [CHAIN_GAP_MS] entremedio). Un viaje en bus o en otro
 * auto que no vuelve a la casa no entra.
 */
object TripChain {
    const val CHAIN_M = 400.0
    const val CHAIN_GAP_MS = 14 * 3_600_000L
    const val MIN_KM = 0.8

    fun meters(la1: Double, lo1: Double, la2: Double, lo2: Double) =
        hypot((la1 - la2) * 111_000, (lo1 - lo2) * 111_000 * cos(Math.toRadians(la1)))

    /** Viajes a enviar: el último (que terminó en casa) y su cadena hacia atrás, del más antiguo al más nuevo. */
    fun toSend(trips: List<Trip>, homeTrip: Trip): List<Trip> {
        val sorted = trips.filter { it.endMs <= homeTrip.endMs && it.km >= MIN_KM }.sortedBy { it.endMs }
        val out = ArrayList<Trip>()
        var cur = homeTrip
        out += cur
        for (t in sorted.reversed()) {
            if (t.startMs >= cur.startMs) continue
            if (cur.startMs - t.endMs > CHAIN_GAP_MS) break
            if (meters(t.endLat, t.endLon, cur.startLat, cur.startLon) > CHAIN_M) break
            out += t; cur = t
        }
        return out.reversed()
    }
}

/**
 * Registra los viajes en vehículo de este teléfono (pedido del usuario, 30-nov: estimar con cuánto llega el auto aunque
 * nadie lea el tablero). El reconocimiento de actividad de Android avisa al subir y bajar de un vehículo; mientras tanto
 * el GPS suma los km. Al terminar en la casa, el viaje (y los encadenados) se manda firmado al Moto por el Wi-Fi.
 * Es aproximado: el Moto lo guarda como viaje estimado y la primera lectura del tablero lo corrige.
 */
@SuppressLint("MissingPermission")
object Trips {
    private const val PREFS = "viajes"
    private var callback: LocationCallback? = null

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun enabled(c: Context) = prefs(c).getBoolean("activo", false)

    /** Quién usa este teléfono (para que el Moto sepa de quién es el viaje). */
    fun driver(c: Context): String? = prefs(c).getString("nombre", null)
    fun setDriver(c: Context, name: String) = prefs(c).edit().putString("nombre", name.trim().take(30)).apply()

    /** Nombre del teléfono en Ajustes (p. ej. "Galaxy A54 de Sofía"), para proponerlo. */
    fun deviceName(c: Context): String? = runCatching {
        android.provider.Settings.Global.getString(c.contentResolver, "device_name")
    }.getOrNull()?.let { n -> Regex("""\bde\s+(\p{L}+)""").find(n)?.groupValues?.get(1) ?: n }

    fun permissions(): Array<String> = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 29) add(Manifest.permission.ACTIVITY_RECOGNITION)
    }.toTypedArray()

    fun hasPermissions(c: Context) = permissions().all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED } &&
        (Build.VERSION.SDK_INT < 29 || c.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED)

    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("activo", on).apply()
        if (on) watch(c) else stopWatching(c)
    }

    private fun pending(c: Context) = PendingIntent.getBroadcast(c, 7, Intent(c, TripReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)

    /** Pide los avisos de subir/bajar de un vehículo (sobreviven mientras la app esté instalada; se renuevan al arrancar). */
    fun watch(c: Context) {
        if (!enabled(c) || !hasPermissions(c)) return
        val ts = listOf(ActivityTransition.ACTIVITY_TRANSITION_ENTER, ActivityTransition.ACTIVITY_TRANSITION_EXIT).map {
            ActivityTransition.Builder().setActivityType(DetectedActivity.IN_VEHICLE).setActivityTransition(it).build()
        }
        runCatching { ActivityRecognition.getClient(c).requestActivityTransitionUpdates(ActivityTransitionRequest(ts), pending(c)) }
    }

    private fun stopWatching(c: Context) {
        runCatching { ActivityRecognition.getClient(c).removeActivityTransitionUpdates(pending(c)) }
        stopGps(c)
    }

    fun onTransition(c: Context, enter: Boolean, atMs: Long) {
        if (enter) startGps(c, atMs) else finish(c, atMs)
    }

    private fun startGps(c: Context, atMs: Long) {
        val p = prefs(c)
        if (p.getLong("ini", 0L) == 0L) p.edit().putLong("ini", atMs).putFloat("km", 0f).remove("la0").remove("lo0").remove("la").remove("lo").apply()
        if (callback != null) return
        val cb = object : LocationCallback() {
            override fun onLocationResult(r: LocationResult) { r.locations.forEach { l -> if (l.accuracy <= 40) point(c, l.latitude, l.longitude) } }
        }
        callback = cb
        runCatching {
            LocationServices.getFusedLocationProviderClient(c).requestLocationUpdates(
                LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5_000).setMinUpdateDistanceMeters(20f).build(), cb, Looper.getMainLooper())
        }
    }

    private fun stopGps(c: Context) {
        callback?.let { runCatching { LocationServices.getFusedLocationProviderClient(c).removeLocationUpdates(it) } }
        callback = null
    }

    private fun point(c: Context, la: Double, lo: Double) {
        val p = prefs(c)
        val e = p.edit()
        if (!p.contains("la0")) e.putString("la0", la.toString()).putString("lo0", lo.toString())
        val pla = p.getString("la", null)?.toDouble(); val plo = p.getString("lo", null)?.toDouble()
        if (pla != null && plo != null) {
            val d = TripChain.meters(pla, plo, la, lo)
            if (d < 3_000) e.putFloat("km", p.getFloat("km", 0f) + (d / 1000).toFloat())   // un salto enorme es un error del GPS
        }
        e.putString("la", la.toString()).putString("lo", lo.toString()).apply()
    }

    /** Bajó del vehículo: el viaje queda guardado; si al rato responde el cargador (está en casa), se manda al Moto. */
    private fun finish(c: Context, atMs: Long) {
        stopGps(c)
        val p = prefs(c)
        val ini = p.getLong("ini", 0L)
        val la0 = p.getString("la0", null)?.toDouble(); val lo0 = p.getString("lo0", null)?.toDouble()
        val la = p.getString("la", null)?.toDouble(); val lo = p.getString("lo", null)?.toDouble()
        val km = p.getFloat("km", 0f).toDouble()
        p.edit().putLong("ini", 0L).apply()
        if (ini == 0L || la0 == null || lo0 == null || la == null || lo == null || km < TripChain.MIN_KM) return
        val t = Trip(ini, atMs, km, la0, lo0, la, lo)
        val all = saved(c).filter { atMs - it.endMs < 2 * TripChain.CHAIN_GAP_MS } + t
        save(c, all)
        p.edit().putLong("esperando_casa", atMs).apply()
        Mini.log(c, "viaje en vehículo: %.1f km".fmt(km))
    }

    /** Lo llama Mini al leer el cargador: si un viaje terminó hace poco y ahora se ve el cargador, se llegó a la casa. */
    fun onChargerSeen(c: Context, nowMs: Long) {
        val p = prefs(c)
        val end = p.getLong("esperando_casa", 0L)
        if (end == 0L) return
        if (nowMs - end > 30 * 60_000L) { p.edit().putLong("esperando_casa", 0L).apply(); return }   // no terminó en la casa
        val trips = saved(c)
        val home = trips.lastOrNull { it.endMs == end } ?: return
        val send = TripChain.toSend(trips, home).filter { it.startMs > p.getLong("enviado_hasta", 0L) }
        p.edit().putLong("esperando_casa", 0L).putLong("enviado_hasta", home.startMs)
            .putString("por_enviar", JSONArray(send.map { json(it) }).toString()).putInt("envios", 0).apply()
        resend(c)
    }

    /** Se manda cada vez que se lee el cargador (cada 30 s), hasta 10 veces: el Moto descarta los repetidos. */
    fun resend(c: Context) {
        val p = prefs(c)
        val n = p.getInt("envios", 99)
        if (n >= 10) return
        val a = JSONArray(p.getString("por_enviar", "[]"))
        if (a.length() == 0) return
        p.edit().putInt("envios", n + 1).apply()
        for (i in 0 until a.length()) {
            val t = a.getJSONObject(i)
            // El nombre va en Base64 (puede tener espacios o tildes) y entra en la firma
            val who = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString((driver(c) ?: "").toByteArray())
            val body = "minicat-viaje %d %d %.2f".fmt(t.getLong("ini"), t.getLong("fin"), t.getDouble("km")).replace(',', '.') +
                (if (who.isNotEmpty()) " $who" else "")
            Mini.broadcastToMoto(c, body + " " + ShareCrypto.sign(body))
        }
    }

    private fun json(t: Trip) = JSONObject().put("ini", t.startMs).put("fin", t.endMs).put("km", t.km)
        .put("la0", t.startLat).put("lo0", t.startLon).put("la", t.endLat).put("lo", t.endLon)

    private fun saved(c: Context): List<Trip> = runCatching {
        val a = JSONArray(prefs(c).getString("lista", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            Trip(it.getLong("ini"), it.getLong("fin"), it.getDouble("km"), it.getDouble("la0"), it.getDouble("lo0"), it.getDouble("la"), it.getDouble("lo"))
        }
    }.getOrDefault(emptyList())

    private fun save(c: Context, l: List<Trip>) = prefs(c).edit().putString("lista", JSONArray(l.map { json(it) }).toString()).apply()

    fun lastTrips(c: Context, n: Int = 3) = saved(c).takeLast(n).reversed()
}

/** Avisos de subir/bajar de un vehículo (reconocimiento de actividad). */
class TripReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (!ActivityTransitionResult.hasResult(i)) return
        val r = ActivityTransitionResult.extractResult(i) ?: return
        for (e in r.transitionEvents) if (e.activityType == DetectedActivity.IN_VEHICLE) {
            val ms = System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtimeNanos() - e.elapsedRealTimeNanos) / 1_000_000
            Trips.onTransition(c.applicationContext, e.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER, ms)
        }
    }
}
