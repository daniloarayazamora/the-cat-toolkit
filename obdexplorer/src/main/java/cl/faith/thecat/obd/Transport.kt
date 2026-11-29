package cl.faith.thecat.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import kotlin.concurrent.thread

/** Canal de bytes bidireccional con el adaptador ELM327. */
interface Transport {
    /** Bytes recibidos del adaptador. Se cierra si la conexión se pierde. */
    val incoming: Channel<ByteArray>
    suspend fun write(bytes: ByteArray)
    fun close()
    fun drain() {
        while (incoming.tryReceive().isSuccess) { /* descartar */ }
    }
}

// ---------------------------------------------------------------- Bluetooth clásico (SPP)

@SuppressLint("MissingPermission")
class ClassicTransport private constructor(private val socket: BluetoothSocket) : Transport {

    override val incoming = Channel<ByteArray>(Channel.UNLIMITED)
    private val out = socket.outputStream

    init {
        thread(name = "elm-reader", isDaemon = true) {
            val input = socket.inputStream
            val buf = ByteArray(1024)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    incoming.trySend(buf.copyOf(n))
                }
            } catch (_: IOException) {
            }
            incoming.close()
        }
    }

    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        out.write(bytes)
        out.flush()
    }

    override fun close() {
        runCatching { socket.close() }
    }

    companion object {
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        suspend fun connect(
            adapter: BluetoothAdapter,
            device: BluetoothDevice,
            log: (String) -> Unit,
        ): ClassicTransport = withContext(Dispatchers.IO) {
            adapter.cancelDiscovery()
            val attempts: List<Pair<String, () -> BluetoothSocket>> = listOf(
                "seguro" to { device.createRfcommSocketToServiceRecord(SPP) },
                "inseguro" to { device.createInsecureRfcommSocketToServiceRecord(SPP) },
                // Muchos clones ELM327 solo aceptan el canal 1 directo
                "canal 1" to {
                    device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                        .invoke(device, 1) as BluetoothSocket
                },
            )
            var last: Exception? = null
            for ((name, make) in attempts) {
                var socket: BluetoothSocket? = null
                try {
                    socket = make()
                    socket.connect()
                    log("Conectado por Bluetooth clásico (RFCOMM $name)")
                    return@withContext ClassicTransport(socket)
                } catch (e: Exception) {
                    runCatching { socket?.close() }
                    last = e
                    log("RFCOMM $name falló: ${e.message}")
                }
            }
            throw IOException("No se pudo conectar por Bluetooth clásico", last)
        }
    }
}

// ---------------------------------------------------------------- Bluetooth LE

@SuppressLint("MissingPermission")
class BleTransport private constructor() : Transport {

    override val incoming = Channel<ByteArray>(Channel.UNLIMITED)

    private lateinit var gatt: BluetoothGatt
    private lateinit var writeChar: BluetoothGattCharacteristic
    private var writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT

    private val connected = CompletableDeferred<Unit>()
    private val discovered = CompletableDeferred<Unit>()
    private val descriptorWritten = CompletableDeferred<Unit>()
    @Volatile private var writeDone = CompletableDeferred<Unit>()
    private val writeMutex = Mutex()

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val e = IOException("BLE desconectado (status $status)")
                connected.completeExceptionally(e)
                discovered.completeExceptionally(e)
                incoming.close()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) discovered.complete(Unit)
            else discovered.completeExceptionally(IOException("Descubrimiento de servicios falló ($status)"))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            descriptorWritten.complete(Unit)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeDone.complete(Unit)
        }

        // Android 13+
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            incoming.trySend(value.copyOf())
        }

        // Android 12 o anterior
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                incoming.trySend(c.value.copyOf())
            }
        }
    }

    private suspend fun start(context: Context, device: BluetoothDevice, log: (String) -> Unit) {
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        withTimeout(15_000) { connected.await() }
        gatt.discoverServices()
        withTimeout(15_000) { discovered.await() }

        for (s in gatt.services) {
            log("  servicio ${s.uuid}")
            for (c in s.characteristics) log("    car. ${c.uuid} props=0x${c.properties.toString(16)}")
        }

        val (notifyChar, wChar) = pickCharacteristics()
            ?: throw IOException("No se encontró un servicio tipo puerto serie en este dispositivo BLE")
        writeChar = wChar
        writeType = if (wChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        log("Usando notificación ${notifyChar.uuid} / escritura ${wChar.uuid}")

        gatt.setCharacteristicNotification(notifyChar, true)
        val cccd = notifyChar.getDescriptor(CCCD)
        if (cccd != null) {
            val value = if (notifyChar.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeDescriptor(cccd, value)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = value
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            }
            withTimeoutOrNull(5_000) { descriptorWritten.await() }
        }
        log("Conectado por Bluetooth LE")
    }

    private fun pickCharacteristics(): Pair<BluetoothGattCharacteristic, BluetoothGattCharacteristic>? {
        val notifyMask = BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE
        val writeMask = BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        // Servicios estándar que nunca son el puerto serie
        val ignored = setOf("1800", "1801", "180a", "180f")
        val candidates = gatt.services.filter { s ->
            val short = s.uuid.toString().substring(4, 8).lowercase()
            !(s.uuid.toString().endsWith("-0000-1000-8000-00805f9b34fb") && short in ignored)
        }
        // Preferir servicios conocidos de adaptadores OBD (FFF0, FFE0, 18F0)
        val preferred = listOf("fff0", "ffe0", "18f0")
        val sorted = candidates.sortedBy { s ->
            val idx = preferred.indexOf(s.uuid.toString().substring(4, 8).lowercase())
            if (idx < 0) 99 else idx
        }
        for (s in sorted) {
            val n = s.characteristics.firstOrNull { it.properties and notifyMask != 0 } ?: continue
            val w = s.characteristics.firstOrNull { it.properties and writeMask != 0 } ?: continue
            return n to w
        }
        return null
    }

    override suspend fun write(bytes: ByteArray) = writeMutex.withLock {
        for (chunk in bytes.toList().chunked(20)) {
            writeDone = CompletableDeferred()
            val arr = chunk.toByteArray()
            if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeCharacteristic(writeChar, arr, writeType)
            } else {
                @Suppress("DEPRECATION")
                writeChar.writeType = writeType
                @Suppress("DEPRECATION")
                writeChar.value = arr
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(writeChar)
            }
            withTimeoutOrNull(2_000) { writeDone.await() }
        }
    }

    override fun close() {
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
    }

    companion object {
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        suspend fun connect(context: Context, device: BluetoothDevice, log: (String) -> Unit): BleTransport {
            val t = BleTransport()
            try {
                t.start(context, device, log)
            } catch (e: Exception) {
                t.close()
                throw e
            }
            return t
        }
    }
}
