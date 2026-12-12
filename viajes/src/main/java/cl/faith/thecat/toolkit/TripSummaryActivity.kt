package cl.faith.thecat.toolkit

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Ventana con el resumen del viaje recién terminado (en vez de una notificación). */
class TripSummaryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setFinishOnTouchOutside(true)
        val id = intent.getLongExtra(EXTRA_ID, 0)
        val trip = Store(this).all().firstOrNull { it.optLong("id") == id } ?: Store(this).latest()
        val d = resources.displayMetrics.density
        val pad = (20 * d).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad / 2) }
        box.addView(TextView(this).apply {
            textSize = 22f; setTypeface(typeface, Typeface.BOLD)
            text = "Detalle del viaje"
        })
        if (trip == null) {
            box.addView(TextView(this).apply { textSize = 16f; text = "No hay viajes guardados." })
        } else {
            box.addView(TextView(this).apply {
                textSize = 14f; alpha = 0.7f
                val fmt = SimpleDateFormat("EEE d MMM, HH:mm", Locale("es", "CL"))
                text = fmt.format(Date(trip.optLong("inicio"))) + " – " + SimpleDateFormat("HH:mm", Locale.US).format(Date(trip.optLong("fin")))
            })
            box.addView(TextView(this).apply {
                textSize = 17f; setPadding(0, pad / 2, 0, 0)
                text = Store.longText(trip)
            })
        }
        // El mapa del recorrido (8-dic: salió de la lista de viajes para despejarla)
        if (trip != null && (TripRoute.file(this, trip.optLong("id")).exists() ||
                (Places.latLon(trip, "ini_lat", "ini_lon") != null && Places.latLon(trip, "fin_lat", "fin_lon") != null)))
            box.addView(Button(this).apply {
                text = "🗺 Ver recorrido en Maps"; isAllCaps = false
                setOnClickListener { TripRoute.mapsUrl(this@TripSummaryActivity, trip)?.let { u -> startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u))) } }
            })
        val buttons = LinearLayout(this).apply { setPadding(0, pad / 2, 0, 0) }
        buttons.addView(Button(this).apply {
            text = "Ver viajes"; isAllCaps = false
            setOnClickListener { startActivity(Intent(this@TripSummaryActivity, HistoryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); finish() }   // 12-dic: a la tarea de la app (antes quedaba en la del resumen, fuera de recientes)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        buttons.addView(Button(this).apply {
            text = "Cerrar"; isAllCaps = false
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(buttons)
        setContentView(ScrollView(this).apply { addView(box) })
    }

    companion object { const val EXTRA_ID = "id" }
}
