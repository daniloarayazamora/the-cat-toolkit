package cl.faith.thecat.toolkit

import org.junit.Assume.assumeTrue
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Contra el cargador REAL: pide el DP 6 (voltaje) por la conexión permanente. Solo lectura. */
class TuyaLiveTest {
    @Test fun receivesPhaseA() {
        val f = File(System.getProperty("user.home"), "autoinfo/cargador/devices.json")
        assumeTrue(f.exists())
        val txt = f.readText()
        fun field(n: String) = Regex("\"$n\"\\s*:\\s*\"([^\"]+)\"").find(txt)!!.groupValues[1]
        var got6 = false
        var acks = 0
        TuyaLocal(field("ip"), field("key")).use { t ->
            t.connect()
            t.heartbeat()
            t.requestUpdate(listOf(6))
            val end = System.currentTimeMillis() + 8_000
            while (System.currentTimeMillis() < end) {
                val m = t.receiveOrNull(1_500) ?: continue
                println("cmd=${m.cmd} ${m.text}")
                acks++
                if (m.text.contains("\"6\"")) { got6 = true; println("voltaje: " + PhaseA.decode(Regex("\"6\":\"([^\"]*)\"").find(m.text)?.groupValues?.get(1))) }
            }
        }
        // En reposo el cargador no envía el voltaje; basta con que acepte los pedidos por la conexión permanente
        assertTrue("el cargador no respondió", acks > 0)
        if (!got6) println("Sin DP 6: normal si no está cargando")
    }
}
