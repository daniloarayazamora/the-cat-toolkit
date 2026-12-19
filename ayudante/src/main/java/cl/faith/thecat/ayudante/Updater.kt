package cl.faith.thecat.ayudante

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Actualización del Sidekick desde Drive (3-dic): el PC deja la APK en "The Cat instaladores" en partes de 6 MB
 * (sidekick-apk.parte0…) más sidekick-version.json ({versionCode, versionName, bytes, sha256, partes, novedades}),
 * con tools/publicar_sidekick.py. El Sidekick lo revisa por el web app cada 3 h (o con la orden "actualizar"); si hay una
 * versión más nueva la baja, revisa el sha256 y avisa ([onReady]). Instalar o seguir con la actual lo decide el dueño
 * en la pantalla; Android pide confirmar la instalación.
 */
class Updater(private val ctx: Context, private val log: (String) -> Unit) {
    data class Ready(val code: Int, val name: String, val notes: String, val apk: File)

    private val prefs = ctx.getSharedPreferences("actualizacion", 0)
    @Volatile var ready: Ready? = null; private set
    @Volatile private var busy = false
    var onReady: ((Ready) -> Unit)? = null
    /** Hay Wi-Fi: la revisión automática baja la versión nueva (45 MB) solo así; con la orden, por donde sea. */
    @Volatile var cheapNet: () -> Boolean = { true }

    fun start() {
        Thread {
            Thread.sleep(60_000)
            while (true) {
                runCatching { check(force = false) }.onFailure { log("actualización: $it") }
                Thread.sleep(3 * 3600_000L)
            }
        }.apply { isDaemon = true; name = "actualizacion" }.start()
    }

    /** Revisa Drive; [force] vuelve a ofrecer una versión que se dejó pasar. Devuelve qué pasó, para el Moto. */
    @Synchronized fun check(force: Boolean): String {
        if (BuildConfig.WEBAPP_URL.isEmpty()) return "sin web app"
        if (busy) return "ya estoy revisando"
        busy = true
        try {
            val m = JSONObject(get("accion=sidekick"))
            if (m.has("error")) return "Drive: ${m.optString("error")}"
            val code = m.optInt("versionCode"); val name = m.optString("versionName")
            val mine = BuildConfig.VERSION_CODE
            if (code <= mine) return "al día (versión $mine)"
            if (!force && prefs.getInt("omitida", 0) >= code) return "versión $code disponible, pero elegiste seguir con la actual"
            ready?.takeIf { it.code == code && it.apk.exists() }?.let { onReady?.invoke(it); return "versión $code lista: confirma en la pantalla del Sidekick" }
            val apk = File(ctx.cacheDir, "sidekick-$code.apk")
            ctx.cacheDir.listFiles { f -> f.name.startsWith("sidekick-") && f.name.endsWith(".apk") && f != apk }?.forEach { it.delete() }
            if (!(apk.exists() && sha256(apk) == m.optString("sha256"))) {
                if (!force && !cheapNet()) return "versión $code disponible: la bajo con Wi-Fi o con la orden"
                log("actualización: bajando la versión $code ($name, ${m.optLong("bytes") / 1_000_000} MB)")
                apk.outputStream().use { out ->
                    for (i in 0 until m.optInt("partes")) {
                        val p = JSONObject(get("accion=sidekickParte&n=$i"))
                        out.write(android.util.Base64.decode(p.getString("base64"), android.util.Base64.DEFAULT))
                    }
                }
                if (apk.length() != m.optLong("bytes") || sha256(apk) != m.optString("sha256")) {
                    apk.delete(); return "la versión $code bajó dañada (se reintenta en 3 h)"
                }
            }
            val r = Ready(code, name, m.optString("novedades"), apk)
            // Para el aviso al Moto cuando quede instalada (10-dic)
            runCatching { ctx.getSharedPreferences("reinicio", 0).edit().putString("novedades_$code", m.optString("novedades")).apply() }
            ready = r
            log("actualización: versión $code ($name) lista para instalar")
            onReady?.invoke(r)
            return "versión $code ($name) lista: confirma en la pantalla del Sidekick"
        } finally { busy = false }
    }

    /** El dueño eligió seguir con la versión actual: no se vuelve a ofrecer esta (sí una más nueva, o con "actualizar"). */
    fun skip(r: Ready) {
        prefs.edit().putInt("omitida", r.code).apply()
        ready = null
        log("actualización: sigue la versión ${BuildConfig.VERSION_CODE} (se omitió la ${r.code})")
    }

