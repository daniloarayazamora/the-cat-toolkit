package cl.faith.thecat.toolkit

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Location
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Fotos de lugares (botón flotante 📷, [FotoBoton]): JPEG 1:1 en la galería del teléfono, carpeta Imágenes/Lugares
 * (aparecen en Google Fotos y NO se borran al desinstalar la app). Las coordenadas van dentro de la foto (EXIF, con
 * el link de Maps en la descripción) y además en un índice de la app (files/fotos.json) para leerlas rápido.
 * Si la app se reinstala, el índice se pierde y las coordenadas se vuelven a leer del EXIF (pide permiso de fotos).
 */
object Photos {
    const val FOLDER = "Pictures/Lugares"

    data class Photo(val uri: Uri, val name: String, val tMs: Long, val lat: Double?, val lon: Double?, val accuracy: Float?) {
        val mapsUrl get() = if (lat != null && lon != null) Places.pointUrl(lat, lon) else null
    }

    private fun indexFile(c: Context) = File(c.filesDir, "fotos.json")

    private fun index(c: Context): Map<String, JSONObject> = runCatching {
        val a = JSONArray(indexFile(c).readText())
        (0 until a.length()).map { a.getJSONObject(it) }.associateBy { it.getString("nombre") }
    }.getOrDefault(emptyMap())

    @Synchronized private fun saveIndex(c: Context, m: Map<String, JSONObject>) =
        indexFile(c).writeText(JSONArray().apply { m.values.forEach { put(it) } }.toString())

    /** Guarda la foto en la galería con las coordenadas; devuelve su nombre. */
    fun save(c: Context, bmp: Bitmap, tMs: Long, loc: Location?): String {
        val name = "lugar_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(tMs)) + ".jpg"
        // 1) JPEG con EXIF en un archivo temporal
        val tmp = File(c.cacheDir, name)
        tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        runCatching {
            val e = ExifInterface(tmp.path)
            e.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(tMs)))
            if (loc != null) {
                e.setAttribute(ExifInterface.TAG_GPS_LATITUDE, dms(loc.latitude))
                e.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, if (loc.latitude < 0) "S" else "N")
                e.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, dms(loc.longitude))
                e.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, if (loc.longitude < 0) "W" else "E")
                e.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, Places.pointUrl(loc.latitude, loc.longitude))
            }
            e.saveAttributes()
        }
        // 2) A la galería (Imágenes/Lugares)
        if (Build.VERSION.SDK_INT >= 29) {
            val r = c.contentResolver
            val v = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, FOLDER)
                put(MediaStore.Images.Media.DATE_TAKEN, tMs)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = r.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v)
                ?: error("la galería no aceptó la foto")
            r.openOutputStream(uri)!!.use { out -> tmp.inputStream().use { it.copyTo(out) } }
            r.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } else {
            tmp.copyTo(File(c.getExternalFilesDir("fotos"), name), overwrite = true)
        }
        tmp.delete()
        // 3) Índice de la app
        val j = JSONObject().put("nombre", name).put("t", tMs)
        if (loc != null) {
            j.put("lat", loc.latitude).put("lon", loc.longitude)
            if (loc.hasAccuracy()) j.put("precision_m", loc.accuracy.toDouble())
        }
        saveIndex(c, index(c) + (name to j))
        return name
    }

    /** Fotos de Imágenes/Lugares, la más nueva primero. */
    fun all(c: Context): List<Photo> {
        val idx = index(c)
        if (Build.VERSION.SDK_INT < 29) {
            return (c.getExternalFilesDir("fotos")?.listFiles()?.toList() ?: emptyList())
                .map { f -> fromIndex(Uri.fromFile(f), f.name, f.lastModified(), idx[f.name]) }.sortedByDescending { it.tMs }
        }
        val out = ArrayList<Photo>()
        val col = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        runCatching {
            c.contentResolver.query(col,
                arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.DATE_TAKEN),
                "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?", arrayOf("$FOLDER%"),
                "${MediaStore.Images.Media.DATE_TAKEN} DESC")?.use { cur ->
                while (cur.moveToNext()) {
                    val uri = ContentUris.withAppendedId(col, cur.getLong(0))
                    out += fromIndex(uri, cur.getString(1), cur.getLong(2), idx[cur.getString(1)])
                }
            }
        }
        return out
    }

    private fun fromIndex(uri: Uri, name: String, t: Long, j: JSONObject?): Photo {
        fun d(k: String) = j?.optDouble(k)?.takeIf { !it.isNaN() }
        return Photo(uri, name, j?.optLong("t") ?: t, d("lat"), d("lon"), d("precision_m")?.toFloat())
    }

    /** Coordenadas leídas de la foto (si no están en el índice, p. ej. tras reinstalar). Las guarda en el índice. */
    fun coordsFromExif(c: Context, p: Photo): Photo {
        if (p.lat != null) return p
        val ll: DoubleArray = runCatching {
            val u: Uri = if (Build.VERSION.SDK_INT >= 29) runCatching { MediaStore.setRequireOriginal(p.uri) }.getOrDefault(p.uri) else p.uri
            c.contentResolver.openInputStream(u)!!.use { s ->
                val f = FloatArray(2)
                if (ExifInterface(s).getLatLong(f)) doubleArrayOf(f[0].toDouble(), f[1].toDouble()) else null
            }
        }.getOrNull() ?: return p
        val q = p.copy(lat = ll[0], lon = ll[1])
        saveIndex(c, index(c) + (p.name to JSONObject().put("nombre", p.name).put("t", p.tMs).put("lat", ll[0]).put("lon", ll[1])))
        return q
    }

    fun bitmap(c: Context, uri: Uri, maxSide: Int): Bitmap? = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        c.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, o) }
        var s = 1; while (o.outWidth / (s * 2) >= maxSide) s *= 2
        c.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s }) }
    }.getOrNull()

    /** Borra de la galería. false si Android no lo permite (foto de una instalación anterior). */
    fun delete(c: Context, p: Photo): Boolean {
        val ok = runCatching {
            if (p.uri.scheme == "file") File(p.uri.path!!).delete() else c.contentResolver.delete(p.uri, null, null) > 0
        }.getOrDefault(false)
        if (ok) saveIndex(c, index(c) - p.name)
        return ok
    }

    /** Grados en el formato racional de EXIF: "33/1,2/1,5964/100". */
    fun dms(v: Double): String {
        val a = abs(v); val d = a.toInt(); val mf = (a - d) * 60; val m = mf.toInt()
        val s = Math.round((mf - m) * 60 * 100)
        return "$d/1,$m/1,$s/100"
    }
}
