package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Una foto: la imagen, cuándo, dónde y el link a Google Maps. */
class PhotoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.getStringExtra("uri") ?: run { finish(); return }
        val p = Photos.all(this).firstOrNull { it.uri.toString() == uri }?.let { Photos.coordsFromExif(this, it) } ?: run { finish(); return }
        val es = Locale("es", "CL")
        val pad = (12 * resources.displayMetrics.density).toInt()
        val w = resources.displayMetrics.widthPixels
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        list.addView(ImageView(this).apply {
            adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(Photos.bitmap(this@PhotoActivity, p.uri, w))
        }, LinearLayout.LayoutParams(-1, -2))
        list.addView(TextView(this).apply {
            textSize = 17f; setTypeface(typeface, Typeface.BOLD); setPadding(0, pad, 0, 0)
            text = SimpleDateFormat("EEEE d 'de' MMMM yyyy, HH:mm", es).format(Date(p.tMs)).replaceFirstChar { it.uppercase() }
        })
        list.addView(TextView(this).apply {
            textSize = 15f; setTextIsSelectable(true)
            text = if (p.lat != null && p.lon != null)
                String.format(Locale.US, "%.6f, %.6f", p.lat, p.lon) + (p.accuracy?.let { String.format(es, "  (± %.0f m)", it) } ?: "")
            else "Sin ubicación (no había GPS al sacarla)"
        })
        p.mapsUrl?.let { url ->
            list.addView(TextView(this).apply {
                textSize = 17f; setPadding(0, pad, 0, pad); setTextColor(0xFF8AB4F8.toInt())
                text = "📍 Ver en Google Maps"
                setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            })
        }
        list.addView(Button(this).apply {
            text = "Borrar foto (también de la galería)"; isAllCaps = false
            setOnClickListener {
                AlertDialog.Builder(this@PhotoActivity).setTitle("¿Borrar esta foto?")
                    .setPositiveButton("Borrar") { _, _ ->
                        if (Photos.delete(this@PhotoActivity, p)) finish()
                        else android.widget.Toast.makeText(this@PhotoActivity, "Esta foto es de una instalación anterior: bórrala desde Google Fotos", android.widget.Toast.LENGTH_LONG).show()
                    }
                    .setNegativeButton("Cancelar", null).show()
            }
        })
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
}
