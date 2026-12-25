import java.util.Properties

plugins {
    id("com.android.application")
}

// Datos del cargador (clave local Tuya) y enlace del % compartido: en local.properties (privado, fuera del código)
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.reader()?.use { load(it) }
}
fun localProp(k: String) = "\"" + (localProps.getProperty(k) ?: "") + "\""

android {
    namespace = "cl.faith.thecat.minicat"
    compileSdk = 37

    defaultConfig {
        applicationId = "cl.faith.thecat.minicat"
        minSdk = 26
        // 36: en Android 17 las apps que apuntan a 37 necesitan un permiso extra para la red local (el cargador)
        targetSdk = 36
        versionCode = 31
        versionName = "1.31"
        buildConfigField("String", "SHARE_KEY", localProp("minicat.shareKey"))   // cifrado del % compartido
        buildConfigField("String", "CHARGER_IP", localProp("charger.ip"))
        buildConfigField("String", "CHARGER_KEY", localProp("charger.key"))
        buildConfigField("String", "SHARED_ID", localProp("minicat.sharedId"))
        // Enlace de la APK en Drive (privada, compartida con los hijos): el aviso de versión nueva la abre
        buildConfigField("String", "APK_URL", localProps.getProperty("minicat.apkId")?.let { "\"https://drive.google.com/file/d/$it/view\"" } ?: "\"\"")
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Lector de QR de Google Play services (sin permiso de cámara: lo maneja el sistema) para vincular
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // Viajes en vehículo (reconocimiento de actividad + GPS) para estimar con cuánto llega el auto
    implementation("com.google.android.gms:play-services-location:21.3.0")
    // Leer la pantalla de la secadora con la cámara (25-dic)
    val camerax = "1.4.2"
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.activity:activity:1.9.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
