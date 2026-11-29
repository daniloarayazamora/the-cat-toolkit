package cl.faith.thecat.minicat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

class ShareCryptoTest {
    private val k1 = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private val k2 = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 1).toByte() })
    private val plain = """{"soc":63.5,"cargando":true,"hora":1800000000000}"""

    @Test fun idaYVuelta() {
        ShareCrypto.keyB64 = k1
        val enc = ShareCrypto.encrypt(plain)
        assertFalse(enc.contains("63.5"))   // el % no se ve en el archivo
        assertEquals(plain, ShareCrypto.decrypt(enc))
    }

    @Test fun otraClaveNoLee() {
        ShareCrypto.keyB64 = k1
        val enc = ShareCrypto.encrypt(plain)
        ShareCrypto.keyB64 = k2
        assertThrows(javax.crypto.AEADBadTagException::class.java) { ShareCrypto.decrypt(enc) }
    }

    @Test fun archivoModificadoNoLee() {
        ShareCrypto.keyB64 = k1
        val j = org.json.JSONObject(ShareCrypto.encrypt(plain))
        val d = Base64.getDecoder().decode(j.getString("datos")); d[3] = (d[3].toInt() xor 1).toByte()
        j.put("datos", Base64.getEncoder().encodeToString(d))
        assertThrows(javax.crypto.AEADBadTagException::class.java) { ShareCrypto.decrypt(j.toString()) }
    }
}
