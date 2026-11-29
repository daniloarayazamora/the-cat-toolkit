import java.util.Properties

plugins {
    id("com.android.application")
}

// Clave de Iternio y token del auto para enviar a ABRP: en local.properties (privado, fuera del código)
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.reader()?.use { load(it) }
}
// -Plimpio: compilación como la de otra persona (sin datos de local.properties, paquete aparte) para probar el asistente
val limpio = project.hasProperty("limpio")
fun localProp(k: String) = "\"" + (if (limpio) "" else localProps.getProperty(k) ?: "") + "\""

android {
    namespace = "cl.faith.thecat.toolkit"
    compileSdk = 37

    defaultConfig {
        applicationId = "cl.faith.thecat.toolkit"
        if (limpio) applicationIdSuffix = ".prueba"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "SHARE_KEY", localProp("minicat.shareKey"))   // cifrado del % compartido
        buildConfigField("String", "ABRP_API_KEY", localProp("abrp.apiKey"))
        buildConfigField("String", "ABRP_TOKEN", localProp("abrp.token"))
        buildConfigField("String", "JACCAM_PASS", localProp("jaccam.pass"))   // Wi-Fi propio de la cámara
        buildConfigField("String", "HOME_SEED", localProp("home.latlon"))     // "lat,lon" de la casa (opcional)
        // Valores iniciales del asistente (opcionales): si están, la app parte configurada
        buildConfigField("String", "CHARGER_IP", localProp("charger.ip"))
        buildConfigField("String", "CHARGER_KEY", localProp("charger.key"))
        buildConfigField("String", "CHARGER_ID", localProp("charger.id"))
        ndk { abiFilters += "arm64-v8a" }   // solo el Moto: el lector de texto pesa mucho por arquitectura
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Leer el % del tablero con la cámara del Moto (panel de llegada)
    val camerax = "1.4.2"
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.activity:activity:1.9.3")
    // Lector de texto de Google Play services (el modelo lo descarga el teléfono: la app queda chica)
    implementation("com.google.android.gms:play-services-mlkit-text-recognition:19.0.1")
    // Conectar con Google (Drive: planilla y respaldos)
    implementation("com.google.android.gms:play-services-auth:21.3.0")
    // Código QR para vincular Mini Cat
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")   // org.json real en las pruebas (Android solo trae una versión vacía)
}

tasks.withType<Test> { testLogging { showStandardStreams = true } }
