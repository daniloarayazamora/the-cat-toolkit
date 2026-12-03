package cl.faith.thecat.toolkit

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Alerta a pantalla completa cuando suena la alarma del auto: sonido de alarma en bucle hasta tocar "Detener". */
class AlertActivity : Activity() {
    private var player: MediaPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true); setTurnScreenOn(true)
        val j = runCatching { JSONObject(intent.getStringExtra("aviso") ?: "{}") }.getOrDefault(JSONObject())
        val test = j.optString("t") == "prueba"
        val pad = (24 * resources.displayMetrics.density).toInt()
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(pad, pad, pad, pad)
            setBackgroundColor(if (test) Color.rgb(30, 60, 110) else Color.rgb(150, 0, 0))
            addView(TextView(context).apply {
                text = if (test) "Prueba del aviso del auto" else "🚨 Sonó la alarma del auto"
                textSize = 28f; setTypeface(typeface, Typeface.BOLD); setTextColor(Color.WHITE); gravity = Gravity.CENTER
            })
            addView(TextView(context).apply {
                text = Vigilancia.split(j).first + "\n" + SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(j.optLong("ts")))
                textSize = 18f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, pad, 0, pad)
            })
            j.optString("url").takeIf { it.isNotEmpty() }?.let { url ->
                addView(Button(context).apply { text = "Ver fotos y audio"; setOnClickListener { stop(); startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } })
            }
            addView(Button(context).apply { text = "🚨 Sirena en el auto (1 min)"; setOnClickListener {
                stop(); kotlin.concurrent.thread { runCatching { Vigilancia.command("sirena", org.json.JSONObject().put("arg", "60")) } }
                android.widget.Toast.makeText(context, "Pedido: la sirena suena 1 minuto.", android.widget.Toast.LENGTH_LONG).show() } })
            addView(Button(context).apply { text = "Vigilancia del auto"; setOnClickListener { stop(); startActivity(Intent(context, VigilanciaActivity::class.java)) } })
            addView(Button(context).apply { text = "Detener"; textSize = 22f; setOnClickListener { stop(); getSystemService(android.app.NotificationManager::class.java).cancel(70); finish() } })
        })
        player = runCatching {
            MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
                setDataSource(this@AlertActivity, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
                isLooping = !test; prepare(); start()
            }
        }.getOrNull()
    }

    /** Calla el sonido; la notificación queda hasta "Detener" (o su botón Apagar). */
    private fun stop() { runCatching { player?.stop(); player?.release() }; player = null }
    override fun onDestroy() { stop(); super.onDestroy() }
    /** Tocaste la pantalla de alarma: ya la estás revisando (la alerta se abre sola, así que abrirla no cuenta). */
    override fun onUserInteraction() { super.onUserInteraction(); RelojAviso.ack(this, "pantalla de alarma") }
}
