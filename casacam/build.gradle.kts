plugins {
    id("com.android.application")
}

// The Cat Casa: cámara de vigilancia del teléfono de la casa (Moto G8 Power, Android 11 sin Google). Sin dependencias.
android {
    namespace = "cl.faith.thecat.casacam"
    compileSdk = 37

    defaultConfig {
        applicationId = "cl.faith.thecat.casacam"
        minSdk = 30
        targetSdk = 30          // el teléfono tiene Android 11; sin las restricciones de servicios de Android 12+
        versionCode = 8
        versionName = "2.6"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
