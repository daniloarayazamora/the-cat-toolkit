package cl.faith.thecat.toolkit

import android.content.Context
import android.util.Log
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Datos en el Google Drive del usuario (cuenta elegida al "Conectar con Google"):
 *  - Carpeta "The Cat Toolkit" con la planilla "The Cat Toolkit – datos" (pestañas Viajes y Cargas, se reescriben
 *    enteras cuando termina un viaje o una carga) y respaldos diarios "respaldo-AAAA-MM-DD.zip" (se guardan 7).
 *  - Permiso drive.file: la app solo ve los archivos que ella misma creó.
 * Proyecto de Google Cloud con cliente OAuth Android (paquete + SHA-1 del certificado); no lleva claves en la app.
 */
object CloudSync {
    private const val TAG = "Viajes"
    const val DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"
    private const val BACKUP_EVERY_MS = 24 * 3600_000L
    private const val RECEIPTS_EVERY_MS = 6 * 3600_000L
    private const val KEEP_BACKUPS = 7
    private val exec = Executors.newSingleThreadExecutor()
    @Volatile var busy = false; private set
    @Volatile var status: String? = null; private set
    var listener: (() -> Unit)? = null

    fun request() = AuthorizationRequest.builder()
        .setRequestedScopes(listOf(Scope(DRIVE_FILE), Scope("email")))
        .build()

    private fun prefs(c: Context) = c.getSharedPreferences("nube", Context.MODE_PRIVATE)
    fun connected(c: Context) = prefs(c).getBoolean("conectado", false)
    fun account(c: Context) = prefs(c).getString("cuenta", null)
    fun sheetUrl(c: Context) = prefs(c).getString("planilla", null)?.let { "https://docs.google.com/spreadsheets/d/$it/edit" }
    fun folderUrl(c: Context) = prefs(c).getString("carpeta", null)?.let { "https://drive.google.com/drive/folders/$it" }
    fun lastSheetMs(c: Context) = prefs(c).getLong("planilla_ms", 0L)
    fun lastBackupMs(c: Context) = prefs(c).getLong("respaldo_ms", 0L)

    /** Recién autorizado desde la pantalla (con token en mano): guarda la cuenta y sube todo. */
    fun onConnected(c: Context, token: String) = exec.execute {
        val app = c.applicationContext
        runCatching {
            val email = http("GET", "https://www.googleapis.com/oauth2/v3/userinfo", token).optString("email", null)
            prefs(app).edit().putBoolean("conectado", true).putString("cuenta", email).apply()
            Events.add("Google conectado: ${email ?: "cuenta"}")
        }.onFailure { status = "no se pudo leer la cuenta: ${it.message}" }
        work(app, forceSheet = true, forceBackup = lastBackupMs(app) == 0L)
    }

    fun disconnect(c: Context) {
        prefs(c).edit().clear().apply()
        status = null
        Events.add("Google desconectado")
    }

    /** Lo llama el servicio cada 30 s: sube la planilla si terminó un viaje/carga y el respaldo si toca. */
    fun tick(c: Context) {
        if (!connected(c) || busy) return
        exec.execute { work(c.applicationContext, false, false) }
    }

    fun syncNow(c: Context, backup: Boolean) = exec.execute { work(c.applicationContext, forceSheet = true, forceBackup = backup) }

    private fun work(c: Context, forceSheet: Boolean, forceBackup: Boolean) {
        if (!connected(c)) return
        val sig = signature(c)
        val p = prefs(c)
        val now = System.currentTimeMillis()
        // También cada 6 h: así entran las boletas nuevas que el script de Google agrega a la pestaña Boletas
        val needSheet = forceSheet || sig != p.getString("firma", null) || now - lastSheetMs(c) > RECEIPTS_EVERY_MS
        val needBackup = forceBackup || now - lastBackupMs(c) > BACKUP_EVERY_MS
        val shared = if (Edition.amigos) JSONObject() else sharedState(c)
        val needShare = !Edition.amigos && shared.toString() != p.getString("minicat_ultimo", null) &&
            now - p.getLong("minicat_ms", 0L) >= 60_000L
        // El registro (☰ → Registro) también va a Drive como registro.txt, cada 10 min si cambió (3-dic: para revisarlo desde el PC)
        val log = File(c.filesDir, "eventos.txt")
        val needLog = log.exists() && log.lastModified() > p.getLong("registro_mod", 0L) && now - p.getLong("registro_ms", 0L) >= 10 * 60_000L
        if (!needSheet && !needBackup && !needShare && !needLog) return
        // Después de un error no se insiste más que cada 10 min
        if (!forceSheet && !forceBackup && now - p.getLong("error_ms", 0L) < 10 * 60_000L) return
        busy = true
        try {
            val token = token(c) ?: return
            val folder = ensureFolder(c, token)
            if (needShare) {
                publishShared(c, token, folder, shared)
                p.edit().putString("minicat_ultimo", shared.toString()).putLong("minicat_ms", now).apply()
            }
            if (needSheet) {
                runCatching { TipsBackfill.run(c) }.onFailure { Log.w(TAG, "tips anteriores", it) }
                writeSheet(c, token, folder)
                p.edit().putString("firma", sig).putLong("planilla_ms", System.currentTimeMillis()).apply()
            }
            if (needLog) {
                val mod = log.lastModified()
                list(token, folder).filter { it.second == "registro.txt" }.forEach { delete(token, it.first) }
                upload(token, folder, "registro.txt", log, "text/plain")
                p.edit().putLong("registro_mod", mod).putLong("registro_ms", now).apply()
            }
            if (needBackup) {
                backup(c, token, folder)
                p.edit().putLong("respaldo_ms", System.currentTimeMillis()).apply()
            }
            status = null
            p.edit().remove("error_ms").apply()
        } catch (e: Exception) {
            Log.w(TAG, "nube", e)
            status = "error: ${e.message}"
            p.edit().putLong("error_ms", System.currentTimeMillis()).apply()
        } finally {
            busy = false
            listener?.invoke()
        }
    }

