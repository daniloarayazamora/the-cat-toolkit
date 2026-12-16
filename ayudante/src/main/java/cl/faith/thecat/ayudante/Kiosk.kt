package cl.faith.thecat.ayudante

import android.app.Activity
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter

/** Administrador del dispositivo: el Sidekick es "dueño" del G100 (se fija por adb: dpm set-device-owner …/.Admin). */
class Admin : DeviceAdminReceiver()

/**
 * Modo kiosco del G100 (3-dic, pedido del usuario: pantalla apagada, sin táctil, todo desde el Moto). Siendo dueño del
 * dispositivo: queda fijo en el Sidekick (sin cortina, inicio ni recientes; el menú de apagado sí funciona), sin pantalla
 * de bloqueo, con permisos concedidos solos, como pantalla de inicio fija, y puede apagar la pantalla (lockNow).
 * La cámara y el micrófono siguen con la pantalla apagada gracias al servicio en primer plano (KeepAlive).
 */
object Kiosk {
    private fun dpm(c: Context) = c.getSystemService(DevicePolicyManager::class.java)
    private fun admin(c: Context) = ComponentName(c, Admin::class.java)

    fun isOwner(c: Context) = runCatching { dpm(c).isDeviceOwnerApp(c.packageName) }.getOrDefault(false)

    /** Ajustes de dueño (idempotente; se llama al abrir). */
    fun setup(c: Context, log: (String) -> Unit) {
        if (!isOwner(c)) return
        val d = dpm(c); val a = admin(c)
        runCatching {
            d.setLockTaskPackages(a, arrayOf(c.packageName))
            d.setLockTaskFeatures(a, DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS)   // apagar con el botón sigue sirviendo
            d.setStatusBarDisabled(a, true)
            d.setKeyguardDisabled(a, true)
            d.setPermissionPolicy(a, DevicePolicyManager.PERMISSION_POLICY_AUTO_GRANT)
            d.addPersistentPreferredActivity(a, IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME); addCategory(Intent.CATEGORY_DEFAULT)
            }, ComponentName(c, MainActivity::class.java))
        }.onFailure { log("kiosco: $it") }
    }

    /** Fija la app en pantalla (sin salida por gestos ni toques). */
    fun pin(a: Activity) {
        if (!isOwner(a)) return
        if (System.currentTimeMillis() < MainActivity.freeUntil) return   // 15-dic: "soltar" también suelta el kiosco
        val am = a.getSystemService(android.app.ActivityManager::class.java)
        if (am.lockTaskModeState == android.app.ActivityManager.LOCK_TASK_MODE_NONE) runCatching { a.startLockTask() }
    }

    /** Apaga la pantalla (sin bloqueo: al prenderla vuelve directo al Sidekick). */
    fun screenOff(c: Context) = isOwner(c) && runCatching { dpm(c).lockNow() }.isSuccess

    /** Deja de ser dueño (orden "kiosco off"): todo vuelve a lo normal. Para volver: dpm set-device-owner por adb. */
    fun release(a: Activity) {
        if (!isOwner(a)) return
        val d = dpm(a); val c = admin(a)
        runCatching { a.stopLockTask() }
        runCatching { d.setStatusBarDisabled(c, false); d.setKeyguardDisabled(c, false); d.clearPackagePersistentPreferredActivities(c, a.packageName) }
        runCatching { d.clearDeviceOwnerApp(a.packageName) }
    }
}
