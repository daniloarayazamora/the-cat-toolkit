package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Los resúmenes en la tele LG, servidos desde el Moto (9-dic; antes los servía el PC): un servidor web chico que solo
 * corre mientras se usa (se apaga tras 20 min sin pedidos) y entrega lo que se pide, nada antes:
 *  - `/t/<llave>/`                    catálogo de todos los resúmenes del Moto (periodos, días y sus viajes)
 *  - `/t/<llave>/lista.json`           el orden del catálogo (para ◀ anterior / siguiente ▶)
 *  - `/t/<llave>/ver/<clave>/…`        la página animada (assets/tele/index.html), su guion, mapas y la voz de cada
 *                                      frase, generada con la voz del teléfono recién cuando la tele la pide
 * La llave cambia cada vez que se enciende: otros aparatos de la red no pueden mirar los resúmenes.
 * La tele se abre por su protocolo (SSAP por websocket); la IP y la llave del enlace con la tele están en tele.json
 * (la deja el PC, o se crea al enlazar: la tele pregunta "¿Permitir?" una vez).
 */
@SuppressLint("StaticFieldLeak")
object Tele {
    const val PUERTO = 8342
    private const val IDLE_MS = 20 * 60_000L
    private lateinit var app: Context
    @Volatile private var server: ServerSocket? = null
    @Volatile private var lastHit = 0L
    private var token = ""
    private val main = Handler(Looper.getMainLooper())

    private fun conf(): File = File(app.getExternalFilesDir(null) ?: app.filesDir, "tele.json")

    /** Abre en la tele un resumen ([clave]) o el catálogo (null). [listo] recibe el resultado, en el hilo principal. */
    fun mostrar(c: Context, clave: String?, listo: (String) -> Unit) {
        app = c.applicationContext
        Thread {
            val r = runCatching {
                val base = encender()
                val url = base + (clave?.let { "ver/${java.net.URLEncoder.encode(it, "UTF-8")}/" } ?: "") + "?v=${System.currentTimeMillis()}#" + Resumen.personaje(app)
                abrirEnTele(url)
                if (clave == null) "Catálogo abierto en la tele." else "Abierto en la tele. Al terminar puedes elegir otro."
            }.getOrElse { "No se pudo: ${it.message}" }
            Events.init(app); Events.add("tele: $r")
            main.post { listo(r) }
        }.start()
    }

    // ------------------------------------------------------------------ servidor
    @Synchronized private fun encender(): String {
        val ip = ipLocal() ?: error("el Moto no está en un Wi-Fi")
        if (server?.isClosed == false) return "http://$ip:$PUERTO/t/$token/"
        token = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val s = ServerSocket(PUERTO); server = s; lastHit = System.currentTimeMillis()
        Thread {
            while (!s.isClosed) {
                val k = runCatching { s.accept() }.getOrNull() ?: break
                Thread { runCatching { atender(k) }; runCatching { k.close() } }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; name = "tele-servidor" }.start()
        Thread {                                                // se apaga solo tras 20 min sin pedidos
            while (!s.isClosed) {
                Thread.sleep(30_000)
                if (System.currentTimeMillis() - lastHit > IDLE_MS) { runCatching { s.close() }; Events.add("tele: servidor apagado (20 min sin uso)") }
            }
            tts?.shutdown(); tts = null
        }.apply { isDaemon = true }.start()
        return "http://$ip:$PUERTO/t/$token/"
    }

    private fun ipLocal(): String? = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && (it.name.startsWith("wlan") || it.name.startsWith("eth")) }
        .flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress

