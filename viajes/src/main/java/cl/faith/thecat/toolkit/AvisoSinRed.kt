package cl.faith.thecat.toolkit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.TelephonyManager
import org.json.JSONObject

/**
 * Avisos del teléfono del auto cuando allá no hay internet (con chip): un SMS firmado "[JAC-ALARMA ts firma]" y luego
 * una llamada. El SMS se verifica con la clave compartida (no se puede imitar) y deja anotado el número del auto; una
 * llamada desde ese número también cuenta como alarma (por si el SMS no llegó). No se repite si ya avisó hace <10 min.
 */
object AvisoSinRed {
    private val RX = Regex("""JAC-ALARMA (\d{9,11}) ([0-9a-f]{24})""")

    fun carNumber(c: Context) = c.getSharedPreferences("vigilancia", 0).getString("tel_auto", null)

    private fun digits(n: String?) = n?.filter { it.isDigit() }?.takeLast(8)

    private fun recentAlarm(c: Context): Boolean {
        val h = Vigilancia.history(c); val now = System.currentTimeMillis()
        for (i in h.length() - 1 downTo 0) {
            val j = h.optJSONObject(i) ?: continue
            if (now - j.optLong("ts") > 600_000) break
            if (j.optString("t") == "alarma") return true
        }
        return false
    }

    fun onSms(c: Context, from: String?, body: String) {
        val m = RX.find(body) ?: return
        val ts = m.groupValues[1].toLong()
        if (Fcm.sign("alarma|$ts") != m.groupValues[2]) { Events.init(c); Events.add("SMS de alarma con firma inválida de $from (ignorado)"); return }
        if (from != null) c.getSharedPreferences("vigilancia", 0).edit().putString("tel_auto", from).apply()
        if (System.currentTimeMillis() / 1000 - ts > 3600 || recentAlarm(c)) return
        Vigilancia.onMessage(c, JSONObject().put("t", "alarma").put("ts", System.currentTimeMillis())
            .put("texto", "El teléfono del auto escuchó la alarma (aviso por SMS: allá no hay internet)."))
    }

    fun isCar(c: Context, number: String?): Boolean { val car = digits(carNumber(c)) ?: return false; return digits(number) == car }

    fun onCall(c: Context, number: String?) {
        val car = digits(carNumber(c)) ?: return
        if (digits(number) != car || recentAlarm(c)) return
        Vigilancia.onMessage(c, JSONObject().put("t", "alarma").put("ts", System.currentTimeMillis())
            .put("texto", "Llamada del teléfono del auto: sonó la alarma y allá no hay internet."))
    }
}

class SmsAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(i) ?: return
        val body = msgs.joinToString("") { it.messageBody ?: "" }
        AvisoSinRed.onSms(c, msgs.firstOrNull()?.originatingAddress, body)
    }
}

class CallAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.getStringExtra(TelephonyManager.EXTRA_STATE)) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                @Suppress("DEPRECATION") val n = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER) ?: return
                if (AvisoSinRed.isCar(c, n)) ringingFromCar = true
                AvisoSinRed.onCall(c, n)
            }
            // Contestaste la llamada del auto: alarma reconocida (el auto corta y deja de llamar) y se abre la alerta
            TelephonyManager.EXTRA_STATE_OFFHOOK -> if (ringingFromCar) {
                ringingFromCar = false
                Events.init(c); Events.add("contestaste la llamada del auto: alarma reconocida")
                RelojAviso.ack(c, "contestaste la llamada", force = true)
                runCatching { c.startActivity(Intent(c, AlertActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            TelephonyManager.EXTRA_STATE_IDLE -> ringingFromCar = false
        }
    }

    companion object { @Volatile private var ringingFromCar = false }
}
