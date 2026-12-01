package cl.faith.thecat.ayudante

/** Un teclado + mouse que manda reportes HID al otro teléfono (Bluetooth clásico o BLE). */
interface Input {
    fun mouse(buttons: Int, dx: Int, dy: Int, wheel: Int): Boolean
    fun keyboard(mod: Int, code: Int): Boolean
}

/** Acciones de alto nivel sobre cualquier Input: mover en pasos, clic, rueda, teclas y texto. */
class Actions(private val i: Input) {
    private fun pause(ms: Long) = Thread.sleep(ms)

    /** Mueve en pasos chicos y lentos (el sistema acelera menos los movimientos lentos). */
    fun move(dx: Int, dy: Int, step: Int = 20) {
        var x = dx; var y = dy
        while (x != 0 || y != 0) {
            val sx = x.coerceIn(-step, step); val sy = y.coerceIn(-step, step)
            if (!i.mouse(0, sx, sy, 0)) return
            x -= sx; y -= sy; pause(12)
        }
    }
    fun click(button: Int = 1) { i.mouse(button, 0, 0, 0); pause(60); i.mouse(0, 0, 0, 0) }
    fun scroll(n: Int) = repeat(kotlin.math.abs(n)) { i.mouse(0, 0, 0, if (n > 0) 1 else -1); pause(40) }
    /** Arrastrar con el botón apretado (para deslizar). */
    fun drag(dx: Int, dy: Int) {
        i.mouse(1, 0, 0, 0); pause(80)
        var x = dx; var y = dy
        while (x != 0 || y != 0) {
            val sx = x.coerceIn(-10, 10); val sy = y.coerceIn(-10, 10)
            i.mouse(1, sx, sy, 0); x -= sx; y -= sy; pause(12)
        }
        pause(80); i.mouse(0, 0, 0, 0)
    }

    /** Tecla por código HID (0x28 Enter, 0x29 Esc, 0x2B Tab, 0x4F→ 0x50← 0x51↓ 0x52↑) con modificadores. */
    fun key(code: Int, mod: Int = 0) { i.keyboard(mod, code); pause(40); i.keyboard(0, 0); pause(40) }
    fun type(text: String) = text.forEach { c -> keyFor(c)?.let { (code, shift) -> key(code, if (shift) 0x02 else 0) } }

    private fun keyFor(c: Char): Pair<Int, Boolean>? = when (c) {
        in 'a'..'z' -> 0x04 + (c - 'a') to false
        in 'A'..'Z' -> 0x04 + (c - 'A') to true
        in '1'..'9' -> 0x1E + (c - '1') to false
        '0' -> 0x27 to false
        ' ' -> 0x2C to false
        '.' -> 0x37 to false; ',' -> 0x36 to false; '-' -> 0x2D to false; '/' -> 0x38 to false
        ':' -> 0x33 to true; '_' -> 0x2D to true; '@' -> 0x1F to true
        else -> null
    }
}
