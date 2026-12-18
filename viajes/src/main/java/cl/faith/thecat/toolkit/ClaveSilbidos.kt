package cl.faith.thecat.toolkit

import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Copia de la clave de silbidos en el Moto (17-dic, pedido del usuario: "siempre la olvido"). Va cifrada con una llave del
 * almacén de llaves de Android que solo se abre tras la huella (o el PIN del teléfono) de los últimos 15 s; no sale del
 * teléfono ni va a Drive ni al registro. Guardarla y verla piden la huella.
 */
object ClaveSilbidos {
    private const val ALIAS = "clave_silbidos"
    private fun prefs(c: Context) = c.getSharedPreferences("clave_silbidos", 0)

    fun disponible() = Build.VERSION.SDK_INT >= 30
    fun guardada(c: Context) = prefs(c).contains("dato")

    private fun llave(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            .apply { if (Build.VERSION.SDK_INT >= 30) setUserAuthenticationParameters(15, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL) }
            .build())
        return g.generateKey()
    }

    /** Pide la huella y después corre [ok] (en el hilo principal); [error] con el motivo si se cancela o falla. */
    fun conHuella(a: Activity, titulo: String, ok: () -> Unit, error: (String) -> Unit) {
        if (!disponible()) { error("este teléfono no lo permite"); return }
        // Si el sistema la rechaza (p. ej. sin permiso), avisa en vez de cerrar la app
        runCatching { BiometricPrompt.Builder(a).setTitle(titulo).setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL).build()
            .authenticate(CancellationSignal(), a.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) {
                    runCatching(ok).onFailure { error(it.message ?: it.javaClass.simpleName) }
                }
                override fun onAuthenticationError(code: Int, msg: CharSequence) { error(msg.toString()) }
            }) }.onFailure { error(it.message ?: it.javaClass.simpleName) }
    }

    fun guardar(c: Context, clave: String) {
        val ci = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, llave()) }
        val dato = ci.doFinal(clave.toByteArray())
        prefs(c).edit().putString("iv", Base64.encodeToString(ci.iv, Base64.NO_WRAP))
            .putString("dato", Base64.encodeToString(dato, Base64.NO_WRAP)).apply()
    }

    fun leer(c: Context): String? {
        val p = prefs(c); val iv = p.getString("iv", null) ?: return null; val dato = p.getString("dato", null) ?: return null
        val ci = Cipher.getInstance("AES/GCM/NoPadding")
        ci.init(Cipher.DECRYPT_MODE, llave(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        return String(ci.doFinal(Base64.decode(dato, Base64.NO_WRAP)))
    }
}