    /** Token sin mostrar nada; si Google pide volver a autorizar, queda el aviso para la pantalla Google. */
    private fun token(c: Context): String? {
        val r = Tasks.await(Identity.getAuthorizationClient(c).authorize(request()), 30, TimeUnit.SECONDS)
        if (r.hasResolution() || r.accessToken == null) {
            status = "hay que volver a conectar con Google (☰ → Google)"
            return null
        }
        return r.accessToken
    }

    /** Cambia cuando un viaje o una carga termina (o se corrige uno terminado). */
    private fun signature(c: Context): String {
        val trips = Store(c).all().filter { it.optBoolean("terminado") && !Store.imported(it) }
        val charges = ChargeLog(c).all().filter { !it.optBoolean("en_curso") }
        return (trips + charges).joinToString("|") { it.toString().hashCode().toString() }.hashCode().toString() + "/${trips.size}/${charges.size}" +
            "/odo${Odometer.all(c).lastOrNull()?.km}"
    }

    // ------------------------------------------------------------ Drive

    private fun ensureFolder(c: Context, token: String): String {
        val p = prefs(c)
        p.getString("carpeta", null)?.let { if (exists(token, it)) return it }
        val id = http("POST", "https://www.googleapis.com/drive/v3/files?fields=id", token,
            JSONObject().put("name", if (Edition.amigos) "Viajes EV" else "The Cat Toolkit").put("mimeType", "application/vnd.google-apps.folder")).getString("id")
        p.edit().putString("carpeta", id).remove("planilla").apply()
        return id
    }

    /**
     * false solo si Google dice que no está (404) o está en la papelera. Cualquier otro error (red, 5xx, token) se
     * propaga: antes contaba como "no existe" y el 10-dic un error pasajero creó otra carpeta y otra planilla, y la
     * app siguió escribiendo ahí mientras el script, la casa y el PC leían la original.
     */
    private fun exists(token: String, id: String): Boolean {
        val conn = URL("https://www.googleapis.com/drive/v3/files/$id?fields=id,trashed").openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000; conn.readTimeout = 30_000
        conn.setRequestProperty("Authorization", "Bearer $token")
        try {
            val code = conn.responseCode
            if (code == 404) return false
            if (code !in 200..299) throw IllegalStateException("Drive $code al revisar $id")
            return !JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optBoolean("trashed")
        } finally { conn.disconnect() }
    }

    // ------------------------------------------------------------ planilla

    private val TABS = listOf("Viajes", "Cargas")

    private fun ensureSheet(c: Context, token: String, folder: String): String {
        val p = prefs(c)
        p.getString("planilla", null)?.let { if (exists(token, it)) return it }
        val id = http("POST", "https://www.googleapis.com/drive/v3/files?fields=id", token,
            JSONObject().put("name", if (Edition.amigos) "Viajes EV – datos" else "The Cat Toolkit – datos").put("mimeType", "application/vnd.google-apps.spreadsheet")
                .put("parents", JSONArray().put(folder))).getString("id")
        // Pestañas Viajes y Cargas (la "Hoja 1" de la planilla nueva pasa a ser Viajes) con encabezado fijo
        val first = http("GET", "https://sheets.googleapis.com/v4/spreadsheets/$id?fields=sheets.properties", token)
            .getJSONArray("sheets").getJSONObject(0).getJSONObject("properties").getInt("sheetId")
        val reqs = JSONArray()
            .put(JSONObject().put("updateSheetProperties", JSONObject()
                .put("properties", JSONObject().put("sheetId", first).put("title", TABS[0]).put("gridProperties", JSONObject().put("frozenRowCount", 1)))
                .put("fields", "title,gridProperties.frozenRowCount")))
            .put(JSONObject().put("addSheet", JSONObject().put("properties", JSONObject().put("title", if (Edition.amigos) "Tips" else TABS[1])
                .put("gridProperties", JSONObject().put("frozenRowCount", 1)))))
        http("POST", "https://sheets.googleapis.com/v4/spreadsheets/$id:batchUpdate", token, JSONObject().put("requests", reqs))
        p.edit().putString("planilla", id).apply()
        return id
    }