    private fun atender(k: Socket) {
        k.soTimeout = 15_000
        val req = k.getInputStream().bufferedReader().readLine() ?: return
        val partes = req.split(" ")
        val ruta = URLDecoder.decode(partes.getOrNull(1)?.substringBefore("?") ?: "/", "UTF-8")
        val out = k.getOutputStream()
        val pre = "/t/$token/"
        if (partes[0] != "GET" || !ruta.startsWith(pre)) return enviar(out, 404, "text/plain", "no".toByteArray())
        lastHit = System.currentTimeMillis()
        val r = ruta.removePrefix(pre)
        when {
            r == "" -> enviar(out, 200, "text/html; charset=utf-8", catalogo().toByteArray())
            r == "lista.json" -> enviar(out, 200, "application/json", JSONArray(orden().map { it.nameWithoutExtension }).toString().toByteArray())
            r.startsWith("ver/") -> {
                val clave = r.removePrefix("ver/").substringBefore("/")
                val archivo = r.removePrefix("ver/$clave/")
                val g = File(Resumen.carpeta(app), "$clave.json")
                if (!Regex("[a-zA-Z0-9_-]+").matches(clave) || !g.exists()) return enviar(out, 404, "text/plain", "no".toByteArray())
                when {
                    archivo == "" || archivo == "index.html" ->
                        enviar(out, 200, "text/html; charset=utf-8", app.assets.open("tele/index.html").use { it.readBytes() })
                    archivo == "guion.json" -> enviar(out, 200, "application/json", g.readBytes())
                    Regex("voz_(\\d+)\\.wav").matches(archivo) -> {
                        val i = archivo.removePrefix("voz_").removeSuffix(".wav").toInt()
                        val w = voz(clave, i, JSONObject(g.readText()))
                        if (w == null) enviar(out, 404, "text/plain", "sin voz".toByteArray()) else enviar(out, 200, "audio/wav", w.readBytes())
                    }
                    Regex("[a-zA-Z0-9_.-]+\\.png").matches(archivo) && File(Resumen.carpeta(app), archivo).exists() ->
                        enviar(out, 200, "image/png", File(Resumen.carpeta(app), archivo).readBytes())
                    else -> enviar(out, 404, "text/plain", "no".toByteArray())
                }
            }
            else -> enviar(out, 404, "text/plain", "no".toByteArray())
        }
    }

