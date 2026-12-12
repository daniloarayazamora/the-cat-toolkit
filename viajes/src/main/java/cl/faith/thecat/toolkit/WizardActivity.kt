package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.text.Html
import android.text.InputType
import android.text.method.LinkMovementMethod
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Asistente de configuración: aparece la primera vez (si la app no viene configurada desde local.properties) y
 * desde ☰ → Configuración. Una pantalla por tema, cada una con su ayuda y links para crear lo que haga falta.
 * Todo menos el auto es opcional ("Omitir"): la app funciona con lo que se configure.
 */
class WizardActivity : Activity() {
    private class Page(val title: String, val help: String, val optional: Boolean,
                       val build: (LinearLayout) -> Unit, val save: () -> String?, val needsCharger: Boolean = false)

    /** ¿Se muestra esta pantalla? La nube de Tuya y Mini Cat solo tienen sentido con el cargador configurado. */
    private fun visible(i: Int) = !pages[i].needsCharger || Config.chargerKey(this) != null

    private lateinit var pages: List<Page>
    private var index = 0
    private lateinit var root: LinearLayout
    private val d by lazy { resources.displayMetrics.density }
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        index = savedInstanceState?.getInt("pagina") ?: intent.getIntExtra(EXTRA_PAGE, 0)
        pages = listOf(welcome(), charger(), cloud(), google(), miniCat(), abrp(), camera(), home(), done())
        val pad = (16 * d).toInt()
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        val scroll = ScrollView(this).apply { addView(root) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            }
            insets
        }
        setContentView(scroll)
        show()
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putInt("pagina", index) }

    override fun onResume() { super.onResume(); if (::root.isInitialized && pages[index].title == GOOGLE) show() }

    // ------------------------------------------------------------ armado de cada pantalla

    // 12-dic: el atrás del teléfono vuelve al paso anterior (antes cerraba la configuración en cualquier paso)
    private fun pasoAnterior(): Boolean {
        if (index == 0) return false
        do index-- while (index > 0 && !visible(index)); show(); return true
    }
    private var atrasPaso: android.window.OnBackInvokedCallback? = null
    private fun armarAtras() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        if (index > 0 && atrasPaso == null) {
            atrasPaso = android.window.OnBackInvokedCallback { pasoAnterior() }
                .also { onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, it) }
        } else if (index == 0) atrasPaso?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it); atrasPaso = null }
    }
    @Deprecated("Android 12 o anterior") override fun onBackPressed() { if (!pasoAnterior()) @Suppress("DEPRECATION") super.onBackPressed() }

    private fun show() {
        armarAtras()
        root.removeAllViews()
        val p = pages[index]
        val shown = pages.indices.filter(::visible)
        root.addView(TextView(this).apply { textSize = 13f; alpha = 0.6f; text = "Paso ${shown.indexOf(index) + 1} de ${shown.size}" })
        root.addView(TextView(this).apply { textSize = 24f; setTypeface(typeface, Typeface.BOLD); text = p.title })
        root.addView(TextView(this).apply {
            textSize = 15f; setPadding(0, (8 * d).toInt(), 0, (12 * d).toInt())
            text = Html.fromHtml(p.help, Html.FROM_HTML_MODE_COMPACT)
            movementMethod = LinkMovementMethod.getInstance()   // los links se abren en el navegador
        })
        p.build(root)
        root.addView(LinearLayout(this).apply {
            setPadding(0, (20 * d).toInt(), 0, 0)
            if (index > 0) addView(button("← Atrás") { do index-- while (index > 0 && !visible(index)); show() }, LinearLayout.LayoutParams(0, -2, 1f))
            if (p.optional) addView(button("Omitir") { next() }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(button(if (index == pages.size - 1) "Terminar" else "Siguiente →") {
                val err = p.save()
                if (err != null) Toast.makeText(this@WizardActivity, err, Toast.LENGTH_LONG).show() else next()
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        // Otros ajustes (4-dic: salieron del menú ☰), al pie de la primera página, que es la que abre ☰ → Configuración
        if (index == 0) {
            root.addView(TextView(this).apply { textSize = 18f; setTypeface(typeface, Typeface.BOLD); text = "Otros"; setPadding(0, (28 * d).toInt(), 0, (4 * d).toInt()) })
            root.addView(android.widget.CheckBox(this).apply {
                text = "Tengo TAG (avisar solo peajes manuales)"; textSize = 15f; isChecked = Tolls.hasTag(context)
                setOnCheckedChangeListener { _, on ->
                    Tolls.setTag(context, on); Events.add("peajes: " + if (on) "con TAG" else "sin TAG (aviso en todas las plazas)")
                }
            })
            root.addView(button("📜 Registro") { startActivity(android.content.Intent(this, EventsActivity::class.java)) })
            root.addView(button("🧪 Sensores XIAO") { startActivity(android.content.Intent(this, XiaoActivity::class.java)) })
        }
    }

    private fun next() {
        Config.apply(this)
        if (index < pages.size - 1) { do index++ while (index < pages.size - 1 && !visible(index)); show(); return }
        Config.setWizardDone(this)
        ReceiverService.start(this)
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }

    private fun button(t: String, onClick: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { onClick() } }
    private fun label(parent: LinearLayout, t: String) = parent.addView(TextView(this).apply {
        text = t; textSize = 14f; setTypeface(typeface, Typeface.BOLD); setPadding(0, (10 * d).toInt(), 0, 0)
    })
    private fun field(parent: LinearLayout, title: String, value: String?, hint: String = "", type: Int = InputType.TYPE_CLASS_TEXT): EditText {
        label(parent, title)
        return EditText(this).apply { setText(value ?: ""); this.hint = hint; inputType = type; isSingleLine = true }.also { parent.addView(it) }
    }
    private fun secret(parent: LinearLayout, title: String, value: String?, hint: String = "") =
        field(parent, title, value, hint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
    private fun number(parent: LinearLayout, title: String, value: Double) =
        field(parent, title, fmt(value), type = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
    private fun result(parent: LinearLayout) = TextView(this).apply { textSize = 14f; setPadding(0, (6 * d).toInt(), 0, 0) }.also { parent.addView(it) }
    /** Sin decimales de más (los valores guardados como Float traen 31.399999…). */
    private fun fmt(v: Double) = String.format(java.util.Locale.US, "%.4f", v).trimEnd('0').trimEnd('.')
    private fun EditText.num() = text.toString().replace(',', '.').trim().toDoubleOrNull()
    private fun EditText.str() = text.toString().trim()

    /** Corre [work] fuera de la pantalla y muestra lo que devuelve en [out]. */
    private fun test(out: TextView, working: String, work: () -> String) {
        out.text = working
        io.execute { val r = runCatching(work).getOrElse { "✖ " + (it.message ?: it.javaClass.simpleName) }; runOnUiThread { out.text = r } }
    }

    // ------------------------------------------------------------ pantallas

    private fun welcome(): Page {
        lateinit var name: EditText; lateinit var battery: EditText; lateinit var mass: EditText
        lateinit var cda: EditText; lateinit var crr: EditText; lateinit var models: RadioGroup
        val all = Config.PRESETS + Config.CUSTOM
        return Page("Tu auto",
            "Bienvenido a <b>The Cat Toolkit</b>. Este asistente deja la app lista para <b>tu</b> auto y <b>tu</b> cargador. " +
            "Todo se guarda solo en este teléfono, y puedes volver a abrirlo cuando quieras desde ☰ → Configuración.<br><br>" +
            "Ponle un nombre al auto (aparece en las pantallas y avisos) y elige el modelo. Si el tuyo no está, elige " +
            "<i>Otro</i> y escribe sus datos: la <b>batería</b> está en la ficha técnica (kWh <i>útiles</i> si los indica); " +
            "la <b>masa</b> es el peso en orden de marcha; el <b>CdA</b> (coeficiente aerodinámico × área frontal, en m²) suele estar " +
            "entre 0,6 y 0,8 en autos chicos, y la <b>resistencia a la rodadura</b> entre 0,008 y 0,013. " +
            "Con esto se calculan el % estimado y las velocidades sugeridas en subidas y bajadas.",
            optional = false,
            build = { v ->
                val car = Config.car(this)
                name = field(v, "Nombre del auto", car.name.takeIf { Config.prefs(this).contains("auto_nombre") }, "por ejemplo: The Cat")
                label(v, "Modelo")
                models = RadioGroup(this).apply {
                    all.forEachIndexed { i, m -> addView(RadioButton(context).apply { id = i + 1; text = m.model }) }
                    check((all.indexOfFirst { it.model == car.model }.takeIf { it >= 0 } ?: 0) + 1)
                }
                v.addView(models)
                battery = number(v, "Batería (kWh)", car.batteryKwh)
                mass = number(v, "Masa (kg, sin conductor)", car.massKg)
                cda = number(v, "CdA (m²)", car.cdA)
                crr = number(v, "Resistencia a la rodadura", car.crr)
                models.setOnCheckedChangeListener { _, id ->
                    val m = all[id - 1]
                    battery.setText(fmt(m.batteryKwh)); mass.setText(fmt(m.massKg)); cda.setText(fmt(m.cdA)); crr.setText(fmt(m.crr))
                }
            },
            save = {
                val b = battery.num(); val m = mass.num(); val a = cda.num(); val r = crr.num()
                when {
                    name.str().isEmpty() -> "Ponle un nombre al auto"
                    b == null || b !in 5.0..250.0 -> "Revisa la batería (entre 5 y 250 kWh)"
                    m == null || m !in 300.0..4000.0 -> "Revisa la masa (entre 300 y 4000 kg)"
                    a == null || a !in 0.2..2.0 -> "Revisa el CdA (entre 0,2 y 2 m²)"
                    r == null || r !in 0.003..0.03 -> "Revisa la resistencia a la rodadura (entre 0,003 y 0,03)"
                    else -> { Config.setCar(this, Config.Car(name.str(), all[models.checkedRadioButtonId - 1].model, b, m, a, r)); null }
                }
            })
    }

    private fun charger(): Page {
        lateinit var id: EditText; lateinit var key: EditText; lateinit var ip: EditText; lateinit var amps: RadioGroup
        return Page("Cargador (Wi‑Fi local)",
            "La app controla cargadores <b>Tuya</b> (los que se manejan con la app <i>Smart Life</i> o <i>Tuya Smart</i>) " +
            "directamente por el Wi‑Fi de la casa, sin pasar por internet. Necesitas tres datos del equipo:<br>" +
            "• <b>ID del dispositivo</b> y <b>local key</b> (la clave del equipo).<br>• <b>IP</b> en tu red (la app la puede buscar).<br><br>" +
            "<b>Cómo obtener el ID y la local key</b> (una sola vez, ~15 min):<br>" +
            "1. Crea una cuenta gratis en la <a href=\"https://platform.tuya.com\">Tuya Developer Platform</a>.<br>" +
            "2. <i>Cloud → Development → Create Cloud Project</i> (tipo <i>Smart Home</i>; el centro de datos de tu cuenta, " +
            "en América es <i>Western America</i>).<br>" +
            "3. En el proyecto: <i>Devices → Link App Account</i> y escanea el QR con la app Smart Life (Yo → ícono de escanear).<br>" +
            "4. Copia el <b>Device ID</b> del cargador. La local key sale en <i>Cloud → API Explorer → Device Management → " +
            "Query device details</i> (campo <code>local_key</code>).<br>" +
            "Alternativa desde un computador: el asistente de <a href=\"https://github.com/jasonacox/tinytuya#setup-wizard---getting-local-keys\">tinytuya</a>.<br><br>" +
            "<b>Ojo:</b> si después vuelves a emparejar el cargador en Smart Life, la local key cambia.<br><br>" +
            "<b>Corriente máxima:</b> la que aguanta <b>tu instalación</b> (enchufe, cable y automático) sin calentarse. " +
            "Si no lo sabes, pregúntale a un electricista; la app pide confirmación para pasar de ese valor.",
            optional = true,
            build = { v ->
                id = field(v, "ID del dispositivo", Config.chargerId(this), "por ejemplo: eb12…")
                key = secret(v, "Local key", Config.chargerKey(this), "16 caracteres")
                ip = field(v, "IP", Config.chargerIp(this), "por ejemplo: 192.168.1.50", InputType.TYPE_CLASS_PHONE)
                val out = result(v)
                v.addView(LinearLayout(this).apply {
                    addView(button("🔎 Buscar IP en la red") {
                        if (key.str().length < 16) { out.text = "Primero escribe la local key"; return@button }
                        test(out, "Buscando el cargador en esta red Wi‑Fi (~15 s)…") {
                            Charger.scan(this@WizardActivity, key.str())?.also { f -> runOnUiThread { ip.setText(f) } }
                                ?.let { "✔ Encontrado en $it" } ?: "✖ No respondió ningún equipo con esa clave en esta red"
                        }
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(button("⚡ Probar") {
                        test(out, "Conectando…") {
                            val st = TuyaLocal(ip.str(), key.str()).use { it.connect().status() }
                            "✔ Responde: " + st.take(120)
                        }
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                })
                label(v, "Corriente máxima de tu instalación")
                amps = RadioGroup(this).apply {
                    orientation = RadioGroup.HORIZONTAL
                    Charger.AMP_STEPS.forEach { a -> addView(RadioButton(context).apply { this.id = a; text = "$a A" }) }
                    check(Config.maxAmps(this@WizardActivity).takeIf { it in Charger.AMP_STEPS } ?: 10)
                }
                v.addView(amps)
            },
            save = {
                when {
                    id.str().isEmpty() && key.str().isEmpty() && ip.str().isEmpty() -> { Config.clearCharger(this); null }
                    key.str().length != 16 -> "La local key tiene 16 caracteres"
                    !ip.str().matches(Regex("""\d{1,3}(\.\d{1,3}){3}""")) -> "Revisa la IP (o búscala con el botón)"
                    else -> { Config.setCharger(this, ip.str(), key.str(), id.str(), amps.checkedRadioButtonId); null }
                }
            })
    }

    private fun cloud(): Page {
        lateinit var key: EditText; lateinit var secret: EditText; lateinit var region: RadioGroup
        val regions = listOf("us" to "América", "eu" to "Europa", "in" to "India", "cn" to "China")
        return Page("Nube de Tuya (respaldo)",
            "Opcional. Cuando el cargador no responde por el Wi‑Fi (o estás fuera de casa), la app puede leerlo y " +
            "controlarlo por la nube de Tuya.<br><br>" +
            "Usa el mismo proyecto del paso anterior: en la <a href=\"https://platform.tuya.com/cloud\">Tuya Developer Platform</a> " +
            "abre tu proyecto → <i>Overview</i> y copia el <b>Access ID</b> y el <b>Access Secret</b>. " +
            "La región es la del centro de datos del proyecto.<br><br>" +
            "El plan gratis de Tuya tiene un límite de consultas al mes: la app consulta cada 1 min solo mientras carga " +
            "y cada 5 min si no. Necesita el <b>ID del dispositivo</b> del paso anterior.",
            optional = true, needsCharger = true,
            build = { v ->
                key = field(v, "Access ID", Config.cloudKey(this))
                secret = secret(v, "Access Secret", Config.cloudSecret(this))
                label(v, "Región")
                region = RadioGroup(this).apply {
                    orientation = RadioGroup.HORIZONTAL
                    regions.forEachIndexed { i, (_, n) -> addView(RadioButton(context).apply { id = i + 1; text = n }) }
                    check(regions.indexOfFirst { it.first == Config.cloudRegion(this@WizardActivity) }.coerceAtLeast(0) + 1)
                }
                v.addView(region)
                val out = result(v)
                v.addView(button("☁ Probar") {
                    val dev = Config.chargerId(this)
                    if (dev.isNullOrEmpty()) { out.text = "Falta el ID del dispositivo (paso anterior)"; return@button }
                    test(out, "Consultando la nube…") {
                        val r = TuyaCloud(key.str(), secret.str(), regions[region.checkedRadioButtonId - 1].first).status(dev)
                        if (r == null) "✔ Credenciales OK (el cargador aparece desconectado de la nube)" else "✔ Responde: " + r.take(100)
                    }
                })
            },
            save = {
                if (key.str().isEmpty() && secret.str().isEmpty()) { Config.clearCloud(this); null }
                else if (key.str().isEmpty() || secret.str().isEmpty()) "Faltan el Access ID o el Access Secret"
                else { Config.setCloud(this, key.str(), secret.str(), regions[region.checkedRadioButtonId - 1].first); null }
            })
    }

    private fun google(): Page {
        return Page(GOOGLE,
            "Opcional. Guarda en <b>tu</b> Google Drive una planilla con los viajes y las cargas, y un respaldo diario. " +
            "La app solo puede ver los archivos que ella misma crea. También es lo que permite compartir el % del auto con Mini Cat.<br><br>" +
            "<b>Si compilaste la app tú mismo</b>, Google exige que la app esté registrada a tu nombre (gratis, una vez):<br>" +
            "1. Crea un proyecto en <a href=\"https://console.cloud.google.com/projectcreate\">Google Cloud</a>.<br>" +
            "2. Activa la <a href=\"https://console.cloud.google.com/apis/library/drive.googleapis.com\">Google Drive API</a> " +
            "y la <a href=\"https://console.cloud.google.com/apis/library/sheets.googleapis.com\">Google Sheets API</a>.<br>" +
            "3. Configura la <a href=\"https://console.cloud.google.com/auth/overview\">pantalla de consentimiento</a> " +
            "(tipo <i>Externo</i>) y publícala en producción (o agrégate como usuario de prueba).<br>" +
            "4. En <a href=\"https://console.cloud.google.com/apis/credentials\">Credenciales</a> crea un " +
            "<i>ID de cliente de OAuth</i> tipo <b>Android</b> con el paquete <code>$packageName</code> y la huella SHA‑1 " +
            "de tu firma (en el computador: <code>./gradlew signingReport</code>).<br>" +
            "No hay que copiar ninguna clave a la app: Google la reconoce por el paquete y la firma.",
            optional = true,
            build = { v ->
                val ok = CloudSync.connected(this)
                v.addView(TextView(this).apply {
                    textSize = 16f
                    text = if (ok) "🟢 Conectado" + (CloudSync.account(this@WizardActivity)?.let { " como $it" } ?: "") else "⚪ Sin conectar"
                })
                v.addView(button(if (ok) "Abrir Google (planilla y respaldo)" else "Conectar con Google") {
                    startActivity(Intent(this, CloudActivity::class.java))
                })
            },
            save = { null })
    }

    private fun miniCat(): Page {
        return Page("Mini Cat for Charge",
            "Opcional. <b>Mini Cat</b> es una app chica para otros teléfonos de la casa (por ejemplo, de tus hijos): " +
            "muestra el % del auto y deja encender, apagar y elegir \"detener al X %\" en el cargador, solo con el Wi‑Fi de la casa.<br><br>" +
            "El % viaja de este teléfono a los otros por tu Google Drive, <b>cifrado</b>: solo los teléfonos vinculados " +
            "tienen la clave. Para vincular uno: instala Mini Cat en él y escanea el código QR que muestra este teléfono " +
            "(aquí abajo o en ☰ → Vincular Mini Cat).<br><br>" +
            "El QR contiene la clave del cargador: muéstralo solo a quien quieras darle el control.",
            optional = true, needsCharger = true,
            build = { v ->
                val out = result(v)
                val has = Config.shareKey(this).isNotEmpty()
                out.text = when {
                    !has -> "Aún no hay clave de cifrado."
                    CloudSync.sharedId(this) == null -> "✔ Clave lista. Falta conectar Google para publicar el %."
                    else -> "✔ Listo: el % se publica cifrado en tu Drive."
                }
                if (!has) v.addView(button("🔑 Crear la clave") {
                    Config.setShareKey(this, Config.newShareKey()); Config.apply(this); show()
                }) else v.addView(button("📱 Mostrar QR para vincular") { PairingQr.show(this) })
            },
            save = { null })
    }

    private fun abrp(): Page {
        lateinit var key: EditText; lateinit var token: EditText
        return Page("A Better Routeplanner",
            "Opcional. Envía al planificador <a href=\"https://abetterrouteplanner.com\">ABRP</a> la posición, velocidad, " +
            "altura y el % del auto mientras manejas, para que recalcule tu llegada con datos reales.<br><br>" +
            "• <b>Token del auto</b>: en ABRP abre tu auto → <i>Configuración → Datos en vivo → Generic</i>, toca " +
            "<i>Link</i> y copia el token.<br>" +
            "• <b>Clave de la aplicación</b> (API key): créala tú mismo en el sitio de " +
            "<a href=\"https://abetterrouteplanner.com\">ABRP</a>: inicia sesión con tu cuenta → menú → <i>Account</i> " +
            "(\"Manage your ABRP account and developer tools\") → <i>API keys</i> → crear una clave de telemetría.",
            optional = true,
            build = { v ->
                key = secret(v, "Clave de la aplicación (API key)", Config.abrpKey(this).ifEmpty { null })
                token = secret(v, "Token del auto", Config.abrpToken(this).ifEmpty { null })
            },
            save = {
                if (key.str().isEmpty() != token.str().isEmpty()) "Faltan la clave o el token"
                else { Config.setAbrp(this, key.str(), token.str()); null }
            })
    }

    private fun camera(): Page {
        lateinit var pass: EditText
        return Page("Cámara del tablero",
            "Opcional. Solo si armaste la cámara del tablero (XIAO ESP32‑S3, carpeta <code>xiao_cam/</code> del proyecto): " +
            "escribe la clave de su Wi‑Fi propio <b>JAC-Cam</b>, la misma que pusiste en <code>secrets.h</code> " +
            "(<code>AP_PASS</code>) al grabar el firmware. Se usa en ☰ → Calibrar cámara.",
            optional = true,
            build = { v -> pass = secret(v, "Clave del Wi‑Fi JAC-Cam", Config.camPass(this).ifEmpty { null }, "mínimo 8 caracteres") },
            save = {
                if (pass.str().isNotEmpty() && pass.str().length < 8) "La clave tiene al menos 8 caracteres"
                else { Config.setCamPass(this, pass.str()); null }
            })
    }

    private fun home(): Page {
        return Page("Tu casa",
            "Opcional. Sirve para terminar los viajes al llegar y para saber qué cargas fueron en casa. " +
            "Si tienes el cargador configurado, la app aprende sola dónde está la casa la primera vez que cargas: " +
            "puedes omitir este paso.<br><br>Si estás en tu casa ahora, puedes guardarla de inmediato.",
            optional = true,
            build = { v ->
                val out = result(v)
                out.text = Config.home(this)?.let { "✔ Casa guardada" } ?: (if (Charger.home(this) != null) "✔ Aprendida con el cargador" else "Sin casa guardada")
                v.addView(button("📍 Estoy en casa: guardar esta ubicación") {
                    if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION), 2); return@button
                    }
                    @Suppress("MissingPermission")
                    val l = getSystemService(LocationManager::class.java).let { lm ->
                        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
                            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
                    }
                    if (l == null || System.currentTimeMillis() - l.time > 10 * 60_000 || l.accuracy > 100) out.text = "✖ No hay una ubicación reciente; abre Maps un momento y vuelve a intentar"
                    else { Config.setHome(this, l.latitude, l.longitude); out.text = "✔ Casa guardada (±${l.accuracy.toInt()} m)" }
                })
            },
            save = { null })
    }

    private fun done(): Page = Page("¡Listo!",
        "Eso es todo. Puedes cambiar cualquier cosa después en ☰ → Configuración.<br><br>" +
        "Para el modo manejo, Android va a pedir permisos de <b>ubicación</b> (también \"todo el tiempo\", para que los viajes " +
        "empiecen solos) y de <b>mostrar sobre otras apps</b> (la ventanita con la pendiente).",
        optional = false,
        build = { v ->
            val car = Config.car(this)
            v.addView(TextView(this).apply {
                textSize = 15f
                text = buildString {
                    append("🚗 ${car.name} (${car.model}, ${fmt(car.batteryKwh)} kWh)\n")
                    append(if (Config.chargerKey(this@WizardActivity) != null) "⚡ Cargador configurado\n" else "⚡ Sin cargador\n")
                    append(if (Config.cloudKey(this@WizardActivity) != null) "☁ Nube de Tuya configurada\n" else "")
                    append(if (CloudSync.connected(this@WizardActivity)) "🟢 Google conectado\n" else "")
                    append(if (Config.abrpToken(this@WizardActivity).isNotEmpty()) "🗺 ABRP configurado\n" else "")
                    append(if (Config.shareKey(this@WizardActivity).isNotEmpty()) "🐱 Mini Cat listo para vincular\n" else "")
                }
            })
        },
        save = { null })

    companion object {
        const val EXTRA_PAGE = "pagina"
        private const val GOOGLE = "Google Drive"
    }
}

/** Código QR con los datos para vincular Mini Cat ([Config.pairingJson]). */
object PairingQr {
    fun show(a: Activity) {
        val json = Config.pairingJson(a)
        if (json == null) { Toast.makeText(a, "Primero configura el cargador", Toast.LENGTH_LONG).show(); return }
        val size = (a.resources.displayMetrics.widthPixels * 0.8).toInt()
        val img = android.widget.ImageView(a).apply { setImageBitmap(bitmap(json, size)); adjustViewBounds = true }
        val note = TextView(a).apply {
            textSize = 14f; gravity = Gravity.CENTER; setPadding(24, 16, 24, 0)
            text = if (CloudSync.sharedId(a) == null) "Ojo: falta conectar Google; Mini Cat podrá controlar el cargador pero aún no verá el %."
                else "En Mini Cat: Vincular → Escanear QR."
        }
        AlertDialog.Builder(a).setTitle("Vincular Mini Cat")
            .setView(LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; addView(img); addView(note) })
            .setPositiveButton("Cerrar", null).show()
    }

    fun bitmap(text: String, size: Int): android.graphics.Bitmap {
        val m = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size,
            mapOf(com.google.zxing.EncodeHintType.MARGIN to 2, com.google.zxing.EncodeHintType.CHARACTER_SET to "UTF-8"))
        val px = IntArray(size * size) { i -> if (m[i % size, i / size]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
        return android.graphics.Bitmap.createBitmap(px, size, size, android.graphics.Bitmap.Config.ARGB_8888)
    }
}

