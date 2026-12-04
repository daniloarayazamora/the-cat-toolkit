package cl.faith.thecat.toolkit

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews

/** Widget de pantalla de inicio: % estimado del auto con barra de progreso, potencia y tiempo restante. */
class ChargeWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        Config.init(context)
        runCatching { ReceiverService.start(context) }   // el servicio es el que lee el cargador
        render(context, manager, ids)
    }

    companion object {
        /** Lo llama el servicio en cada lectura del cargador. */
        fun updateAll(c: Context) {
            val m = AppWidgetManager.getInstance(c)
            val ids = m.getAppWidgetIds(ComponentName(c, ChargeWidget::class.java))
            if (ids.isNotEmpty()) render(c, m, ids)
        }

        private fun render(c: Context, m: AppWidgetManager, ids: IntArray) {
            val s = ChargeSummary.from(c)
            val v = RemoteViews(c.packageName, R.layout.widget_carga)
            val exact = s.soc != null && Charger.socExact(c) && Charger.estimatedSoc?.let { kotlin.math.round(it).toInt() } == s.soc
            v.setTextViewText(R.id.w_soc, s.soc?.let { (if (exact) "" else "≈ ") + "$it %" } ?: "— %")
            v.setTextViewText(R.id.w_title, if (s.active) "Cargando" else s.title.substringAfter(" · ", s.title))
            v.setProgressBar(R.id.w_bar, 100, s.soc ?: 0, false)
            v.setViewVisibility(R.id.w_bar, if (s.soc != null) View.VISIBLE else View.INVISIBLE)
            v.setTextViewText(R.id.w_detail, s.detail)
            v.setTextViewText(R.id.w_eta, s.eta ?: if (s.goal < 100) "meta ${s.goal} %" else "")
            // Con la pila: solo la pila (y el estado si no está cargando), como en la notificación
            PilaImagen.bitmap(c)?.let { pila ->
                v.setImageViewBitmap(R.id.w_pila, pila)
                v.setViewVisibility(R.id.w_pila, View.VISIBLE)
                for (id in intArrayOf(R.id.w_soc, R.id.w_bar, R.id.w_detail, R.id.w_eta)) v.setViewVisibility(id, View.GONE)
                val rest = s.title.replace(Regex("^Auto (≈ )?\\d+ %( → \\d+ %)?( · )?"), "")
                v.setTextViewText(R.id.w_title, rest)
                v.setViewVisibility(R.id.w_title, if (rest.isEmpty() || s.active) View.GONE else View.VISIBLE)
            }
            v.setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(c, 1, Intent(c, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            m.updateAppWidget(ids, v)
        }
    }
}
