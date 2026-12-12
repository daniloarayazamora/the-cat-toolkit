package cl.faith.thecat.toolkit

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Pantalla de manejo a pantalla completa: flecha y pendiente grandes con su color, SUBE/BAJA/PLANO,
 * perfil del último km y el viaje. Sin consejos. Abajo: iniciar/terminar, voz, ventanita flotante, detección automática.
 */
@SuppressLint("SetTextI18n")
class DriveActivity : Activity() {
    private lateinit var big: TextView
    private lateinit var advice: TextView
    private lateinit var profile: HorizonView
    private lateinit var bumps: ResaltosBar
    private lateinit var trip: TextView
    private lateinit var status: TextView
    private lateinit var startBtn: Button
    private lateinit var voiceBtn: Button
    private lateinit var bubbleBtn: Button
    private lateinit var awakeBtn: Button
    private lateinit var autoBtn: Button
    private lateinit var modoBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val d = resources.displayMetrics.density
        fun tv(size: Float, bold: Boolean = false) = TextView(this).apply {
            textSize = size; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }
        big = tv(84f, true)
        advice = tv(30f, true)
        // La misma montañita de la ventanita: 500 m atrás, 4 km adelante y tu posición (punto blanco y raya)
        profile = HorizonView(this)
        bumps = ResaltosBar(this)
        trip = tv(17f).apply { setTextColor(Color.LTGRAY) }
        status = tv(16f).apply { setTextColor(Color.GRAY) }
        fun btn(onClick: () -> Unit) = Button(this).apply { isAllCaps = false; setOnClickListener { onClick() } }
        startBtn = btn {
            if (Drive.active) Drive.stop(this)
            else if (!Drive.hasLocation(this)) requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1)
            else { ReceiverService.start(this); Drive.start(this, manual = true) }
            render()
        }
        voiceBtn = btn { Drive.setVoice(this, !Drive.voice(this)); render() }
        bubbleBtn = btn { toggleBubble() }
        autoBtn = btn { toggleAuto() }
        modoBtn = btn { Modo.next(this); render() }
        awakeBtn = btn { Drive.setAwake(this, !Drive.awakeOn(this)); render() }
        val recal = btn {
            AlertDialog.Builder(this).setTitle("Recalibrar la pendiente")
                .setMessage("Se borra la calibración y se vuelve a aprender sola: en la próxima detención (teléfono quieto en el soporte) " +
                    "y al acelerar con decisión en línea recta.\n\nNormalmente no hace falta: si mueves el teléfono en el soporte, lo nota solo.")
                .setPositiveButton("Recalibrar") { _, _ -> Drive.recalibrate() }
                .setNegativeButton("Cancelar", null).show()
        }.apply { text = "Recalibrar" }

        val row1 = LinearLayout(this).apply { addView(startBtn, lp()); addView(voiceBtn, lp()); addView(awakeBtn, lp()) }
        val row2 = LinearLayout(this).apply { addView(bubbleBtn, lp()); addView(autoBtn, lp()); addView(recal, lp()) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            val p = (16 * d).toInt(); setPadding(p, p, p, p)
            addView(big, LinearLayout.LayoutParams(-1, 0, 3f))
            addView(advice, LinearLayout.LayoutParams(-1, -2))
            addView(profile, LinearLayout.LayoutParams(-1, ((150 + HorizonView.STRIP_DP) * d).toInt()).apply { topMargin = (12 * d).toInt() })
            addView(bumps, LinearLayout.LayoutParams(-1, (ResaltosBar.H_DP * d).toInt()).apply { topMargin = (4 * d).toInt() })
            addView(trip, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * d).toInt() })
            addView(status, LinearLayout.LayoutParams(-1, -2))
            addView(View(context), LinearLayout.LayoutParams(-1, 0, 1f))
            addView(modoBtn, LinearLayout.LayoutParams(-1, -2))
            addView(row1); addView(row2)
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                val p = (16 * d).toInt()
                v.setPadding(b.left + p, b.top + p, b.right + p, b.bottom + p)
            }
            insets
        }
        setContentView(root)
    }

    private fun lp() = LinearLayout.LayoutParams(0, -2, 1f)

    override fun onResume() {
        super.onResume()
        Drive.screenVisible = true
        Drive.listener = { runOnUiThread { render() } }
        render()
    }

    override fun onPause() {
        Drive.screenVisible = false
        Drive.listener = null
        super.onPause()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (Drive.hasLocation(this)) {
            ReceiverService.start(this)   // vuelve a declarar el servicio con permiso de ubicación
            if (code == 1) Drive.start(this, manual = true)
            Drive.watchForDriving()
        }
        render()
    }

    private fun toggleBubble() {
        if (!Drive.bubbleOn(this) || !Settings.canDrawOverlays(this)) {
            if (!Settings.canDrawOverlays(this)) {
                AlertDialog.Builder(this).setTitle("Ventanita sobre otras apps")
                    .setMessage("Para ver la pendiente encima de Uber o Maps, activa \"Mostrar sobre otras apps\" para The Cat Toolkit en la pantalla que se abrirá.")
                    .setPositiveButton("Abrir ajustes") { _, _ ->
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    }.setNegativeButton("Cancelar", null).show()
            }
            Drive.setBubble(this, true)
        } else Drive.setBubble(this, false)
        render()
    }

    private fun toggleAuto() {
        if (Drive.autoOn(this) && Drive.hasBackgroundLocation(this)) { Drive.setAuto(this, false); render(); return }
        Drive.setAuto(this, true)
        if (!Drive.hasLocation(this)) { requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 2); return }
        if (!Drive.hasBackgroundLocation(this)) {
            AlertDialog.Builder(this).setTitle("Detectar solo cuando manejas")
                .setMessage("Para activarse sola (por ejemplo mientras usas Uber), la app necesita la ubicación \"Permitir todo el tiempo\".\n\n" +
                    "Casi no gasta batería: mientras no manejas solo mira la ubicación que ya piden otras apps y la red cada minuto. " +
                    "El GPS completo se enciende solo al ir a más de 20 km/h y se apaga tras 10 minutos detenido.")
                .setPositiveButton("Continuar") { _, _ -> requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 3) }
                .setNegativeButton("Cancelar", null).show()
        }
        render()
    }

    private fun render() {
        val s = Drive.state
        if (s == null) {
            big.text = "🐱"
            big.setTextColor(Color.WHITE)
            advice.text = when {
                !Drive.hasLocation(this) -> "Toca \"Iniciar manejo\" y permite la ubicación"
                Drive.active -> "Iniciando…"
                Drive.autoOn(this) && Drive.hasBackgroundLocation(this) -> "Se activa solo al manejar"
                else -> "Toca \"Iniciar manejo\""
            }
            advice.setTextColor(Color.WHITE)
            trip.text = ""; status.text = ""
            bumps.barra = null; profile.reason = "la montañita aparece al manejar"; profile.points = null; profile.hints = emptyList(); profile.gapM = null
        } else {
            val c = Drive.color(s.terrain)
            if (s.big == "—") {
                big.text = "—"; big.setTextColor(Color.WHITE)
                advice.text = s.advice; advice.setTextColor(Color.WHITE)
            } else {
                big.text = "${Drive.arrow(s.terrain)} ${s.big}"; big.setTextColor(c)
                advice.text = Drive.word(s.terrain); advice.setTextColor(c)
            }
            profile.reason = Drive.horizonReason; profile.points = Drive.horizon; profile.hints = Drive.hints; profile.gapM = Drive.horizonGapM; profile.gapText = Drive.horizonGapText
            bumps.barra = Resaltos.barra
            trip.text = s.trip
            status.text = listOfNotNull(
                if (s.gpsOk) "GPS ●" else "GPS ○",
                s.speedKmh?.let { "$it km/h" },
                if (s.calibrated) "calibrada" else "calibrando",
                if (!Abrp.configured()) null else when (Drive.abrpOk) { true -> "ABRP ✔"; false -> "ABRP ✖"; null -> null },
            ).joinToString("   ") + (Drive.wx?.let { w ->
                "\n" + Weather.short(w.tempC, Drive.headingNow()?.let { w.headwindKmh(it) })
            } ?: "")
        }
        startBtn.text = if (Drive.active) "Terminar manejo" else "Iniciar manejo"
        voiceBtn.text = if (Drive.voice(this)) "Voz: sí" else "Voz: no"
        awakeBtn.text = if (Drive.awakeOn(this)) "Pantalla: siempre" else "Pantalla: normal"
        // En esta pantalla, también sin el permiso de ventanas
        if (Drive.active && Drive.awakeOn(this)) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Modo.get(this).let { m -> modoBtn.text = "Modo: ${m.emoji} ${m.nombre}  (toca para cambiar)" }
        bubbleBtn.text = if (Drive.bubbleOn(this) && Settings.canDrawOverlays(this)) "Ventanita: sí" else "Ventanita: no"
        autoBtn.text = if (Drive.autoOn(this) && Drive.hasBackgroundLocation(this)) "Automático: sí" else "Automático: no"
    }
}
