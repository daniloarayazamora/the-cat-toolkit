package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.Window
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.util.WeakHashMap

/**
 * El botón atrás según el árbol de menús (12-dic, pedido del usuario). Si una pantalla se abrió desde una notificación,
 * la burbuja o el resumen de fin de viaje, queda sola en la tarea y "atrás" sacaba de la app. Ahora, si está sola, atrás
 * lleva a su pantalla de arriba en el menú (p. ej. Resumen → Viajes → principal). Si se llegó navegando, atrás funciona
 * como siempre (vuelve a la anterior).
 */
class App : Application() {
    override fun onCreate() { super.onCreate(); registerActivityLifecycleCallbacks(Atras) }
}

object Atras : Application.ActivityLifecycleCallbacks {
    /** Pantalla → la de arriba en el menú. */
    private val padre: Map<Class<out Activity>, Class<out Activity>> = mapOf(
        HistoryActivity::class.java to MainActivity::class.java,
        ResumenActivity::class.java to HistoryActivity::class.java,
        ChargerActivity::class.java to MainActivity::class.java,
        ChargesActivity::class.java to ChargerActivity::class.java,
        VigilanciaActivity::class.java to MainActivity::class.java,
        CamSetupActivity::class.java to VigilanciaActivity::class.java,
        GalleryActivity::class.java to MainActivity::class.java,
        PhotoActivity::class.java to GalleryActivity::class.java,
        CloudActivity::class.java to MainActivity::class.java,
        EventsActivity::class.java to MainActivity::class.java,
        XiaoActivity::class.java to MainActivity::class.java,
        DriveActivity::class.java to MainActivity::class.java,
    )
    private val registrados = WeakHashMap<Activity, Any>()

    /**
     * "Abrir la app" desde la notificación fija o el widget (12-dic): igual que el ícono del inicio, trae la app tal como
     * estaba. Antes abría otra pantalla principal encima de la que había, y atrás quedaba en la misma pantalla varias veces.
     */
    fun abrirApp(c: android.content.Context): Intent =
        (c.packageManager.getLaunchIntentForPackage(c.packageName) ?: Intent(c, MainActivity::class.java))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)

    private fun subir(a: Activity): Boolean {
        val p = padre[a.javaClass] ?: return false
        if (!a.isTaskRoot) return false
        a.startActivity(Intent(a, p))
        a.finish()
        return true
    }

    override fun onActivityCreated(a: Activity, b: Bundle?) {
        if (padre[a.javaClass] == null || Build.VERSION.SDK_INT >= 33) return
        // Android 12 o anterior: el atrás llega como tecla
        val orig = a.window.callback ?: return
        a.window.callback = object : Window.Callback by orig {
            override fun dispatchKeyEvent(e: KeyEvent): Boolean {
                if (e.keyCode == KeyEvent.KEYCODE_BACK && a.isTaskRoot) {
                    if (e.action == KeyEvent.ACTION_UP && subir(a)) return true
                    if (e.action == KeyEvent.ACTION_DOWN) return true
                }
                return orig.dispatchKeyEvent(e)
            }
        }
    }

    override fun onActivityResumed(a: Activity) {
        if (Build.VERSION.SDK_INT < 33 || padre[a.javaClass] == null) return
        val cb = registrados[a]
        if (a.isTaskRoot && cb == null) {
            val nuevo = OnBackInvokedCallback { subir(a) }
            a.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, nuevo)
            registrados[a] = nuevo
        } else if (!a.isTaskRoot && cb != null) {
            a.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb as OnBackInvokedCallback)
            registrados.remove(a)
        }
    }

    override fun onActivityDestroyed(a: Activity) { registrados.remove(a) }
    override fun onActivityStarted(a: Activity) {}
    override fun onActivityPaused(a: Activity) {}
    override fun onActivityStopped(a: Activity) {}
    override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
}