    private fun writeSheet(c: Context, token: String, folder: String) {
        val id = ensureSheet(c, token, folder)
        val props = http("GET", "https://sheets.googleapis.com/v4/spreadsheets/$id?fields=properties.locale,sheets(properties(sheetId,title),bandedRanges(bandedRangeId),conditionalFormats)", token)
        // Separador de argumentos de las fórmulas según el idioma de la planilla (inglés "," y español ";")
        linkSep = if (props.optJSONObject("properties")?.optString("locale", "")?.startsWith("en") == true) "," else ";"
        putTab(token, id, TABS[0], tripRows(c))
        // Lecturas del odómetro (la pestaña la crea el script; si aún no existe, se intenta la próxima vez)
        // Tips del correo semanal: un tramo por fila (la pestaña se crea si falta)
        runCatching {
            val titles = props.optJSONArray("sheets")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).getJSONObject("properties").optString("title") } }.orEmpty()
            if ("Tips" !in titles) http("POST", "https://sheets.googleapis.com/v4/spreadsheets/$id:batchUpdate", token, JSONObject().put("requests",
                JSONArray().put(JSONObject().put("addSheet", JSONObject().put("properties", JSONObject().put("title", "Tips")
                    .put("gridProperties", JSONObject().put("frozenRowCount", 1)))))))
            putTab(token, id, "Tips", tipRows(c))
        }.onFailure { Log.w(TAG, "pestaña Tips", it) }
        if (Edition.amigos) return   // solo Viajes y Tips: nada de cargas, boletas, odómetro ni balance
        // Peajes detectados en los viajes (manuales y Autopase): el script los junta en la pestaña Peajes
        runCatching {
            val titles = props.optJSONArray("sheets")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).getJSONObject("properties").optString("title") } }.orEmpty()
            if ("Peajes viajes" !in titles) http("POST", "https://sheets.googleapis.com/v4/spreadsheets/$id:batchUpdate", token, JSONObject().put("requests",
                JSONArray().put(JSONObject().put("addSheet", JSONObject().put("properties", JSONObject().put("title", "Peajes viajes")
                    .put("gridProperties", JSONObject().put("frozenRowCount", 1)))))))
            putTab(token, id, "Peajes viajes", tollRows(c))
        }.onFailure { Log.w(TAG, "pestaña Peajes viajes", it) }
        Odometer.all(c).takeIf { it.isNotEmpty() }?.let { l ->
            runCatching { putTab(token, id, "Odómetro", listOf(listOf<Any?>("Fecha", "Km")) + l.map { listOf<Any?>(time(it.ms), it.km) }) }
        }
        val receipts = runCatching { Receipts.parse(readTab(token, id, "Boletas")) }.getOrDefault(emptyList())
        // Desde cuándo hay cargador en casa (Config: carga_casa_desde = AAAA-MM-DD)
        val homeSince = runCatching {
            val v = readTab(token, id, "Config").firstOrNull { it.getOrNull(0) == "carga_casa_desde" }?.getOrNull(1)
            v?.let { SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("America/Santiago") }.parse(it)!!.time }
        }.getOrNull()
        putTab(token, id, TABS[1], chargeRows(c, receipts, homeSince))
        saveBalance(c, receipts, runCatching { readTab(token, id, "Ingresos") }.getOrDefault(emptyList()),
            runCatching { readTab(token, id, "Bencina equivalente") }.getOrDefault(emptyList()), homeSince)
        runCatching { saveCosts(c, readTab(token, id, "Créditos"), readTab(token, id, "Movimientos auto")) }
        if (prefs(c).getInt("formato", 0) < FORMAT_VERSION) {
            formatSheet(token, id, props)
            prefs(c).edit().putInt("formato", FORMAT_VERSION).apply()
        }
    }

    // ------------------------------------------------------------ formato de la planilla (una vez por versión)

    private const val FORMAT_VERSION = 3
    @Volatile private var linkSep = ";"

    /** Link de Maps como texto corto "🗺 Ver" (fórmula HYPERLINK). */
    private fun link(url: String?, label: String) = url?.let { "=HYPERLINK(\"$it\"$linkSep\"$label\")" }

    /**
     * Encabezado naranjo (color del gato) en negrita, filas alternadas, formatos de fecha y números, anchos de
     * columna, colores por valor (Wh/km y kW) y pestañas de color. Los valores se reescriben sin tocar el formato.
     */
    private fun formatSheet(token: String, id: String, props: JSONObject) {
        val sheets = props.optJSONArray("sheets") ?: return
        val reqs = JSONArray()
        fun rgb(hex: String) = JSONObject().put("red", Integer.parseInt(hex.substring(0, 2), 16) / 255.0)
            .put("green", Integer.parseInt(hex.substring(2, 4), 16) / 255.0).put("blue", Integer.parseInt(hex.substring(4, 6), 16) / 255.0)
        fun range(sid: Int, c0: Int, c1: Int, r0: Int = 1) = JSONObject().put("sheetId", sid).put("startRowIndex", r0)
            .put("startColumnIndex", c0).put("endColumnIndex", c1)
        fun numFmt(sid: Int, c0: Int, c1: Int, type: String, pattern: String, align: String = "RIGHT") = reqs.put(JSONObject().put("repeatCell", JSONObject()
            .put("range", range(sid, c0, c1))
            .put("cell", JSONObject().put("userEnteredFormat", JSONObject()
                .put("numberFormat", JSONObject().put("type", type).put("pattern", pattern)).put("horizontalAlignment", align)))
            .put("fields", "userEnteredFormat(numberFormat,horizontalAlignment)")))
        fun center(sid: Int, c0: Int, c1: Int) = reqs.put(JSONObject().put("repeatCell", JSONObject()
            .put("range", range(sid, c0, c1)).put("cell", JSONObject().put("userEnteredFormat", JSONObject().put("horizontalAlignment", "CENTER")))
            .put("fields", "userEnteredFormat.horizontalAlignment")))
        fun width(sid: Int, c0: Int, c1: Int, px: Int) = reqs.put(JSONObject().put("updateDimensionProperties", JSONObject()
            .put("range", JSONObject().put("sheetId", sid).put("dimension", "COLUMNS").put("startIndex", c0).put("endIndex", c1))
            .put("properties", JSONObject().put("pixelSize", px)).put("fields", "pixelSize")))
        fun scale(sid: Int, col: Int, lowGood: Boolean) = reqs.put(JSONObject().put("addConditionalFormatRule", JSONObject().put("index", 0)
            .put("rule", JSONObject().put("ranges", JSONArray().put(range(sid, col, col + 1)))
                .put("gradientRule", JSONObject()
                    .put("minpoint", JSONObject().put("type", "MIN").put("color", rgb(if (lowGood) "B7E1CD" else "F4C7C3")))
                    .put("midpoint", JSONObject().put("type", "PERCENTILE").put("value", "50").put("color", rgb("FFFFFF")))
                    .put("maxpoint", JSONObject().put("type", "MAX").put("color", rgb(if (lowGood) "F4C7C3" else "B7E1CD")))))))
        fun textRule(sid: Int, c0: Int, c1: Int, text: String, fg: String, bg: String?) = reqs.put(JSONObject().put("addConditionalFormatRule", JSONObject().put("index", 0)
            .put("rule", JSONObject().put("ranges", JSONArray().put(range(sid, c0, c1)))
                .put("booleanRule", JSONObject()
                    .put("condition", JSONObject().put("type", "TEXT_EQ").put("values", JSONArray().put(JSONObject().put("userEnteredValue", text))))
                    .put("format", JSONObject().put("textFormat", JSONObject().put("foregroundColor", rgb(fg))).apply { bg?.let { put("backgroundColor", rgb(it)) } })))))

        for (i in 0 until sheets.length()) {
            val sh = sheets.getJSONObject(i)
            val p = sh.getJSONObject("properties")
            val sid = p.getInt("sheetId"); val title = p.getString("title")
            if (title != TABS[0] && title != TABS[1]) continue   // Boletas, Base sin auto, Config: las maneja el script
            val cols = if (title == TABS[0]) 16 else 14
            // Se borra lo aplicado antes (para poder volver a aplicar una versión nueva)
            sh.optJSONArray("bandedRanges")?.let { b -> for (k in 0 until b.length())
                reqs.put(JSONObject().put("deleteBanding", JSONObject().put("bandedRangeId", b.getJSONObject(k).getInt("bandedRangeId")))) }
            val nCond = sh.optJSONArray("conditionalFormats")?.length() ?: 0
            repeat(nCond) { reqs.put(JSONObject().put("deleteConditionalFormatRule", JSONObject().put("sheetId", sid).put("index", 0))) }
            // Pestaña de color, encabezado fijo y alto
            reqs.put(JSONObject().put("updateSheetProperties", JSONObject()
                .put("properties", JSONObject().put("sheetId", sid).put("tabColorStyle", JSONObject().put("rgbColor", rgb(if (title == TABS[0]) "1A73E8" else "34A853")))
                    .put("gridProperties", JSONObject().put("frozenRowCount", 1)))
                .put("fields", "tabColorStyle,gridProperties.frozenRowCount")))
            // Filas alternadas con encabezado naranjo
            reqs.put(JSONObject().put("addBanding", JSONObject().put("bandedRange", JSONObject()
                .put("range", JSONObject().put("sheetId", sid).put("startRowIndex", 0).put("endRowIndex", 2000).put("startColumnIndex", 0).put("endColumnIndex", cols))
                .put("rowProperties", JSONObject().put("headerColor", rgb("E8710A")).put("firstBandColor", rgb("FFFFFF")).put("secondBandColor", rgb("FDF1E7"))))))
            reqs.put(JSONObject().put("repeatCell", JSONObject()
                .put("range", JSONObject().put("sheetId", sid).put("startRowIndex", 0).put("endRowIndex", 1).put("startColumnIndex", 0).put("endColumnIndex", cols))
                .put("cell", JSONObject().put("userEnteredFormat", JSONObject()
                    .put("textFormat", JSONObject().put("bold", true).put("foregroundColor", rgb("FFFFFF")))
                    .put("horizontalAlignment", "CENTER").put("verticalAlignment", "MIDDLE").put("wrapStrategy", "WRAP")))
                .put("fields", "userEnteredFormat(textFormat,horizontalAlignment,verticalAlignment,wrapStrategy)")))
            reqs.put(JSONObject().put("updateDimensionProperties", JSONObject()
                .put("range", JSONObject().put("sheetId", sid).put("dimension", "ROWS").put("startIndex", 0).put("endIndex", 1))
                .put("properties", JSONObject().put("pixelSize", 42)).put("fields", "pixelSize")))
            // Fechas, números y anchos
            numFmt(sid, 0, 2, "DATE_TIME", "ddd dd-mm-yyyy hh:mm", "LEFT"); width(sid, 0, 2, 150)
            if (title == TABS[0]) {
                numFmt(sid, 2, 3, "NUMBER", "0"); numFmt(sid, 3, 4, "NUMBER", "0.0")
                numFmt(sid, 4, 6, "NUMBER", "0\" %\""); numFmt(sid, 6, 7, "NUMBER", "0.0\" %\""); numFmt(sid, 7, 8, "NUMBER", "0.00")
                center(sid, 8, 9); numFmt(sid, 9, 10, "NUMBER", "0"); numFmt(sid, 10, 11, "NUMBER", "0.0\" °C\"")
                numFmt(sid, 11, 13, "NUMBER", "0.0"); center(sid, 13, 15)
                width(sid, 2, 8, 78); width(sid, 8, 9, 82); width(sid, 9, 13, 78); width(sid, 13, 14, 70); width(sid, 14, 15, 95)
                numFmt(sid, 15, 16, "NUMBER", "0.00\" l\""); width(sid, 15, 16, 90)
                scale(sid, 9, lowGood = true)                                   // Wh/km: verde bajo, rojo alto
                textRule(sid, 8, 9, "estimado", "9E9E9E", null)                  // estimado en gris
                textRule(sid, 8, 9, "sí", "137333", "E6F4EA")                    // medido en verde
            } else {
                numFmt(sid, 2, 3, "NUMBER", "0.0\" h\""); center(sid, 3, 4); numFmt(sid, 4, 5, "NUMBER", "0.00")
                numFmt(sid, 5, 8, "NUMBER", "0\" %\""); numFmt(sid, 7, 8, "NUMBER", "+0.0\" %\""); numFmt(sid, 8, 9, "NUMBER", "0.00\" kW\"")
                center(sid, 9, 10); center(sid, 10, 11); numFmt(sid, 11, 12, "NUMBER", "\"$\"#,##0"); numFmt(sid, 12, 13, "NUMBER", "\"$\"#,##0"); center(sid, 13, 14)
                width(sid, 2, 9, 82); width(sid, 9, 10, 95); width(sid, 3, 4, 170); width(sid, 10, 14, 90)
                textRule(sid, 3, 4, "casa (estimada por boleta)", "9E9E9E", null)   // estimadas en gris
                scale(sid, 8, lowGood = false)                                  // kW promedio: verde alto
                textRule(sid, 3, 4, "fuera", "B06000", "FEF7E0")                 // cargas fuera en ámbar
            }
        }
        http("POST", "https://sheets.googleapis.com/v4/spreadsheets/$id:batchUpdate", token, JSONObject().put("requests", reqs))
        Events.add("formato aplicado a la planilla (versión $FORMAT_VERSION)")
    }

    /** Ganancias (pestaña Ingresos) y gasto de cada carga, para la tarjeta de balance de la pantalla principal. */
    private fun saveBalance(c: Context, receipts: List<Receipts.Receipt>, ingresos: List<List<String>>, bencina: List<List<String>> = emptyList(),
                            homeSince: Long? = null) {
        val logged = ChargeLog(c).all().filter { !it.optBoolean("en_curso") }.sortedBy { it.optLong("inicio") }
        val merged = Receipts.merge(logged.map { j ->
            Receipts.Charge(j.optLong("inicio"), j.optLong("fin"), home = j.optString("lugar") == "casa", kwh = j.optDouble("kwh", 0.0),
                freeAt = j.optString("gratis").takeIf { it.isNotEmpty() })
        }, receipts, homeSince)
        val spent = merged.costs.map { (i, k) -> Finance.Entry(logged[i].optLong("inicio"), k.total) } +
            merged.extras.map { Finance.Entry(it.startMs, it.cost.total) }
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("America/Santiago") }
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = df.timeZone }
        /** Columna de fecha y de monto de una pestaña con encabezado ("$12.345" o 12345). */
        fun entries(tab: List<List<String>>, amount: String): List<Finance.Entry> {
            val h = tab.firstOrNull() ?: return emptyList()
            val fi = h.indexOf("Fecha"); val mi = h.indexOf(amount)
            if (fi < 0 || mi < 0) return emptyList()
            return tab.drop(1).mapNotNull { r ->
                val f = r.getOrNull(fi) ?: return@mapNotNull null
                val ms = runCatching { df.parse(f)!!.time }.getOrNull() ?: runCatching { day.parse(f)!!.time + 12 * 3_600_000L }.getOrNull()
                    ?: return@mapNotNull null
                val amt = r.getOrNull(mi)?.replace(Regex("[^0-9-]"), "")?.toIntOrNull() ?: return@mapNotNull null
                Finance.Entry(ms, amt)
            }
        }
        Finance.save(c, entries(ingresos, "Monto"), spent, entries(bencina, "Costo"))
    }

    /** 21-dic: capex (pestaña Créditos, privada) y opex (Movimientos auto) para el balance y el widget de costos. */
    private fun saveCosts(c: Context, cred: List<List<String>>, movs: List<List<String>>) {
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("America/Santiago") }
        fun num(s: String?) = s?.replace(Regex("[^0-9.,-]"), "")?.replace(".", "")?.replace(",", ".")?.toDoubleOrNull()
        fun date(s: String?) = s?.trim()?.trimStart('\'')?.takeIf { it.isNotEmpty() }?.let { runCatching { day.parse(it)!!.time + 12 * 3_600_000L }.getOrNull() }
        val h = cred.firstOrNull() ?: return
        fun col(r: List<String>, name: String) = h.indexOf(name).takeIf { it >= 0 }?.let { r.getOrNull(it) }
        val arr = org.json.JSONArray(); var price = 0L; var morning = 0L
        for (r in cred.drop(1)) {
            val name = r.getOrNull(0) ?: continue
            if (name.startsWith("Precio Kia")) { morning = num(col(r, "Monto"))?.toLong() ?: 0; continue }
            if (name.startsWith("Precio")) { price = num(col(r, "Monto"))?.toLong() ?: 0; continue }
            val n = num(col(r, "Cuotas"))?.toInt() ?: continue; val first = date(col(r, "Primera cuota")) ?: continue
            arr.put(JSONObject().put("nombre", name).put("cuotas", n).put("cuota", num(col(r, "Cuota"))?.toLong() ?: 0)
                .put("final", num(col(r, "Cuota final"))?.toLong() ?: 0).put("final_ms", date(col(r, "Fecha cuota final")) ?: 0L)
                .put("primera", first).put("total", num(col(r, "Costo total"))?.toLong() ?: 0))
        }
        val mh = movs.firstOrNull() ?: emptyList()
        val fi = mh.indexOf("Fecha"); val mi = mh.indexOf("Monto"); val ci = mh.indexOf("Categoría")
        val opex = if (fi < 0 || mi < 0 || ci < 0) emptyList() else movs.drop(1).mapNotNull { r ->
            val cat = r.getOrNull(ci) ?: return@mapNotNull null
            if (cat !in Finance.OPEX) return@mapNotNull null
            Triple(date(r.getOrNull(fi)) ?: return@mapNotNull null, num(r.getOrNull(mi))?.toLong() ?: return@mapNotNull null, cat)
        }
        Finance.saveCosts(c, arr, opex, price, morning)
    }

    /** Valores de una pestaña como texto (vacío si no existe). */
    private fun readTab(token: String, id: String, tab: String): List<List<String>> {
        val range = URLEncoder.encode("'$tab'", "UTF-8")
        val v = runCatching { http("GET", "https://sheets.googleapis.com/v4/spreadsheets/$id/values/$range?valueRenderOption=UNFORMATTED_VALUE&dateTimeRenderOption=FORMATTED_STRING", token) }
            .getOrNull()?.optJSONArray("values") ?: return emptyList()
        return (0 until v.length()).map { i -> v.getJSONArray(i).let { r -> (0 until r.length()).map { r.get(it).toString() } } }
    }

    /**
     * Botón "Actualizar boletas": le pide al script de Google (web app; dirección y clave en la pestaña oculta Config,
     * las escribe instalarBoletas) que busque boletas nuevas en Gmail, y después reescribe la planilla.
     */
    fun refreshReceipts(c: Context, done: (String) -> Unit) = exec.execute {
        val app = c.applicationContext
        val msg = runCatching {
            val token = token(app) ?: error("falta conectar Google")
            val id = prefs(app).getString("planilla", null) ?: error("aún no hay planilla")
            val conf = readTab(token, id, "Config").associate { it.getOrElse(0) { "" } to it.getOrElse(1) { "" } }
            val url = conf["boletas_url"]?.takeIf { it.startsWith("https://") } ?: error("falta instalar el script de boletas (instalarBoletas)")
            val conn = URL(url + "?clave=" + URLEncoder.encode(conf["boletas_clave"] ?: "", "UTF-8")).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000; conn.readTimeout = 6 * 60_000
            conn.instanceFollowRedirects = true
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val r = JSONObject(text)
            r.optString("error").takeIf { it.isNotEmpty() }?.let { error(it) }
            work(app, forceSheet = true, forceBackup = false)
            "Boletas nuevas: ${r.optInt("nuevas")}" + (if (r.optInt("pendientes") > 0) " (siguen ${r.optInt("pendientes")} en segundo plano)" else "") +
                " · total ${r.optInt("total")}"
        }.getOrElse { "No se pudo: ${it.message}" }
        Events.add("boletas: $msg")
        done(msg)
    }

    private fun putTab(token: String, id: String, tab: String, rows: List<List<Any?>>) {
        val range = URLEncoder.encode("'$tab'", "UTF-8")
        http("POST", "https://sheets.googleapis.com/v4/spreadsheets/$id/values/$range:clear", token, JSONObject())
        val values = JSONArray()
        rows.forEach { r -> values.put(JSONArray().apply { r.forEach { put(it ?: "") } }) }
        http("PUT", "https://sheets.googleapis.com/v4/spreadsheets/$id/values/$range?valueInputOption=USER_ENTERED", token,
            JSONObject().put("range", "'$tab'").put("majorDimension", "ROWS").put("values", values))
    }

    private val fmt get() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
    private fun time(ms: Long) = if (ms > 0) fmt.format(Date(ms)) else ""
    private fun num(j: JSONObject, k: String): Any? = if (j.has(k) && !j.isNull(k)) j.get(k) else null
    private fun r1(v: Double) = Math.round(v * 10) / 10.0
    private fun r2(v: Double) = Math.round(v * 100) / 100.0

    /** Quién hizo el viaje: el nombre del dueño para los de esta app, "Mini Cat · Sofía" para los que mandó Mini Cat. */
    private fun origin(c: Context, t: JSONObject): String = when (t.optString("origen", "")) {
        "minicat" -> "Mini Cat" + (t.optString("conductor", "").takeIf { it.isNotEmpty() && it != "null" }?.let { " · $it" } ?: "")
        "moto", "" -> Config.ownerName(c) ?: t.optString("origen", "")
        "google" -> "Cronología de Google"
        else -> t.optString("origen", "")
    }

    fun tripRows(c: Context): List<List<Any?>> {
        val head = listOf("Inicio", "Fin", "Minutos", "Km", "% salida", "% llegada", "% usado", "kWh", "Medido", "Wh/km",
            "Temp °C", "Viento km/h", "Viento de frente km/h", "Origen", "Mapa", "Litros Morning")
        val rows = Store(c).all().filter { it.optBoolean("terminado") && !Store.imported(it) }.sortedBy { it.optLong("inicio", it.optLong("id")) }.map { t ->
            val use = TripUseCalc.of(t)
            val km = t.optDouble("km", 0.0)
            val route = Places.latLon(t, "ini_lat", "ini_lon")?.let { a -> Places.latLon(t, "fin_lat", "fin_lon")?.let { b -> Places.routeUrl(a.first, a.second, b.first, b.second) } }
            listOf(time(t.optLong("inicio", t.optLong("id"))), time(t.optLong("fin")), num(t, "minutos"), km,
                num(t, "soc_salida") ?: num(t, "carga_inicial"), num(t, "soc_llegada") ?: num(t, "carga_final"),
                use?.let { r1(it.pct) }, use?.let { r2(it.kwh) }, use?.let { if (it.measured) "sí" else if (it.partial) "parcial" else "estimado" },
                use?.takeIf { km > 0 }?.let { Math.round(it.kwh * 1000 / km) }, num(t, "temp_c"), num(t, "viento_kmh"),
                num(t, "viento_frente_kmh"), origin(c, t), link(route, "🗺 Ver"), num(t, "litros_morning"))
        }
        return listOf(head) + rows
    }

    /** Tramos largos de cada viaje: velocidad elegida vs la de referencia y la energía ahorrada (+) o gastada de más (−). */
    fun tipRows(c: Context): List<List<Any?>> {
        val head = listOf("Inicio", "Tipo", "Calle", "Lat", "Lon", "Km", "Pendiente °", "Vel. media", "Vel. referencia", "Referencia", "Wh")
        val rows = Store(c).all().filter { it.optBoolean("terminado") && !Store.imported(it) }.flatMap { t ->
            val a = t.optJSONArray("tips") ?: return@flatMap emptyList()
            (0 until a.length()).map { a.getJSONObject(it) }
        }.sortedBy { it.optLong("inicio") }.map { x ->
            listOf(time(x.optLong("inicio")), x.optString("tipo"), num(x, "calle"), num(x, "lat"), num(x, "lon"), num(x, "km"),
                Math.round(Math.toDegrees(Math.atan(x.optDouble("pendiente_pct", 0.0) / 100)) * 10) / 10.0,
                num(x, "vel_media"), num(x, "vel_ref"), x.optString("ref"), num(x, "wh"))
        }
        return listOf(head) + rows
    }

    /** Peajes de cada viaje (mismas columnas que la pestaña Peajes del script; Id "app:…"). */
    fun tollRows(c: Context): List<List<Any?>> {
        val head = listOf("Fecha", "Autopista", "Peajes", "Otros cargos", "Total", "Patentes", "Correo", "Id")
        val f = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("America/Santiago") }
        val rows = Store(c).all().filter { it.optBoolean("terminado") && !Store.imported(it) }.flatMap { t ->
            val a = t.optJSONArray("peajes") ?: return@flatMap emptyList()
            (0 until a.length()).map { a.getJSONObject(it) }
        }.sortedBy { it.optLong("hora") }.map { x ->
            val v = x.optInt("pesos")
            listOf<Any?>(f.format(Date(x.optLong("hora"))), "${x.optString("concesion")} – ${x.optString("plaza")} (${x.optString("pago")})",
                v, 0, v, "${x.optString("tarifa")}, ${x.optString("sentido")}, según la app", "", "app:${x.optLong("hora")}:${x.optString("plaza")}")
        }
        return listOf(head) + rows
    }

    fun chargeRows(c: Context, receipts: List<Receipts.Receipt> = emptyList(), homeSince: Long? = null): List<List<Any?>> {
        val head = listOf("Inicio", "Fin", "Horas", "Lugar", "kWh", "% inicio", "% fin", "% cargado", "kW promedio", "Mapa",
            "Proveedor", "Costo", "$/kWh", "Boleta")
        val logged = ChargeLog(c).all().filter { !it.optBoolean("en_curso") }.sortedBy { it.optLong("inicio") }
        val merged = Receipts.merge(logged.map { j ->
            Receipts.Charge(j.optLong("inicio"), j.optLong("fin"), home = j.optString("lugar") == "casa", kwh = j.optDouble("kwh", 0.0),
                freeAt = j.optString("gratis").takeIf { it.isNotEmpty() })
        }, receipts, homeSince)
        fun costCols(k: Receipts.Cost?) = listOf(k?.provider, k?.total, k?.pricePerKwh, link(k?.link, "🧾 Ver"))
        val rows = logged.mapIndexed { i, j ->
            val h = (j.optLong("fin") - j.optLong("inicio")) / 3_600_000.0
            val kwh = j.optDouble("kwh", 0.0)
            j.optLong("inicio") to listOf(time(j.optLong("inicio")), time(j.optLong("fin")), r2(h), j.optString("lugar"), kwh,
                num(j, "pct_inicio"), num(j, "pct_fin"), num(j, "pct_cargado"),
                if (h > 0.05) r2(kwh / h) else null,
                link(Places.latLon(j, "lat", "lon")?.let { Places.pointUrl(it.first, it.second) }, "📍 Ver")) + costCols(merged.costs[i])
        } + merged.extras.map { e ->
            e.startMs to listOf(time(e.startMs), e.endMs?.let { time(it) }, null, e.place, e.kwh, null, null, null, null, null) + costCols(e.cost)
        }
        return listOf(head) + rows.sortedBy { it.first }.map { it.second }
    }

    // ------------------------------------------------------------ % compartido con Mini Cat for Charge

    /** Enlace público (solo lectura) del estado para Mini Cat; null hasta la primera publicación. */
    fun sharedId(c: Context) = prefs(c).getString("minicat_id", null)

    /** Lo que ve Mini Cat: % estimado, si carga, meta y eficiencia (sin hora: cambia solo si cambia algo). */
    private fun sharedState(c: Context): JSONObject {
        val st = Charger.last?.takeIf { it.fresh() }
        val soc = Bateria.pct(c)
        return JSONObject()
            .put("v", 1)
            .put("soc", soc?.let { Math.round(it * 10) / 10.0 } ?: JSONObject.NULL)
            .put("cargando", st?.charging == true)
            .put("estado", st?.state ?: JSONObject.NULL)
            .put("meta", Charger.target(c))
            .put("eficiencia", Math.round(Charger.efficiency(c) * 1000) / 1000.0)
            .put("lleno_sin_validar", Charger.fullUnverified(c))
            .put("exacto", soc != null && Charger.socExact(c))
            .put("llegada", Charger.chargeBase(c)?.toInt() ?: Charger.arrivalSoc(c) ?: JSONObject.NULL)
            .put("lleno_a", Charger.doneAtMs(c) ?: JSONObject.NULL)
            .put("pausa_hasta", ChargePause.until(c) ?: JSONObject.NULL)
            .put("sidekick", sidekickReading(c))
            .put("enchufes", Enchufes.forMiniCat(c))
    }

    /**
     * Última batería leída en el tablero por el Sidekick (3-dic), como llegó al Moto (Firebase o Bluetooth, en vivo o
     * la final), con su hora: cambia solo cuando llega una lectura nueva. null si nunca llegó ninguna.
     */
    private fun sidekickReading(c: Context): Any {
        val p = Drive.prefs(c)
        val soc = p.getInt("sidekick_soc", -1); val at = p.getLong("sidekick_ms", 0L)
        return if (soc in 0..100 && at > 0) JSONObject().put("soc", soc).put("hora", at) else JSONObject.NULL
    }

    private fun publishShared(c: Context, token: String, folder: String, state: JSONObject) {
        if (ShareCrypto.keyB64.isEmpty()) return   // Mini Cat no configurado: no se publica nada
        // Cifrado: el archivo es público por enlace, pero solo Mini Cat (con la clave) puede leerlo
        val body = ShareCrypto.encrypt(JSONObject(state.toString()).put("hora", System.currentTimeMillis()).toString())
        val p = prefs(c)
        var id = p.getString("minicat_id", null)?.takeIf { exists(token, it) }
        if (id == null) {
            val f = File(c.cacheDir, "minicat_estado.json").apply { writeText(body) }
            upload(token, folder, "minicat_estado.json", f, "application/json")
            id = list(token, folder).firstOrNull { it.second == "minicat_estado.json" }?.first ?: return
            // Cualquiera con el enlace puede leerlo (decisión del usuario): Mini Cat lo lee sin iniciar sesión
            http("POST", "https://www.googleapis.com/drive/v3/files/$id/permissions", token,
                JSONObject().put("role", "reader").put("type", "anyone"))
            p.edit().putString("minicat_id", id).apply()
            Events.add("estado para Mini Cat publicado en Drive")
            return
        }
        val conn = URL("https://www.googleapis.com/upload/drive/v3/files/$id?uploadType=media").openConnection() as HttpURLConnection
        conn.requestMethod = "PATCH"; conn.doOutput = true
        conn.connectTimeout = 15_000; conn.readTimeout = 30_000
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body.toByteArray()) }
        val code = conn.responseCode
        conn.disconnect()
        if (code !in 200..299) throw IllegalStateException("estado Mini Cat: $code")
    }

    // ------------------------------------------------------------ respaldo

    /** Zip con los datos de la app (viajes, cargas, ajustes, registros); sin las alturas (dem, ~800 MB). */
    private fun backup(c: Context, token: String, folder: String) {
        val zip = File(c.cacheDir, "respaldo.zip")
        ZipOutputStream(zip.outputStream().buffered()).use { z ->
            fun add(dir: File?, prefix: String, skip: Set<String> = emptySet()) {
                dir?.walkTopDown()?.filter { it.isFile }?.forEach { f ->
                    val rel = f.relativeTo(dir).path
                    if (skip.any { rel == it || rel.startsWith("$it/") }) return@forEach
                    z.putNextEntry(ZipEntry("$prefix/$rel")); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
                }
            }
            add(c.filesDir, "files")
            add(File(c.applicationInfo.dataDir, "shared_prefs"), "shared_prefs")
            add(c.getExternalFilesDir(null), "externos", setOf("dem"))
        }
        val name = "respaldo-" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ".zip"
        // Si ya hay uno de hoy se reemplaza
        val existing = list(token, folder).filter { it.second.startsWith("respaldo-") }
        existing.filter { it.second == name }.forEach { delete(token, it.first) }
        upload(token, folder, name, zip)
        zip.delete()
        // Se guardan los últimos 7
        list(token, folder).filter { it.second.startsWith("respaldo-") }.sortedByDescending { it.second }
            .drop(KEEP_BACKUPS).forEach { delete(token, it.first) }
        Events.add("respaldo subido a Google Drive: $name")
    }

    private fun list(token: String, folder: String): List<Pair<String, String>> {
        val q = URLEncoder.encode("'$folder' in parents and trashed=false", "UTF-8")
        val arr = http("GET", "https://www.googleapis.com/drive/v3/files?q=$q&fields=files(id,name)&pageSize=100", token).optJSONArray("files") ?: JSONArray()
        return (0 until arr.length()).map { arr.getJSONObject(it).let { f -> f.getString("id") to f.getString("name") } }
    }

    private fun delete(token: String, id: String) = runCatching { http("DELETE", "https://www.googleapis.com/drive/v3/files/$id", token) }

    /** Sube un archivo a la carpeta de la app en Drive (bloqueante). Devuelve el error, o null si subió. */
    fun uploadNow(c: Context, name: String, file: File, type: String = "application/zip"): String? = runCatching {
        if (!connected(c)) return "no está conectado con Google (☰ → Google)"
        val token = token(c) ?: return status ?: "sin permiso de Google"
        upload(token, ensureFolder(c, token), name, file, type)
    }.exceptionOrNull()?.let { it.message ?: it.toString() }

    /** Como [uploadNow], pero reemplaza el archivo de ese nombre si ya estaba (un viaje que se volvió a grabar). */
    fun replaceNow(c: Context, name: String, file: File, type: String): String? = runCatching {
        if (!connected(c)) return "no está conectado con Google (☰ → Google)"
        val token = token(c) ?: return status ?: "sin permiso de Google"
        val folder = ensureFolder(c, token)
        list(token, folder).filter { it.second == name }.forEach { delete(token, it.first) }
        upload(token, folder, name, file, type)
    }.exceptionOrNull()?.let { it.message ?: it.toString() }

    /**
     * Registro por segundo de un viaje → Drive (10-dic, pedido del usuario: que los resúmenes se armen aunque el Moto
     * no esté en la casa). Va comprimido (viaje_….csv.gz); el copiloto del PC lo baja de la carpeta de la app.
     */
    fun subirRegistro(c: Context, f: File?) {
        if (f == null || !f.exists() || f.length() < 2_000 || Edition.amigos) return
        kotlin.concurrent.thread {
            val gz = File(c.cacheDir, f.name + ".gz")
            runCatching { java.util.zip.GZIPOutputStream(gz.outputStream()).use { o -> f.inputStream().use { it.copyTo(o) } } }
            val err = replaceNow(c.applicationContext, gz.name, gz, "application/gzip")
            gz.delete()
            Events.init(c); Events.add("registro del viaje ${f.name} " + (err?.let { "no se pudo subir a Drive ($it)" } ?: "subido a Drive para el resumen"))
        }
    }

    /**
     * Video o enlace a la tele de la casa, desde cualquier parte (16-dic, pedido del usuario). El video se sube a la
     * carpeta de la app y al lado una orden firmada "casa-tele-<ts>-<firma>.json" con su id y un permiso de acceso de
     * esta app (drive.file, dura 1 h) para que el teléfono de la casa lo baje directo, sin límite de tamaño, y lo borre.
     */
    fun teleCasa(c: Context, video: File?, tipo: String, url: String?): String? = runCatching {
        if (!connected(c)) return "no está conectado con Google (☰ → Google)"
        val token = token(c) ?: return status ?: "sin permiso de Google"
        val folder = ensureFolder(c, token)
        val ts = System.currentTimeMillis()
        val o = JSONObject()
        if (video != null) o.put("video", upload(token, folder, "casa-video-$ts", video, tipo)).put("tipo", tipo).put("token", token)
        else o.put("url", url)
        val f = File(c.cacheDir, "casa-tele.json").apply { writeText(o.toString()) }
        upload(token, folder, "casa-tele-$ts-${Fcm.sign("tele.$ts")}.json", f, "application/json")
        f.delete()
    }.exceptionOrNull()?.let { it.message ?: it.toString() }

    private fun upload(token: String, folder: String, name: String, file: File, type: String = "application/zip"): String {
        val boundary = "gatito" + System.currentTimeMillis()
        val meta = JSONObject().put("name", name).put("parents", JSONArray().put(folder)).toString()
        val conn = URL("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"; conn.doOutput = true
        conn.connectTimeout = 20_000; conn.readTimeout = 120_000
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
        conn.setChunkedStreamingMode(64 * 1024)
        conn.outputStream.use { o ->
            o.write("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n--$boundary\r\nContent-Type: $type\r\n\r\n".toByteArray())
            file.inputStream().use { it.copyTo(o) }
            o.write("\r\n--$boundary--\r\n".toByteArray())
        }
        val code = conn.responseCode
        if (code !in 200..299) throw IllegalStateException("subida $code: " + conn.errorStream?.bufferedReader()?.readText()?.take(200))
        val id = runCatching { JSONObject(conn.inputStream.bufferedReader().readText()).optString("id") }.getOrDefault("")
        conn.disconnect()
        return id
    }

    // ------------------------------------------------------------ HTTP

    private fun http(method: String, url: String, token: String, body: JSONObject? = null): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15_000; conn.readTimeout = 30_000
        conn.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        if (code !in 200..299) {
            val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrDefault(text.take(200))
            throw IllegalStateException("$code $msg")
        }
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }
}
