package cl.faith.thecat.autoinfo

import android.content.pm.PackageManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.hardware.CarHardwareManager
import androidx.car.app.hardware.common.CarUnit
import androidx.car.app.hardware.common.CarValue
import androidx.car.app.hardware.common.OnCarDataAvailableListener
import androidx.car.app.hardware.info.CarInfo
import androidx.car.app.hardware.info.EnergyLevel
import androidx.car.app.hardware.info.Mileage
import androidx.car.app.hardware.info.Speed
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.Locale

class CarInfoScreen(carContext: CarContext) : Screen(carContext), DefaultLifecycleObserver {

    private val executor = ContextCompat.getMainExecutor(carContext)
    private val carInfo: CarInfo by lazy {
        carContext.getCarService(CarHardwareManager::class.java).carInfo
    }

    // Últimos datos recibidos (null = aún no llegan)
    private var energy: EnergyLevel? = null
    private var speed: Speed? = null
    private var mileage: Mileage? = null

    // Error al suscribirse (p. ej. permiso denegado); null = suscrito correctamente
    private var energyError: String? = null
    private var speedError: String? = null
    private var mileageError: String? = null

    private var permissionsRequested = false

    private val energyListener = OnCarDataAvailableListener<EnergyLevel> { energy = it; invalidate() }
    private val speedListener = OnCarDataAvailableListener<Speed> { speed = it; invalidate() }
    private val mileageListener = OnCarDataAvailableListener<Mileage> { mileage = it; invalidate() }

    init {
        lifecycle.addObserver(this)
    }

    override fun onStart(owner: LifecycleOwner) {
        val missing = PERMISSIONS.filter {
            ContextCompat.checkSelfPermission(carContext, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty() && !permissionsRequested) {
            permissionsRequested = true
            carContext.requestPermissions(missing) { _, _ -> subscribe() }
        } else {
            subscribe()
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        runCatching { carInfo.removeEnergyLevelListener(energyListener) }
        runCatching { carInfo.removeSpeedListener(speedListener) }
        runCatching { carInfo.removeMileageListener(mileageListener) }
    }

    private fun subscribe() {
        energyError = trySubscribe { carInfo.addEnergyLevelListener(executor, energyListener) }
        speedError = trySubscribe { carInfo.addSpeedListener(executor, speedListener) }
        mileageError = trySubscribe { carInfo.addMileageListener(executor, mileageListener) }
        invalidate()
    }

    /** Devuelve null si la suscripción funcionó, o un mensaje explicando por qué no. */
    private inline fun trySubscribe(block: () -> Unit): String? = try {
        block(); null
    } catch (e: SecurityException) {
        "No disponible: permiso denegado"
    } catch (e: Exception) {
        "No disponible: ${e.javaClass.simpleName}"
    }

    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
            .addItem(energyRow())
            .addItem(rangeRow())
            .addItem(speedRow())
            .addItem(odometerRow())
            .build()

        return ListTemplate.Builder()
            .setTitle("Datos del vehículo")
            .setHeaderAction(Action.APP_ICON)
            .setSingleList(list)
            .build()
    }

    // ---------- Filas ----------

    private fun energyRow(): Row {
        val title = "Nivel de energía"
        energyError?.let { return row(title, it) }
        val e = energy ?: return row(title, WAITING)
        val low = if (e.energyIsLow.status == CarValue.STATUS_SUCCESS && e.energyIsLow.value == true) " (bajo)" else ""
        return row(
            title,
            "Batería: " + e.batteryPercent.describe { "%.0f %%".fmt(it) + low },
            "Combustible: " + e.fuelPercent.describe { "%.0f %%".fmt(it) + low },
        )
    }

    private fun rangeRow(): Row {
        val title = "Autonomía"
        energyError?.let { return row(title, it) }
        val e = energy ?: return row(title, WAITING)
        return row(title, e.rangeRemainingMeters.describe { formatDistance(it, e.distanceDisplayUnit) })
    }

    private fun speedRow(): Row {
        val title = "Velocidad"
        speedError?.let { return row(title, it) }
        val s = speed ?: return row(title, WAITING)
        // Preferimos la velocidad "de tablero"; si no existe, la velocidad bruta.
        val value = if (s.displaySpeedMetersPerSecond.status == CarValue.STATUS_SUCCESS) {
            s.displaySpeedMetersPerSecond
        } else {
            s.rawSpeedMetersPerSecond
        }
        return row(title, value.describe { formatSpeed(it, s.speedDisplayUnit) })
    }

    private fun odometerRow(): Row {
        val title = "Odómetro"
        mileageError?.let { return row(title, it) }
        val m = mileage ?: return row(title, WAITING)
        return row(title, m.odometerMeters.describe { formatDistance(it, m.distanceDisplayUnit) })
    }

    private fun row(title: String, vararg lines: String): Row =
        Row.Builder().setTitle(title).apply { lines.forEach { addText(it) } }.build()

    // ---------- Formato ----------

    /** Convierte un CarValue en texto, indicando claramente cuando no está disponible. */
    private fun <T> CarValue<T>.describe(format: (T) -> String): String {
        val v = value
        return when (status) {
            CarValue.STATUS_SUCCESS -> if (v != null) format(v) else "No disponible: sin valor"
            CarValue.STATUS_UNIMPLEMENTED -> "No disponible: el vehículo no lo soporta"
            CarValue.STATUS_UNAVAILABLE -> "No disponible en este momento"
            else -> "No disponible: estado desconocido"
        }
    }

    private fun formatDistance(meters: Float, unit: CarValue<Int>): String =
        when (unit.successValue()) {
            CarUnit.MILE -> "%.1f mi".fmt(meters / 1609.344f)
            CarUnit.METER -> "%.0f m".fmt(meters)
            else -> "%.1f km".fmt(meters / 1000f)
        }

    private fun formatSpeed(mps: Float, unit: CarValue<Int>): String =
        when (unit.successValue()) {
            CarUnit.MILES_PER_HOUR -> "%.0f mph".fmt(mps * 2.236936f)
            CarUnit.METERS_PER_SEC -> "%.1f m/s".fmt(mps)
            else -> "%.0f km/h".fmt(mps * 3.6f)
        }

    private fun <T> CarValue<T>.successValue(): T? =
        if (status == CarValue.STATUS_SUCCESS) value else null

    private fun String.fmt(vararg args: Any): String = String.format(Locale.getDefault(), this, *args)

    companion object {
        private const val WAITING = "Esperando datos…"
        private val PERMISSIONS = listOf(
            "com.google.android.gms.permission.CAR_FUEL",
            "com.google.android.gms.permission.CAR_SPEED",
            "com.google.android.gms.permission.CAR_MILEAGE",
        )
    }
}
