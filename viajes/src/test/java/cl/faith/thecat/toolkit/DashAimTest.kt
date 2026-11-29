package cl.faith.thecat.toolkit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

class DashAimTest {
    private fun load(path: String, width: Int = 200): Triple<IntArray, Int, Int> {
        val src = ImageIO.read(File(path))
        val h = src.height * width / src.width
        val img = java.awt.image.BufferedImage(width, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
        img.createGraphics().apply { drawImage(src.getScaledInstance(width, h, java.awt.Image.SCALE_AREA_AVERAGING), 0, 0, null); dispose() }
        return Triple(img.getRGB(0, 0, width, h, null, 0, width), width, h)
    }

    private val base = "../videos_tablero/"

    @Test fun findsScreenInChargingPhoto() {
        val (px, w, h) = load(base + "carga_apagado_48pct.jpg")
        val r = DashAim.analyze(px, w, h)
        println("carga: found=${r.found} cover=%.2f dx=%.2f dy=%.2f roll=%.1f side=%.2f vert=%.2f sat=%.3f sharp=%.0f %s".format(
            r.coverage, r.dx, r.dy, r.rollDeg, r.sideRatio, r.vertRatio, r.saturated, r.sharpness, r.tips))
        assertTrue(r.found)
        // En la foto la pantalla ocupa ~52 % del ancho, algo corrida y casi derecha
        assertTrue(r.coverage in 0.45..0.60)
        assertTrue(kotlin.math.abs(r.rollDeg) < 3)
        assertTrue(r.tips.any { it.startsWith("Acércala") })
    }

    @Test fun rotatedScreenGivesRollTip() {
        val (px, w, h) = load(base + "carga_apagado_48pct.jpg")
        // Girar la imagen 6° y volver a medir
        val src = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB).apply { setRGB(0, 0, w, h, px, 0, w) }
        val rot = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
        rot.createGraphics().apply { rotate(Math.toRadians(6.0), w / 2.0, h / 2.0); drawImage(src, 0, 0, null); dispose() }
        val r = DashAim.analyze(rot.getRGB(0, 0, w, h, null, 0, w), w, h)
        println("girada: roll=%.1f %s".format(r.rollDeg, r.tips))
        assertTrue(r.found)
        assertTrue(r.rollDeg in 4.0..8.0)
        assertTrue(r.tips.any { it.startsWith("Gírala") })
    }

    @Test fun videoFrames() {
        File(base + "cuadros_v1").listFiles()!!.sorted().filterIndexed { i, _ -> i % 4 == 0 }.forEach { f ->
            val (px, w, h) = load(f.path)
            val r = DashAim.analyze(px, w, h)
            println("${f.name}: found=${r.found} cover=%.2f roll=%.1f side=%.2f %s".format(r.coverage, r.rollDeg, r.sideRatio, r.tips))
        }
    }

    @Test fun darkFrameNotFound() {
        val px = IntArray(100 * 75) { 0x101010 }
        assertFalse(DashAim.analyze(px, 100, 75).found)
    }
}
