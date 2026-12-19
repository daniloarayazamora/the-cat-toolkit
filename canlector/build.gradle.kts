plugins {
    id("com.android.application")
}

// The Cat CAN (18-dic, pedido del usuario): lee las tramas de la sonda CAN (XIAO + SN65HVD230, Bluetooth "JAC-CAN") y las
// graba con el GPS para descifrarlas en el PC. Sin dependencias.
android {
    namespace = "cl.faith.thecat.can"
    compileSdk = 37

    defaultConfig {
        applicationId = "cl.faith.thecat.can"
        minSdk = 30
        targetSdk = 36          // con 37, Android 17 pide un permiso extra para la red local
        versionCode = 3
        versionName = "1.2"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
