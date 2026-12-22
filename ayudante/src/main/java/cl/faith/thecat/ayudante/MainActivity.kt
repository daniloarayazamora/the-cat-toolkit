package cl.faith.thecat.ayudante

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.hardware.camera2.CameraDevice
import android.os.Bundle
import android.util.Log
import android.view.TextureView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * Ayudante: pantalla con la cámara y un registro. Se maneja desde el PC:
 *   adb shell am broadcast -p cl.faith.thecat.ayudante -a cl.faith.thecat.ayudante.CMD --es c "<comando>"
 * Comandos:
 *   decir texto                     lo dice en voz alta (instrucciones para quien tiene el otro teléfono)
 *   serie seg n [exp iso foco]      n fotos, una cada seg segundos, guardadas en files/serie/ (para probar sin conexión)
 *   foto [exp_ms iso foco_m zoom]   (sin números = automática; "-" deja ese valor en automático)
 *   ble                             teclado/mouse Bluetooth de bajo consumo (por defecto; el otro teléfono lo vincula)
 *   hid [mouse|toque|todo]          teclado/mouse Bluetooth clásico (si el teléfono tiene el perfil HID activo)
 *   visible | buscar | vinculados | vincular MAC | conectar MAC | desconectar
 *   mover dx dy | esquina | clic | derecho | rueda n | arrastrar dx dy
 *   toque x y | deslizar x1 y1 x2 y2 [ms]   (x, y en fracción 0..1 de la pantalla)
 *   tecla código [mod] | escribir texto | inicio | atras | enter | tab
 * El registro va a logcat con la etiqueta "Ayudante".
 */
class MainActivity : Activity() {
    private lateinit var logView: TextView
    private lateinit var cam: Cam
    private lateinit var hid: Hid
    private lateinit var ble: BleHid
    private lateinit var jac: JacCamServer
    private lateinit var rec: Recorder
    private lateinit var ahorro: Ahorro
    @Volatile private var lastShotAt = 0L
    private lateinit var guard: Guard
    private lateinit var prueba: Prueba
    private lateinit var barrido: Barrido
    private lateinit var posicion: Posicion

    /** Saca una foto y espera el JPEG (bloqueante; de a una, la piden el Bluetooth y el grabador). */
    @Synchronized private fun takePhoto(): ByteArray? {
        ensureOpen()
        lastShotAt = System.currentTimeMillis()
        return cam.shootSync()?.jpg.also { lastShotAt = System.currentTimeMillis() }   // con el ajuste que eligió la prueba de cámara (o automático)
    }

    /** Foto con su distancia de foco, para la calibración de posición ([Posicion]). */
    @Synchronized private fun takeShot(): Cam.Shot? {
        ensureOpen()
        lastShotAt = System.currentTimeMillis()
        return cam.shootSync().also { lastShotAt = System.currentTimeMillis() }
    }

    /** Ráfaga para el grabador (7-dic, [Cam.shootBurst]). */
    @Synchronized private fun takeBurst(n: Int): Cam.Burst? {
        ensureOpen()
        lastShotAt = System.currentTimeMillis()
        return cam.shootBurst(n).also { lastShotAt = System.currentTimeMillis() }
    }

    private fun ensureOpen() {
        // Modo estacionado: la cámara está cerrada; se abre y se espera (hasta 6 s)
        if (!cam.isOpen && !backReleased) {
            if (::ahorro.isInitialized) runCatching { ahorro.wake("foto") }
            runOnUiThread { cam.open() }
            var t0 = System.currentTimeMillis()
            while (!cam.isOpen && System.currentTimeMillis() - t0 < 6_000) Thread.sleep(200)
            // Bloqueada por haber partido por detrás (tras actualizarse): la pantalla un momento y otra vez
            if (!cam.isOpen && cam.lastError == CameraDevice.StateCallback.ERROR_CAMERA_DISABLED) {
                runOnUiThread { wakeScreen(1); screenOnUntil = System.currentTimeMillis() + 20_000L }
                Thread.sleep(1_500); runOnUiThread { cam.open() }
                t0 = System.currentTimeMillis()
                while (!cam.isOpen && System.currentTimeMillis() - t0 < 6_000) Thread.sleep(200)
            }
        }
    }
    private var act: Actions? = null   // sobre el BLE o el clásico, según cuál se activó
    private fun inp() = act ?: Actions(ble).also { act = it }
    private val worker = Executors.newSingleThreadExecutor()
    private val lines = ArrayDeque<String>()
    private var tts: android.speech.tts.TextToSpeech? = null
    // Ajustes de la última foto pedida por el PC (los usa el toque en pantalla)
    private var lastExp: Double? = 220.0
    private var lastIso: Int? = 3200
    private var lastFocus: Double? = 0.12

    // ---------- Pantalla: negra con un botón; al tocarlo, la cámara con lo que se lee y qué corregir ----------
    private lateinit var cover: FrameLayout
    private lateinit var button: android.widget.Button
    private lateinit var info: TextView
    private lateinit var calib: android.widget.Button
    private lateinit var zoneView: ZoneView
    private lateinit var testBtn: android.widget.Button
    private lateinit var sweepBtn: android.widget.Button
    private lateinit var controls: android.widget.LinearLayout
    private lateinit var pauseBtn: android.widget.Button
    private val prefs by lazy { getSharedPreferences("pantalla", MODE_PRIVATE) }
    private lateinit var updater: Updater
    /** Pantalla apagada (3-dic): todo se ve en el Moto; se prende solo con "pantalla ver" o en las pruebas en pantalla. */
    @Volatile private var backReleased = false
    private var camWokeAt = 0L
    private val screenOffMode get() = prefs.getBoolean("pantalla_apagada", true)
    @Volatile private var screenOnUntil = 0L
    private var interactiveSince = 0L
    /** Táctil: apagado salvo con la orden "tactil on" (los toques fantasma no hacen nada). */
    private val touchOn get() = prefs.getBoolean("tactil", false)

    override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean = if (touchOn) super.dispatchTouchEvent(e) else true

    private fun applyScreenMode() {
        val off = screenOffMode && System.currentTimeMillis() > screenOnUntil
        if (off) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setTurnScreenOn(!off)
    }

    /** Prende la pantalla [min] minutos (para mirar la cámara a mano). */
    private fun wakeScreen(min: Int) {
        screenOnUntil = System.currentTimeMillis() + min * 60_000L
        applyScreenMode()
        @Suppress("DEPRECATION") getSystemService(android.os.PowerManager::class.java).newWakeLock(
            android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "sidekick:ver").acquire(3_000)
    }

    /** Cada segundo: con la pantalla apagada pedida y nada que mostrar, si alguien (o el cargador) la prendió, se apaga a los 15 s. */
    private fun keepScreenOff() {
        val now = System.currentTimeMillis()
        if (!screenOffMode || now < screenOnUntil || shownUntil > 0) { interactiveSince = 0; return }
        if (screenOnUntil > 0) { screenOnUntil = 0; applyScreenMode() }
        val on = getSystemService(android.os.PowerManager::class.java).isInteractive
        if (!on) { interactiveSince = 0; return }
        if (interactiveSince == 0L) interactiveSince = now
        else if (now - interactiveSince > 15_000) { interactiveSince = 0; if (!Kiosk.screenOff(this)) applyScreenMode() }
    }
    /** Versión nueva bajada de Drive, esperando que el dueño elija (3-dic). Mientras se ve el aviso, no graba. */
    @Volatile private var pendingUpdate: Updater.Ready? = null
    /** Quedó pedida una instalación de antes (versiones viejas esperaban a que el auto se detuviera): se instala al tiro. */
    @Volatile private var installWhenIdle = false
    private var updatePanel: android.widget.LinearLayout? = null
    private lateinit var root: FrameLayout
    /** En pausa (en la casa, por ejemplo): no graba ni habla; vuelve sola a las 12 h. La alarma sigue vigilando. */
    private val paused get() = System.currentTimeMillis() < prefs.getLong("pausa_hasta", 0)
    /** Hibernado por orden (22-dic, ver [Ahorro.hibernar]): ni grabador, ni cámara, ni voz. */
    private val hibernado get() = getSharedPreferences("ahorro", 0).getBoolean("hibernado", false)
    private var wasHibernado = false
    private var parkedAntes = false
    private lateinit var sonda: SondaEscucha

