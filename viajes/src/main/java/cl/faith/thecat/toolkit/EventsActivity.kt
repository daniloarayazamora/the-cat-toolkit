package cl.faith.thecat.toolkit

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** ☰ → Registro: lo último primero. */
class EventsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Events.init(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val log = TextView(this).apply { textSize = 13f; setTextIsSelectable(true); typeface = android.graphics.Typeface.MONOSPACE }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad)
            addView(TextView(context).apply {
                textSize = 18f; setTypeface(typeface, android.graphics.Typeface.BOLD)
                text = "Registro"
            })
            addView(TextView(context).apply {
                textSize = 14f
                text = "Android Auto: " + when (CarLink.connected) { true -> "conectado"; false -> "desconectado"; null -> "sin dato" } +
                    "\nViaje: " + (if (Drive.active) "en curso" else "no") +
                    "\nMostrar sobre otras apps: " + (if (android.provider.Settings.canDrawOverlays(context)) "sí" else "NO") +
                    "\nVentanita: " + (if (Drive.bubbleOn(context)) "sí" else "no") +
                    " · Automático: " + (if (Drive.autoOn(context)) "sí" else "no")
            })
            addView(Button(context).apply { text = "Borrar registro"; isAllCaps = false; setOnClickListener { Events.clear(); log.text = "" } })
            addView(log)
        }
        log.text = Events.text()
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
