package cl.faith.thecat.ayudante

import android.content.Context
import android.graphics.RectF

/**
 * Encuadre bloqueado del tablero (7-dic, pedido del usuario), compartido por el grabador y el modo prueba/verboso.
 * Antes el modo prueba buscaba el tablero de cero en cada foto (un reflejo o el volante y decía "no veo ninguna pantalla
 * encendida"), el grabador imponía cada 30 s una zona fija guardada, y los dos se peleaban la zona (cada cambio reinicia
 * la vista previa: luz y foco). Y la zona fija nunca se revisaba: el 6-dic apuntó 11 min al tapiz tras moverse el soporte.
 *
 * Ahora: al leer el tablero se bloquea esa zona (la exposición y el foco se ajustan solos dentro de ella) y todas las
 * fotos la usan. Solo se vuelve a buscar ante un cambio grande que no deje leer:
 *  - el teléfono se movió en el soporte (la gravedad promedio se aparta más de [MOVED_DEG] por más de 15 s), o
 *  - lleva [NO_READ_MS] sin leer nada con el bloqueo.
 * Mientras busca sigue usando la zona bloqueada: si la búsqueda encuentra otra y ahí se lee, se bloquea la nueva.
 */
object Encuadre {
    @Volatile var zona: RectF? = null; private set
    @Volatile private var lastReadAt = 0L
    @Volatile private var lockedAt = 0L
    private var lockGrav: FloatArray? = null
    private val grav = FloatArray(3)
    private var gravAt = 0L
    private var movedSince = 0L
    private const val MOVED_DEG = 6.0
    private const val NO_READ_MS = 45_000L
    private const val PARTIAL_MS = 120_000L
    @Volatile private var lastFullAt = System.currentTimeMillis()

    /** Se leyó la batería, el ODO o la autonomía (no solo la velocidad). */
    fun full() { lastFullAt = System.currentTimeMillis() }
    @Volatile private var log: ((String) -> Unit)? = null

    /** Al partir: la última zona buena (o la fijada a mano) como bloqueo inicial. */
    fun init(c: Context, log: (String) -> Unit) {
        this.log = log
        if (zona == null) Tablero.saved(c)?.let { zona = RectF(it); lockedAt = System.currentTimeMillis(); lastReadAt = lockedAt }
    }

    /** Muestra del acelerómetro (del grabador o del modo prueba): gravedad promedio de unos segundos. */
    @Synchronized fun gravity(x: Float, y: Float, z: Float) {
        val now = System.currentTimeMillis()
        val dt = if (gravAt == 0L) 1.0 else ((now - gravAt) / 3000.0).coerceIn(0.0, 1.0)   // constante de ~3 s
        gravAt = now
        grav[0] += ((x - grav[0]) * dt).toFloat(); grav[1] += ((y - grav[1]) * dt).toFloat(); grav[2] += ((z - grav[2]) * dt).toFloat()
        val ref = lockGrav ?: return
        if (angle(grav, ref) > MOVED_DEG) { if (movedSince == 0L) movedSince = now } else movedSince = 0L
    }