    /** Puede instalar apps (permiso especial "instalar apps desconocidas" para el Sidekick). */
    fun canInstall() = ctx.packageManager.canRequestPackageInstalls()

    /** Instala con el instalador de Android: muestra su confirmación (Instalar / Cancelar). */
    fun install(r: Ready) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            .apply {
                setAppPackageName(ctx.packageName)
                // Android 12+: sin preguntar si el Sidekick es quien lo instaló (instalado con "pm install -i" o tras la
                // primera actualización). Si no, Android igual pide confirmar en la pantalla del G100.
                if (android.os.Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("sidekick.apk", 0, r.apk.length()).use { out -> r.apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val intent = Intent(ctx, InstallResult::class.java)
            s.commit(PendingIntent.getBroadcast(ctx, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender)
        }
        log("actualización: instalando la versión ${r.code}")
    }

    /**
     * Instala otra app de The Cat desde Drive sin tocar la pantalla (19-dic, pedido del usuario: The Cat CAN en el Sidekick
     * sin adb). El archivo se baja por el web app (solo carpetas de The Cat); el Sidekick es dueño del teléfono, así que
     * Android instala sin preguntar. Solo apps de The Cat (cl.faith.thecat.*), nunca el propio Sidekick.
     */
    fun installApp(id: String): String {
        if (!id.matches(Regex("[A-Za-z0-9_-]{20,80}"))) return "id de Drive inválido"
        val body = JSONObject().put("clave", BuildConfig.WEBAPP_CLAVE).put("bajar", JSONObject().put("id", id)).toString()
        var c = URL(BuildConfig.WEBAPP_URL).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000; c.readTimeout = 180_000; c.instanceFollowRedirects = false
        c.requestMethod = "POST"; c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toByteArray()) }
        if (c.responseCode in 300..399) { val to = c.getHeaderField("Location"); c.disconnect(); c = URL(to).openConnection() as HttpURLConnection }
        val r = JSONObject(c.inputStream.bufferedReader().readText()); c.disconnect()
        if (r.has("error")) return "Drive: ${r.optString("error")}"
        val apk = File(ctx.cacheDir, "app-otra.apk")
        apk.writeBytes(android.util.Base64.decode(r.getString("base64"), android.util.Base64.DEFAULT))
        val info = ctx.packageManager.getPackageArchiveInfo(apk.path, 0) ?: return "el archivo no es una APK"
        val pkg = info.packageName
        if (!pkg.startsWith("cl.faith.thecat.") || pkg == ctx.packageName) { apk.delete(); return "no instalo $pkg (solo otras apps de The Cat)" }
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg)
            if (android.os.Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sid = pi.createSession(params)
        pi.openSession(sid).use { s ->
            s.openWrite("app.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            s.commit(PendingIntent.getBroadcast(ctx, sid, Intent(ctx, InstallResult::class.java).putExtra("otra", pkg),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender)
        }
        log("instalando $pkg ${info.versionName} desde Drive")
        return "instalando $pkg ${info.versionName} (${apk.length() / 1000} kB)"
    }

    private fun get(query: String): String {
        val c = URL(BuildConfig.WEBAPP_URL + "?clave=" + java.net.URLEncoder.encode(BuildConfig.WEBAPP_CLAVE, "UTF-8") + "&" + query)
            .openConnection() as HttpURLConnection
        c.connectTimeout = 20_000; c.readTimeout = 120_000
        return try { c.inputStream.bufferedReader().readText() } finally { c.disconnect() }
    }

    private fun sha256(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; d.update(b, 0, n) } }
        return d.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Respuesta del instalador de Android: si pide confirmación se muestra; el resultado queda en el registro. */
class InstallResult : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                // Mientras se ve la confirmación de Android, el Sidekick no se vuelve a poner al frente
                MainActivity.freeUntil = maxOf(MainActivity.freeUntil, System.currentTimeMillis() + 3 * 60_000L)
                c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                MainActivity.instance?.onInstallNeedsTap()
            }
            PackageInstaller.STATUS_SUCCESS -> {
                android.util.Log.i("Ayudante", "actualización instalada")
                i.getStringExtra("otra")?.let { p -> Guard.instance?.tellMoto("Sidekick: $p instalada desde Drive") }
            }
            else -> {
                i.getStringExtra("otra")?.let { p -> Guard.instance?.tellMoto("Sidekick: no se pudo instalar $p ($st ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""})"); return }
                MainActivity.freeUntil = c.getSharedPreferences("camara", 0).getLong("suelto_hasta", 0L)
                MainActivity.instance?.onInstallFailed("$st ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""}".trim())
            }
        }
    }
}
