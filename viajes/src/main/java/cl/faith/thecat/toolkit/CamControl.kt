package cl.faith.thecat.toolkit

import android.content.Context
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Órdenes a la cámara del tablero (el teléfono del techo): primero por Bluetooth (sirve en el auto sin internet;
 * si responde, está conectado) y, si no lo encuentra, por Firebase (la respuesta llega después como aviso).
 */
object CamControl {
    @Volatile var busy = false; private set

    /**
     * Trae por Bluetooth la última prueba de la cámara ([kind] "barrido" o "prueba") y la sube a la carpeta de Drive
     * (para revisarla desde el computador). [progress] informa los pasos.
     */
    fun fetchAndUpload(c: Context, kind: String, progress: (String) -> Unit, done: (ok: Boolean, text: String) -> Unit) {
        if (busy) return done(false, "Esperando la orden anterior…")
        busy = true
        val app = c.applicationContext
        thread {
            try {
                progress("Conectando con el teléfono del auto…")
                val t0 = System.currentTimeMillis()
                val r = runCatching { CamLink(app).use { link ->
                    link.connect(10_000)
                    progress("Conectado. El teléfono del auto está armando el paquete…")
                    val head = link.request("paquete $kind").text
                    if (!head.startsWith("paquete ")) return@use CamLink.Reply('T', head.toByteArray())
                    val (size, crc) = head.split(" ").let { it[1].toInt() to it[2].toLong() }
                    val part = 16 * 1024; val n = (size + part - 1) / part
                    val out = java.io.ByteArrayOutputStream(size)
                    var fails = 0
                    for (i in 0 until n) {
                        while (true) {
                            val ok = runCatching {
                                val p = link.request("parte $i")
                                val bb = java.nio.ByteBuffer.wrap(p.data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                                check(p.type == 'P' && p.data.size >= 8 && bb.getInt(0) == i) { "parte equivocada" }
                                val d = p.data.copyOfRange(8, p.data.size)
                                check(java.util.zip.CRC32().apply { update(d) }.value.toInt() == bb.getInt(4)) { "parte dañada" }
                                out.write(d)
                            }
                            if (ok.isSuccess) break
                            if (++fails > 40 || !link.connected) throw java.io.IOException("demasiadas pérdidas (${ok.exceptionOrNull()?.message})")
                            link.drain()
                        }
                        if (i % 4 == 0) progress("Recibiendo: ${(i + 1) * 100 / n} % (${size / 1024} KB" + (if (fails > 0) ", $fails reintentos" else "") + ")…")
                    }
                    val all = out.toByteArray()
                    if (java.util.zip.CRC32().apply { update(all) }.value != crc) throw java.io.IOException("el paquete llegó dañado")
                    CamLink.Reply('Z', all)
                } } 
                    .getOrElse { android.util.Log.w("CamControl", "paquete", it); Events.add("paquete de la cámara: $it")
                        return@thread done(false, "✘ No pude traer las fotos por Bluetooth: ${it.message}") }
                android.util.Log.i("CamControl", "paquete: tipo ${r.type}, ${r.data.size} bytes")
                CarPhoneWatch.markSeen(app)
                if (r.type != 'Z') return@thread done(false, "✘ El teléfono del auto respondió: ${r.text}")
                val secs = (System.currentTimeMillis() - t0) / 1000
                val name = "camara_${kind}_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".zip"
                val f = java.io.File(app.getExternalFilesDir(null), "camara").apply { mkdirs() }.resolve(name)
                f.writeBytes(r.data)
                progress("Recibidas ${r.data.size / 1024} KB en $secs s. Subiendo a Drive…")
                val err = CloudSync.uploadNow(app, name, f)
                android.util.Log.i("CamControl", "paquete: subida ${err ?: "ok"}")
                Events.add("paquete de la cámara: ${r.data.size / 1024} KB, " + (err ?: "subido a Drive"))
                done(err == null, if (err == null) "✔ Subido a Drive: $name (${r.data.size / 1024} KB, Bluetooth $secs s). Ya lo puede revisar Claude."
                                  else "Recibido (${r.data.size / 1024} KB) pero no se pudo subir: $err. Queda guardado en el Moto: ${f.name}")
            } catch (e: Throwable) {
                android.util.Log.w("CamControl", "paquete", e); Events.add("paquete de la cámara: $e")
                done(false, "✘ Error: $e")
            } finally { busy = false }
        }
    }

    /** [cmd] por Bluetooth ("ves", "verboso 5", "prueba 10", "prueba off"); [fcmType] + [extra] por internet. */
    fun send(c: Context, cmd: String, fcmType: String, extra: JSONObject = JSONObject(), done: (ok: Boolean, text: String) -> Unit) {
        if (busy) return done(false, "Esperando la orden anterior…")
        busy = true
        val app = c.applicationContext
        thread {
            val t0 = System.currentTimeMillis()
            val ble = runCatching { CamLink(app).use { it.connect(8_000); it.request(cmd).text } }
            busy = false
            ble.getOrNull()?.let {
                CarPhoneWatch.markSeen(app)
                return@thread done(true, "✔ Conectado por Bluetooth (${(System.currentTimeMillis() - t0) / 1000} s)\n$it")
            }
            val f = if (Fcm.configured) runCatching { Vigilancia.command(fcmType, extra) } else Result.failure(Exception("sin Firebase"))
            done(false, "✘ Sin conexión Bluetooth (${ble.exceptionOrNull()?.message}).\n" +
                if (f.isSuccess) "Enviado por internet: la respuesta llega como aviso si el teléfono del auto tiene datos."
                else "Tampoco por internet: ${f.exceptionOrNull()?.message}")
        }
    }
}
