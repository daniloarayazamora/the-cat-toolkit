package cl.faith.thecat.toolkit

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cliente LOCAL (sin nube) del protocolo Tuya 3.5, el del cargador. Basado en el comportamiento de tinytuya.
 *
 * Mensaje: [00006699][0000][seq][cmd][largo] [iv 12][datos cifrados AES-GCM][tag 16] [00009966]
 * El encabezado (sin el prefijo) va como datos autenticados (AAD) del GCM.
 * Al conectar se negocia una clave de sesión con la clave local del equipo.
 *
 * Solo usa Java estándar (sin Android), para poder probarlo desde el computador.
 */
class TuyaLocal(
    private val ip: String,
    private val localKey: String,
    private val port: Int = 6668,
    private val timeoutMs: Int = 5_000,
) : Closeable {
    private val realKey = localKey.toByteArray(Charsets.UTF_8)
    private var sessionKey: ByteArray = realKey
    private var seq = 1
    private var socket: Socket? = null
    private lateinit var input: DataInputStream
    private val random = SecureRandom()

    class Message(val cmd: Int, val payload: ByteArray) {
        val text: String get() = String(payload, Charsets.UTF_8)
    }

    fun connect(): TuyaLocal {
        val s = Socket()
        s.connect(InetSocketAddress(ip, port), timeoutMs)
        s.soTimeout = timeoutMs
        socket = s
        input = DataInputStream(s.getInputStream().buffered())
        negotiate()
        return this
    }

    /** Pide el estado: devuelve el JSON con "dps". */
    fun status(): String {
        send(DP_QUERY_NEW, "{}".toByteArray())
        return receiveJson { it.contains("\"dps\"") }
    }

    /** Cambia un dato (DP). [jsonValue] ya en formato JSON: true, 10, "\"charge_now\"". */
    fun set(dp: Int, jsonValue: String): String {
        val t = System.currentTimeMillis() / 1000
        val json = """{"protocol":5,"t":$t,"data":{"dps":{"$dp":$jsonValue}}}"""
        send(CONTROL_NEW, VERSION_HEADER + json.toByteArray())
        return runCatching { receiveJson { it.contains("\"dps\"") } }.getOrDefault("")
    }

    /** Pide al equipo que envíe ahora ciertos datos (los "raw", como el voltaje, no vienen en status()). */
    fun requestUpdate(dps: List<Int>) = send(UPDATEDPS, """{"dpId":${dps.joinToString(",", "[", "]")}}""".toByteArray())

    /** Mantiene viva la conexión. */
    fun heartbeat() = send(HEART_BEAT, "{}".toByteArray())

    /** Envía un cambio sin esperar respuesta (para la conexión permanente, que lee todo en su propio ciclo). */
    fun setNoWait(dp: Int, jsonValue: String) {
        val t = System.currentTimeMillis() / 1000
        send(CONTROL_NEW, VERSION_HEADER + """{"protocol":5,"t":$t,"data":{"dps":{"$dp":$jsonValue}}}""".toByteArray())
    }

    /** Siguiente mensaje, o null si no llega nada en [ms]. */
    fun receiveOrNull(ms: Int): Message? {
        socket!!.soTimeout = ms
        return try { receive() } catch (_: java.net.SocketTimeoutException) { null } finally { socket!!.soTimeout = timeoutMs }
    }

    override fun close() { runCatching { socket?.close() } }

    // ------------------------------------------------------------ negociación de la clave de sesión

    private fun negotiate() {
        val localNonce = ByteArray(16).also { random.nextBytes(it) }
        sessionKey = realKey
        send(SESS_KEY_NEG_START, localNonce)
        val resp = receive()
        if (resp.cmd != SESS_KEY_NEG_RESP) throw IOException("negociación: respuesta inesperada ${resp.cmd}")
        val expected = hmac(realKey, localNonce)
        // La respuesta es nonce remoto (16) + HMAC del nonce local (32), a veces precedida de un código de 4 bytes
        val off = listOf(0, 4).firstOrNull { o ->
            resp.payload.size >= o + 48 && resp.payload.copyOfRange(o + 16, o + 48).contentEquals(expected)
        } ?: throw IOException("negociación: la clave local no coincide")
        val remoteNonce = resp.payload.copyOfRange(off, off + 16)
        send(SESS_KEY_NEG_FINISH, hmac(realKey, remoteNonce))

        val xor = ByteArray(16) { (localNonce[it].toInt() xor remoteNonce[it].toInt()).toByte() }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(realKey, "AES"), GCMParameterSpec(128, localNonce.copyOf(12)))
        sessionKey = c.doFinal(xor).copyOf(16)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    // ------------------------------------------------------------ envío y recepción

    private fun send(cmd: Int, payload: ByteArray) {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val length = 12 + payload.size + 16
        val header = ByteBuffer.allocate(18).putInt(PREFIX).putShort(0).putInt(seq++).putInt(cmd).putInt(length).array()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(128, iv))
        c.updateAAD(header, 4, 14)
        val ctTag = c.doFinal(payload)
        val out = ByteBuffer.allocate(18 + 12 + ctTag.size + 4).put(header).put(iv).put(ctTag).putInt(SUFFIX).array()
        socket!!.getOutputStream().apply { write(out); flush() }
    }

    fun receive(): Message {
        // Buscar el prefijo 00006699
        var window = 0
        while (window != PREFIX) window = (window shl 8) or (input.readUnsignedByte())
        val rest = ByteArray(14).also { input.readFully(it) }
        val bb = ByteBuffer.wrap(rest)
        bb.short; bb.int
        val cmd = bb.int
        val length = bb.int
        if (length !in 28..100_000) throw IOException("largo inválido $length")
        val body = ByteArray(length).also { input.readFully(it) }
        input.readInt() // sufijo
        val iv = body.copyOfRange(0, 12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(128, iv))
        c.updateAAD(rest, 0, 14)
        var p = c.doFinal(body, 12, length - 12)
        // Código de retorno de 4 bytes antes del JSON
        if (p.size >= 5 && p[0] != '{'.code.toByte() && p[4] == '{'.code.toByte()) p = p.copyOfRange(4, p.size)
        // Encabezado de versión "3.5" + 12 bytes
        if (p.size >= 15 && p[0] == '3'.code.toByte() && p[1] == '.'.code.toByte()) p = p.copyOfRange(15, p.size)
        return Message(cmd, p)
    }

    /** Lee mensajes hasta encontrar un JSON que cumpla [accept] (los demás, como acuses vacíos, se descartan). */
    private fun receiveJson(accept: (String) -> Boolean): String {
        repeat(5) {
            val m = receive()
            val t = m.text.trim()
            if (t.startsWith("{") && accept(t)) return t
        }
        throw IOException("sin respuesta con datos")
    }

    companion object {
        const val PREFIX = 0x00006699
        const val SUFFIX = 0x00009966
        const val SESS_KEY_NEG_START = 3
        const val SESS_KEY_NEG_RESP = 4
        const val SESS_KEY_NEG_FINISH = 5
        const val CONTROL_NEW = 0x0d
        const val DP_QUERY_NEW = 0x10
        const val HEART_BEAT = 0x09
        const val UPDATEDPS = 0x12
        private val VERSION_HEADER = "3.5".toByteArray() + ByteArray(12)
    }
}
