package cl.faith.thecat.toolkit

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

class DashAimRefTest {
    /** Cámara fijada sobre el volante (27-nov, de noche): no debe pedir correcciones. */
    @Test fun fixedAboveWheelNeedsNoTips() {
        val src = ImageIO.read(File("../videos_tablero/camara_volante_ref.jpg"))
        val w = 200; val h = src.height * w / src.width
        val img = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
        img.createGraphics().apply { drawImage(src.getScaledInstance(w, h, java.awt.Image.SCALE_AREA_AVERAGING), 0, 0, null); dispose() }
        val r = DashAim.analyze(img.getRGB(0, 0, w, h, null, 0, w), w, h)
        val a = DashAim.advise(r, true, r.sharpness, mutableSetOf())
        println("REF found=${r.found} " + DashAim.summary(a) + "\n" + a.tips.joinToString("\n") + "\n" + DashAim.table(a, r.sharpness))
        assertTrue(a.tips.toString(), r.found && a.ok)
    }
}
