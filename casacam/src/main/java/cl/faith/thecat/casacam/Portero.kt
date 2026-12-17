package cl.faith.thecat.casacam

import android.content.Context
import android.telecom.Call
import android.telecom.CallScreeningService
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Llamadas que entran al teléfono de la casa (17-dic, pedido del usuario): solo las del Moto y del Sidekick.
 * Las demás se rechazan sin sonar ni avisar y quedan en files/llamadas.txt. Los números permitidos van solo en las
 * preferencias (orden "llamadas <n1,n2>" por el puerto local; nunca en el código). Sin lista no se bloquea nada.
 * Necesita el rol de filtro de llamadas, dado por adb una vez:
 *   adb shell cmd role add-role-holder android.app.role.CALL_SCREENING cl.faith.thecat.casacam
 */
class Portero : CallScreeningService() {
    override fun onScreenCall(d: Call.Details) {
        val incoming = d.callDirection == Call.Details.DIRECTION_INCOMING
        val num = d.handle?.schemeSpecificPart.orEmpty()
        val ok = !incoming || permitido(this, num)
        respondToCall(d, if (ok) CallResponse.Builder().build()
            else CallResponse.Builder().setDisallowCall(true).setRejectCall(true).setSkipNotification(true).build())
        if (incoming) anotar(this, if (ok) "llamada permitida: entra" else "llamada rechazada de " + num.ifBlank { "número oculto" })
    }

    companion object {
        private fun cola(s: String) = s.filter { it.isDigit() }.takeLast(8)

        fun lista(c: Context): List<String> =
            c.getSharedPreferences("casa", 0).getString("llamadas_ok", "").orEmpty().split(",").map { cola(it) }.filter { it.length == 8 }

        /** Mismo número si coinciden los últimos 8 dígitos (con o sin +56 9). */
        fun permitido(c: Context, num: String): Boolean {
            val l = lista(c)
            return l.isEmpty() || (cola(num).length == 8 && cola(num) in l)
        }

        private val fmt = SimpleDateFormat("dd/MM HH:mm:ss", Locale.US)
        fun anotar(c: Context, s: String) {
            Log.i("CasaCam", s)
            synchronized(fmt) { runCatching { File(c.filesDir, "llamadas.txt").appendText(fmt.format(Date()) + "  " + s + "\n") } }
        }
    }
}
