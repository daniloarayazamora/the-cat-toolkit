plugins {
    id("com.android.application")
}

android {
    namespace = "cl.faith.thecat.autoinfo"
    compileSdk = 37

    defaultConfig {
        applicationId = "cl.faith.thecat.autoinfo"
        minSdk = 23
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.car.app:app:1.4.0")
    // Implementación de CarHardwareManager para Android Auto (proyectado desde el teléfono)
    implementation("androidx.car.app:app-projected:1.4.0")
}
