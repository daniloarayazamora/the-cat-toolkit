package cl.faith.thecat.toolkit

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Abre un enlace de Drive en la app de Drive (17-dic, pedido del usuario: cada foto de vigilancia pedía elegir la cuenta,
 * porque el navegador no sabe cuál de las cuentas del teléfono usar; la app de Drive usa la suya). Sin la app, o si no
 * lo acepta, se abre como antes.
 */
object AbrirDrive {
    fun abrir(c: Context, url: String) {
        val u = Uri.parse(url)
        val nueva = { i: Intent -> if (c !is android.app.Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); i }
        if (u.host?.endsWith("drive.google.com") == true || u.host?.endsWith("docs.google.com") == true) {
            if (runCatching { c.startActivity(nueva(Intent(Intent.ACTION_VIEW, u).setPackage("com.google.android.apps.docs"))) }.isSuccess) return
        }
        c.startActivity(nueva(Intent(Intent.ACTION_VIEW, u)))
    }
}