    private fun pause() {
        prefs.edit().putLong("pausa_hasta", System.currentTimeMillis() + 12 * 3600_000L).apply()
        if (prueba.active) stopTest()
        rec.stopAuto(); tts?.stop()
        log("pausa: sin grabar ni hablar hasta reanudar (o 12 h)")
        updatePauseUi()
    }

    private fun resume() {
        prefs.edit().putLong("pausa_hasta", 0).apply()
        if (!hibernado) rec.startAuto()
        log("pausa: reanudado")
        updatePauseUi()
    }

    private fun updatePauseUi() {
        pauseBtn.text = if (paused) "▶ Reanudar" else "⏸ Pausa"
        button.text = if (paused) "⏸ En pausa (doble toque)" else "Ver cámara (o doble toque)"
    }
    private lateinit var cropView: android.widget.ImageView
    private var testUntil = 0L
    private var verboseUntil = 0L
    private var lastVerbose = 0L
    private var lastFixSaid: String? = null
    private var lastFixAt = 0L
    private var shownUntil = 0L
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())

    private fun buildScreen(tv: TextureView) {
        val dp = resources.displayMetrics.density
        // La vista previa 4:3 centrada (la cámara entrega 1440×1080), con el recuadro de la zona encima
        val preview = FrameLayout(this)
        zoneView = ZoneView(this)
        preview.addView(tv, FrameLayout.LayoutParams(-1, -1)); preview.addView(zoneView, FrameLayout.LayoutParams(-1, -1))
        info = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 15f; setShadowLayer(6f, 0f, 0f, Color.BLACK)
            setBackgroundColor(0x88000000.toInt()); setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
        }
        button = android.widget.Button(this).apply {
            text = "Ver cámara (o doble toque)"; isAllCaps = false; textSize = 13f
            setTextColor(0xFF606060.toInt()); setBackgroundColor(0xFF101010.toInt())
            setOnClickListener { show() }
        }
        calib = android.widget.Button(this).apply {
            text = "Calibrar alarma"; isAllCaps = false
            setOnClickListener {
                shownUntil = System.currentTimeMillis() + 60_000
                Thread {
                    tts?.speak("Haz sonar la alarma del auto ahora, durante diez segundos.", android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "c")
                    Thread.sleep(4_000)
                    val r = guard.detector.calibrate()
                    tts?.speak(r, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "c")
                    log(r)
                }.start()
            }
        }
        testBtn = android.widget.Button(this).apply {
            text = "Modo prueba"; isAllCaps = false
            setOnClickListener { if (prueba.active) stopTest() else startTest() }
        }
        cropView = android.widget.ImageView(this).apply {
            setBackgroundColor(Color.BLACK); scaleType = android.widget.ImageView.ScaleType.FIT_CENTER; visibility = android.view.View.GONE
        }
        val verboseBtn = android.widget.Button(this).apply {
            text = "Verboso 5 min"; isAllCaps = false
            setOnClickListener { if (verboseUntil > 0) stopTest() else startVerbose(5) }
        }
        pauseBtn = android.widget.Button(this).apply {
            isAllCaps = false
            setOnClickListener { if (paused) resume() else pause() }
        }
        sweepBtn = android.widget.Button(this).apply {
            text = "Probar cámara"; isAllCaps = false
            setOnClickListener { if (barrido.active) barrido.stop() else startSweep() }
        }
        controls = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            addView(pauseBtn); addView(testBtn); addView(verboseBtn); addView(sweepBtn)
        }
        // Doble toque en la pantalla negra: la cámara con los controles; doble toque en la cámara: de vuelta a negro
        val toCamera = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent) = true
            override fun onDoubleTap(e: android.view.MotionEvent): Boolean { show(); return true }
        })
        val toBlack = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent) = true
            override fun onDoubleTap(e: android.view.MotionEvent): Boolean { if (!prueba.active) hide(); return true }
        })
        cover = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(button, FrameLayout.LayoutParams((190 * dp).toInt(), (48 * dp).toInt()))
            setOnTouchListener { _, e -> toCamera.onTouchEvent(e) }
        }
        root = FrameLayout(this)
        setContentView(root.apply {
            setBackgroundColor(Color.BLACK)
            addView(preview, FrameLayout.LayoutParams(-1, -1).apply { gravity = android.view.Gravity.CENTER })
            addView(info, FrameLayout.LayoutParams(-1, -2).apply { gravity = android.view.Gravity.BOTTOM })
            addView(calib, FrameLayout.LayoutParams(-2, -2).apply { gravity = android.view.Gravity.TOP or android.view.Gravity.END })
            addView(controls, FrameLayout.LayoutParams(-2, -2).apply { gravity = android.view.Gravity.TOP or android.view.Gravity.START })
            addView(cropView, FrameLayout.LayoutParams((220 * dp).toInt(), (130 * dp).toInt()).apply {
                gravity = android.view.Gravity.TOP or android.view.Gravity.START; topMargin = (52 * dp).toInt() })
            addView(cover, FrameLayout.LayoutParams(-1, -1))
            setOnTouchListener { _, e -> toBlack.onTouchEvent(e) }   // en modo prueba solo sale con su botón
        })
        // 4:3 dentro de la pantalla apaisada
        preview.post {
            val p = preview.parent as android.view.View
            val h = p.height; val w = minOf(p.width, h * 4 / 3)
            preview.layoutParams = FrameLayout.LayoutParams(w, w * 3 / 4).apply { gravity = android.view.Gravity.CENTER }
        }
        hide()
    }

    private fun show() {
        shownUntil = System.currentTimeMillis() + 60_000
        cover.visibility = android.view.View.GONE
        info.visibility = android.view.View.VISIBLE
        calib.visibility = android.view.View.VISIBLE
        controls.visibility = android.view.View.VISIBLE
        window.attributes = window.attributes.apply { screenBrightness = android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
        refresh()
    }

    /** Pantalla completa: sin barra de estado ni botones de Android (que quedarían marcados y no son negros). */
    @Suppress("DEPRECATION")
    private fun immersive() {
        window.decorView.systemUiVisibility = (android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
            or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) immersive() }

    private fun hide() {
        if (::prueba.isInitialized && prueba.active) stopTest()
        shownUntil = 0
        controls.visibility = android.view.View.GONE
        cropView.visibility = android.view.View.GONE
        cover.visibility = android.view.View.VISIBLE
        info.visibility = android.view.View.GONE
        calib.visibility = android.view.View.GONE
        window.attributes = window.attributes.apply { screenBrightness = 0.02f }   // negro y al mínimo
        moveButton()
        immersive()
    }

    /** El botón cambia de lugar cada minuto, para no marcar la pantalla (AMOLED). */
    private fun moveButton() {
        val p = cover.width - button.width; val q = cover.height - button.height
        if (p <= 0 || q <= 0) return
        button.translationX = (Math.random() * p).toFloat(); button.translationY = (Math.random() * q).toFloat()
    }

    /** Modo prueba: pantalla encendida con qué corregir y qué se lee, hasta tocar "Terminar prueba" (o 20 min). */
    private fun startTest(minutes: Int = 20) {
        show()
        testUntil = System.currentTimeMillis() + minutes * 60_000L
        testBtn.text = "Terminar prueba"
        cropView.visibility = android.view.View.VISIBLE
        lastFixSaid = null
        refocus()
        prueba.start()
    }

    private fun stopTest() {
        verboseUntil = 0
        prueba.stop()
        testBtn.text = "Modo prueba"
        cropView.visibility = android.view.View.GONE
        shownUntil = System.currentTimeMillis() + 60_000
    }

    /**
     * Paquete .zip con la última prueba de cámara ("barrido", por omisión) o del modo prueba ("prueba"): textos tal cual,
     * fotos achicadas (recortes a 1000 px, completas a 1280 px) para que pase por Bluetooth en ~1 min.
     */
    private fun pack(kind: String): ByteArray? {
        val base = java.io.File(getExternalFilesDir(null), if (kind.startsWith("prueba")) "prueba" else "barrido")
        val dir = base.listFiles()?.filter { it.isDirectory && (it.list()?.size ?: 0) > 1 }?.maxByOrNull { it.name } ?: return null
        val files = dir.listFiles()!!.sortedBy { it.name }
        val jpgs = files.filter { it.name.endsWith(".jpg") }
        // El modo prueba puede tener cientos de fotos: se toman a lo más 40 repartidas
        val pick = if (jpgs.size > 40) jpgs.filterIndexed { i, _ -> i % ((jpgs.size + 39) / 40) == 0 } else jpgs
        val bo = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(bo).use { z ->
            for (f in files) {
                if (f.name.endsWith(".jpg") && f !in pick) continue
                val bytes = if (!f.name.endsWith(".jpg")) f.readBytes() else runCatching {
                    val full = f.name.contains("completa")
                    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(f.path, o)
                    val max = if (full) 1280 else 1000
                    var ss = 1; while (o.outWidth / (ss * 2) >= max) ss *= 2
                    val b = android.graphics.BitmapFactory.decodeFile(f.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = ss })
                    val sc = if (b.width > max) android.graphics.Bitmap.createScaledBitmap(b, max, b.height * max / b.width, true) else b
                    java.io.ByteArrayOutputStream().also { sc.compress(android.graphics.Bitmap.CompressFormat.JPEG, if (full) 70 else 80, it) }.toByteArray()
                }.getOrNull() ?: continue
                z.putNextEntry(java.util.zip.ZipEntry("${dir.name}/${f.name}")); z.write(bytes); z.closeEntry()
            }
        }
        log("paquete ${dir.parentFile?.name}/${dir.name}: ${bo.size() / 1024} KB")
        return bo.toByteArray()
    }

    @Volatile private var focusBusy = false
    /** Lecturas del tablero desde que se congeló el foco (para aprender qué distancia sirve). */
    private var focusReads = 0
    private var focusLastLee = 0L
    private var focusLearned = false
    /** El foco actual vino de lo aprendido (si no lee nada con él, se olvida). */
    private var focusFromMemory = false

    /** Distancias (dioptrías) con que el foco congelado leyó bien varias veces; las últimas 5. */
    private fun goodFocus(): List<Float> = prefs.getString("focos_buenos", "").orEmpty().split(",").mapNotNull { it.toFloatOrNull() }
    private fun learnedFocus(): Float? = goodFocus().sorted().let { if (it.isEmpty()) null else it[it.size / 2] }

    /**
     * Foco congelado automático: apenas lee el tablero, enfoca ahí y deja el lente quieto (el volante ya no lo
     * distrae); si pasan 3 min sin poder leerlo, suelta el foco para que vuelva a buscarlo.
     * 5-dic: antes solo lo soltaba si además "veía" el tablero, y con el foco mal congelado ni eso: quedó 14 min pegado
     * en 1,25 m sin leer, también durante el verboso. Ahora lo suelta igual, el modo prueba/verboso parte con foco
     * libre, y recuerda las distancias que leyeron bien (5 lecturas) para usarlas si el autofoco se va lejos.
     */
    private fun keepFocus() {
        if (focusBusy || (paused && !prueba.active) || barrido.active || posicion.active || !prefs.getBoolean("foco_auto", true)) return
        val now = System.currentTimeMillis()
        if (cam.frozen && Vision.leeAt != focusLastLee && Vision.leeAt > 0) {
            focusLastLee = Vision.leeAt; focusReads++
            val d = cam.frozenD
            if (focusReads >= 5 && !focusLearned && d != null) {
                focusLearned = true
                prefs.edit().putString("focos_buenos", (goodFocus() + d).takeLast(5).joinToString(",")).apply()
                log(String.format(java.util.Locale.US, "foco: %.2f m lee bien, queda aprendido", 1 / d))
            }
        }
        val freeze = !cam.frozen && cam.zone != null && now - Vision.leeAt < 15_000
        val release = cam.frozen && now - Vision.leeAt > 180_000 && (rec.active || prueba.active)
        if (!freeze && !release) return
        focusBusy = true
        Thread {
            try {
                if (freeze) {
                    focusReads = 0; focusLearned = false; focusLastLee = Vision.leeAt
                    val (msg, fromMemory) = cam.freezeFocus(learnedFocus())
                    focusFromMemory = fromMemory
                    log(msg)
                } else {
                    // Con lo aprendido no leyó nada: esa memoria no sirve (se movió el soporte)
                    if (focusFromMemory && focusReads == 0) { prefs.edit().remove("focos_buenos").apply(); log("foco: lo aprendido no sirvió, lo olvido") }
                    cam.releaseFocus(); log("foco suelto: no leo hace 3 min, vuelve a enfocar solo")
                }
            } finally { focusBusy = false }
        }.start()
    }

    /** Modo prueba o verboso: parte con el foco libre para que enfoque de nuevo (5-dic). */
    private fun refocus() {
        if (!cam.frozen || focusBusy) return
        focusBusy = true
        Thread { try { cam.releaseFocus(); log("foco suelto para la prueba: vuelve a enfocar") } finally { focusBusy = false } }.start()
    }

    /** Prueba amplia de la cámara (foco y exposición); el mejor ajuste queda para todas las fotos. */
    private fun startSweep() {
        if (barrido.active) return
        if (prueba.active) stopTest()
        show()
        cropView.visibility = android.view.View.VISIBLE
        sweepBtn.text = "Detener prueba de cámara"
        say("Prueba de cámara: unos tres minutos. No muevas el teléfono.")
        barrido.start { r -> runOnUiThread {
            sweepBtn.text = "Probar cámara"
            say(if (r.contains("✔")) "Prueba de cámara terminada. Leo el tablero." else "Prueba de cámara terminada. No logré leer el tablero.")
        } }
    }

    /** 8-dic (pedido del usuario): volumen de la voz (parlante, música) fijo desde el Moto; 50 % por omisión. */
    private fun volumen() = runCatching {
        val am = getSystemService(android.media.AudioManager::class.java); val st = android.media.AudioManager.STREAM_MUSIC
        val v = prefs.getInt("volumen", 50); val max = am.getStreamMaxVolume(st)
        am.setStreamVolume(st, if (v == 0) 0 else maxOf(1, Math.round(max * v / 100f)), 0)
    }

    private fun say(t: String) = tts?.speak(t, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "v")

    /** Modo verboso: el modo prueba más la voz diciendo lo que ve cada ~10 s, por [minutes] minutos. */
    private fun startVerbose(minutes: Int) {
        if (!prueba.active) startTest(minutes) else testUntil = maxOf(testUntil, System.currentTimeMillis() + minutes * 60_000L)
        verboseUntil = System.currentTimeMillis() + minutes * 60_000L
        lastVerbose = System.currentTimeMillis()
        say("Modo verboso por $minutes minutos. Te digo lo que veo.")
    }

    /** Órdenes del Moto (por Bluetooth o Firebase) para la cámara del tablero; devuelve la respuesta en texto. */
    /** Última batería leída en el tablero (de las lecturas guardadas de los viajes), para "¿qué ves?" por Bluetooth. */
    private fun lastDashBattery(): String = runCatching {
        val dirs = java.io.File(getExternalFilesDir(null), "viajes").listFiles()?.sortedByDescending { it.name } ?: emptyList()
        for (d in dirs.take(15)) {
            val f = java.io.File(d, "lecturas.csv"); if (!f.exists()) continue
            val row = f.readLines().drop(1).lastOrNull { it.split(',').getOrNull(3)?.toIntOrNull() != null } ?: continue
            val c = row.split(',')
            val t = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.US).format(java.util.Date(c[0].toLong()))
            return@runCatching "Última batería leída en el tablero: ${c[3]} % ($t" + (c.getOrNull(5)?.takeIf { it.isNotEmpty() }?.let { ", ODO $it km" } ?: "") +
                (c.getOrNull(4)?.takeIf { it.isNotEmpty() }?.let { ", autonomía $it km" } ?: "") + ")."
        }
        "Aún no hay batería leída en el tablero."
    }.getOrDefault("No pude revisar las lecturas guardadas.")

    private fun remote(c: String): String? {
        val a = c.trim().split(Regex("\\s+"))
        val n = a.getOrNull(1)?.toIntOrNull()
        return when (a[0]) {
            // 9-dic: pista del Moto para la detección del viaje ([Senales]); sin respuesta, para que el Moto no avise nada
            "senal" -> { rec.senal(a.getOrElse(1) { "" }); null }
            "pausa" -> { runOnUiThread { pause() }; "En pausa: no graba ni habla (12 h o hasta reanudar). La alarma sigue vigilando." }
            "volumen" -> { val v = (n ?: 50).coerceIn(0, 100); prefs.edit().putInt("volumen", v).apply(); volumen()
                tts?.speak("Volumen $v por ciento.", android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "vol"); "Volumen de la voz: $v %." }
            "reanudar" -> { runOnUiThread { resume() }; "Reanudado: graba cuando el auto se mueva." }
            "verboso" -> if (a.getOrNull(1) == "off") { runOnUiThread { stopTest() }; "Modo verboso apagado." }
                         else { val m = (n ?: 5).coerceIn(1, 30); runOnUiThread { startVerbose(m) }; "Modo verboso por $m min: el teléfono del auto dice lo que ve." }
            "prueba" -> if (a.getOrNull(1) == "off") { runOnUiThread { stopTest() }; "Modo prueba terminado." }
                        else { val m = (n ?: 10).coerceIn(1, 30); runOnUiThread { if (!prueba.active) startTest(m) }; "Modo prueba por $m min (pantalla encendida)." }
            "posicion" -> if (a.getOrNull(1) == "off") posicion.stop().also { r -> guard.tellMoto(r) } else {
                if (prueba.active) runOnUiThread { stopTest() }
                Thread { runCatching { cam.releaseFocus() } }.start()
                volumen()
                posicion.start()   // 8-dic: solo queda la calibración en el soporte ("columna"/"pilar" de Moto antiguos también caen aquí)
            }
            "barrido" -> when (a.getOrNull(1)) {
                "off" -> { barrido.stop(); "Prueba de cámara detenida." }
                "auto" -> { cam.profile = null; getSharedPreferences("camara", 0).edit().remove("perfil").apply(); "Cámara en automático." }
                else -> { runOnUiThread { startSweep() }; "Prueba de cámara empezada (unos 3 min, con el auto encendido y sin mover el teléfono). Pregunta \"¿qué ves?\" para el resultado." }
            }
            "foco" -> when (a.getOrNull(1)) {
                "soltar", "auto" -> { prefs.edit().putBoolean("foco_auto", a[1] == "auto").apply(); cam.releaseFocus()
                    if (a[1] == "auto") "Foco automático: se congela al leer el tablero." else "Foco suelto y sin congelar (autofoco normal)." }
                "congelar" -> cam.freezeFocus().first
                else -> if (cam.frozen) "Foco congelado" + (cam.frozenD?.let { String.format(java.util.Locale.US, " en %.2f m", 1 / it) } ?: "") else "Foco: autofoco (se congela al leer el tablero)."
            }
            "ultima" -> lastDashBattery()
            "pantalla" -> when (a.getOrNull(1)) {
                "on" -> { prefs.edit().putBoolean("pantalla_apagada", false).apply(); runOnUiThread { wakeScreen(1) }; "Pantalla del Sidekick siempre encendida (como antes)." }
                "off" -> { prefs.edit().putBoolean("pantalla_apagada", true).apply(); screenOnUntil = 0
                    runOnUiThread { applyScreenMode(); Kiosk.screenOff(this) }; "Pantalla del Sidekick apagada (sigue grabando y escuchando)." }
                "ver" -> { val m = (a.getOrNull(2)?.toIntOrNull() ?: 5).coerceIn(1, 30); runOnUiThread { wakeScreen(m); show() }; "Pantalla del Sidekick encendida $m min, con la cámara." }
                else -> "Pantalla: " + (if (screenOffMode) "apagada" else "siempre encendida") + ", táctil " + (if (touchOn) "activo" else "desactivado") +
                    ", kiosco " + (if (Kiosk.isOwner(this)) "sí" else "no") + "."
            }
            // Calibrar la alarma sin tocar la pantalla: avisa por voz, escucha 10 s y la respuesta llega al Moto
            "calibrar" -> {
                Thread {
                    tts?.speak("Haz sonar la alarma del auto ahora, durante diez segundos.", android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "c")
                    Thread.sleep(4_000)
                    val r = guard.detector.calibrate()
                    tts?.speak(r, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "c"); log(r)
                    guard.tellMoto("Calibración de la alarma: $r")
                }.start()
                "Calibrando: haz sonar la alarma del auto ahora (10 s). El resultado llega como aviso."
            }
            "tactil" -> { val on = a.getOrNull(1) == "on"; prefs.edit().putBoolean("tactil", on).apply()
                if (on) "Táctil del Sidekick activo (vuelve a desactivarse con \"tactil off\")." else "Táctil del Sidekick desactivado: los toques no hacen nada." }
            "kiosco" -> if (a.getOrNull(1) == "off") { runOnUiThread { Kiosk.release(this) }; "Modo kiosco quitado: el G100 vuelve a lo normal (para volver: adb dpm set-device-owner)." }
                else "Kiosco: " + if (Kiosk.isOwner(this)) "activo (dueño del dispositivo)." else "no (falta dpm set-device-owner por adb)."
            "viaje" -> when (a.getOrNull(1)) {
                "inicio" -> if (paused) "En pausa: no grabo (usa Reanudar)." else { rec.manual(true); "Viaje empezado a mano: grabo y leo el tablero." }
                "fin" -> { rec.manual(false); "Viaje terminado a mano." }
                else -> if (rec.active) "Grabando" + (if (rec.manualOn) " (viaje a mano)." else ".") else "Sin grabar."
            }
            // Orden del Moto por Bluetooth: el mismo mensaje firmado que por Firebase (se verifica firma y hora)
            "orden" -> {
                val j = runCatching { org.json.JSONObject(c.trim().substringAfter(' ')) }.getOrNull()
                val m = j?.let { Fcm.unpack(mapOf("m" to it.optString("m"), "s" to it.optString("s"))) }
                if (m == null) "orden rechazada (firma u hora)" else { guard.onCommand(m, "Bluetooth"); "orden recibida: ${m.optString("t")}" }
            }
            // Otra app de The Cat desde Drive, sin tocar la pantalla (19-dic): "instalarapp <id de Drive>"; el resultado llega al Moto
            "instalarapp" -> { val id = a.getOrNull(1).orEmpty()
                Thread { guard.tellMoto("Sidekick: " + runCatching { updater.installApp(id) }.getOrElse { "error al instalar ($it)" }) }.start()
                "Bajando e instalando la app desde Drive…" }
            "actualizar" -> if (a.getOrNull(1) == "instalar" || a.getOrNull(1) == "seguir") {
                val r = pendingUpdate
                when {
                    r == null -> "No hay una versión nueva esperando (estoy en la ${BuildConfig.VERSION_NAME})."
                    a[1] == "seguir" -> { updater.skip(r); pendingUpdate = null; installWhenIdle = false; closeUpdate()
                        "Sigo con la versión ${BuildConfig.VERSION_NAME} (no se instala la ${r.name})." }
                    // Siempre al tiro, aunque esté grabando (5-dic, pedido del usuario): el hueco de ~1 min en el viaje no importa
                    else -> { runOnUiThread { installUpdate(r) }; "Instalando la ${r.name}: me reinicio en un momento." }
                }
            } else {
                // Bajar 45 MB toma minutos: se responde altiro y el resultado llega después al Moto
                Thread { guard.tellMoto("Sidekick, actualización: " + runCatching { updater.check(force = true) }.getOrElse { "error ($it)" }) }.start()
                "Buscando una versión nueva del Sidekick en Drive (estoy en la ${BuildConfig.VERSION_NAME})…"
            }
            "ves" -> if (barrido.active || barrido.finishedAt > 0 && System.currentTimeMillis() - barrido.finishedAt < 600_000) barrido.text
                     else if (prueba.active) prueba.text.lines().drop(1).joinToString("\n")
                     else "Sin modo prueba. " + (if (rec.active) "Grabando (${rec.frames} fotos). " else "Sin grabar (auto quieto). ") +
                         when (rec.seen) { true -> "Tablero encontrado."; false -> "Tablero NO encontrado."; null -> "" } + " " + guard.status() +
                         "\n" + lastDashBattery()
            else -> null
        }
    }

    private var tick = 0
    private val ticker = object : Runnable {
        override fun run() {
            if (barrido.active || System.currentTimeMillis() - barrido.finishedAt < 120_000) shownUntil = maxOf(shownUntil, System.currentTimeMillis() + 60_000)
            if (prueba.active) {
                if (System.currentTimeMillis() > testUntil) stopTest() else shownUntil = System.currentTimeMillis() + 60_000
            }
            if (verboseUntil > 0) {
                val now = System.currentTimeMillis()
                if (now > verboseUntil) { say("Fin del modo verboso."); stopTest() }
                else if (now - lastVerbose > 10_000) { lastVerbose = now; prueba.spoken?.let { say(it) } }
            }
            if (shownUntil > 0) { if (System.currentTimeMillis() > shownUntil) hide() else refresh() }
            else if (++tick % 60 == 0) moveButton()
            if (tick % 60 == 0 && !paused && prefs.getLong("pausa_hasta", 0) > 0) resume()   // pasaron las 12 h
            checkBattery()
            keepScreenOff()
            pendingUpdate?.let {
                if (updatePanel == null && !rec.active) showUpdate(it)
                if (installWhenIdle) { installWhenIdle = false; installUpdate(it) }
            }
            if (System.currentTimeMillis() / 1000 % 15 == 0L) {
                val parked = ::ahorro.isInitialized && ahorro.parked
                // Un error del ahorro nunca debe botar la app (4-dic: sin permiso de Wi-Fi la cerraba y quedaba sin órdenes)
                if (::ahorro.isInitialized) runCatching { ahorro.tick(rec.lastMotionAt, battery().second, jac.connected || guard.live?.connected == true, rec.active, guard.robbery) }
                    .onFailure { log("ahorro: $it") }
                // Salió de la hibernación al enchufarlo: vuelve el grabador
                if (wasHibernado && !hibernado && !paused) rec.startAuto()
                wasHibernado = hibernado
                // Estacionado: sin Bluetooth (jac.ensure lo prendería)
                if (!parked) startJac().also { jac.ensure() }
                else if (!parkedAntes) runCatching { jac.stop() }   // 22-dic: estacionado con Bluetooth (sonda): sin servidor de la cámara
                parkedAntes = parked
                // Cámara solo cuando hace falta (4-dic, pedido del usuario): en viaje, en pruebas/calibración o al pedir
                // una foto (takePhoto la abre); quieta 2 min sin fotos, se cierra
                val now = System.currentTimeMillis()
                val camNeeded = rec.active || prueba.active || barrido.active || verboseUntil > 0 || shownUntil > 0
                if (cam.isOpen && !camNeeded && now - lastShotAt > 2 * 60_000L) { cam.close(); log("cámara cerrada (sin uso)") }
                if (camNeeded && !cam.isOpen && !backReleased && (resumed || screenOffMode) && checkSelfPermission(android.Manifest.permission.CAMERA) == 0) {
                    // Android no deja abrir la cámara a una app que partió por detrás (tras actualizarse): se prende la
                    // pantalla 20 s para que quede a la vista; la cámara abre y sigue con la pantalla apagada
                    if (cam.lastError == CameraDevice.StateCallback.ERROR_CAMERA_DISABLED && now - camWokeAt > 5 * 60_000L) {
                        camWokeAt = now; log("cámara bloqueada por estar detrás: prendo la pantalla un momento")
                        wakeScreen(1); screenOnUntil = now + 20_000L
                    } else cam.open()
                }
            }
            if (System.currentTimeMillis() / 1000 % 5 == 0L) { Vision.check(); keepFocus() }   // el "veo bien" se vence solo   // Bluetooth siempre prendido
            if (tick % 5 == 0) immersive()   // la barra de navegación puede volver al tocar: se esconde de nuevo
            ui.postDelayed(this, 1_000)
        }
    }

    private val lastSaid = mutableMapOf<String, Long>()
    /** Voz solo para corregir, cada aviso a lo más cada 5 min. */
    private fun correct(key: String, text: String) {
        if (paused) return
        val now = System.currentTimeMillis()
        if (now - (lastSaid[key] ?: 0L) < 300_000) return
        lastSaid[key] = now
        tts?.speak(text, android.speech.tts.TextToSpeech.QUEUE_ADD, null, key)
    }

    private fun battery(): Pair<Int, Boolean> {
        val b = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return 100 to true
        val pct = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, 0) * 100 / maxOf(1, b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100))
        return pct to (b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0)
    }

    private fun checkBattery() {
        if (tick % 30 != 0) return
        val (pct, plugged) = battery()
        if (pct < 15 && !plugged) correct("bateria", "Batería baja. Enchufa el teléfono.")
    }

    private fun refresh() {
        zoneView.zone = cam.zone; zoneView.invalidate()
        if (barrido.active || (barrido.finishedAt > 0 && System.currentTimeMillis() - barrido.finishedAt < 600_000 && !prueba.active)) {
            info.text = barrido.text + if (barrido.active) "" else "\n(doble toque para volver a negro)"
            cropView.visibility = android.view.View.VISIBLE
            cropView.setImageBitmap(barrido.crop)
            return
        }
        if (prueba.active) {
            info.text = prueba.text
            cropView.setImageBitmap(prueba.crop)
            // Voz: solo la corrección principal, cuando cambia (y a lo más cada 20 s)
            val f = prueba.mainFix; val now = System.currentTimeMillis()
            if (verboseUntil == 0L && f != null && f != lastFixSaid && now - lastFixAt > 20_000) {
                lastFixSaid = f; lastFixAt = now
                tts?.speak(f.substringBefore(':'), android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "p")
            }
            return
        }
        val (pct, plugged) = battery()
        val now = System.currentTimeMillis()
        val lines = mutableListOf<String>()
        lines += "(doble toque para volver a negro)"
        lines += when {
            rec.active -> "● Grabando: ${rec.frames} fotos" + if (now - rec.lastPhotoAt > 5_000) "  (la cámara no responde)" else ""
            else -> "○ Esperando que el auto se mueva"
        }
        lines += when (rec.seen) {
            true -> "Tablero: encontrado (recuadro verde)"
            false -> if (Tablero.lastMean < 60) "Tablero: NO lo veo" else "Tablero: de día no lo distingo; guardo el cuadro completo"
            null -> "Tablero: se busca al empezar a grabar"
        }
        lines += "Lecturas (%, Power/Charge): todavía no — en calibración con los viajes grabados"
        lines += "Moto por Bluetooth: " + if (jac.connected) "conectado" else "sin conexión (se conecta al abrir Cámara BLE)"
        val d = guard.detector
        lines += "Alarma del auto: " + (if (d.calibrated) "calibrada" else "SIN calibrar (botón arriba a la derecha)") +
            (if (d.listening) " · escuchando (${d.level.toInt()} dB, fondo ${d.floor.toInt()} dB)" else " · micrófono apagado")
        lines += "Aviso al Moto: " + (if (Fcm.configured) "Firebase listo · último: ${guard.lastSent}" else "falta configurar Firebase") +
            if (guard.robbery) " · MODO ROBO ACTIVO" else ""
        lines += "Batería: $pct %" + if (plugged) " (cargando)" else ""
        rec.problem?.let { lines += "⚠ $it" }
        if (pct < 15 && !plugged) lines += "⚠ Batería baja: enchufa el teléfono."
        info.text = lines.joinToString("\n")
    }

    private val logFmt = java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.US)
    fun log(s: String) {
        Log.i("Ayudante", s)
        // También a files/registro.txt (3-dic): se sube a Drive para revisarlo sin adb
        synchronized(logFmt) { runCatching {
            val f = java.io.File(filesDir, "registro.txt")
            f.appendText(logFmt.format(java.util.Date()) + "  " + s.replace("\n", " ⏎ ") + "\n")
            if (f.length() > 600_000) f.writeText(f.readLines().takeLast(3000).joinToString("\n", postfix = "\n"))
        } }
        runOnUiThread {
            lines.addLast(s); while (lines.size > 14) lines.removeFirst()
            logView.text = lines.joinToString("\n")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyScreenMode()
        // Se muestra sobre la pantalla de bloqueo y la enciende: es un teléfono dedicado a cámara
        setShowWhenLocked(true); applyScreenMode()
        getSystemService(android.app.KeyguardManager::class.java)?.requestDismissKeyguard(this, null)
        val tv = TextureView(this)
        logView = TextView(this).apply { visibility = android.view.View.GONE }   // registro: solo logcat
        buildScreen(tv)
        tts = android.speech.tts.TextToSpeech(this) { st -> if (st == 0) tts?.language = java.util.Locale("es", "CL") }
        volumen()
        cam = Cam(this, tv, ::log)
        cam.previewTurn = prefs.getFloat("vista_giro", 0f)
        Giro.start(this, cam.sensorDeg)
        hid = Hid(this, ::log)
        ble = BleHid(this, ::log)
        // Cámara del tablero por Bluetooth, con el protocolo de la XIAO JAC-Cam (el Moto la usa tal cual)
        jac = JacCamServer(this, ::log, cam) { takePhoto() }
        guard = Guard(this, ::log, { takePhoto() }, { release -> backReleased = release; runOnUiThread { if (release) cam.close() else cam.open() } })
        guard.meter = { z -> cam.setZone(android.graphics.RectF(z)) }
        guard.focus = { on -> if (on) cam.freezeFocus().first else { cam.releaseFocus(); "foco suelto" } }
        prueba = Prueba(this, cam, ::log) { takePhoto() }
        Encuadre.init(this, ::log)
        barrido = Barrido(this, cam, ::log)
        // 7-dic: calibración de la posición sobre la pantalla de instrumentos (se inicia y termina desde el Moto)
        posicion = Posicion(this, ::log, { takeShot() },
            { release -> backReleased = release; runOnUiThread { if (release) cam.close() else cam.open() } },
            { t -> say(t) },
            { r -> val cur = cam.zone
                if (cur == null || kotlin.math.abs(cur.centerX() - r.centerX()) > 0.05f || kotlin.math.abs(cur.centerY() - r.centerY()) > 0.05f ||
                    kotlin.math.abs(cur.width() - r.width()) > 0.05f) cam.setZone(android.graphics.RectF(r)) })
        jac.blob = { pack(it) }
        cam.profile = Cam.Ajuste.fromJson(getSharedPreferences("camara", 0).getString("perfil", null))
        rec = Recorder(this, cam, ::log, { if (!paused) tts?.speak(it, android.speech.tts.TextToSpeech.QUEUE_ADD, null, "r") }, { takePhoto() }, { takeBurst(it) })
        rec.onRing = { if (!it.cortado) guard.noteRing(it.power, it.charge) }   // 8-dic: cortado por el aro = no se informa
        registerReceiver(cmd, IntentFilter(ACTION), Context.RECEIVER_EXPORTED)
        // Los permisos de Bluetooth "cercano" existen desde Android 12; antes basta con el del manifiesto
        val missing = (listOf(android.Manifest.permission.CAMERA) + if (android.os.Build.VERSION.SDK_INT >= 31) listOf(
            android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_ADVERTISE) else emptyList()) + (
            // aviso sin internet: SMS y llamada al dueño
            listOf(android.Manifest.permission.SEND_SMS, android.Manifest.permission.CALL_PHONE, android.Manifest.permission.ANSWER_PHONE_CALLS))
            .filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        // Con la pantalla apagada la respuesta de permisos no llega nunca: el Bluetooth de la cámara arranca igual si ya
        // tiene los suyos (dueño del dispositivo: se conceden solos), y el reloj de cada segundo lo vuelve a intentar
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
        startJac()
        startForegroundService(Intent(this, KeepAlive::class.java))
        if (!paused && !hibernado) rec.startAuto()   // graba solo cuando el auto se mueve (salvo en pausa o hibernado)
        updatePauseUi()
        guard.statusSink = { jac.setStatus(it) }
        // Se abre después (hilo "vivo" de Guard, a los 8 s): dos servidores Bluetooth abiertos a la vez se pisan y quedaba
        // sin el de la cámara (3-dic)
        guard.live = LiveLink(this, ::log).apply {
            // Órdenes del Moto por el enlace en vivo: las mismas firmadas que por la otra conexión (firma y hora)
            onOrder = { t ->
                val j = runCatching { org.json.JSONObject(t) }.getOrNull()
                val m = j?.let { Fcm.unpack(mapOf("m" to it.optString("m"), "s" to it.optString("s"))) }
                if (m == null) { log("orden por el enlace en vivo rechazada (firma u hora)"); false }
                else { guard.onCommand(m, "Bluetooth (enlace en vivo)"); true }
            }
        }
        // Todo va también al anuncio Bluetooth (respaldo sin internet, 3-dic)
        rec.onTripBattery = { soc, at, odo -> guard.noteDash(soc, at, false); guard.sendTripBattery(soc, at, odo) }
        rec.motoNear = { guard.live?.connected == true }
        rec.onParked = { guard.sendTripEnd("estacionado") }
        rec.onUnmounted = { guard.noteEnd(System.currentTimeMillis()); guard.sendTripEnd() }
        rec.onLiveBattery = { soc, low -> guard.noteDash(soc, System.currentTimeMillis(), low); guard.sendLiveBattery(soc, low) }
        rec.onDashMessage = { k -> guard.sendDashMessage(k) }
        rec.onAutoHold = { t -> guard.tellMoto(t, "autohold") }
        rec.onSpeed = { v -> guard.noteSpeed(v) }
        rec.onGearCruise = { g, cr -> guard.noteGearCruise(g, cr) }
        // Lo que lee el modo prueba o verboso, igual (5-dic)
        prueba.onSpeed = { v -> guard.noteSpeed(v) }
        prueba.onBattery = { soc, low -> guard.noteDash(soc, System.currentTimeMillis(), low); guard.sendLiveBattery(soc, low) }
        rec.onDepartureBattery = { soc, at, odo -> guard.noteDash(soc, at, false); guard.sendTripBattery(soc, at, odo, departure = true) }
        // Por Bluetooth sin firma solo lo inofensivo; táctil, kiosco y actualizar llegan como "orden {…}" firmada
        jac.extra = { c -> if (Regex("^(tactil|kiosco|actualizar)\\b").containsMatchIn(c.trim())) "Esa orden debe venir firmada desde el Moto." else remote(c) }
        Vision.onChange = { guard.publishStatus() }
        guard.extra = { remote(it) }   // estado también por Bluetooth (respaldo sin internet)
        instance = this
        Kiosk.setup(this, ::log)
        updater = Updater(this, ::log)
        ahorro = Ahorro(this, ::log)
        updater.cheapNet = { runCatching { ahorro.unmetered() }.getOrDefault(false) }
        guard.cheapNet = { runCatching { ahorro.unmetered() }.getOrDefault(false) }
        guard.onWake = { why -> runCatching { ahorro.wake(why) } }
        guard.onPark = { min -> runCatching { ahorro.forcePark(min) } }
        // 22-dic: escucha el anuncio de la sonda CAN y toma su lugar (ABRP, cargas) cuando el Moto no está
        sonda = SondaEscucha(this, ::log) { t, f -> guard.toMoto(t, f) }.also { it.start() }
        guard.sondaTexto = { sonda.texto() }
        guard.onHibernate = { on ->
            if (on) {
                ahorro.hibernar(); wasHibernado = true
                runOnUiThread { rec.stopAuto(); tts?.stop(); if (prueba.active) stopTest(); runCatching { cam.close() }; Kiosk.screenOff(this) }
                "Sidekick hibernado: Bluetooth, Wi-Fi, cámara, GPS, sensores y voz apagados; solo datos para órdenes. Despierta con «Despertar» o al enchufarlo."
            } else if (!hibernado) "El Sidekick no estaba hibernado."
            else {
                ahorro.despertar("orden despertar"); wasHibernado = false
                runOnUiThread { if (!paused) rec.startAuto() }
                "Sidekick despierto: vuelve todo (Bluetooth, Wi-Fi, grabador)."
            }
        }
        Thread { runCatching { ahorro.trimApps() }.onFailure { log("ahorro: apps ($it)") } }.start()
        runCatching { Portero.vibrateOnly(this, ::log) }
        // 7-dic (pedido del usuario): sin confirmación: apenas baja y se verifica (sha256), se instala sola, ande o no el
        // auto; al Moto solo se le avisa. Android no pregunta porque el Sidekick es quien se instaló a sí mismo.
        updater.onReady = { r -> if (pendingUpdate?.code != r.code) {
            pendingUpdate = r
            guard.tellMoto("Sidekick: instalando la versión nueva ${r.name} (tenía la ${BuildConfig.VERSION_NAME})." +
                (if (r.notes.isNotBlank()) "\n${r.notes}" else ""))
            installUpdate(r)
        } }
        updater.start()
        // Recién actualizado: se le cuenta al Moto
        getSharedPreferences("actualizacion", 0).let { p ->
            val before = p.getInt("version", 0)
            if (before in 1 until BuildConfig.VERSION_CODE) guard.tellMoto("Sidekick actualizado: ahora tiene la versión ${BuildConfig.VERSION_NAME}.")
            p.edit().putInt("version", BuildConfig.VERSION_CODE).apply()
        }
        guard.start()     // vigilancia: alarma del auto y órdenes del Moto (Firebase)
        ticker.run()
        freeUntil = getSharedPreferences("camara", 0).getLong("suelto_hasta", 0L)
        log("The Cat Sidekick listo")
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) { cam.open(); startJac() }

    private fun startJac() {
        val bt = if (android.os.Build.VERSION.SDK_INT >= 31) listOf(android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_ADVERTISE) else emptyList()
        if (bt.all { checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }) jac.start()
    }
    override fun onResume() { super.onResume(); resumed = true; Kiosk.pin(this); lastShotAt = System.currentTimeMillis(); if (checkSelfPermission(android.Manifest.permission.CAMERA) == 0) cam.open() }
    // Con la pantalla apagada la cámara sigue abierta (graba y lee el tablero igual)
    override fun onPause() { super.onPause(); resumed = false; leftAt = System.currentTimeMillis(); if (!screenOffMode) cam.close() }
    override fun onDestroy() { if (instance === this) instance = null; resumed = false; unregisterReceiver(cmd); tts?.shutdown(); ble.stop(); jac.stop(); if (::sonda.isInitialized) sonda.stop(); rec.stopAuto(); guard.stop(); if (prueba.active) prueba.stop(); super.onDestroy() }

    private val cmd = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val line = i.getStringExtra("c") ?: return
            worker.execute { try { run(line) } catch (e: Exception) { log("error en '$line': $e") } }
        }
    }

    private fun run(line: String) {
        val a = line.trim().split(Regex("\\s+"))
        fun d(n: Int) = a.getOrNull(n)?.takeIf { it != "-" }?.toDouble()
        when (a[0]) {
            // Una orden de vigilancia como si llegara del Moto (pruebas por adb): orden <t> [arg]
            "orden" -> guard.onCommand(org.json.JSONObject().put("t", a.getOrElse(1) { "" }).put("ts", System.currentTimeMillis()).apply { a.getOrNull(2)?.let { put("arg", it) } })
            "advertir" -> guard.warn(a.getOrNull(1)?.toIntOrNull() ?: 1)
            "decir" -> tts?.speak(line.trim().substringAfter(' '), android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "d")
            "foto" -> runOnUiThread {
                if (a.size > 1) { lastExp = d(1); lastIso = d(2)?.toInt(); lastFocus = d(3) }
                cam.shoot(d(1), d(2)?.toInt(), d(3), d(4)?.toFloat() ?: 1f)
            }
            // serie seg n [exp iso foco]: una foto cada "seg" segundos, "n" veces, guardadas en files/serie/ con la hora
            "serie" -> {
                val every = a[1].toLong(); val n = a[2].toInt()
                val fmt = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                Thread {
                    for (k in 1..n) {
                        cam.keepAs = "IMG_${fmt.format(java.util.Date())}.jpg"
                        runOnUiThread { cam.shoot(d(3), d(4)?.toInt(), d(5), 1f) }
                        Thread.sleep(every * 1000)
                    }
                    log("serie terminada ($n fotos)")
                }.start()
            }
            // Soltar: deja usar el teléfono (ajustes, chip…) sin que la app vuelva sola al frente; "soltar off" lo termina
            "soltar" -> { val m = a.getOrNull(1)?.let { when (it) { "off" -> 0; "siempre" -> 1_000_000; else -> it.toIntOrNull() } } ?: 30
                freeUntil = System.currentTimeMillis() + m * 60_000L
                getSharedPreferences("camara", 0).edit().putLong("suelto_hasta", freeUntil).apply()   // sobrevive reinicios
                runOnUiThread { if (m > 0) runCatching { stopLockTask() } else Kiosk.pin(this) }   // 15-dic: también el kiosco
                log(if (m == 0) "vuelve a quedarse al frente" else "suelto por $m min: no vuelvo solo al frente") }
            "frente" -> startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            "ble" -> { ble.start(); act = Actions(ble) }
            "jaccam" -> jac.start()
            "grabar" -> when (a.getOrNull(1)) { "off" -> rec.stopAuto(); "ya" -> rec.forceStart(); else -> rec.startAuto() }
            "buscar" -> log(jac.find())
            "zona" -> { val p = a.drop(1).mapNotNull { it.toIntOrNull() }
                cam.setZone(if (p.size >= 4) android.graphics.RectF(p[0] / 1000f, p[1] / 1000f, (p[0] + p[2]) / 1000f, (p[1] + p[3]) / 1000f) else null) }
            "modoprueba" -> runOnUiThread { if (a.getOrNull(1) == "off") stopTest() else startTest() }
            "paquete" -> log("paquete: ${pack(a.getOrElse(1) { "barrido" })?.size ?: 0} bytes")
            "verboso", "ves", "pausa", "reanudar", "barrido", "foco", "posicion", "volumen" -> log(remote(line) ?: "")
            // leer [n]: interpreta las últimas n fotos del tablero de la última prueba (para revisar el intérprete)
            "leer" -> {
                val dir = a.getOrNull(2)?.let { java.io.File(getExternalFilesDir(null), "prueba/$it") }
                    ?: java.io.File(getExternalFilesDir(null), "prueba").listFiles()?.filter { it.isDirectory && it.list()!!.any { n -> n.startsWith("tablero") } }?.maxByOrNull { it.name }
                dir?.listFiles()?.filter { it.name.startsWith("tablero") }?.sortedBy { it.name }?.takeLast(a.getOrNull(1)?.toIntOrNull() ?: 10)?.forEach { f ->
                    val b = android.graphics.BitmapFactory.decodeFile(f.path)
                    val (o, rot) = Vision.ocrEitherWay(b)
                    log("leer ${f.name}${if (rot) " (girada)" else ""}: ${Vision.parse(o.words)}  ← ${o.lines.joinToString(" | ").take(120)}")
                    if (a.getOrNull(3) == "cajas") log("cajas ${f.name} ${b.width}x${b.height}: " + o.words.joinToString(" ") { "${it.t}@${it.r.left},${it.r.top},${it.r.width()}x${it.r.height()}" })
                }
            }
            // detectar <carpeta>: qué pantalla elige el detector en cada foto completa guardada
            "detectar" -> java.io.File(getExternalFilesDir(null), "prueba/${a.getOrElse(1) { "" }}").listFiles()
                ?.filter { it.name.startsWith("completa") }?.sortedBy { it.name }?.forEach { f ->
                    val zs = Tablero.find(f.readBytes())
                    val z = zs.firstOrNull() ?: Tablero.byText(f.readBytes())?.also { log("detectar ${f.name}: por texto") }
                    log("detectar ${f.name}: " + (z?.toString() ?: "nada") + "  (de ${zs.size})")
                }
            "vista" -> { cam.previewTurn = a.getOrNull(1)?.toFloatOrNull() ?: 0f
                prefs.edit().putFloat("vista_giro", cam.previewTurn).apply(); runOnUiThread { cam.fitPreview() } }
            // cabeza <ruta bajo files>: qué parte de cada foto completa es persona (por tercios: izquierda, centro, derecha; y el total)
            "cabeza" -> java.io.File(getExternalFilesDir(null), a.getOrElse(1) { "" }).listFiles()
                ?.filter { it.name.startsWith("completa") }?.sortedBy { it.name }?.forEach { f ->
                    val b = android.graphics.BitmapFactory.decodeFile(f.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 })
                    val up = Giro.upright(b, a.getOrNull(2)?.toIntOrNull() ?: Giro.turn)
                    val m = Cabeza.mask(up)
                    if (m == null) log("cabeza ${f.name}: falló") else log("cabeza ${f.name}: total %.2f · izq %.2f centro %.2f der %.2f · abajo-izq %.2f".format(
                        m.fraction(), m.fraction(android.graphics.RectF(0f, 0f, .33f, 1f)), m.fraction(android.graphics.RectF(.33f, 0f, .66f, 1f)),
                        m.fraction(android.graphics.RectF(.66f, 0f, 1f, 1f)), m.fraction(android.graphics.RectF(0f, .4f, .5f, 1f))))
                }
            // bateria <soc> [hora ms]: prueba del envío de la batería del viaje al Moto
            "bateria" -> guard.sendTripBattery(a[1].toInt(), a.getOrNull(2)?.toLongOrNull() ?: System.currentTimeMillis(), null)
            "giro" -> { Giro.fix(this, a.getOrNull(1)?.toIntOrNull()); log("giro: ${Giro.label} (${Giro.turn}°)") }
            "ev" -> cam.setEv(a.getOrNull(1)?.toIntOrNull() ?: 0)
            "hid" -> { hid.start(a.getOrElse(1) { "mouse" }); act = Actions(hid) }
            "visible" -> startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300))
            "buscar" -> hid.scan()
            "vinculados" -> hid.bonded()
            "vincular" -> hid.pair(a[1])
            "conectar" -> hid.connect(a[1])
            "desconectar" -> hid.disconnect()
            "mover" -> inp().move(a[1].toInt(), a[2].toInt(), a.getOrNull(3)?.toInt() ?: 20)
            "esquina" -> inp().move(-4000, -4000, 60)          // lleva el puntero arriba a la izquierda
            "clic" -> inp().click(1)
            "derecho" -> inp().click(2)
            "rueda" -> inp().scroll(a[1].toInt())
            "arrastrar" -> inp().drag(a[1].toInt(), a[2].toInt())
            "toque" -> hid.tap(a[1].toDouble(), a[2].toDouble())
            "tecla" -> inp().key(Integer.decode(a[1]), a.getOrNull(2)?.let { Integer.decode(it) } ?: 0)
            "escribir" -> inp().type(line.trim().substringAfter(' '))
            "enter" -> inp().key(0x28)
            "tab" -> inp().key(0x2B)
            "arriba" -> inp().key(0x52)
            "abajo" -> inp().key(0x51)
            "atras" -> inp().key(0x29)                 // Esc = atrás en Android
            "inicio" -> inp().key(0x28, 0x08)           // Meta+Enter = inicio en Android
            else -> log(remote(line) ?: "comando desconocido: ${a[0]}")
        }
        log("ok: $line")
    }

    /**
     * Aviso de versión nueva a pantalla completa: Instalar (Android pide confirmar) o Seguir con la actual. Mientras se ve,
     * el Sidekick no graba (la alarma sigue vigilando). Solo aparece con el auto quieto (sin grabar).
     */
    private fun showUpdate(r: Updater.Ready, error: String? = null) = runOnUiThread {
        updatePanel?.let { root.removeView(it) }
        rec.stopAuto(); tts?.stop()
        val dp = resources.displayMetrics.density
        fun b(t: String, f: () -> Unit) = android.widget.Button(this).apply { text = t; isAllCaps = false; textSize = 20f; setOnClickListener { f() } }
        val msg = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 20f
            text = "Hay una versión nueva del Sidekick: ${r.name}\n(ahora tienes la ${BuildConfig.VERSION_NAME})" +
                (if (r.notes.isNotBlank()) "\n\n${r.notes}" else "") +
                (if (error != null) "\n\n⚠ No se instaló: $error" else "") +
                (if (!updater.canInstall()) "\n\nLa primera vez Android pide permitir que el Sidekick instale apps: actívalo y vuelve con Atrás." else "") +
                "\n\nMientras no elijas, el Sidekick no graba (la alarma sigue vigilando)."
        }
        val panel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL; setBackgroundColor(0xFF102030.toInt())
            val pad = (24 * dp).toInt(); setPadding(pad, pad, pad, pad); gravity = android.view.Gravity.CENTER
            isClickable = true   // los toques no pasan a la pantalla de abajo
            addView(msg)
            addView(android.widget.LinearLayout(this@MainActivity).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL; setPadding(0, (20 * dp).toInt(), 0, 0)
                addView(b("⬇ Instalar") { installUpdate(r) })
                addView(android.widget.Space(this@MainActivity), android.widget.LinearLayout.LayoutParams((24 * dp).toInt(), 1))
                addView(b("Seguir con la actual") {
                    updater.skip(r); pendingUpdate = null; closeUpdate()
                    guard.tellMoto("Sidekick: sigue con la versión ${BuildConfig.VERSION_NAME} (no se instaló la ${r.name}).")
                })
            })
        }
        root.addView(panel, FrameLayout.LayoutParams(-1, -1))
        updatePanel = panel
        log("actualización: aviso en pantalla (${r.name}); sin grabar hasta que elijas")
    }

    private fun closeUpdate() = runOnUiThread {
        updatePanel?.let { root.removeView(it) }; updatePanel = null
        if (!paused && !hibernado) rec.startAuto()
    }

    private fun installUpdate(r: Updater.Ready) {
        // Android no deja salir del aviso de permiso si el Sidekick se vuelve a poner al frente: 3 min libres
        freeUntil = maxOf(freeUntil, System.currentTimeMillis() + 3 * 60_000L)
        if (!updater.canInstall()) {
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:$packageName"))) }
            return
        }
        worker.execute { runCatching { updater.install(r) }.onFailure { onInstallFailed(it.toString()) } }
    }

    /** Android pide confirmar en la pantalla del G100 (no se pudo sin preguntar): se avisa al Moto. */
    fun onInstallNeedsTap() {
        log("actualización: Android pide confirmar en la pantalla")
        guard.tellMoto("Android pide confirmar la instalación en la pantalla del Sidekick (toca Instalar/Actualizar allá).")
    }

    /** El instalador de Android no lo instaló (cancelado o error): vuelve el aviso, para reintentar o seguir. */
    fun onInstallFailed(why: String) {
        log("actualización: no se instaló ($why)")
        freeUntil = getSharedPreferences("camara", 0).getLong("suelto_hasta", 0L)
        pendingUpdate?.let { showUpdate(it, why) }
    }

    companion object {
        @Volatile var instance: MainActivity? = null
        const val ACTION = "cl.faith.thecat.ayudante.CMD"
        /** Para KeepAlive: si la pantalla está al frente y desde cuándo no lo está. */
        @Volatile var resumed = false
        @Volatile var leftAt = 0L
        /** Hasta cuándo no se vuelve sola al frente (comando soltar). */
        @Volatile var freeUntil = 0L
    }
}
