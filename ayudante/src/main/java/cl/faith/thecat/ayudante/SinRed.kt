package cl.faith.thecat.ayudante

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.telecom.TelecomManager
import android.telephony.SmsManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Aviso de alarma sin internet (con chip): un SMS firmado al número del dueño y después una llamada que se corta sola
 * a los 30 s. El Moto reconoce el SMS por la firma (nadie más puede imitarlo) y aprende el número de este teléfono,
 * así que si el SMS no llega, la llamada desde este número también la toma como alarma. Una vez cada 10 min como máximo.
 */
object SinRed {
    private var lastAt = 0L

    fun owner(c: Context): String? = c.getSharedPreferences("vigilancia", 0).getString("tel_dueno", null)?.takeIf { it.isNotBlank() }

    /** SMS + llamada. Devuelve qué se hizo (para el registro). */
    @SuppressLint("MissingPermission")
    fun alert(c: Context, log: (String) -> Unit, force: Boolean = false): String {
        val tel = owner(c) ?: return "sin número del dueño (configúralo desde el Moto)".also(log)
        val now = System.currentTimeMillis()
        if (!force && now - lastAt < 600_000) return "SMS y llamada ya hechos hace poco"
        lastAt = now
        val sms = sms(c, tel)
        log("sin red: $sms")
        Thread.sleep(8_000)   // que el SMS llegue antes que la llamada
        val call = call(c, tel, 30)
        log("sin red: $call")
        return "$sms, $call"
    }

    /** SMS firmado de alarma (el Moto lo reconoce por la firma). */
    fun sms(c: Context, tel: String): String {
        val now = System.currentTimeMillis(); val ts = now / 1000
        val hora = SimpleDateFormat("HH:mm", Locale.US).format(Date(now))
        // Texto corto y sin tildes ni emojis: cabe en un solo SMS
        val body = "Alarma del auto $hora [JAC-ALARMA $ts ${Fcm.sign("alarma|$ts")}]"
        return runCatching { c.getSystemService(SmsManager::class.java).sendTextMessage(tel, null, body, null, null); "SMS enviado" }
            .getOrElse { "SMS falló: ${it.message}" }
    }

    /** Llama al número y corta sola a los [seconds] s (bloqueante). */
    @SuppressLint("MissingPermission")
    fun call(c: Context, tel: String, seconds: Int, stopIf: () -> Boolean = { false }): String = runCatching {
        c.startActivity(Intent(Intent.ACTION_CALL, Uri.parse("tel:$tel")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        // Corta antes si la alarma ya se reconoció (contestaste: el Moto manda "visto")
        val end = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < end && !stopIf()) Thread.sleep(1_000)
        @Suppress("DEPRECATION") c.getSystemService(TelecomManager::class.java).endCall()
        "llamada hecha"
    }.getOrElse { "llamada falló: ${it.message}" }
}
