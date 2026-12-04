package cl.faith.thecat.minicat

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * ¿Hay una versión nueva? Cada 1 h lee minicat/version.json del repositorio público (se actualiza recién cuando la APK
 * nueva ya está en Drive). Si es más nueva que esta, avisa una vez por versión; el aviso abre la APK en Drive (privada:
 * solo la ven las cuentas con las que se compartió).
 */
object Update {
    private const val URL_VERSION = "https://raw.githubusercontent.com/daniloarayazamora/the-cat-toolkit/main/minicat/version.json"
    private const val EVERY_MS = 3600_000L   // cada 1 h (3-dic): el aviso llega pronto tras publicar

    /** [apkId]: archivo de Drive de la APK cifrada (viene cifrado en version.json: el repositorio es público). */
    class Info(val code: Int, val name: String, val notes: String, val apkId: String? = null)

    /** La versión nueva conocida (null si esta es la última). */
    @Volatile var available: Info? = null; private set
    var onNew: ((Info) -> Unit)? = null
    private var lastCheck = 0L

    private fun prefs(c: Context) = c.getSharedPreferences("version", Context.MODE_PRIVATE)

    fun check(c: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastCheck < EVERY_MS) return
        lastCheck = now
        val conn = URL(URL_VERSION).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000; conn.readTimeout = 10_000; conn.useCaches = false
        val j = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        conn.disconnect()
        val apkId = j.optString("apk").takeIf { it.isNotEmpty() }?.let { runCatching { ShareCrypto.decrypt(it) }.getOrNull() }
        val info = Info(j.getInt("versionCode"), j.optString("versionName"), j.optString("novedades"), apkId)
        if (info.code <= BuildConfig.VERSION_CODE || (BuildConfig.APK_URL.isEmpty() && apkId == null)) { available = null; return }
        available = info
        val p = prefs(c)
        p.edit().putString("novedades", info.notes).apply()   // para el aviso de "se actualizó"
        if (p.getInt("avisada", 0) < info.code) {
            p.edit().putInt("avisada", info.code).apply()
            onNew?.invoke(info)
        }
    }

    /** Actualizar desde la app: se baja e instala sola (o, sin la APK cifrada configurada, se abre en Drive como antes). */
    fun apkUrl() = available?.apkId?.let { "https://drive.usercontent.google.com/download?id=$it&export=download&confirm=t" }

    fun updateIntent(c: Context): Intent = if (available?.apkId != null)
        Intent(c, UpdateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) else downloadIntent()

    fun downloadIntent() = Intent(Intent.ACTION_VIEW, Uri.parse(BuildConfig.APK_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
