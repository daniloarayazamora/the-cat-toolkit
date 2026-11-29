package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.View
import android.view.WindowManager

/**
 * Pantalla siempre encendida mientras hay un viaje: una ventanita invisible de 1×1 px encima de todo con
 * FLAG_KEEP_SCREEN_ON (no recibe toques). Funciona con cualquier app al frente (Maps, Uber) y aunque la ventanita
 * de la pendiente esté apagada. Requiere el permiso "Mostrar sobre otras apps"; sin él, solo la pantalla de Manejo
 * mantiene la pantalla encendida.
 */
@SuppressLint("StaticFieldLeak")
object KeepAwake {
    private var view: View? = null

    fun set(c: Context, on: Boolean) {
        if (on == (view != null)) return
        val wm = c.getSystemService(WindowManager::class.java)
        if (on) {
            if (!Settings.canDrawOverlays(c)) return
            val v = View(c.applicationContext)
            val p = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSPARENT)
            runCatching { wm.addView(v, p); view = v; Events.add("pantalla encendida mientras manejas") }
                .onFailure { Events.add("no se pudo mantener la pantalla encendida: ${it.message}") }
        } else {
            view?.let { runCatching { wm.removeView(it) } }
            view = null
            Events.add("pantalla vuelve a apagarse sola")
        }
    }
}
