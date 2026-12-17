package cl.faith.thecat.casacam

import android.Manifest
import android.app.Activity
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.TextView
import java.io.File
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/** Administrador del dispositivo (dueño, se fija una vez por adb: dpm set-device-owner cl.faith.thecat.casacam/.Admin). */
class Admin : DeviceAdminReceiver()

/** Al prender, y después de actualizarse sola: el servicio (y la alarma, si estaba en modo robo: reiniciarlo a la fuerza no la apaga). */
class Arranque : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        c.startActivity(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/** Políticas de dueño del dispositivo (idempotente). */
object Dueno {
    private fun dpm(c: Context) = c.getSystemService(DevicePolicyManager::class.java)
    private fun admin(c: Context) = ComponentName(c, Admin::class.java)
    fun es(c: Context) = runCatching { dpm(c).isDeviceOwnerApp(c.packageName) }.getOrDefault(false)

    fun preparar(c: Context, log: (String) -> Unit) {
        if (!es(c)) return
        val d = dpm(c); val a = admin(c)
        runCatching {
            d.setLockTaskPackages(a, arrayOf(c.packageName))
            // Fijo en la alarma: sin menú de apagado, sin cortina, sin inicio ni recientes
            d.setLockTaskFeatures(a, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
            for (r in listOf(UserManager.DISALLOW_FACTORY_RESET, UserManager.DISALLOW_SAFE_BOOT, UserManager.DISALLOW_AIRPLANE_MODE))
                d.addUserRestriction(a, r)
            for (p in listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION, Manifest.permission.ACTIVITY_RECOGNITION))
                d.setPermissionGrantState(a, c.packageName, p, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
            d.setLocationEnabled(a, true)
        }.onFailure { log("dueño: $it") }
        // Termux (vigilancia) lee las fotos: el permiso de archivos se le perdió tras un reinicio (16-dic)
        runCatching {
            for (p in listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
                d.setPermissionGrantState(a, "com.termux", p, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
        }.onFailure { log("permiso de Termux: $it") }
        adbWifi(c, log)
        prepararPin(c, log)
    }

    // PIN de emergencia (17-dic, revisión de seguridad): el teléfono no tiene clave para que la videollamada entre sola; si
    // se lo llevan (modo robo), la app le pone una clave al azar y bloquea la pantalla, y Termux se lo manda al Moto. Funciona
    // sin Wi-Fi ni adb. Requiere un token de reinicio de clave, que se activa solo mientras el teléfono no tiene clave.
    private fun token(c: Context): ByteArray {
        val p = c.getSharedPreferences("dueno", 0)
        p.getString("rpt", null)?.let { return android.util.Base64.decode(it, 0) }
        val t = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        p.edit().putString("rpt", android.util.Base64.encodeToString(t, android.util.Base64.NO_WRAP)).apply()
        return t
    }
    private fun prepararPin(c: Context, log: (String) -> Unit) = runCatching {
        val d = dpm(c); val a = admin(c)
        if (!d.isResetPasswordTokenActive(a)) { d.setResetPasswordToken(a, token(c)); log("PIN de emergencia: token ${if (d.isResetPasswordTokenActive(a)) "activo" else "pendiente"}") }
    }.onFailure { log("PIN de emergencia: $it") }

    /** Pone una clave al azar fácil de tipear y bloquea; la devuelve (o null si no se pudo). */
    fun bloquear(c: Context, log: (String) -> Unit): String? {
        if (!es(c)) return null
        val d = dpm(c); val a = admin(c)
        // fácil de tipear, al estilo del usuario: dos palabras simples (cada una con o sin mayúscula inicial) y dos números,
        // con un mismo separador al azar entre las partes: nada, ".", "-" o "_"; p. ej. "Luna-gato-47" (~30 millones)
        val r = java.security.SecureRandom()
        fun palabra() = PALABRAS[r.nextInt(PALABRAS.size)].let { if (r.nextBoolean()) it.replaceFirstChar(Char::uppercase) else it }
        val sep = arrayOf("", ".", "-", "_")[r.nextInt(4)]
        val pin = listOf(palabra(), palabra(), (10 + r.nextInt(90)).toString()).joinToString(sep)
        return runCatching {
            if (!d.resetPasswordWithToken(a, pin, token(c), 0)) error("token no activo")
            c.getSharedPreferences("dueno", 0).edit().putString("pin", pin).apply()
            d.lockNow(); log("PIN de emergencia puesto y pantalla bloqueada"); pin
        }.onFailure { log("PIN de emergencia: $it") }.getOrNull()
    }

    private val PALABRAS = arrayOf("abrigo", "abril", "agosto", "arbol", "arena", "arroz", "auto", "azul", "ballena", "barco", "bici", "blanco", "bolsa", "boton", "bufanda", "buho", "burro", "cabra", "caja", "cama", "camisa", "campo", "carta", "casa", "cerro", "choclo", "cielo", "cobre", "cometa", "conejo", "cuchara", "cuerda", "dado", "delfin", "dorado", "enero", "este", "estrella", "falda", "flauta", "flor", "foca", "fuego", "gato", "globo", "gorro", "gris", "guante", "hielo", "hierro", "hoja", "humo", "isla", "juego", "jueves", "julio", "junio", "lago", "lana", "lapiz", "leche", "leon", "libro", "limon", "llave", "lluvia", "lobo", "loro", "luna", "lunes", "madera", "manzana", "mar", "martes", "marzo", "mayo", "mesa", "miel", "mono", "monte", "moto", "muro", "naranja", "negro", "nieve", "norte", "nube", "nudo", "oeste", "olla", "oso", "oveja", "palta", "pan", "papa", "papel", "pato", "pelota", "pera", "perro", "pez", "piano", "piedra", "plata", "plato", "playa", "pollo", "puerta", "pulpo", "queso", "radio", "rama", "raton", "rayo", "reloj", "rio", "rojo", "rosa", "rueda", "seda", "silla", "sobre", "sol", "sopa", "sur", "tambor", "taza", "techo", "tierra", "tigre", "tomate", "tortuga", "tren", "trueno", "uva", "vaca", "vaso", "ventana", "verde", "vidrio", "viento", "viernes", "zapato", "zorro")

    fun pin(c: Context): String? = c.getSharedPreferences("dueno", 0).getString("pin", null)

    /** Quita el PIN (vuelve a sin clave, para que la videollamada entre sola). */
    fun desbloquear(c: Context, log: (String) -> Unit) {
        if (!es(c) || pin(c) == null) return
        runCatching {
            if (!dpm(c).resetPasswordWithToken(admin(c), null, token(c), 0)) error("token no activo")
            c.getSharedPreferences("dueno", 0).edit().remove("pin").apply(); log("PIN de emergencia quitado")
        }.onFailure { log("PIN de emergencia: $it") }
    }

    /** Depuración inalámbrica siempre prendida (Android la apaga al reiniciar o al cambiar de red): adb de respaldo sin tocar el teléfono. */
    private var adbReiniciado = false
    fun adbWifi(c: Context, log: (String) -> Unit, forzar: Boolean = false) {
        if (!es(c)) return
        runCatching {
            val d = dpm(c); val a = admin(c)
            // Tras un reinicio el ajuste puede quedar en 1 sin que Android levante el servicio: la primera vez lo apaga y prende
            if (forzar || !adbReiniciado) {
                adbReiniciado = true
                d.setGlobalSetting(a, "adb_wifi_enabled", "0"); Thread.sleep(1500)
                d.setGlobalSetting(a, "adb_wifi_enabled", "1"); log("adb inalámbrico reiniciado")
            } else if (android.provider.Settings.Global.getInt(c.contentResolver, "adb_wifi_enabled", 0) != 1)
                d.setGlobalSetting(a, "adb_wifi_enabled", "1")
        }.onFailure { log("adb inalámbrico: $it") }
    }

    /** Se actualiza sola (sin adb): instala el APK recibido; Android solo acepta uno firmado con la misma llave. */
    fun instalar(c: Context, apk: ByteArray): String? {
        if (!es(c)) return "no soy dueña del dispositivo"
        return runCatching {
            val pi = c.packageManager.packageInstaller
            val sp = android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                .apply { setAppPackageName(c.packageName) }
            val id = pi.createSession(sp)
            pi.openSession(id).use { s ->
                s.openWrite("casacam.apk", 0, apk.size.toLong()).use { o -> o.write(apk); s.fsync(o) }
                val fin = android.app.PendingIntent.getBroadcast(c, id, Intent(c, Arranque::class.java).setAction("instalado"),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT)
                s.commit(fin.intentSender)
            }
            null
        }.getOrElse { it.toString() }
    }

    fun soltar(c: Context) {
        if (!es(c)) return
        val d = dpm(c); val a = admin(c)
        runCatching {
            for (r in listOf(UserManager.DISALLOW_FACTORY_RESET, UserManager.DISALLOW_SAFE_BOOT, UserManager.DISALLOW_AIRPLANE_MODE)) d.clearUserRestriction(a, r)
            d.setStatusBarDisabled(a, false)
            @Suppress("DEPRECATION") d.clearDeviceOwnerApp(c.packageName)
        }
    }

    fun barraDeEstado(c: Context, off: Boolean) { if (es(c)) runCatching { dpm(c).setStatusBarDisabled(admin(c), off) } }
}

/**
 * Modo robo de The Cat Casa (16-dic, pedido del usuario: si entran a robar y se llevan el teléfono, que se defienda).
 *
 * Cuándo (solo con la vigilancia armada, o sea sin ti en casa):
 *  1. Lo toman: la gravedad gira > 30° respecto de donde estaba quieto, o un tirón de > 4 m/s². Se anota ([tomadoAt]):
 *     la vigilancia te avisa en silencio y la cámara, armada, ya está sacando fotos.
 *  2. Se lo llevan: en los 3 min siguientes, desenchufado y ≥ 6 pasos (podómetro: ~4 m) o fuera del Wi-Fi de la casa.
 *     Ahí empieza la alarma. También se puede activar a mano (orden "robo 1").
 * Alarma: pantalla destellando (fija con el modo kiosco: no se puede salir ni apagar desde el menú), voz a todo volumen
 * (alarma.wav, en los archivos de la app: no va en el repositorio porque dice el departamento), GPS cada ~10 s y fotos
 * cada 6 s alternando cámaras (salvo en el bolsillo: sensor de proximidad; o si la foto sale negra). A oscuras la foto
 * de atrás va con flash, y si la cámara de adelante (iluminada por la pantalla) ve una cara, fogonazo blanco.
 * Se apaga con la clave de silbidos ([Silbido], en las pausas de la voz) o con la orden "robo 0" (firmada, desde el
 * Toolkit, vía casa/vigilancia.py).
 */
class Robo(private val s: CamService, private val h: Handler) : SensorEventListener {
    private val prefs get() = s.getSharedPreferences("casa", 0)
    val activo get() = prefs.getBoolean("robo", false)
    @Volatile var tomadoAt = 0L; private set
    @Volatile var enchufado = true; private set
    /** % de batería (-1 si no se sabe). */
    @Volatile var bateria = -1; private set
    @Volatile var pasos = 0; private set
    @Volatile var lux = 100f; private set
    @Volatile var cerca = false; private set
    @Volatile var desactivadoPor: String? = null
    private val fixes = ArrayDeque<Location>()
    private var base: FloatArray? = null
    private val g = FloatArray(3)
    private var quietoDesde = 0L
    private var tirones = 0
    private var pasosAlTomar = 0
    private var wifiCasa: String? = null
    private val sm = s.getSystemService(SensorManager::class.java)
    private val am = s.getSystemService(AudioManager::class.java)

    private fun pct(i: Intent): Int {
        val l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val e = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return if (l < 0 || e <= 0) -1 else l * 100 / e
    }

    fun iniciar() {
        Dueno.preparar(s) { s.log(it) }
        listOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_STEP_DETECTOR, Sensor.TYPE_LIGHT, Sensor.TYPE_PROXIMITY).forEach { t ->
            sm.getDefaultSensor(t)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL, h) }
        }
        val bat = s.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { enchufado = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0; bateria = pct(i); revisar() }
        }, IntentFilter(Intent.ACTION_BATTERY_CHANGED), null, h)
        enchufado = (bat?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 1) != 0
        bat?.let { bateria = pct(it) }
        if (activo) h.post { arrancar() }
    }

    /** La vigilancia se armó o desarmó: el Wi-Fi de ese momento es el de la casa. */
    fun armado(on: Boolean) { if (on) wifiCasa = wifiActual(); base = null; tomadoAt = 0 }

    @Suppress("DEPRECATION")
    private fun wifiActual(): String? = runCatching {
        s.applicationContext.getSystemService(WifiManager::class.java).connectionInfo?.bssid?.takeIf { it != "02:00:00:00:00:00" }
    }.getOrNull()

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_LIGHT -> lux = e.values[0]
            Sensor.TYPE_PROXIMITY -> cerca = e.values[0] < e.sensor.maximumRange
            Sensor.TYPE_STEP_DETECTOR -> { pasos++; revisar() }
            Sensor.TYPE_ACCELEROMETER -> acel(e.values)
        }
    }

    private fun acel(v: FloatArray) {
        val ahora = System.currentTimeMillis()
        for (i in 0..2) g[i] = 0.8f * g[i] + 0.2f * v[i]
        val mod = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        if (abs(mod - 9.8f) < 0.6f) { if (quietoDesde == 0L) quietoDesde = ahora } else quietoDesde = 0L
        val b = base
        // Posición de reposo: 10 s quieto; después la sigue lento mientras siga quieto y casi igual
        if (b == null) { if (quietoDesde > 0 && ahora - quietoDesde > 10_000) base = g.copyOf(); return }
        val ang = angulo(b, g)
        if (ang < 5 && quietoDesde > 0) for (i in 0..2) b[i] = 0.99f * b[i] + 0.01f * g[i]
        if (!s.armado || activo) return
        tirones = if (abs(mod - 9.8f) > 4f) tirones + 1 else 0
        if ((ang > 30 || tirones >= 2) && ahora - tomadoAt > 3 * 60_000L) {
            tomadoAt = ahora; pasosAlTomar = pasos
            s.log("robo: tomaron el teléfono (giro ${ang.toInt()}°)")
        }
        revisar()
    }

    private fun angulo(a: FloatArray, b: FloatArray): Double {
        val d = (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]).toDouble()
        val n = sqrt((a[0] * a[0] + a[1] * a[1] + a[2] * a[2]).toDouble()) * sqrt((b[0] * b[0] + b[1] * b[1] + b[2] * b[2]).toDouble())
        return Math.toDegrees(acos((d / n).coerceIn(-1.0, 1.0)))
    }

    private fun revisar() {
        if (activo || !s.armado || tomadoAt == 0L || System.currentTimeMillis() - tomadoAt > 3 * 60_000L || enchufado) return
        val anduvo = pasos - pasosAlTomar >= 6
        val salio = wifiCasa != null && wifiActual() != wifiCasa
        if (anduvo || salio) activar(if (anduvo) "${pasos - pasosAlTomar} pasos" else "fuera del Wi-Fi de la casa")
    }

    fun activar(por: String) {
        if (activo) return
        prefs.edit().putBoolean("robo", true).putLong("robo_desde", System.currentTimeMillis()).apply()
        desactivadoPor = null
        s.log("robo: ALARMA ($por)")
        h.post { arrancar(); Dueno.bloquear(s, s::log) }
    }

    fun desactivar(por: String) {
        if (!activo) return
        prefs.edit().putBoolean("robo", false).apply()
        desactivadoPor = por; tomadoAt = 0; base = null
        s.log("robo: desactivada ($por)")
        h.post { detener(); Dueno.desbloquear(s, s::log) }
    }

    // ---------- alarma ----------
    private var gpsListener: LocationListener? = null
    private var sonando: Thread? = null

    private fun arrancar() {
        Dueno.barraDeEstado(s, true)
        s.startActivity(Intent(s, RoboActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        gps(true)
        s.fotosRobo(true)
        if (sonando?.isAlive != true) sonando = Thread({ sonar() }, "alarma").apply { isDaemon = true; start() }
    }

    private fun detener() {
        gps(false); s.fotosRobo(false)
        Dueno.barraDeEstado(s, false)
        RoboActivity.actual?.let { a -> a.runOnUiThread { a.terminar() } }
    }

    @Suppress("MissingPermission")
    private fun gps(on: Boolean) {
        val lm = s.getSystemService(LocationManager::class.java)
        gpsListener?.let { runCatching { lm.removeUpdates(it) } }; gpsListener = null
        if (!on) return
        val l = LocationListener { loc -> synchronized(fixes) { fixes.addLast(loc); while (fixes.size > 500) fixes.removeFirst() } }
        gpsListener = l
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER))
            runCatching { lm.requestLocationUpdates(p, 10_000L, 0f, l, h.looper) }.onFailure { s.log("robo: sin $p ($it)") }
    }

    /** Ubicaciones nuevas desde la última vez (las saca de la cola): [ms, lat, lon, precisión m, fuente]. */
    fun sacarUbicaciones(): List<String> = synchronized(fixes) {
        val r = fixes.map { "[${it.time},${it.latitude},${it.longitude},${it.accuracy.toInt()},\"${it.provider}\"]" }
        fixes.clear(); r
    }

    private fun volumenMax() {
        for (st in listOf(AudioManager.STREAM_ALARM, AudioManager.STREAM_MUSIC, AudioManager.STREAM_RING))
            runCatching { am.setStreamVolume(st, am.getStreamMaxVolume(st), 0) }
        runCatching { am.ringerMode = AudioManager.RINGER_MODE_NORMAL }
    }

    /** Voz a todo volumen; en cada pausa escucha la clave de silbidos (3 s, más mientras siga silbando). */
    @Suppress("MissingPermission")
    private fun sonar() {
        val wav = File(s.getExternalFilesDir(null), "alarma.wav")
        val sil = Silbido()
        while (activo) {
            volumenMax()
            if (wav.exists()) runCatching {
                val listo = java.util.concurrent.CountDownLatch(1)
                val mp = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    setDataSource(wav.path); prepare(); setOnCompletionListener { listo.countDown() }; start()
                }
                listo.await(30, java.util.concurrent.TimeUnit.SECONDS); mp.release()
            }.onFailure { s.log("robo: audio ($it)") }
            else runCatching { ToneGenerator(AudioManager.STREAM_ALARM, 100).apply { startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 3000) }; Thread.sleep(3000) }
            if (!activo) break
            // escuchar
            val clave = prefs.getString("clave", null)?.takeIf { Silbido.claveValida(it) } ?: run { Thread.sleep(1000); null } ?: continue
            val min = AudioRecord.getMinBufferSize(Silbido.SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = runCatching { AudioRecord(MediaRecorder.AudioSource.MIC, Silbido.SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 8192)) }.getOrNull() ?: continue
            sil.reiniciar()
            val pcm = ShortArray(1024)
            val t0 = System.currentTimeMillis()
            runCatching {
                rec.startRecording()
                while (activo) {
                    val n = rec.read(pcm, 0, pcm.size); if (n > 0) sil.agregar(pcm, n)
                    val t = System.currentTimeMillis() - t0
                    val silbando = sil.silencio < 45 && sil.notas.isNotEmpty()   // 45 cuadros ≈ 1,5 s
                    if (sil.codigo() == clave) { desactivar("clave de silbidos"); break }
                    if (t > 20_000 || (t > 3_000 && !silbando)) break
                }
            }
            runCatching { rec.stop() }; rec.release()
        }
    }
}

