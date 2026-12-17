package cl.faith.thecat.ayudante

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Llamadas que entran al Sidekick (4-dic, pedido del usuario): solo las del Moto (17-dic: y las de "tel_permitidos") (el número del dueño, "tel_dueno",
 * el mismo al que llama en una alarma). Las demás se rechazan sin sonar ni avisar, y quedan en el registro.
 * Si aún no hay número configurado no se bloquea nada (para no dejar fuera al Moto).
 * Necesita el rol de filtro de llamadas, dado por adb una vez:
 *   adb shell cmd role add-role-holder android.app.role.CALL_SCREENING cl.faith.thecat.ayudante
 */
class Portero : CallScreeningService() {
    override fun onScreenCall(d: Call.Details) {
        val incoming = Build.VERSION.SDK_INT < 29 || d.callDirection == Call.Details.DIRECTION_INCOMING
        val num = d.handle?.schemeSpecificPart.orEmpty()
        val ok = !incoming || allowed(this, num)
        respondToCall(d, if (ok) CallResponse.Builder().build()
            else CallResponse.Builder().setDisallowCall(true).setRejectCall(true).setSkipNotification(true).build())
        if (incoming) log(this, "llamada " + (if (ok) "del Moto: entra" else "rechazada de " + num.ifBlank { "número oculto" }))
    }

    companion object {
        /**
         * Mismo número si coinciden los últimos 8 dígitos (con o sin +56 9). Además del Moto, la familia y el teléfono
         * de la casa (17-dic, pedido del usuario): "tel_permitidos" en las preferencias, separados por coma (nunca en
         * el código); se cambian con la orden "permitidos" del Moto (Guard).
         */
        fun allowed(c: Context, num: String): Boolean {
            val owner = SinRed.owner(c) ?: return true
            fun tail(s: String) = s.filter { it.isDigit() }.takeLast(8)
            val extra = c.getSharedPreferences("vigilancia", 0).getString("tel_permitidos", "").orEmpty().split(",").map { tail(it) }
            return tail(num).length == 8 && (tail(num) == tail(owner) || tail(num) in extra)
        }

        /** Timbre en solo vibración (la sirena usa el canal de alarma y la voz el de medios: no les afecta). */
        fun vibrateOnly(c: Context, log: (String) -> Unit) {
            val am = c.getSystemService(AudioManager::class.java) ?: return
            if (am.ringerMode != AudioManager.RINGER_MODE_VIBRATE) {
                runCatching { am.ringerMode = AudioManager.RINGER_MODE_VIBRATE }
                    .onSuccess { log("timbre: solo vibración") }.onFailure { log("timbre: no pude dejarlo en vibración ($it)") }
            }
        }

        private val fmt = SimpleDateFormat("dd/MM HH:mm:ss", Locale.US)
        private fun log(c: Context, s: String) {
            Log.i("Ayudante", s)
            synchronized(fmt) { runCatching { File(c.filesDir, "registro.txt").appendText(fmt.format(Date()) + "  " + s + "\n") } }
        }
    }
}
