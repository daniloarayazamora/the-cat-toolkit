package cl.faith.thecat.toolkit

import kotlin.math.abs
import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * Configuración de cada usuario, en el teléfono (prefs "config"; los datos del cargador siguen en prefs "cargador").
 * La llena el asistente ([WizardActivity]). Si quien compila puso valores en local.properties, sirven de valor
 * inicial (BuildConfig) y el asistente aparece ya completado.
 *
 * Al actualizar una instalación que ya funcionaba (el cargador configurado), [migrate] copia todo a las prefs y da
 * el asistente por hecho: no hay que volver a configurar nada.
 */
object Config {
    private const val VERSION = 1

    /** Perfil del auto: lo que cambia la física y las estimaciones. */
    data class Car(val name: String, val model: String, val batteryKwh: Double, val massKg: Double, val cdA: Double, val crr: Double)

    /** Modelos con valores conocidos; "otro" deja escribirlos. */
    val PRESETS = listOf(
        // cdA 0,65 (12-dic): ajustado con las mesetas de velocidad en la bajada de la Ruta 68 tras el desvío a Viña
        // (114-120 km/h estables al 4,7 % según el mapa de alturas; el usuario puso neutro un par de veces); con 0,72
        // la física daba ~108. Con 0,65 da ~135 km/h al 6 %, como los ~130 que ha visto en bajadas pronunciadas
        Car("", "JAC e-JS1", 31.4, 1070.0, 0.65, 0.011),
    )
    val CUSTOM = Car("", "Otro", 40.0, 1400.0, 0.70, 0.011)

    fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("config", Context.MODE_PRIVATE)
    private fun charger(c: Context) = c.getSharedPreferences("cargador", Context.MODE_PRIVATE)

    fun wizardDone(c: Context) = prefs(c).getBoolean("asistente_listo", false)
    fun setWizardDone(c: Context) = prefs(c).edit().putBoolean("asistente_listo", true).apply()

    // ------------------------------------------------------------ auto
    fun car(c: Context): Car {
        val p = prefs(c)
        val base = PRESETS.firstOrNull { it.model == p.getString("auto_modelo", null) } ?: PRESETS[0]
        return Car(
            name = p.getString("auto_nombre", null) ?: "Mi auto",
            model = p.getString("auto_modelo", base.model)!!,
            batteryKwh = p.getFloat("auto_bateria_kwh", base.batteryKwh.toFloat()).toDouble(),
            massKg = p.getFloat("auto_masa_kg", base.massKg.toFloat()).toDouble(),
            // El 0,72 guardado por el asistente era el valor de fábrica anterior: pasa al calibrado
            cdA = p.getFloat("auto_cda", base.cdA.toFloat()).toDouble().let { if (abs(it - 0.72) < 0.001 && base.model == "JAC e-JS1") base.cdA else it },
            crr = p.getFloat("auto_crr", base.crr.toFloat()).toDouble(),
        )
    }
    fun carName(c: Context) = car(c).name

    /** Nombre de quien usa la app (Origen de sus viajes en la planilla). De local.properties al compilar, o se pregunta. */
    fun ownerName(c: Context): String? = prefs(c).getString("dueno", null) ?: BuildConfig.OWNER_NAME.ifEmpty { null }
    fun setOwnerName(c: Context, n: String) = prefs(c).edit().putString("dueno", n.trim().take(30)).apply()
    fun setCar(c: Context, car: Car) = prefs(c).edit()
        .putString("auto_nombre", car.name.trim().ifEmpty { "Mi auto" }).putString("auto_modelo", car.model)
        .putFloat("auto_bateria_kwh", car.batteryKwh.toFloat()).putFloat("auto_masa_kg", car.massKg.toFloat())
        .putFloat("auto_cda", car.cdA.toFloat()).putFloat("auto_crr", car.crr.toFloat()).apply()

    // ------------------------------------------------------------ cargador (prefs "cargador", como siempre)
    fun chargerIp(c: Context) = charger(c).getString("ip", null) ?: BuildConfig.CHARGER_IP.ifEmpty { null }
    fun chargerKey(c: Context) = charger(c).getString("key", null) ?: BuildConfig.CHARGER_KEY.ifEmpty { null }
    fun chargerId(c: Context) = charger(c).getString("id", null) ?: BuildConfig.CHARGER_ID.ifEmpty { null }
    fun maxAmps(c: Context) = charger(c).getInt("max_amps", 10)
    fun setCharger(c: Context, ip: String, key: String, id: String, maxAmps: Int) = charger(c).edit()
        .putString("ip", ip.trim()).putString("key", key.trim()).putString("id", id.trim()).putInt("max_amps", maxAmps).apply()
    fun clearCharger(c: Context) = charger(c).edit().remove("ip").remove("key").remove("id").apply()

