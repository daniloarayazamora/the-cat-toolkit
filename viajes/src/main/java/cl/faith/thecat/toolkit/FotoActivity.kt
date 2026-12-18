package cl.faith.thecat.toolkit

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Foto de vigilancia dentro del Toolkit, con la cuenta de Google ya conectada (17-dic, pedido del usuario: abrirla por el
 * navegador pedía elegir la cuenta cada vez). Las fotos las sube la casa, no el Toolkit, así que hace falta permiso de
 * lectura de Drive: Google lo pregunta una sola vez. Lo que no es imagen, o si algo falla, se abre en la app de Drive.
 */
class FotoActivity : Activity() {
    companion object {
        private const val REQ = 41
        private const val DRIVE_LECTURA = "https://www.googleapis.com/auth/drive.readonly"
        fun abrir(c: Context, url: String) {
            if (idDe(url) == null) { AbrirDrive.abrir(c, url); return }
            c.startActivity(Intent(c, FotoActivity::class.java).putExtra("url", url)
                .apply { if (c !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        }
        fun idDe(url: String) = Regex("/d/([A-Za-z0-9_-]{10,})").find(url)?.groupValues?.get(1)
            ?: Regex("[?&]id=([A-Za-z0-9_-]{10,})").find(url)?.groupValues?.get(1)
    }

    private lateinit var img: ImageView
    private lateinit var estado: TextView
    private val url get() = intent.getStringExtra("url") ?: ""

    private fun pedido() = AuthorizationRequest.builder()
        .setRequestedScopes(listOf(Scope(CloudSync.DRIVE_FILE), Scope("email"), Scope(DRIVE_LECTURA))).build()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        img = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK) }
        estado = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER; text = "Bajando la foto…" }
        val barra = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(Button(context).apply { text = "Abrir en Drive"; isAllCaps = false; setOnClickListener { AbrirDrive.abrir(this@FotoActivity, url) } })
            addView(Button(context).apply { text = "Cerrar"; isAllCaps = false; setOnClickListener { finish() } })
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(img, FrameLayout.LayoutParams(-1, -1))
            addView(estado, FrameLayout.LayoutParams(-1, -1))
            addView(barra, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            setOnApplyWindowInsetsListener { v, i -> v.setPadding(0, i.systemWindowInsetTop, 0, i.systemWindowInsetBottom); i }
        })
        cargar()
    }

    private fun cargar() {
        val id = idDe(url) ?: return finish()
        val cache = File(cacheDir, "foto_$id.jpg")
        thread {
            val r = runCatching {
                if (!cache.exists()) {
                    val a = Tasks.await(Identity.getAuthorizationClient(this).authorize(pedido()), 30, TimeUnit.SECONDS)
                    if (a.hasResolution()) {
                        runOnUiThread { estado.text = "Google pide permiso para ver tus fotos de Drive (una sola vez)"
                            startIntentSenderForResult(a.pendingIntent!!.intentSender, REQ, null, 0, 0, 0, null) }
                        return@thread
                    }
                    val c = URL("https://www.googleapis.com/drive/v3/files/$id?alt=media").openConnection() as HttpURLConnection
                    c.connectTimeout = 15_000; c.readTimeout = 60_000
                    c.setRequestProperty("Authorization", "Bearer ${a.accessToken}")
                    try {
                        if (c.responseCode !in 200..299) error("Drive ${c.responseCode}")
                        if (c.contentType?.startsWith("image/") == false) error("no es una foto")
                        val tmp = File(cacheDir, "foto_$id.tmp")
                        c.inputStream.use { i -> tmp.outputStream().use { i.copyTo(it) } }
                        tmp.renameTo(cache)
                    } finally { c.disconnect() }
                }
                // Achicada a lo que cabe en la pantalla (la foto completa de la cámara es grande)
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(cache.path, o)
                val lado = maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 2
                var s = 1; while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= lado) s *= 2
                BitmapFactory.decodeFile(cache.path, BitmapFactory.Options().apply { inSampleSize = s }) ?: error("no se pudo leer la foto")
            }
            runOnUiThread {
                r.onSuccess { img.setImageBitmap(it); estado.text = "" }
                 .onFailure { cache.delete(); estado.text = "No pude bajarla (${it.message}): la abro en Drive"
                     AbrirDrive.abrir(this, url); finish() }
            }
        }
    }

    @Deprecated("startIntentSenderForResult")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != REQ) return
        if (res == RESULT_OK) cargar() else { AbrirDrive.abrir(this, url); finish() }
    }
}
