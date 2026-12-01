package cl.faith.thecat.toolkit

import android.content.Context
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Órdenes a la cámara del tablero (el teléfono del techo): primero por Bluetooth (sirve en el auto sin internet;
 * si responde, está conectado) y, si no lo encuentra, por Firebase (la respuesta llega después como aviso).
 */
object CamControl {
    @Volatile var busy = false; private set

    /** [cmd] por Bluetooth ("ves", "verboso 5", "prueba 10", "prueba off"); [fcmType] + [extra] por internet. */
    fun send(c: Context, cmd: String, fcmType: String, extra: JSONObject = JSONObject(), done: (ok: Boolean, text: String) -> Unit) {
        if (busy) return done(false, "Esperando la orden anterior…")
        busy = true
        val app = c.applicationContext
        thread {
            val t0 = System.currentTimeMillis()
            val ble = runCatching { CamLink(app).use { it.connect(8_000); it.request(cmd).text } }
            busy = false
            ble.getOrNull()?.let {
                CarPhoneWatch.markSeen(app)
                return@thread done(true, "✔ Conectado por Bluetooth (${(System.currentTimeMillis() - t0) / 1000} s)\n$it")
            }
            val f = if (Fcm.configured) runCatching { Vigilancia.command(fcmType, extra) } else Result.failure(Exception("sin Firebase"))
            done(false, "✘ Sin conexión Bluetooth (${ble.exceptionOrNull()?.message}).\n" +
                if (f.isSuccess) "Enviado por internet: la respuesta llega como aviso si el teléfono del auto tiene datos."
                else "Tampoco por internet: ${f.exceptionOrNull()?.message}")
        }
    }
}