    fun cloudKey(c: Context) = charger(c).getString("cloud_key", null)
    fun cloudSecret(c: Context) = charger(c).getString("cloud_secret", null)
    fun cloudRegion(c: Context) = charger(c).getString("cloud_region", "us")!!
    fun setCloud(c: Context, key: String, secret: String, region: String) = charger(c).edit()
        .putString("cloud_key", key.trim()).putString("cloud_secret", secret.trim()).putString("cloud_region", region).apply()
    fun clearCloud(c: Context) = charger(c).edit().remove("cloud_key").remove("cloud_secret").apply()

    // ------------------------------------------------------------ ABRP, Mini Cat, cámara, casa
    fun abrpKey(c: Context) = prefs(c).getString("abrp_clave", null) ?: BuildConfig.ABRP_API_KEY
    fun abrpToken(c: Context) = prefs(c).getString("abrp_token", null) ?: BuildConfig.ABRP_TOKEN
    fun setAbrp(c: Context, key: String, token: String) =
        prefs(c).edit().putString("abrp_clave", key.trim()).putString("abrp_token", token.trim()).apply()

    /** Clave AES del % compartido con Mini Cat (Base64), o "" si Mini Cat no se usa. */
    fun shareKey(c: Context) = prefs(c).getString("minicat_clave", null) ?: BuildConfig.SHARE_KEY
    fun setShareKey(c: Context, k: String) = prefs(c).edit().putString("minicat_clave", k).apply()
    fun newShareKey(): String = java.util.Base64.getEncoder()
        .encodeToString(ByteArray(32).also { java.security.SecureRandom().nextBytes(it) })

    fun camPass(c: Context) = prefs(c).getString("camara_clave", null) ?: BuildConfig.JACCAM_PASS
    fun setCamPass(c: Context, p: String) = prefs(c).edit().putString("camara_clave", p).apply()

    /** Casa inicial (lat, lon) hasta que se aprende con el cargador. */
    fun home(c: Context): Pair<Double, Double>? =
        (prefs(c).getString("casa", null) ?: BuildConfig.HOME_SEED).split(',').mapNotNull { it.trim().toDoubleOrNull() }
            .takeIf { it.size == 2 }?.let { it[0] to it[1] }
    fun setHome(c: Context, lat: Double, lon: Double) = prefs(c).edit().putString("casa", "$lat,$lon").apply()

    /**
     * Datos para vincular Mini Cat (código QR): cargador, clave del % compartido y archivo de Drive.
     * Contiene claves: se muestra solo cuando el usuario lo pide.
     */
    fun pairingJson(c: Context): String? {
        val key = chargerKey(c) ?: return null
        return JSONObject()
            .put("app", "minicat").put("v", 1)
            .put("auto", carName(c))
            .put("ip", chargerIp(c) ?: "").put("clave", key)
            .put("compartido", CloudSync.sharedId(c) ?: "")
            .put("cifrado", shareKey(c))
            .toString()
    }

    // ------------------------------------------------------------ al arrancar

    /**
     * Copia a las prefs lo que venía de local.properties y deja lista una instalación que ya funcionaba.
     * Así las versiones siguientes no dependen de cómo se compilaron.
     */
    fun migrate(c: Context) {
        val p = prefs(c)
        if (p.getInt("version", 0) >= VERSION) return
        val e = p.edit()
        val existing = charger(c).getString("key", null) != null
        if (existing) {
            // Instalación que ya funcionaba: no se pregunta nada de nuevo
            if (!p.contains("auto_nombre")) e.putString("auto_nombre", "The Cat")
            if (!p.contains("auto_modelo")) e.putString("auto_modelo", PRESETS[0].model)
            e.putBoolean("asistente_listo", true)
        }
        fun keep(k: String, v: String) { if (!p.contains(k) && v.isNotEmpty()) e.putString(k, v) }
        keep("abrp_clave", BuildConfig.ABRP_API_KEY); keep("abrp_token", BuildConfig.ABRP_TOKEN)
        keep("minicat_clave", BuildConfig.SHARE_KEY); keep("camara_clave", BuildConfig.JACCAM_PASS)
        keep("casa", BuildConfig.HOME_SEED)
        keep("dueno", BuildConfig.OWNER_NAME)
        e.putInt("version", VERSION).apply()
        // Cargador desde local.properties (compilación nueva con datos): queda en sus prefs de siempre
        if (!existing && BuildConfig.CHARGER_KEY.isNotEmpty()) charger(c).edit()
            .putString("ip", BuildConfig.CHARGER_IP).putString("key", BuildConfig.CHARGER_KEY)
            .putString("id", BuildConfig.CHARGER_ID).apply()
    }

    /** Pasa la configuración a los módulos que la usan sin Context (física, cifrado, ABRP). */
    fun apply(c: Context) {
        val car = car(c)
        Charger.BATTERY_KWH = car.batteryKwh
        EcoAdvisor.massKg = car.massKg + 80   // + conductor
        EcoAdvisor.cdA = car.cdA
        EcoAdvisor.crr = car.crr
        ShareCrypto.keyB64 = shareKey(c)
        Abrp.apiKey = abrpKey(c); Abrp.token = abrpToken(c)
    }

    fun init(c: Context) { migrate(c); apply(c) }
}
