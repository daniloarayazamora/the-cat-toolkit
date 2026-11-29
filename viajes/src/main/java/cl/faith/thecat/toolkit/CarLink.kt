package cl.faith.thecat.toolkit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executors

/**
 * Sabe si el teléfono está conectado a Android Auto (con cable o inalámbrico), igual que
 * androidx.car.app.connection.CarConnection pero sin la librería: Android Auto publica el estado en el proveedor
 * "androidx.car.app.connection" y avisa los cambios con un broadcast. Requiere el <queries> del manifiesto.
 */
object CarLink {
    private const val TAG = "CarLink"
    private const val AUTHORITY = "androidx.car.app.connection"
    private const val ACTION = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"
    private const val COLUMN = "CarConnectionState"
    private val uri: Uri = Uri.Builder().scheme("content").authority(AUTHORITY).build()
    private val worker = Executors.newSingleThreadExecutor()

    /** true conectado, false desconectado, null aún no se sabe. */
    @Volatile var connected: Boolean? = null; private set
    private var receiver: BroadcastReceiver? = null
    @Volatile private var warned = false

    /** [onChange] se llama (en un hilo de fondo) cuando cambia la conexión: true al conectar, false al desconectar. */
    fun watch(c: Context, onChange: (Boolean) -> Unit) {
        val app = c.applicationContext
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, i: Intent) { query(app, onChange) }
        }
        val f = IntentFilter(ACTION)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(r, f, Context.RECEIVER_EXPORTED)
        else app.registerReceiver(r, f)
        receiver = r
        query(app, onChange)
        // Respaldo: si el aviso de Android Auto no llega, revisar igual cada 20 s
        val h = Handler(Looper.getMainLooper())
        h.post(object : Runnable { override fun run() { query(app, onChange); h.postDelayed(this, 20_000) } })
        Events.add("Android Auto: vigilando")
    }

    private fun query(app: Context, onChange: (Boolean) -> Unit) = worker.execute {
        val type = runCatching {
            val cur = app.contentResolver.query(uri, arrayOf(COLUMN), null, null, null)
            if (cur == null) { if (!warned) { warned = true; Events.add("Android Auto: no responde (¿no instalado o sin permiso?)") }; 0 }
            else cur.use {
                val col = it.getColumnIndex(COLUMN)
                if (col >= 0 && it.moveToNext()) it.getInt(col) else 0
            }
        }.getOrElse { if (!warned) { warned = true; Events.add("Android Auto: error al consultar: ${it.message}") }; 0 }
        val now = type != 0
        val was = connected
        connected = now
        if (was != now) {
            Log.i(TAG, "Android Auto: ${if (now) "conectado" else "desconectado"} (tipo $type)")
            Events.add("Android Auto: ${if (now) "conectado" else "desconectado"} (tipo $type)")
            onChange(now)
        }
    }
}
