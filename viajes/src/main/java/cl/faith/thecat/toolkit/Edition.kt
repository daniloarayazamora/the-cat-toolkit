package cl.faith.thecat.toolkit

/**
 * Edición de la app. "amigos" (Viajes EV): solo viajes y uso de batería, empezando y terminando cada viaje con una
 * lectura del tablero; sin cargador, cargas, boletas, Mini Cat, ABRP, odómetro ni datos del dueño.
 */
object Edition {
    val amigos: Boolean get() = BuildConfig.FLAVOR == "amigos"
}