    private fun enviar(o: OutputStream, code: Int, tipo: String, cuerpo: ByteArray) {
        val estado = if (code == 200) "OK" else "Not Found"
        o.write(("HTTP/1.1 $code $estado\r\nContent-Type: $tipo\r\nContent-Length: ${cuerpo.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
        o.write(cuerpo); o.flush()
    }

    // ------------------------------------------------------------------ catálogo
    /** Periodos (año, meses, semanas) arriba; después cada día, del más nuevo al más antiguo, con sus viajes debajo. */
    private fun orden(): List<File> {
        val fs = Resumen.guiones(app)
        fun llave(f: File): String {
            val n = f.nameWithoutExtension
            return when (n.substringBefore("_")) {
                "anio" -> "3" + n; "mes" -> "2" + n; "semana" -> "1" + n
                "dia" -> "0" + n.removePrefix("dia_") + "_9999"
                "viaje" -> "0" + n.removePrefix("viaje_")
                else -> "0" + n
            }
        }
        // periodos: primero el año, luego meses y semanas (cada grupo del más nuevo al más antiguo); días y viajes después
        val (per, dias) = fs.partition { it.name.startsWith("anio_") || it.name.startsWith("mes_") || it.name.startsWith("semana_") }
        return per.sortedWith(compareBy<File> { -(llave(it)[0] - '0') }.thenByDescending { llave(it) }) + dias.sortedByDescending { llave(it) }
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun catalogo(): String {
        val sb = StringBuilder()
        sb.append("""<!DOCTYPE html><html lang="es"><head><meta charset="utf-8"><title>The Cat · Resúmenes</title><style>
            html,body{margin:0;background:#0e1116;color:#fff;font-family:"LG Smart UI",Roboto,Arial,sans-serif}
            h1{font-size:5vh;margin:3vh 4vw 1vh} h2{font-size:3.4vh;color:#E8710A;margin:3vh 4vw 1vh}
            a{display:block;margin:.8vh 4vw;padding:1.6vh 2vw;background:#1b232d;border-radius:1vh;color:#fff;text-decoration:none;border:.5vh solid transparent;font-size:3.2vh}
            a.v{margin-left:8vw;background:#161b22;font-size:2.8vh} a:focus{border-color:#E8710A;background:#2a3a4c;outline:none}
            span{color:#aab2bd;font-size:.8em;margin-left:1.5vw}</style></head><body><h1><svg width="7vh" height="7vh" viewBox="0 0 100 100" style="vertical-align:middle;margin-right:1.5vw"><circle cx="50" cy="50" r="48" fill="#E8710A"/><path d="M26 30 L30 12 L44 26 Z M74 30 L70 12 L56 26 Z" fill="#1b1b1b"/><path d="M29 27 L31 18 L38 25 Z M71 27 L69 18 L62 25 Z" fill="#f2a65a"/><ellipse cx="50" cy="52" rx="28" ry="25" fill="#1b1b1b"/><rect x="31" y="42" width="38" height="8" rx="4" fill="#5a0d0d"/><rect x="33" y="43.5" width="8" height="5" rx="2" fill="#e0433a"/><path d="M47 58 L53 58 L50 61 Z" fill="#ff9db0"/><path d="M22 60 L38 58 M22 66 L38 62 M78 60 L62 58 M78 66 L62 62" stroke="#fff" stroke-width="2"/></svg>Resúmenes</h1>""")
        var grupo = ""
        for ((i, f) in orden().withIndex()) {
            val g = Resumen.leer(f) ?: continue
            val n = f.nameWithoutExtension
            val tipo = n.substringBefore("_")
            val nuevo = when (tipo) { "anio", "mes", "semana" -> "Periodos"; else -> "Días y viajes" }
            if (nuevo != grupo) { grupo = nuevo; sb.append("<h2>$grupo</h2>") }
            val h = n.substringAfterLast("_").takeIf { tipo == "viaje" && it.length == 4 }?.let { "${it.take(2)}:${it.drop(2)} · " } ?: ""
            sb.append("""<a ${if (tipo == "viaje") "class=\"v\" " else ""}href="ver/${java.net.URLEncoder.encode(n, "UTF-8")}/"${if (i == 0) " id=\"p\"" else ""}>""")
            sb.append(esc(if (tipo == "viaje") h + g.optString("resumen") else g.optString("titulo")))
            if (tipo != "viaje") sb.append("<span>").append(esc(g.optString("resumen"))).append("</span>")
            sb.append("</a>")
        }
        // el personaje elegido en el teléfono viaja en el # de la dirección: se pasa a cada enlace
        sb.append("""<script>var h=location.hash;var as=document.getElementsByTagName("a");for(var i=0;i<as.length;i++)as[i].href+=h;
            var p=document.getElementById("p");if(p)p.focus();
            // control solo con flechas y OK: el foco salta de un resumen al otro (la tele no lo hace sola)
            document.addEventListener("keydown",function(e){var k=e.keyCode;
              if(k>=37&&k<=40){var j=-1;for(var i=0;i<as.length;i++)if(as[i]===document.activeElement)j=i;
                j=j<0?0:Math.max(0,Math.min(as.length-1,j+(k===37||k===38?-1:1)));as[j].focus();
                if(as[j].scrollIntoView)as[j].scrollIntoView(false);e.preventDefault();}
              else if(k===13&&document.activeElement&&document.activeElement.tagName==="A"){location.href=document.activeElement.href;e.preventDefault();}});
            </script></body></html>""")
        return sb.toString()
    }

    // ------------------------------------------------------------------ voz (recién cuando la tele la pide)
    @Volatile private var tts: TextToSpeech? = null
    private val listos = ConcurrentHashMap<String, CountDownLatch>()

    private fun motor(): TextToSpeech? {
        tts?.let { return it }
        val l = CountDownLatch(1); var ok = false
        val t = TextToSpeech(app) { st -> ok = st == TextToSpeech.SUCCESS; l.countDown() }
        l.await(10, TimeUnit.SECONDS)
        if (!ok) return null
        val prefer = listOf("es-CL", "es-US", "es-MX", "es-419", "es-AR", "es-CO", "es-ES")
        val voces = runCatching { t.voices }.getOrNull().orEmpty()
            .filter { it.locale.language == "es" && !it.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
        val v = voces.sortedWith(compareBy({ it.isNetworkConnectionRequired }, { prefer.indexOf(it.locale.toLanguageTag()).let { i -> if (i < 0) 99 else i } }, { -it.quality })).firstOrNull()
        if (v != null) t.voice = v else prefer.firstOrNull { t.setLanguage(Locale.forLanguageTag(it)) >= TextToSpeech.LANG_AVAILABLE }
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) { listos.remove(id)?.countDown() }
            @Deprecated("API vieja") override fun onError(id: String) { listos.remove(id)?.countDown() }
        })
        tts = t
        return t
    }

    /** Lo que la voz lee mejor escrito (lo mismo que hacía el PC para Piper). */
    private val FEM = setOf("carga", "frenada", "vez", "hora", "noche", "subida", "bajada", "semana", "aceleración", "parada", "vuelta", "cuesta", "curva", "persona")

    private fun paraVoz(t: String): String {
        var s = Regex("""\$\s?(\d{1,3}(?:[.\s]\d{3})+|\d+)""").replace(t) { it.groupValues[1].replace(Regex("[.\\s]"), "") + " pesos" }
        s = Regex("""(\d{1,2}):(\d{2})""").replace(s) { m -> if (m.groupValues[2] == "00") "${m.groupValues[1].toInt()} en punto" else "${m.groupValues[1].toInt()} ${m.groupValues[2]}" }
        // 9-dic: "1 viaje" se leía "uno viaje": un/una y veintiún/treinta y un…
        s = Regex("""(?<![\d.,])(\d{1,2}) ([a-záéíóúñ]+)""").replace(s) { m ->
            val n = m.groupValues[1].toInt(); val w = m.groupValues[2]
            if (n % 10 != 1 || n == 11) m.value else {
                val fem = w in FEM || w.removeSuffix("s") in FEM || w.removeSuffix("es") in FEM
                if (n == 1) (if (fem) "una " else "un ") + w
                else listOf("", "", "veinti", "treinta y ", "cuarenta y ", "cincuenta y ", "sesenta y ", "setenta y ", "ochenta y ", "noventa y ")[n / 10] +
                    (if (fem) "una" else if (n == 21) "ún" else "un") + " " + w
            }
        }
        return s.replace("km/h", "kilómetros por hora").replace(" km", " kilómetros").replace("%", " por ciento").replace("°", " grados")
    }

    @Synchronized private fun voz(clave: String, i: Int, g: JSONObject): File? {
        val texto = g.optJSONArray("escenas")?.optJSONObject(i)?.optString("texto") ?: return null
        val dir = File(app.cacheDir, "tele/$clave").also { it.mkdirs() }
        val w = File(dir, "voz_$i.wav"); val marca = File(dir, "voz_$i.txt")
        if (w.exists() && marca.exists() && marca.readText() == texto) return w
        val t = motor() ?: return null
        val id = "tele_${clave}_$i"
        val l = CountDownLatch(1); listos[id] = l
        if (t.synthesizeToFile(paraVoz(texto), null, w, id) != TextToSpeech.SUCCESS) { listos.remove(id); return null }
        l.await(30, TimeUnit.SECONDS)
        if (!w.exists() || w.length() < 1000) return null
        marca.writeText(texto)
        return w
    }

    // ------------------------------------------------------------------ la tele LG (SSAP por websocket)
    private val PERMISOS = listOf("LAUNCH", "LAUNCH_WEBAPP", "APP_TO_APP", "CLOSE", "TEST_OPEN", "TEST_PROTECTED", "CONTROL_AUDIO",
        "CONTROL_DISPLAY", "CONTROL_INPUT_TEXT", "CONTROL_POWER", "READ_INSTALLED_APPS", "READ_CURRENT_CHANNEL",
        "READ_RUNNING_APPS", "READ_TV_CURRENT_TIME", "READ_POWER_STATE", "WRITE_NOTIFICATION_TOAST", "READ_NETWORK_STATE",
        "READ_APP_STATUS", "READ_INPUT_DEVICE_LIST", "CONTROL_MOUSE_AND_KEYBOARD", "CONTROL_TV_SCREEN")

    private fun abrirEnTele(url: String) {
        val cf = runCatching { JSONObject(conf().readText()) }.getOrNull() ?: error("falta enlazar la tele (el PC deja su dirección al conectarse al Moto)")
        val ip = cf.optString("ip").ifEmpty { error("falta la dirección de la tele") }
        // La tele usa un certificado propio (autofirmado): se acepta solo para esta conexión, a su IP de la casa
        val confia = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {}
            override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(confia), SecureRandom()) }
        val cliente = OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory, confia).hostnameVerifier { h, _ -> h == ip }
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(70, TimeUnit.SECONDS).build()
        var fallo: String? = null
        for (dir in listOf("wss://$ip:3001", "ws://$ip:3000")) {
            fallo = null
            val fin = CountDownLatch(1)
            val ws = cliente.newWebSocket(Request.Builder().url(dir).build(), object : WebSocketListener() {
                override fun onOpen(w: WebSocket, r: Response) {
                    val manifest = JSONObject().put("manifestVersion", 1).put("appVersion", "1.0").put("permissions", JSONArray(PERMISOS))
                        .put("signed", JSONObject().put("appId", "cl.faith.thecat").put("vendorId", "thecat").put("created", "20261208")
                            .put("localizedAppNames", JSONObject().put("", "The Cat")).put("localizedVendorNames", JSONObject().put("", "The Cat"))
                            .put("permissions", JSONArray(PERMISOS)).put("serial", "thecat-1"))
                        .put("signatures", JSONArray().put(JSONObject().put("signatureVersion", 1).put("signature", "-")))
                    val p = JSONObject().put("forcePairing", false).put("pairingType", "PROMPT").put("manifest", manifest)
                    cf.optString("llave").takeIf { it.isNotEmpty() }?.let { p.put("client-key", it) }
                    w.send(JSONObject().put("type", "register").put("id", "reg0").put("payload", p).toString())
                }
                override fun onMessage(w: WebSocket, text: String) {
                    val r = JSONObject(text)
                    when {
                        r.optString("type") == "registered" -> {
                            val llave = r.getJSONObject("payload").optString("client-key")
                            if (llave.isNotEmpty() && llave != cf.optString("llave")) { cf.put("llave", llave); conf().writeText(cf.toString()) }
                            w.send(JSONObject().put("type", "request").put("id", "q1").put("uri", "ssap://system.launcher/open")
                                .put("payload", JSONObject().put("target", url)).toString())
                        }
                        r.optString("id") == "q1" -> {
                            if (r.optString("type") == "error") fallo = r.optString("error")
                            w.close(1000, null); fin.countDown()
                        }
                        r.optString("type") == "error" -> { fallo = r.optString("error"); w.close(1000, null); fin.countDown() }
                    }
                }
                override fun onFailure(w: WebSocket, t: Throwable, r: Response?) { fallo = "la tele no responde (${t.message})"; fin.countDown() }
            })
            if (!fin.await(75, TimeUnit.SECONDS)) { ws.cancel(); fallo = "la tele no contestó (¿está apagada o pide permiso en pantalla?)" }
            if (fallo == null) return
            if (fallo?.startsWith("la tele no responde") != true) break   // respondió con un error: no tiene caso probar el otro puerto
        }
        error(fallo ?: "la tele no respondió")
    }
}
