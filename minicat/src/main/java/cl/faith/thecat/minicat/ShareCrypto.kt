package cl.faith.thecat.minicat

import java.util.Base64
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cifrado del % compartido entre The Cat Toolkit y Mini Cat for Charge (AES-256-GCM). El archivo de Drive es
 * público por enlace: sin la clave (solo en las dos apps, desde local.properties) se ve texto sin sentido.
 * Formato: {"v":2,"iv":"<base64>","datos":"<base64 cifrado+tag>"}.
 */
object ShareCrypto {
    /** Clave en base64 (32 bytes); se puede cambiar en las pruebas. */
    var keyB64: String = BuildConfig.SHARE_KEY
    private fun key() = SecretKeySpec(Base64.getDecoder().decode(keyB64), "AES")

    /** Firma corta (HMAC-SHA256 con la misma clave) para los avisos por el Wi-Fi de la casa. */
    fun sign(msg: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(java.util.Base64.getDecoder().decode(keyB64), "HmacSHA256"))
        return mac.doFinal(msg.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    }

    fun encrypt(plain: String): String {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        val data = c.doFinal(plain.toByteArray())
        return JSONObject().put("v", 2).put("iv", Base64.getEncoder().encodeToString(iv))
            .put("datos", Base64.getEncoder().encodeToString(data)).toString()
    }

    /** Descifra un archivo (la APK de una versión nueva): mismo formato, "datos" son los bytes cifrados. */
    fun decryptBytes(text: String): ByteArray {
        val j = JSONObject(text)
        val iv = Base64.getDecoder().decode(j.getString("iv"))
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        return c.doFinal(Base64.getDecoder().decode(j.getString("datos")))
    }

    /** Descifra; falla si la clave no corresponde o alguien modificó el archivo. */
    fun decrypt(text: String): String {
        val j = JSONObject(text)
        val iv = Base64.getDecoder().decode(j.getString("iv"))
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        return String(c.doFinal(Base64.getDecoder().decode(j.getString("datos"))))
    }
}
