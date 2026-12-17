package cl.faith.thecat.toolkit

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/** ☰ → Vigilancia del auto: órdenes al teléfono cámara (modo robo, fotos, ubicación, audio) y el historial de avisos. */
class VigilanciaActivity : Activity() {
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        setContentView(ScrollView(this).apply { addView(list) })
    }

    override fun onResume() { super.onResume(); render() }

    private fun send(cmd: String, extra: JSONObject = JSONObject(), done: String) = thread {
        val r = runCatching { Vigilancia.order(this, cmd, extra) }
        runOnUiThread { Toast.makeText(this, r.exceptionOrNull()?.let { "No se pudo (sin Bluetooth ni internet): ${it.message}" } ?: "$done (por ${r.getOrNull()})", Toast.LENGTH_LONG).show() }
    }

    /** Resultado de la última orden a la cámara del tablero (se muestra bajo sus botones). */
    private var camReply = ""

    /**
     * Orden a la cámara del tablero: primero por Bluetooth (sirve en el auto sin internet; si responde, está conectado),
     * y si no lo encuentra, por Firebase (la respuesta llega después como aviso).
     */
    private fun camCommand(cmd: String, fcmType: String, extra: JSONObject = JSONObject()) {
        camReply = "Enviando '$cmd' por Bluetooth…"; render()
        CamControl.send(this, cmd, fcmType, extra) { _, text -> runOnUiThread { camReply = text; render() } }
    }

    /**
     * Mensaje que el teléfono del auto dice por el parlante cuando suena la alarma: un texto (voz sintética) o una
     * grabación con tu voz (hasta 15 s). Se puede probar allá (Decir ahora) o apagar.
     */
    private fun messageDialog() {
        val prefs = getSharedPreferences("vigilancia", 0)
        val def = "Este vehículo está siendo vigilado por un sistema inteligente y tenemos fotos de sus rostros. Recomiendo desistir."
        val dp = resources.displayMetrics.density
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((20 * dp).toInt(), 0, (20 * dp).toInt(), 0) }
        val edit = android.widget.EditText(this).apply { setText(prefs.getString("mensaje", def)); minLines = 3 }
        val state = TextView(this).apply { textSize = 14f; setPadding(0, (8 * dp).toInt(), 0, 0) }
        fun refresh() {
            state.text = when {
                VozMensaje.recording -> "🔴 Grabando… (toca Detener; máximo 15 s)"
                VozMensaje.file(this).exists() -> "Tu grabación: lista" + (if (prefs.getBoolean("voz_enviada", false)) " y en el auto." else " (sin enviar).")
                else -> "Sin grabación con tu voz."
            } + "\nEn el auto se usa: " + (if (prefs.getBoolean("usa_voz", false)) "tu voz" else "el texto (voz sintética)")
        }
        val rec = Button(this).apply { isAllCaps = false }
        fun recLabel() { rec.text = if (VozMensaje.recording) "⏹ Detener grabación" else "🎙 Grabar con mi voz" }
        rec.setOnClickListener {
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 5); return@setOnClickListener
            }
            if (VozMensaje.recording) { val sec = VozMensaje.stop(); prefs.edit().putBoolean("voz_enviada", false).apply()
                Toast.makeText(this, "Grabados $sec s", Toast.LENGTH_SHORT).show() }
            else runCatching { VozMensaje.start(this) }.onFailure { Toast.makeText(this, "No pude grabar: ${it.message}", Toast.LENGTH_LONG).show() }
            recLabel(); refresh()
        }
        recLabel(); refresh()
        val play = Button(this).apply { isAllCaps = false; text = "▶ Escuchar mi grabación"; setOnClickListener { VozMensaje.play(this@VigilanciaActivity) } }
        val sendVoice = Button(this).apply { isAllCaps = false; text = "📤 Enviar mi voz al auto y usarla"
            setOnClickListener {
                if (VozMensaje.recording) VozMensaje.stop()
                if (!VozMensaje.file(this@VigilanciaActivity).exists()) { Toast.makeText(context, "Primero graba el mensaje.", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
                state.text = "Enviando tu voz al auto…"
                thread {
                    val r = runCatching { VozMensaje.send(this@VigilanciaActivity) }
                    runOnUiThread {
                        r.onSuccess { prefs.edit().putBoolean("voz_enviada", true).putBoolean("usa_voz", true).apply() }
                        Toast.makeText(this@VigilanciaActivity, r.exceptionOrNull()?.let { "No se pudo: ${it.message}" }
                            ?: "Enviada en ${r.getOrNull()} partes. Llega la confirmación como aviso.", Toast.LENGTH_LONG).show()
                        refresh()
                    }
                }
            } }
        box.addView(edit); box.addView(rec); box.addView(play); box.addView(sendVoice); box.addView(state)
        android.app.AlertDialog.Builder(this).setTitle("Mensaje a los ladrones")
            .setMessage("Lo dice 3 veces por el parlante, a todo volumen, cuando el teléfono del auto escucha la alarma. Llega al auto por internet.")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Usar el texto") { _, _ ->
                val t = edit.text.toString().trim().ifEmpty { def }
                prefs.edit().putString("mensaje", t).putBoolean("usa_voz", false).apply()
                send("mensaje", JSONObject().put("arg", t), "Enviado. Llega la confirmación como aviso.")
            }
            .setNeutralButton("Decir ahora") { _, _ -> send("decir", done = "Pedido: lo dirá en el auto una vez.") }
            .setNegativeButton("Apagar mensaje") { _, _ -> send("mensaje", JSONObject().put("arg", "off"), "Mensaje apagado.") }
            .setOnDismissListener { if (VozMensaje.recording) VozMensaje.stop(); VozMensaje.stopPlay() }
            .show()
    }

    /**
     * Si el auto no tiene internet, su teléfono (con chip) manda un SMS firmado a este número y llama. Aquí se le da el
     * número y se piden los permisos para reconocer el SMS y la llamada.
     */
    /** Sirena áspera a todo volumen en el teléfono del auto (para espantar ladrones), por el tiempo elegido. */
    private fun sirenDialog() {
        val opts = arrayOf("30 segundos", "1 minuto", "3 minutos", "5 minutos")
        val secs = intArrayOf(30, 60, 180, 300)
        android.app.AlertDialog.Builder(this).setTitle("🚨 Sirena en el auto")
            .setItems(opts) { _, i -> send("sirena", JSONObject().put("arg", secs[i].toString()), "Pedido: la sirena suena ${opts[i]}.") }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun noNetDialog() {
        val prefs = getSharedPreferences("vigilancia", 0)
        val perms = arrayOf(android.Manifest.permission.RECEIVE_SMS, android.Manifest.permission.READ_PHONE_STATE, android.Manifest.permission.READ_CALL_LOG)
        val missing = perms.filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 6)
        val edit = android.widget.EditText(this).apply {
            hint = "Tu número: +569…"; inputType = android.text.InputType.TYPE_CLASS_PHONE; setText(prefs.getString("tel_mio", ""))
        }
        // Número del chip del teléfono del auto: las llamadas desde él se toman como alarma (el SMS firmado también lo enseña)
        val carEdit = android.widget.EditText(this).apply {
            hint = "Número del auto: +569…"; inputType = android.text.InputType.TYPE_CLASS_PHONE; setText(AvisoSinRed.carNumber(this@VigilanciaActivity) ?: "")
        }
        // 17-dic (pedido del usuario): el resto de las llamadas al Sidekick y al teléfono de la casa se rechazan solas
        val okEdit = android.widget.EditText(this).apply {
            hint = "+569…, +569…"; inputType = android.text.InputType.TYPE_CLASS_PHONE; setText(prefs.getString("tel_permitidos", ""))
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL; setPadding(48, 8, 48, 0)
            addView(android.widget.TextView(context).apply { text = "Tu número (a donde avisa):" }); addView(edit)
            addView(android.widget.TextView(context).apply { text = "Número del chip del auto:" }); addView(carEdit)
            addView(android.widget.TextView(context).apply { text = "También pueden llamar al auto y a la casa (separados por coma):" }); addView(okEdit)
        }
        android.app.AlertDialog.Builder(this).setTitle("Aviso sin internet")
            .setMessage("Si suena la alarma y el teléfono del auto no tiene internet, manda un SMS a tu número y luego llama " +
                "(no hace falta contestar: el número basta).")
            .setView(box)
            .setPositiveButton("Guardar") { _, _ ->
                val n = edit.text.toString().trim()
                val carN = carEdit.text.toString().filter { it.isDigit() || it == '+' }
                prefs.edit().putString("tel_mio", n).apply { if (carN.length >= 8) putString("tel_auto", carN) }.apply()
                send("telefono", JSONObject().put("arg", n), "Enviado. Llega la confirmación como aviso.")
                val ok = okEdit.text.toString().split(",").map { x -> x.filter { it.isDigit() || it == '+' } }.filter { it.count(Char::isDigit) >= 8 }
                if (ok.joinToString(",") != prefs.getString("tel_permitidos", "")) {
                    prefs.edit().putString("tel_permitidos", ok.joinToString(",")).apply()
                    send("permitidos", JSONObject().put("arg", ok.joinToString(",")), "Lista enviada al auto y a la casa.")
                    // La casa: el Moto, el auto y la lista (últimos 8 dígitos de cada uno, seguidos)
                    val casa = (listOf(n, carN) + ok).map { x -> x.filter(Char::isDigit).takeLast(8) }.filter { it.length == 8 }.distinct()
                    val app = applicationContext
                    kotlin.concurrent.thread { Casa.orden(app, "permitidos" + casa.joinToString(""))?.let { e -> Events.init(app); Events.add("casa: lista de llamadas no enviada ($e)") } }
                }
            }
            .setNeutralButton("Probar SMS y llamada") { _, _ -> send("prueba", JSONObject().put("arg", "sms"), "Pedido: en ~1 min llega el SMS y luego la llamada.") }
            .setNegativeButton("Cerrar", null).show()
    }

    private var more = false

    /**
     * ¿La alarma está calibrada? (4-dic, pedido del usuario: que se vea a simple vista). Sale de la bandera 8 del estado
     * que el Sidekick anuncia por Bluetooth; se muestra con la antigüedad del dato (estacionado apaga el Bluetooth).
     */
    private fun alarmLine() {
        val b = CarPhoneWatch.lastSeen(this)
        list.addView(TextView(this).apply {
            textSize = 16f; setTypeface(typeface, Typeface.BOLD); setPadding(0, 6, 0, 6)
            if (b == null) { text = "🔔 Alarma: aún no sé si está calibrada (el Sidekick no se ha visto por Bluetooth)"; return@apply }
            val min = (System.currentTimeMillis() - b.optLong("ts")) / 60_000
            val age = when { min < 2 -> "ahora"; min < 120 -> "hace $min min"; min < 2880 -> "hace ${min / 60} h"; else -> "hace ${min / 1440} días" }
            val ok = b.optBoolean("calibrada")
            text = (if (ok) "🔔 Alarma calibrada ✅" else "⚠ Alarma SIN calibrar: usa \"Calibrar la alarma\"") +
                (if (b.optBoolean("robo")) " · MODO ROBO" else "") + "  ($age)"
            setTextColor(if (ok) 0xFF2E7D32.toInt() else 0xFFC62828.toInt())
        })
    }

    private fun render() {
        list.removeAllViews()
        fun btn(label: String, f: () -> Unit) = list.addView(Button(this).apply { text = label; isAllCaps = false; setOnClickListener { f() } })
        // ---------- Cámara del tablero (J6) ----------
        list.addView(TextView(this).apply { textSize = 22f; setTypeface(typeface, Typeface.BOLD); text = "Sidekick" })
        list.addView(TextView(this).apply {
            textSize = 14f
            text = CarPhoneWatch.lastSeen(this@VigilanciaActivity)?.let { b ->
                val min = (System.currentTimeMillis() - b.optLong("ts")) / 60_000
                (if (min <= 3) "🟢 Cerca: " else "⚪ ") + "visto por Bluetooth hace $min min · batería ${b.optInt("bateria")} %" +
                    (if (b.optBoolean("cargando")) " (cargando)" else "") +
                    if (min > 5) "" else if (b.optBoolean("lee")) "\n👁 Veo bien (leo el tablero)" else if (b.optBoolean("tablero")) "\n👁 Veo el tablero, pero no leo" else "\n👁 No veo el tablero"
            } ?: "⚪ Todavía no lo he visto por Bluetooth"
        })
        alarmLine()
        list.addView(TextView(this).apply {
            val st = CamBar.status(this@VigilanciaActivity)
            textSize = 18f; setTypeface(typeface, Typeface.BOLD); setPadding(0, 8, 0, 8)
            text = st.dash
            setCompoundDrawables(CamBar.btIcon(this@VigilanciaActivity, st.color, (24 * resources.displayMetrics.density).toInt()), null, null, null)
            compoundDrawablePadding = (8 * resources.displayMetrics.density).toInt()
        })
        // 4-dic (pedido del usuario): primero lo que más usamos; la alarma aparte; el mantenimiento plegado bajo "Más…".
        // Se quitaron las pruebas que nunca se usaron (foco y exposición, traer fotos de pruebas, pausa, estado, aviso de ida y vuelta)
        btn(if (Drive.active) "⏹ Terminar viaje (Moto y Sidekick)" else "▶ Empezar viaje (Moto y Sidekick)") {
            val start = !Drive.active
            if (start) Drive.start(this, manual = true) else Drive.stop(this)
            send("camviaje", JSONObject().put("arg", if (start) "inicio" else "fin"), if (start) "Viaje empezado" else "Viaje terminado")
            render()
        }
        btn("🔗 ¿Está conectado? ¿Qué ves?") { camCommand("ves", "camves") }
        btn("🗣 Modo verboso 5 min (dice lo que ve)") { camCommand("verboso 5", "verboso", JSONObject().put("arg", "5")) }
        btn("⏹ Terminar verboso / prueba") { camCommand("prueba off", "camprueba", JSONObject().put("arg", "off")) }
        // 7-dic: calibrar dónde poner el Sidekick; 8-dic (pedido del usuario): un solo botón, en el soporte, sin pantalla/columna/pilar
        val calibrando = getSharedPreferences("vigilancia", 0).getBoolean("calibrando_posicion", false)
        fun calib(arg: String) {
            getSharedPreferences("vigilancia", 0).edit().putBoolean("calibrando_posicion", arg != "off").apply()
            camCommand("posicion $arg", "camposicion", JSONObject().put("arg", arg))
        }
        if (calibrando) btn("⏹ Terminar calibración en el soporte (y ver el resumen)") { calib("off") }
        else btn("📐 Calibrar en el soporte (te dice qué mover)") { calib("on") }
        // 8-dic (pedido del usuario): volumen de la voz del Sidekick, 50 % por omisión
        val vol = getSharedPreferences("vigilancia", 0).getInt("volumen_sidekick", 50)
        list.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            fun v(nuevo: Int) {
                val x = nuevo.coerceIn(0, 100); getSharedPreferences("vigilancia", 0).edit().putInt("volumen_sidekick", x).apply()
                camCommand("volumen $x", "camvolumen", JSONObject().put("arg", "$x"))
            }
            addView(Button(context).apply { text = "🔉 −"; setOnClickListener { v(vol - 10) } })
            addView(TextView(context).apply { textSize = 17f; text = "  Voz del Sidekick: $vol %  "; gravity = Gravity.CENTER })
            addView(Button(context).apply { text = "🔊 +"; setOnClickListener { v(vol + 10) } })
        })
        if (camReply.isNotEmpty()) list.addView(TextView(this).apply { textSize = 14f; setPadding(0, 8, 0, 8); text = camReply })
        // 6-dic (pedido del usuario): la pila del Sidekick estando lejos (sin Bluetooth); llega como aviso por internet
        btn("🔋 Pila del Sidekick (por internet)") { send("estado", done = "Pedido. La respuesta llega como aviso en unos segundos.") }
        btn("📷 Fotos ahora (ambas cámaras)") { send("fotos", done = "Pedido. Llegan en un minuto aprox.") }
        btn("📍 Ubicación ahora") { send("ubicacion", done = "Pedido.") }
        btn("🎙 Grabar audio 30 s") { send("audio", done = "Pedido. Llega en un minuto aprox.") }

        list.addView(TextView(this).apply { textSize = 22f; setTypeface(typeface, Typeface.BOLD); text = "\nAlarma y robo" })
        if (!Fcm.configured) list.addView(TextView(this).apply { textSize = 15f; text = "Falta configurar Firebase (ver instrucciones). Sin eso no llegan los avisos." })
        else {
            list.addView(TextView(this).apply {
                textSize = 14f; alpha = 0.8f
                text = "El teléfono del auto avisa si suena la alarma. Con el modo robo manda ubicación, fotos de ambas cámaras y audio cada pocos minutos.\n"
            })
            alarmLine()
            btn("🎚 Calibrar la alarma (hazla sonar 10 s)") { send("camcalibrar", done = "Calibrando: haz sonar la alarma; el resultado llega como aviso") }
            btn("⌚ Probar ciclo de alarma (reloj; a los 2 min SMS y llamadas)") {
                send("prueba", JSONObject().put("arg", "reloj"), "Enviado. El reloj vibrará cada 20 s; aprieta Detener en la alerta antes de 2 min o vienen SMS y llamadas (contestar también la reconoce).")
            }
            btn("🚨 Sirena a todo volumen en el auto…") { sirenDialog() }
            btn("🔇 Apagar sirena") { send("sirena", JSONObject().put("arg", "off"), "Pedido: se apaga en unos segundos.") }
            btn("🗣 Mensaje a los ladrones (lo dice al sonar la alarma)…") { messageDialog() }
            btn("🚨 Activar modo robo") { send("robo", JSONObject().put("on", true), "Modo robo activado: irán llegando ubicación y fotos.") }
            btn("Desactivar modo robo") { send("robo", JSONObject().put("on", false), "Modo robo desactivado.") }
            btn("📵 Aviso sin internet (SMS y llamada)…") { noNetDialog() }
        }

        // Mantenimiento: plegado
        btn(if (more) "▲ Menos" else "▼ Más… (actualizar, pantalla, táctil, calibrar cámara)") { more = !more; render() }
        if (more) {
            btn("⬇ Buscar versión nueva del Sidekick en Drive") { send("camactualizar", done = "Pedido: el resultado llega como aviso") }
            btn("💡 Ver la pantalla del Sidekick 5 min (cámara)") { send("campantalla", JSONObject().put("arg", "ver 5"), "Pantalla del Sidekick encendida 5 min") }
            btn("👆 Activar el táctil del Sidekick") { send("camtactil", JSONObject().put("arg", "on"), "Táctil activo") }
            btn("🚫 Desactivar el táctil del Sidekick") { send("camtactil", JSONObject().put("arg", "off"), "Táctil desactivado") }
            btn("🎥 Video del tablero 60 s (con el auto encendido)") { send("video", JSONObject().put("arg", "60"), "Pedido: el Sidekick ajusta luz y foco y te avisa listo; ahí apaga, prende y apaga el auto. Las fotos quedan en el Sidekick.") }
            btn("🧪 Modo prueba 10 min (pantalla encendida)") { camCommand("prueba 10", "camprueba", JSONObject().put("arg", "10")) }
            if (Config.camPass(this).isNotEmpty()) btn("🎯 Calibrar cámara") { startActivity(Intent(this, CamSetupActivity::class.java)) }
            // 10-dic (pedido del usuario): diagnóstico del enlace con el Sidekick; "Pedir estado" prueba que una orden llegue
            btn("🩺 Diagnóstico del enlace") {
                val seen = CarPhoneWatch.lastSeen(this)
                val adv = seen?.let { "hace ${(System.currentTimeMillis() - it.optLong("ts")) / 1000} s" } ?: "nunca"
                val txt = SidekickLive.diag() + "\nestado para la barrita: $adv" +
                    (seen?.let { "\npila del Sidekick: ${it.optInt("bateria")} %" + (if (it.optBoolean("cargando")) " cargando" else "") +
                        " · leyendo el tablero: " + (if (it.optBoolean("lee")) "sí" else "no") } ?: "")
                Events.init(this); Events.add("diagnóstico del enlace: " + txt.replace("\n", " · "))
                android.app.AlertDialog.Builder(this).setTitle("Enlace con el Sidekick").setMessage(txt)
                    .setPositiveButton("Pedir estado al Sidekick") { _, _ ->
                        val app = applicationContext
                        kotlin.concurrent.thread {
                            val via = runCatching { Vigilancia.order(app, "estado") }.getOrElse { "no salió: ${it.message}" }
                            runOnUiThread { Toast.makeText(app, "Pedido por $via; la respuesta llega como aviso." + if (via == "internet") " Por internet no le llega si el Sidekick no tiene datos." else "", Toast.LENGTH_LONG).show() }
                        }
                    }.setNegativeButton("Cerrar", null).show()
            }
            // 10-dic (pedido del usuario): reiniciar el Sidekick a distancia (por el enlace, Bluetooth o internet)
            btn("🔄 Reiniciar Sidekick") {
                fun go(arg: String) {
                    val app = applicationContext
                    kotlin.concurrent.thread {
                        val via = runCatching { Vigilancia.order(app, "reiniciar", JSONObject().put("arg", arg)) }.getOrElse { "no salió: ${it.message}" }
                        Events.init(app); Events.add("reinicio del Sidekick ($arg) pedido por $via")
                        runOnUiThread { Toast.makeText(app, "Reinicio pedido por $via. Si le llega, avisa antes de reiniciarse.", Toast.LENGTH_LONG).show() }
                    }
                }
                android.app.AlertDialog.Builder(this).setTitle("Reiniciar el Sidekick")
                    .setMessage("Solo la app: vuelve en ~10 s.\nEl teléfono: vuelve en ~1 min (el enlace y la lectura del tablero se cortan mientras).")
                    .setPositiveButton("El teléfono") { _, _ -> go("telefono") }
                    .setNeutralButton("Solo la app") { _, _ -> go("app") }
                    .setNegativeButton("Cancelar", null).show()
            }
            btn("🔋 Batería según el Sidekick") { Toast.makeText(this, Vigilancia.syncFromSidekick(this), Toast.LENGTH_LONG).show() }
        }

        list.addView(TextView(this).apply { textSize = 17f; setTypeface(typeface, Typeface.BOLD); text = "\nÚltimos avisos" })
        val h = Vigilancia.history(this)
        if (h.length() == 0) list.addView(TextView(this).apply { text = "Todavía no hay avisos." })
        val fmt = SimpleDateFormat("EEE d MMM HH:mm", Locale("es", "CL"))
        for (i in h.length() - 1 downTo 0) {
            val j = h.optJSONObject(i) ?: continue
            val (text, links) = Vigilancia.split(j)
            list.addView(TextView(this).apply {
                textSize = 14f; setPadding(0, 14, 0, 2)
                this.text = fmt.format(Date(j.optLong("ts"))) + " · " + j.optString("t") + (if (text.isNotEmpty()) "\n$text" else "")
            })
            // Enlaces abreviados: "📷 Tablero · 📷 Conductor · 🎙 Audio · 📍 Mapa", cada uno se toca
            if (links.isNotEmpty()) list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                for ((name, url) in links) addView(TextView(context).apply {
                    this.text = name; textSize = 14f; setPadding(0, 4, 28, 10)
                    setTextColor(android.graphics.Color.rgb(90, 160, 255))
                    setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                })
            })
        }
    }
}
