package cl.faith.thecat.toolkit

/** Voltaje, corriente y potencia reales del cargador (DP 6 "phase_a": 2 bytes V×10, 3 bytes mA, 3 bytes W). */
data class PhaseA(val volts: Double, val amps: Double, val watts: Int) {
    companion object {
        fun decode(base64: String?): PhaseA? {
            if (base64.isNullOrEmpty()) return null
            val b = runCatching { java.util.Base64.getDecoder().decode(base64) }.getOrNull() ?: return null
            if (b.size < 8) return null
            fun u(i: Int) = b[i].toInt() and 0xFF
            val v = (u(0) shl 8 or u(1)) / 10.0
            val ma = u(2) shl 16 or (u(3) shl 8) or u(4)
            val w = u(5) shl 16 or (u(6) shl 8) or u(7)
            return PhaseA(v, ma / 1000.0, w)
        }
    }
}
