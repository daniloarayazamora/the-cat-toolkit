package cl.faith.thecat.minicat

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Bundle
import android.widget.TextView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * "Sí, actualizar" (3-dic): baja de Drive la APK nueva cifrada (el archivo es público por enlace pero solo se puede leer
 * con la clave de Mini Cat, como el %), la descifra, revisa que sea una versión más nueva de Mini Cat y la instala con
 * el instalador de Android. La primera vez Android pide permitir que Mini Cat instale apps; después, en Android 12+,
 * se instala sin preguntar (Mini Cat ya es quien la instaló).
 */
class UpdateActivity : Activity() {
    private lateinit var msg: TextView
    @Volatile private var apk: File? = null
    @Volatile private var busy = false
    private var askedPermission = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        msg = TextView(this).apply { textSize = 18f; val p = (24 * resources.displayMetrics.density).toInt(); setPadding(p, p, p, p) }
        setContentView(msg)
        getSystemService(android.app.NotificationManager::class.java).cancel(MiniService.ID_UPDATE)
    }

    override fun onResume() { super.onResume(); step() }

    private fun say(t: String) = runOnUiThread { msg.text = t }

    private fun step() {
        if (busy) return
        val f = apk
        if (f == null) { download(); return }
        if (!packageManager.canRequestPackageInstalls()) {
            if (askedPermission) { say("Sin el permiso no se puede actualizar. Vuelve a intentarlo desde Mini Cat."); return }
            askedPermission = true
            say("Android pide permitir que Mini Cat instale apps: actívalo y vuelve con Atrás.")
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:$packageName")))
            return
        }
        install(f)
    }

    private fun download() {
        busy = true
        say("Bajando la versión nueva…")
        Thread {
            try {
                if (Update.apkUrl() == null) runCatching { Update.check(this, force = true) }   // la app se reinició desde el aviso
                val url = Update.apkUrl() ?: run { say("No hay una actualización que se pueda bajar sola."); return@Thread }
                var c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 20_000; c.readTimeout = 120_000; c.instanceFollowRedirects = true
                val text = c.inputStream.bufferedReader().use { it.readText() }; c.disconnect()
                val bytes = ShareCrypto.decryptBytes(text)
                val f = File(cacheDir, "minicat-nueva.apk").apply { writeBytes(bytes) }
                @Suppress("DEPRECATION") val info = packageManager.getPackageArchiveInfo(f.path, 0)
                val code = info?.longVersionCode ?: 0
                if (info?.packageName != packageName) { say("El archivo bajado no es Mini Cat."); return@Thread }
                if (code <= BuildConfig.VERSION_CODE) { say("Ya tienes la última versión (${BuildConfig.VERSION_NAME})."); return@Thread }
                apk = f
                say("Versión ${info.versionName} lista. Instalando…")
            } catch (e: Exception) { say("No se pudo bajar la actualización: ${e.message}") }
            finally { busy = false }
            if (apk != null) runOnUiThread { step() }
        }.start()
    }

    private fun install(f: File) {
        busy = true
        Thread {
            try {
                val pi = packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(packageName)
                    if (android.os.Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                val id = pi.createSession(params)
                pi.openSession(id).use { s ->
                    s.openWrite("minicat.apk", 0, f.length()).use { out -> f.inputStream().use { it.copyTo(out) }; s.fsync(out) }
                    s.commit(PendingIntent.getBroadcast(this, id, Intent(this, InstallResult::class.java),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender)
                }
                say("Instalando… Mini Cat se cierra y vuelve a abrirse sola.")
            } catch (e: Exception) { say("No se pudo instalar: ${e.message}"); busy = false }
        }.start()
    }
}

/** Respuesta del instalador: si pide confirmación se muestra; si falla, se dice. */
class InstallResult : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> android.widget.Toast.makeText(c, "Mini Cat no se actualizó (${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: st})",
                android.widget.Toast.LENGTH_LONG).show()
        }
    }
}

/** "No" en el aviso: se cierra; esa versión no se vuelve a ofrecer sola (sí desde el botón de la app). */
class UpdateNo : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { c.getSystemService(android.app.NotificationManager::class.java).cancel(MiniService.ID_UPDATE) }
}
