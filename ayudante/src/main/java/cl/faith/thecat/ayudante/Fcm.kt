package cl.faith.thecat.ayudante

import android.content.Context
import android.util.Base64
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec

/**
 * Avisos entre el Moto y el teléfono cámara del auto por Firebase Cloud Messaging (gratis), sin servidor propio:
 * cada teléfono escucha un "tema" de nombre secreto (derivado de la clave compartida) y el otro le publica ahí.
 * Para publicar se usa la cuenta de servicio del proyecto (en BuildConfig, desde un archivo privado fuera del repo).
 * Los mensajes van firmados (HMAC con la clave compartida) y se descartan si la firma o la hora no calzan.
 * (Este archivo es igual en la app del Moto y en el Ayudante, salvo el paquete.)
 */
object Fcm {
    /** Tema donde el Moto recibe avisos del auto, y donde el teléfono cámara recibe órdenes. */
    val TOPIC_ALERTS get() = topic("avisos")
    val TOPIC_COMMANDS get() = topic("ordenes")

    val configured get() = BuildConfig.FCM_PROJECT.isNotEmpty() && BuildConfig.FCM_APP_ID.isNotEmpty() && BuildConfig.SHARE_KEY.isNotEmpty()

    private fun topic(kind: String): String {
        val h = MessageDigest.getInstance("SHA-256").digest((BuildConfig.SHARE_KEY + "|fcm|" + kind).toByteArray())
        return "auto_" + h.take(10).joinToString("") { "%02x".format(it) }
    }

    /** Inicializa Firebase con los datos del proyecto (sin el plugin google-services) y se suscribe a [topic]. */
    fun init(c: Context, topic: String, log: (String) -> Unit = {}) {
        if (!configured) return
        if (FirebaseApp.getApps(c).isEmpty()) FirebaseApp.initializeApp(c, FirebaseOptions.Builder()
            .setProjectId(BuildConfig.FCM_PROJECT).setApiKey(BuildConfig.FCM_API_KEY)
            .setApplicationId(BuildConfig.FCM_APP_ID).setGcmSenderId(BuildConfig.FCM_SENDER).build())
        FirebaseMessaging.getInstance().subscribeToTopic(topic)
            .addOnCompleteListener { log(if (it.isSuccessful) "Firebase: escuchando" else "Firebase: no se pudo suscribir (${it.exception?.message})") }
    }

    /** Firma HMAC-SHA256 (12 bytes en hex) con la clave compartida de local.properties. */
    private fun sign(m: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(Base64.decode(BuildConfig.SHARE_KEY, Base64.DEFAULT), "HmacSHA256"))
        return mac.doFinal(m.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    }

    /** Arma el mensaje firmado: {"m": json, "s": firma}. */
    fun pack(type: String, fields: JSONObject = JSONObject()): Map<String, String> {
        val m = fields.put("t", type).put("ts", System.currentTimeMillis()).toString()
        return mapOf("m" to m, "s" to sign(m))
    }

    /** Verifica la firma y que no tenga más de 15 min; devuelve el JSON o null. */
    fun unpack(data: Map<String, String>): JSONObject? {
        val m = data["m"] ?: return null
        if (data["s"] != sign(m)) return null
        val j = runCatching { JSONObject(m) }.getOrNull() ?: return null
        return j.takeIf { kotlin.math.abs(System.currentTimeMillis() - it.optLong("ts")) < 15 * 60_000 }
    }

    private var token: String? = null
    private var tokenUntil = 0L

    /** Token OAuth de la cuenta de servicio (JWT firmado con su clave privada), guardado ~50 min. */
    @Synchronized private fun accessToken(): String {
        token?.takeIf { System.currentTimeMillis() < tokenUntil }?.let { return it }
        val now = System.currentTimeMillis() / 1000
        fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val head = b64("""{"alg":"RS256","typ":"JWT"}""".toByteArray())
        val claims = b64(JSONObject().put("iss", BuildConfig.FCM_SA_EMAIL)
            .put("scope", "https://www.googleapis.com/auth/firebase.messaging")
            .put("aud", "https://oauth2.googleapis.com/token").put("iat", now).put("exp", now + 3600).toString().toByteArray())
        val pem = BuildConfig.FCM_SA_KEY.replace("\\n", "\n").lines().filter { !it.startsWith("-----") }.joinToString("")
        val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.decode(pem, Base64.DEFAULT)))
        val sig = Signature.getInstance("SHA256withRSA").apply { initSign(key); update("$head.$claims".toByteArray()) }.sign()
        val jwt = "$head.$claims.${b64(sig)}"
        val r = post("https://oauth2.googleapis.com/token", "application/x-www-form-urlencoded",
            "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=$jwt", null)
        token = JSONObject(r).getString("access_token"); tokenUntil = System.currentTimeMillis() + 50 * 60_000
        return token!!
    }

    /** Publica en un tema, con prioridad alta (despierta al teléfono aunque esté en reposo). Bloqueante. */
    fun send(topic: String, data: Map<String, String>) {
        if (!configured || BuildConfig.FCM_SA_KEY.isEmpty()) throw IllegalStateException("Firebase no configurado")
        val msg = JSONObject().put("message", JSONObject().put("topic", topic)
            .put("data", JSONObject(data as Map<*, *>))
            .put("android", JSONObject().put("priority", "HIGH").put("ttl", "900s")))
        post("https://fcm.googleapis.com/v1/projects/${BuildConfig.FCM_PROJECT}/messages:send", "application/json",
            msg.toString(), accessToken())
    }

    private fun post(url: String, type: String, body: String, bearer: String?): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000; c.readTimeout = 20_000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", type)
            bearer?.let { c.setRequestProperty("Authorization", "Bearer $it") }
            c.outputStream.use { it.write(body.toByteArray()) }
            val ok = c.responseCode in 200..299
            val text = (if (ok) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
            if (!ok) throw java.io.IOException("HTTP ${c.responseCode}: ${text.take(200)}")
            return text
        } finally { c.disconnect() }
    }
}
