package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** ☰ → Google: conectar la cuenta, abrir la planilla o la carpeta del Drive, subir o respaldar ahora. */
class CloudActivity : Activity() {
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        val scroll = ScrollView(this).apply { addView(list) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            }
            insets
        }
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        CloudSync.listener = { runOnUiThread { render() } }
        render()
    }

    override fun onPause() { CloudSync.listener = null; super.onPause() }

    private fun connect() {
        Identity.getAuthorizationClient(this).authorize(CloudSync.request())
            .addOnSuccessListener { r ->
                if (r.hasResolution()) startIntentSenderForResult(r.pendingIntent!!.intentSender, REQ, null, 0, 0, 0, null)
                else onAuthorized(r)
            }
            .addOnFailureListener { Toast.makeText(this, "No se pudo conectar: ${it.message}", Toast.LENGTH_LONG).show() }
    }

    @Deprecated("startIntentSenderForResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ) return
        runCatching { Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data) }
            .onSuccess { onAuthorized(it) }
            .onFailure { Toast.makeText(this, "No se conectó: ${it.message}", Toast.LENGTH_LONG).show() }
    }

    private fun onAuthorized(r: AuthorizationResult) {
        val t = r.accessToken ?: run { Toast.makeText(this, "Google no entregó permiso", Toast.LENGTH_LONG).show(); return }
        Toast.makeText(this, "Conectado. Creando la planilla y el primer respaldo…", Toast.LENGTH_LONG).show()
        CloudSync.onConnected(this, t)
        render()
    }

    private fun render() {
        list.removeAllViews()
        list.addView(TextView(this).apply { textSize = 22f; setTypeface(typeface, Typeface.BOLD); text = "Google (nube)" })
        // Estado de la conexión, bien visible
        val on = CloudSync.connected(this)
        val problem = CloudSync.status?.contains("volver a conectar") == true
        list.addView(TextView(this).apply {
            textSize = 17f; setTypeface(typeface, Typeface.BOLD); setPadding(0, 12, 0, 0)
            setTextColor(when { !on -> android.graphics.Color.GRAY; problem -> android.graphics.Color.rgb(230, 150, 40); else -> android.graphics.Color.rgb(60, 180, 90) })
            text = when {
                !on -> "⚪ No conectada"
                problem -> "🟠 Conectada, pero Google pide volver a autorizar"
                else -> "🟢 Conectada como ${CloudSync.account(this@CloudActivity) ?: "tu cuenta"}"
            }
        })
        val fmt = SimpleDateFormat("dd-MM HH:mm", Locale.US)
        fun ago(ms: Long) = if (ms > 0) fmt.format(Date(ms)) else "todavía no"
        list.addView(TextView(this).apply {
            textSize = 15f; setPadding(0, 16, 0, 16)
            text = if (!CloudSync.connected(this@CloudActivity))
                (if (Edition.amigos) "Guarda en tu Google Drive una planilla con tus viajes y sus tips (se actualiza al terminar cada uno) " else "Guarda en tu Google Drive una planilla con tus viajes y cargas (se actualiza al terminar cada uno) ") +
                    "y un respaldo diario de los datos de la app.\n\nLa app solo puede ver los archivos que ella misma crea."
            else buildString {
                append("Planilla actualizada: ${ago(CloudSync.lastSheetMs(this@CloudActivity))}")
                append("\nÚltimo respaldo: ${ago(CloudSync.lastBackupMs(this@CloudActivity))}")
                CloudSync.status?.let { append("\n⚠ $it") }
            }
        })
        fun button(label: String, f: () -> Unit) = list.addView(Button(this).apply { isAllCaps = false; textSize = 17f; text = label; setOnClickListener { f() } })
        if (!CloudSync.connected(this)) { button("Conectar con Google") { connect() }; return }
        CloudSync.sheetUrl(this)?.let { u -> button("📊 Abrir planilla") { open(u) } }
        CloudSync.folderUrl(this)?.let { u -> button("📁 Abrir carpeta en Drive") { open(u) } }
        CloudSync.sharedId(this)?.let { id ->
            button("🐱 Copiar enlace para Mini Cat") {
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Mini Cat", "https://drive.google.com/file/d/$id/view"))
                toast("Enlace copiado")
            }
        }
        if (Charger.configured(this) && Config.shareKey(this).isNotEmpty()) button("📱 Vincular Mini Cat (QR)") { PairingQr.show(this) }
        button("⬆ Actualizar planilla ahora") { CloudSync.syncNow(this, backup = false); toast("Subiendo…") }
        button("💾 Respaldar ahora") { CloudSync.syncNow(this, backup = true); toast("Respaldando…") }
        // Boletas de carga y de Chilquinta (script de Google): busca nuevas en Gmail y las cruza con las cargas
        button("🧾 Actualizar boletas") {
            toast("Buscando boletas en tu correo… (puede tardar un par de minutos)")
            CloudSync.refreshReceipts(this) { msg -> runOnUiThread { toast(msg); render() } }
        }
        if (CloudSync.status?.contains("volver a conectar") == true) button("Volver a conectar con Google") { connect() }
        button("Desconectar de Google") {
            AlertDialog.Builder(this).setTitle("¿Desconectar de Google?")
                .setMessage("Dejan de subirse la planilla, los respaldos y el % para Mini Cat. Lo ya subido queda en tu Drive.")
                .setPositiveButton("Desconectar") { _, _ -> CloudSync.disconnect(this); render() }
                .setNegativeButton("Cancelar", null).show()
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun open(u: String) = startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))

    companion object { private const val REQ = 41 }
}
