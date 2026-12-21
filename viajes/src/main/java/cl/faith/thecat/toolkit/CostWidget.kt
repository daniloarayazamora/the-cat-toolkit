package cl.faith.thecat.toolkit

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.view.View
import android.widget.RemoteViews

/** Widget "Costos del auto" (21-dic, pedido del usuario): la misma tabla del balance de la app (total y 6 meses). */
class CostWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = render(context, manager, ids)

    companion object {
        private val R_ROW = intArrayOf(R.id.wt_r0, R.id.wt_r1, R.id.wt_r2, R.id.wt_r3, R.id.wt_r4, R.id.wt_r5, R.id.wt_r6, R.id.wt_r7)
        private val R_L = intArrayOf(R.id.wt_l0, R.id.wt_l1, R.id.wt_l2, R.id.wt_l3, R.id.wt_l4, R.id.wt_l5, R.id.wt_l6, R.id.wt_l7)
        private val R_A = intArrayOf(R.id.wt_a0, R.id.wt_a1, R.id.wt_a2, R.id.wt_a3, R.id.wt_a4, R.id.wt_a5, R.id.wt_a6, R.id.wt_a7)
        private val R_B = intArrayOf(R.id.wt_b0, R.id.wt_b1, R.id.wt_b2, R.id.wt_b3, R.id.wt_b4, R.id.wt_b5, R.id.wt_b6, R.id.wt_b7)

        fun updateAll(c: Context) {
            val m = AppWidgetManager.getInstance(c)
            val ids = m.getAppWidgetIds(ComponentName(c, CostWidget::class.java))
            if (ids.isNotEmpty()) render(c, m, ids)
        }

        private fun render(c: Context, m: AppWidgetManager, ids: IntArray) {
            val v = RemoteViews(c.packageName, R.layout.widget_costos)
            val rows = Finance.table(c) ?: emptyList()
            val green = 0xFF50C86E.toInt(); val red = 0xFFE6645A.toInt()
            v.setTextViewText(R.id.wt_meses, "${Finance.MONTHS} meses")
            for (i in R_ROW.indices) {
                val r = rows.getOrNull(i)
                v.setViewVisibility(R_ROW[i], if (r == null) View.GONE else View.VISIBLE)
                if (r == null) continue
                v.setTextViewText(R_L[i], r.label)
                for ((id, x) in listOf(R_A[i] to r.total, R_B[i] to r.recent)) {
                    v.setTextViewText(id, (if (r.kind == 2 && x > 0 && r.label != "Neto") "+" else "") + Finance.pesos(x))
                    v.setTextColor(id, when (r.kind) { 0 -> green; 1 -> red; else -> if (x >= 0) green else red })
                }
            }
            v.setTextViewText(R.id.wc_falta, if (rows.isEmpty()) "Sin datos: abre la app con Google conectado" else Finance.capexLeft(c) ?: "")
            v.setOnClickPendingIntent(R.id.wc_root, PendingIntent.getActivity(c, 3, Atras.abrirApp(c),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            m.updateAppWidget(ids, v)
        }
    }
}
