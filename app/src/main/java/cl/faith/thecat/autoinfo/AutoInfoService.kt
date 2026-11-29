package cl.faith.thecat.autoinfo

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator

class AutoInfoService : CarAppService() {

    // Solo para desarrollo: acepta cualquier host (DHU incluido).
    // En producción usar una lista de hosts permitidos.
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreateSession(): Session = object : Session() {
        override fun onCreateScreen(intent: Intent): Screen = CarInfoScreen(carContext)
    }
}
