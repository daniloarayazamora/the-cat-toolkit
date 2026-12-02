package cl.faith.thecat.ayudante

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.ParcelUuid
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * El teléfono se hace pasar por la cámara del tablero "JAC-Cam" (la XIAO): mismo servicio BLE y mismo protocolo,
 * así The Cat Toolkit del Moto lo usa sin cambios (pantalla Cámara BLE, CamLink).
 * Comandos (texto escrito en CMD): "snap" foto completa, "crop x y w h [q]" recorte en milésimas (0..1000),
 * "status", "set size N" (9=800, 10=1024, 13=1600, 17=2048 px de ancho).
 * Además: "buscar" (o "set af 2", el botón Enfocar del Moto) encuentra la pantalla del tablero y mide ahí la luz
 * y el foco; "zona x y w h" la fija a mano (milésimas), "zona off" vuelve a todo el cuadro; "ev N" compensa la
 * exposición. Con zona fijada, "snap" manda solo esa zona (con margen) a resolución completa.
 * Respuestas por notificaciones de DATA: 'J' + largo (4 bytes LE) + JPEG, o 'T' + largo + texto, en trozos de MTU−3.
 * 'L' + largo + JSON queda para lecturas continuas (Power/Charge, %) cuando la lectura en el teléfono esté lista.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class JacCamServer(
    private val ctx: Context,
    private val log: (String) -> Unit,
    private val cam: Cam,
    /** Saca una foto y devuelve el JPEG completo (bloqueante). */
    private val takePhoto: () -> ByteArray?,
) {
    private val mgr = ctx.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private var host: BluetoothDevice? = null
    private var mtu = 23
    private lateinit var data: BluetoothGattCharacteristic
    private val sent = LinkedBlockingQueue<Int>()          // confirmaciones de cada notificación enviada
    private val worker = Executors.newSingleThreadExecutor()
    private var width = 1600
    /** Órdenes que no son de cámara (modo prueba, verboso, "ves"): las atiende la pantalla y devuelve la respuesta. */
    /** Arma un archivo para mandar (paquete de pruebas). */
    @Volatile var blob: ((String) -> ByteArray?)? = null
    @Volatile var extra: ((String) -> String?)? = null
    var started = false; private set
    val connected get() = host != null

    private val SERVICE = UUID.fromString("6a1c0001-5c2e-4a8e-9d1f-0e5f2a7c3b10")
    private val CMD = UUID.fromString("6a1c0002-5c2e-4a8e-9d1f-0e5f2a7c3b10")
    private val DATA = UUID.fromString("6a1c0003-5c2e-4a8e-9d1f-0e5f2a7c3b10")
    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    fun start() {
        if (started) return
        started = true
        val s = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        s.addCharacteristic(BluetoothGattCharacteristic(CMD,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE))
        data = BluetoothGattCharacteristic(DATA, BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ).apply {
            addDescriptor(BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        }
        s.addCharacteristic(data)
        server = mgr.openGattServer(ctx, cb)
        server?.addService(s)
    }

    private val cb = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) { log("JAC-Cam: servicio listo ($status)"); advertise() }
        override fun onConnectionStateChange(d: BluetoothDevice, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) log("JAC-Cam: conectado ${d.address}")
            else if (d == host) { host = null; log("JAC-Cam: desconectado"); advertise() }
        }
        override fun onMtuChanged(d: BluetoothDevice, m: Int) { mtu = m; log("JAC-Cam: MTU $m") }
        override fun onNotificationSent(d: BluetoothDevice, status: Int) { sent.offer(status) }
        override fun onCharacteristicReadRequest(d: BluetoothDevice, req: Int, off: Int, c: BluetoothGattCharacteristic) {
            server?.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, 0, ByteArray(0))
        }
        override fun onDescriptorReadRequest(d: BluetoothDevice, req: Int, off: Int, desc: BluetoothGattDescriptor) {
            server?.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, 0, desc.value ?: byteArrayOf(0, 0))
        }
        override fun onDescriptorWriteRequest(d: BluetoothDevice, req: Int, desc: BluetoothGattDescriptor,
                                              prep: Boolean, resp: Boolean, off: Int, v: ByteArray?) {
            desc.value = v
            if (desc.uuid == CCCD && v != null && v.isNotEmpty() && v[0].toInt() != 0) { host = d; log("JAC-Cam: suscrito") }
            if (resp) server?.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, off, v)
        }
        override fun onCharacteristicWriteRequest(d: BluetoothDevice, req: Int, c: BluetoothGattCharacteristic,
                                                  prep: Boolean, resp: Boolean, off: Int, v: ByteArray?) {
            if (resp) server?.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, off, null)
            if (c.uuid == CMD && v != null) { host = d; val t = String(v).trim(); worker.execute { handle(t) } }
        }
    }

    private val adv = object : AdvertiseCallback() {
        override fun onStartSuccess(s: AdvertiseSettings) = log("JAC-Cam: anunciando")
        override fun onStartFailure(e: Int) = log("JAC-Cam: no se pudo anunciar ($e)")
    }

    private fun advertise() {
        val a = mgr.adapter.bluetoothLeAdvertiser ?: return log("JAC-Cam: sin anuncios BLE")
        a.stopAdvertising(adv)
        a.startAdvertising(
            AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).setConnectable(true).setTimeout(0).build(),
            AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE)).build(),
            // Estado en la respuesta al escaneo: el Moto lo lee al pasar cerca, sin conectarse
            AdvertiseData.Builder().addServiceData(ParcelUuid(SERVICE), status).build(), adv)
        lastAdvert = System.currentTimeMillis()
    }

    /** [versión, batería %, banderas: 1 cargando, 2 alarma hace < 10 min, 4 modo robo, 8 alarma calibrada]. */
    @Volatile private var status = byteArrayOf(0, 0, 0)   // versión 0 = todavía sin medir (el Moto lo ignora)
    private var lastAdvert = 0L

    /** Cambia el estado anunciado; se vuelve a anunciar si cambió (a lo más cada 30 s, salvo la alarma: altiro). */
    @Synchronized fun setStatus(s: ByteArray) {
        if (s.contentEquals(status)) return
        val urgent = status[0].toInt() == 0 || ((s[2].toInt() and 2) != 0 && (status[2].toInt() and 2) == 0)
        status = s
        if (server != null && (urgent || System.currentTimeMillis() - lastAdvert > 30_000)) advertise()
    }

    fun stop() { mgr.adapter.bluetoothLeAdvertiser?.stopAdvertising(adv); server?.close(); server = null; started = false }

    private var wasOff = false
    /** Llamar seguido: si alguien apagó el Bluetooth lo vuelve a prender, y al volver rearma el servidor y el anuncio. */
    @android.annotation.SuppressLint("MissingPermission")
    fun ensure() {
        val ad = mgr.adapter ?: return
        if (!ad.isEnabled) {
            if (!wasOff) log("JAC-Cam: Bluetooth apagado, prendiéndolo")
            wasOff = true
            runCatching { @Suppress("DEPRECATION") ad.enable() }
            return
        }
        if (wasOff || (started && server == null)) {
            wasOff = false
            log("JAC-Cam: Bluetooth de vuelta, rearmando")
            runCatching { stop() }; start()
        }
    }

    private fun handle(c: String) {
        log("JAC-Cam: '$c'")
        try {
            when {
                c.startsWith("snap") -> {
                    val z = cam.zone?.takeIf { !c.contains("full") }?.let { Tablero.margin(it, 0.15f) }
                    val crop = z?.let { listOf((it.left * 1000).toInt(), (it.top * 1000).toInt(), (it.width() * 1000).toInt(), (it.height() * 1000).toInt()) }
                    sendFrame('J', takePhoto()?.let { scaled(it, crop, 85) } ?: return sendText("error: sin foto"))
                }
                c.startsWith("buscar") || c.startsWith("set af") -> sendText(find())
                c.startsWith("zona") -> {
                    val p = c.split(Regex("\\s+")).drop(1).mapNotNull { it.toIntOrNull() }
                    if (p.size >= 4) cam.setZone(android.graphics.RectF(p[0] / 1000f, p[1] / 1000f, (p[0] + p[2]) / 1000f, (p[1] + p[3]) / 1000f))
                    else cam.setZone(null)
                    sendText(status())
                }
                c.startsWith("ev") -> { cam.setEv(c.substringAfter("ev").trim().toIntOrNull() ?: 0); sendText(status()) }
                c.startsWith("crop") -> {
                    val p = c.split(Regex("\\s+")).drop(1).mapNotNull { it.toIntOrNull() }
                    if (p.size < 4) return sendText("uso: crop x y w h [q]")
                    val q = (p.getOrNull(4)?.let { 100 - it * 3 } ?: 85).coerceIn(40, 95)   // la XIAO usa calidad 0..63 (menos = mejor)
                    sendFrame('J', takePhoto()?.let { scaled(it, p.take(4), q) } ?: return sendText("error: sin foto"))
                }
                c.startsWith("set size") -> {
                    width = when (c.substringAfter("set size").trim().toIntOrNull()) { 9 -> 800; 10 -> 1024; 13 -> 1600; 17 -> 2048; else -> width }
                    sendText(status())
                }
                c.startsWith("status") -> sendText(status())
                // paquete [barrido|prueba]: la última prueba comprimida (fotos achicadas + resultados), para subirla desde el Moto
                c.startsWith("paquete") -> sendFrame('Z', blob?.invoke(c.substringAfter("paquete").trim()) ?: return sendText("error: no hay pruebas guardadas"))
                else -> sendText(extra?.invoke(c) ?: "ok (teléfono: '$c' no aplica)")
            }
        } catch (e: Exception) { sendText("error: $e") }
    }

    private fun status() = "${android.os.Build.MODEL}: ancho $width px, MTU $mtu, ev ${cam.ev} ${cam.evRange}, zona " +
        (cam.zone?.let { String.format(java.util.Locale.US, "%.0f %.0f %.0f %.0f", it.left * 1000, it.top * 1000, it.width() * 1000, it.height() * 1000) } ?: "todo el cuadro")

    /** Busca la pantalla del tablero en una foto nueva y mide ahí la luz y el foco. */
    fun find(): String {
        cam.setZone(null)
        Thread.sleep(800)                                   // que la exposición se acomode al cuadro completo
        val jpg = takePhoto() ?: return "error: sin foto"
        val zs = Tablero.find(jpg)
        if (zs.isEmpty()) return "no encontré pantallas encendidas (¿auto apagado o de día?)"
        cam.setZone(zs[0].r)
        log("JAC-Cam: tablero en ${zs[0]}")
        return "tablero: ${zs[0]}" + (if (zs.size > 1) "\notras: " + zs.drop(1).take(3).joinToString("; ") else "") + "\n" + status()
    }

    /** Achica al ancho elegido; con recorte (milésimas del cuadro) usa la resolución completa del recorte, hasta 2048 px. */
    private fun scaled(jpeg: ByteArray, crop: List<Int>?, quality: Int): ByteArray {
        var bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        if (crop != null) {
            val (x, y, w, h) = crop.map { it.coerceIn(0, 1000) }
            val r = Rect(bmp.width * x / 1000, bmp.height * y / 1000,
                (bmp.width * (x + w) / 1000).coerceAtMost(bmp.width), (bmp.height * (y + h) / 1000).coerceAtMost(bmp.height))
            bmp = Bitmap.createBitmap(bmp, r.left, r.top, maxOf(1, r.width()), maxOf(1, r.height()))
        }
        val target = if (crop != null) minOf(bmp.width, 2048) else width
        if (bmp.width > target) bmp = Bitmap.createScaledBitmap(bmp, target, bmp.height * target / bmp.width, true)
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
    }

    fun sendText(t: String) = sendFrame('T', t.toByteArray())

    /** Lectura continua del tablero (JSON); se ignora si el Moto no está suscrito. */
    fun sendReading(json: String) { if (host != null) worker.execute { sendFrame('L', json.toByteArray()) } }

    private fun sendFrame(type: Char, payload: ByteArray) {
        val h = host ?: return
        val n = payload.size
        val all = byteArrayOf(type.code.toByte(), n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte()) + payload
        val chunk = maxOf(20, mtu - 3)
        var off = 0
        val t0 = System.currentTimeMillis()
        while (off < all.size) {
            val part = all.copyOfRange(off, minOf(all.size, off + chunk))
            sent.clear()
            data.value = part
            if (server?.notifyCharacteristicChanged(h, data, false) != true) { Thread.sleep(20); continue }
            sent.poll(2, TimeUnit.SECONDS) ?: return log("JAC-Cam: envío cortado en $off/${all.size}")
            off += part.size
        }
        if (type == 'J' || type == 'Z') log("JAC-Cam: foto ${n / 1024} KB en ${System.currentTimeMillis() - t0} ms")
    }
}
