package cl.faith.thecat.toolkit

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Prueba contra el cargador REAL de la red (solo lee el estado). Se omite si no está la configuración. */
class TuyaLocalTest {
    @Test fun readsRealCharger() {
        val f = File(System.getProperty("user.home"), "autoinfo/cargador/devices.json")
        assumeTrue(f.exists())
        val txt = f.readText()
        fun field(n: String) = Regex("\"$n\"\\s*:\\s*\"([^\"]+)\"").find(txt)!!.groupValues[1]
        TuyaLocal(field("ip"), field("key")).use { t ->
            val st = t.connect().status()
            println("Estado del cargador: $st")
            assertTrue(st.contains("\"dps\""))
        }
    }
}
