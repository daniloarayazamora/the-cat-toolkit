plugins {
    id("com.android.application")
}

// Ayudante: herramienta de desarrollo para el Moto. Cámara con exposición manual y mouse/teclado/toque
// Bluetooth (perfil HID), ambos manejados por adb, para configurar otro teléfono cuya pantalla casi no se ve.
android {
    namespace = "cl.faith.thecat.ayudante"
    compileSdk = 37

    defaultConfig {
        applicationId = "cl.faith.thecat.ayudante"
        minSdk = 28   // BluetoothHidDevice existe desde Android 9
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
