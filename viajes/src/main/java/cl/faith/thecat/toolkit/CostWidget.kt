package cl.faith.thecat.toolkit

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.widget.RemoteViews

/** Widget de costos (21-dic, pedido del usuario): capex de los créditos, opex y la comparación con un Kia Morning. */
class CostWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = render(context, manager, ids)

    companion object {
        fun updateAll(c: Context) {
            val m = AppWidgetManager.getInstance(c)
            val ids = m.getAppWidgetIds(ComponentName(c, CostWidget::class.java))
            if (ids.isNotEmpty()) render(c, m, ids)
        }

        private fun render(c: Context, m: AppWidgetManager, ids: IntArray) {
            val v = RemoteViews(c.packageName, R.layout.widget_costos)
            val k = Finance.costs(c)
            if (k == null) {
                v.setTextViewText(R.id.wc_capex, "Sin datos: abre la app con Google conectado")
                v.setTextViewText(R.id.wc_opex, ""); v.setTextViewText(R.id.wc_vs, "")
            } else {
                val df = java.text.SimpleDateFormat("MM-yyyy", java.util.Locale.US)
                val pct = if (k.capexTotal > 0) (k.capexPaid * 100 / k.capexTotal).toInt() else 0
                v.setTextViewText(R.id.wc_capex, "Capex ${Finance.pesos(k.capexPaid)} de ${Finance.pesos(k.capexTotal)} ($pct %)")
                v.setProgressBar(R.id.wc_bar, 100, pct, false)
                v.setTextViewText(R.id.wc_falta, "Falta ${Finance.pesos(k.capexLeft)} · ${Finance.pesos(k.monthly)}/mes" +
                    (k.nextFinal?.let { (ms, x) -> " · final ${Finance.pesos(x)} ${df.format(java.util.Date(ms))}" } ?: ""))
                v.setTextViewText(R.id.wc_opex, "Opex ${Finance.pesos(k.opexTotal)} · ${Finance.MONTHS} meses ${Finance.pesos(k.opexRecent)}")
                v.setTextViewText(R.id.wc_vs, (if (k.vsMorning >= 0) "vs Morning: +" else "vs Morning: −") + Finance.pesos(kotlin.math.abs(k.vsMorning)))
                v.setTextColor(R.id.wc_vs, if (k.vsMorning >= 0) 0xFF50C86E.toInt() else 0xFFE6645A.toInt())
            }
            v.setOnClickPendingIntent(R.id.wc_root, PendingIntent.getActivity(c, 3, Atras.abrirApp(c),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            m.updateAppWidget(ids, v)
        }
    }
}