    private fun angle(a: FloatArray, b: FloatArray): Double {
        val na = kotlin.math.sqrt((a[0] * a[0] + a[1] * a[1] + a[2] * a[2]).toDouble())
        val nb = kotlin.math.sqrt((b[0] * b[0] + b[1] * b[1] + b[2] * b[2]).toDouble())
        if (na < 1 || nb < 1) return 0.0
        return Math.toDegrees(kotlin.math.acos(((a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / (na * nb)).coerceIn(-1.0, 1.0)))
    }

    /** Por qué hay que volver a buscar el tablero (null = el bloqueo sigue bueno). */
    fun suspect(): String? {
        if (zona == null) return "sin tablero bloqueado"
        val now = System.currentTimeMillis()
        if (movedSince > 0 && now - movedSince > 15_000) return "el teléfono se movió en el soporte"
        if (now - lastReadAt > NO_READ_MS) return "no leo el tablero " + hace()
        // 10-dic: lee algo (la velocidad) pero hace rato nada más: quizás el bloqueo no es el mejor; se busca alternando con él
        if (now - lastFullAt > PARTIAL_MS && now - lockedAt > PARTIAL_MS) return "leo solo partes del tablero"
        return null
    }

    /** El teléfono se movió en el soporte hace más de 15 s (la zona fijada a mano deja de valer). */
    fun movedInMount() = movedSince > 0 && System.currentTimeMillis() - movedSince > 15_000

    /** Zona fijada a mano que sigue valiendo (el teléfono no se ha movido en el soporte). */
    fun pin(c: Context): RectF? = Tablero.pinned(c)?.takeIf { !movedInMount() }

    /** [a] y [b] se superponen en más de un 30 % del menor. */
    fun overlaps(a: RectF, b: RectF): Boolean {
        val i = RectF(); if (!i.setIntersect(a, b)) return false
        return i.width() * i.height() > 0.3f * minOf(a.width() * a.height(), b.width() * b.height())
    }

    /**
     * Fijada a mano (orden "zona"): queda bloqueada al tiro, aunque haya otra. La referencia para saber si el teléfono se
     * movió es la del soporte en el auto ("grav_soporte"), no la de este momento: el 11-dic se fijó con el teléfono en el
     * escritorio, y en el auto creyó que se había movido y soltó la zona.
     */
    @Synchronized fun force(c: Context, r: RectF) {
        zona = RectF(r); lockedAt = System.currentTimeMillis(); lastReadAt = lockedAt; movedSince = 0L
        lockGrav = c.getSharedPreferences("camara", 0).getString("grav_soporte", null)?.split(',')?.mapNotNull { it.toFloatOrNull() }
            ?.takeIf { it.size == 3 }?.toFloatArray()
    }

    /** Se leyó el tablero con la zona [r]: queda bloqueada (si es otra, se cambia y se guarda). */
    @Synchronized fun read(c: Context, r: RectF) {
        val now = System.currentTimeMillis()
        // 11-dic: con zona fijada a mano y el teléfono quieto, lo leído en otra parte no cuenta (el 11-dic bloqueó la
        // pantalla del Moto, que también muestra "%" y "km", y antes la multimedia con Maps)
        val pin = pin(c)
        if (pin != null && !overlaps(pin, r)) return
        val cur = zona
        val other = cur == null || kotlin.math.abs(cur.centerX() - r.centerX()) > 0.03f || kotlin.math.abs(cur.centerY() - r.centerY()) > 0.03f ||
            r.width() < cur.width() * 0.7f || r.height() < cur.height() * 0.7f   // 10-dic: también al achicarse (ver Recorder.tighten)
        if (other) {
            if (!Tablero.plausible(r)) return
            zona = RectF(r); lockedAt = now
            // La zona fijada a mano solo se suelta si el teléfono se movió en el soporte (11-dic)
            if (Tablero.pinned(c) != null && movedInMount()) {
                Tablero.pin(c, null)
                (log ?: { s: String -> android.util.Log.i("Ayudante", s) }).invoke("encuadre: el teléfono se movió en el soporte, suelto la zona fijada")
            }
            Tablero.remember(c, r)
            log?.invoke("encuadre: tablero bloqueado en " + String.format(java.util.Locale.US, "%.3f,%.3f,%.3f,%.3f", r.left, r.top, r.right, r.bottom))
        }
        lastReadAt = now
        synchronized(this) { lockGrav = grav.copyOf().takeIf { gravAt > 0 } ?: lockGrav; movedSince = 0L }
    }

    /**
     * "hace N minutos" desde la última lectura, para decirlo en voz alta (7-dic, pedido del usuario: nunca en segundos;
     * sobre 5 minutos, solo "hace más de 5 minutos").
     */
    fun hace(): String {
        val min = sinceRead() / 60_000
        return when {
            min < 1 -> "hace menos de un minuto"
            min == 1L -> "hace un minuto"
            min <= 5 -> "hace $min minutos"
            else -> "hace más de 5 minutos"
        }
    }

    /** Hace cuánto se leyó con el bloqueo (para los avisos). */
    fun sinceRead() = System.currentTimeMillis() - lastReadAt
}