/** Pantalla de la alarma: destellos a pleno brillo, fija (modo kiosco del dueño del dispositivo). */
class RoboActivity : Activity() {
    companion object { @Volatile var actual: RoboActivity? = null }
    private val h = Handler(Looper.getMainLooper())
    private lateinit var v: TextView
    private var fase = 0
    @Volatile private var blancoHasta = 0L
    @Volatile private var fogonazoHasta = 0L
    private var saliendo = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        actual = this
        setShowWhenLocked(true); setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.attributes = window.attributes.apply { screenBrightness = 1f }
        v = TextView(this).apply { gravity = Gravity.CENTER; textSize = 44f; text = "TELÉFONO ROBADO\nRASTREADO POR GPS"; setTextColor(Color.WHITE) }
        setContentView(v)
        h.post(object : Runnable { override fun run() { destello(); if (!saliendo) h.postDelayed(this, 120) } })
    }

    private fun destello() {
        val ahora = System.currentTimeMillis()
        fase++
        when {
            ahora < fogonazoHasta -> v.setBackgroundColor(if (fase % 2 == 0) Color.WHITE else Color.BLACK).also { v.setTextColor(Color.TRANSPARENT) }
            ahora < blancoHasta -> { v.setBackgroundColor(Color.WHITE); v.setTextColor(Color.TRANSPARENT) }
            else -> { v.setBackgroundColor(if (fase % 4 < 2) Color.RED else Color.WHITE); v.setTextColor(if (fase % 4 < 2) Color.WHITE else Color.RED) }
        }
    }

    /** Pantalla blanca fija [ms] (luz para la cámara de adelante). */
    fun iluminar(ms: Long) { blancoHasta = System.currentTimeMillis() + ms }
    /** Destello blanco/negro rápido en la cara de quien mira. */
    fun fogonazo(ms: Long) { fogonazoHasta = System.currentTimeMillis() + ms }

    override fun onResume() {
        super.onResume()
        if (getSharedPreferences("casa", 0).getBoolean("robo", false)) runCatching { startLockTask() } else terminar()
    }

    fun terminar() {
        saliendo = true
        runCatching { stopLockTask() }
        actual = null
        finish()
    }

    override fun onDestroy() { if (actual === this) actual = null; super.onDestroy() }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {}
    override fun onKeyDown(keyCode: Int, event: KeyEvent?) =
        keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE || super.onKeyDown(keyCode, event)
}
