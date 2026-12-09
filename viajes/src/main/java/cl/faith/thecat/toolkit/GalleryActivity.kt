package cl.faith.thecat.toolkit

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

/** ☰ → Fotos: cuadrícula de 3 columnas, la más nueva primero; un toque abre la foto. */
class GalleryActivity : Activity() {
    private val exec = Executors.newSingleThreadExecutor()
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (12 * resources.displayMetrics.density).toInt()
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
        // Tras reinstalar, las fotos anteriores ya no son "de la app": hace falta el permiso de fotos para verlas
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !asked) { asked = true; requestPermissions(arrayOf(android.Manifest.permission.READ_MEDIA_IMAGES, android.Manifest.permission.ACCESS_MEDIA_LOCATION), 1) }
        render()
    }
    private var asked = false

    override fun onRequestPermissionsResult(rc: Int, p: Array<String>, r: IntArray) { super.onRequestPermissionsResult(rc, p, r); render() }

    private fun render() {
        list.removeAllViews()
        list.addView(TextView(this).apply { textSize = 22f; setTypeface(typeface, Typeface.BOLD); text = "Fotos" })
        val photos = Photos.all(this)
        if (photos.isEmpty()) {
            list.addView(TextView(this).apply {
                textSize = 15f; setPadding(0, 24, 0, 0)
                text = "Todavía no hay fotos.\n\nToca el botón flotante 📷 (se pone con \"📷 Fotos\" en la pantalla principal): saca una foto cuadrada con la cámara trasera y guarda dónde estabas.\n\n" +
                    "Quedan en la galería del teléfono (Imágenes › Lugares) y no se borran si desinstalas la app."
            })
            return
        }
        list.addView(TextView(this).apply { textSize = 14f; alpha = 0.8f; text = "${photos.size} fotos · en la galería: Imágenes › Lugares"; setPadding(0, 4, 0, 12) })
        val cols = 3
        val gap = (4 * resources.displayMetrics.density).toInt()
        val cell = (resources.displayMetrics.widthPixels - list.paddingLeft - list.paddingRight) / cols - 2 * gap
        val grid = GridLayout(this).apply { columnCount = cols }
        for (p in photos) {
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFF333333.toInt())
                setOnClickListener { startActivity(Intent(this@GalleryActivity, PhotoActivity::class.java).putExtra("uri", p.uri.toString())) }
            }
            grid.addView(iv, GridLayout.LayoutParams().apply { width = cell; height = cell; setMargins(gap, gap, gap, gap) })
            exec.execute {
                val bmp = Photos.bitmap(this, p.uri, cell)
                runOnUiThread { iv.setImageBitmap(bmp) }
            }
        }
        list.addView(grid)
    }

    override fun onDestroy() { exec.shutdown(); super.onDestroy() }
}
