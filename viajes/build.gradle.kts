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

// Firebase (avisos del teléfono cámara del auto): proyecto en local.properties y cuenta de servicio en un JSON privado
fun firebaseSa(): Pair<String, String> {
    val path = localProps.getProperty("firebase.serviceAccount") ?: return "" to ""
    val f = File(path.replace("~", System.getProperty("user.home")))
    if (!f.exists()) return "" to ""
    @Suppress("UNCHECKED_CAST")
    val m = groovy.json.JsonSlurper().parse(f) as Map<String, Any>
    return (m["client_email"] as String) to (m["private_key"] as String).replace("\n", "\\n")
}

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
        buildConfigField("String", "OWNER_NAME", localProp("owner.name"))     // nombre del dueño (Origen de sus viajes)
        // Valores iniciales del asistente (opcionales): si están, la app parte configurada
        buildConfigField("String", "CHARGER_IP", localProp("charger.ip"))
        buildConfigField("String", "CHARGER_KEY", localProp("charger.key"))
        buildConfigField("String", "CHARGER_ID", localProp("charger.id"))
        val (saEmail, saKey) = if (limpio) "" to "" else firebaseSa()
        buildConfigField("String", "FCM_PROJECT", localProp("firebase.projectId"))
        buildConfigField("String", "FCM_API_KEY", localProp("firebase.apiKey"))
        buildConfigField("String", "FCM_SENDER", localProp("firebase.senderId"))
        buildConfigField("String", "FCM_APP_ID", localProp("firebase.appId.toolkit"))
        buildConfigField("String", "FCM_SA_EMAIL", "\"$saEmail\"")
        buildConfigField("String", "FCM_SA_KEY", "\"$saKey\"")
        ndk { abiFilters += "arm64-v8a" }   // solo el Moto: el lector de texto pesa mucho por arquitectura
        manifestPlaceholders["appLabel"] = "The Cat Toolkit"
    }

    // Dos ediciones del mismo código: la completa (tuya) y "amigos" (solo viajes y batería, sin carga ni datos personales)
    flavorDimensions += "edicion"
    productFlavors {
        create("completa") { dimension = "edicion" }
        create("amigos") {
            dimension = "edicion"
            applicationId = "cl.faith.thecat.viajes"
            versionNameSuffix = "-amigos"
            manifestPlaceholders["appLabel"] = "Viajes EV"
            // Nada de local.properties: ni claves, ni casa, ni cargador
            for (k in listOf("SHARE_KEY", "ABRP_API_KEY", "ABRP_TOKEN", "JACCAM_PASS", "HOME_SEED", "CHARGER_IP", "CHARGER_KEY", "CHARGER_ID", "OWNER_NAME",
                    "FCM_PROJECT", "FCM_API_KEY", "FCM_SENDER", "FCM_APP_ID", "FCM_SA_EMAIL", "FCM_SA_KEY"))
                buildConfigField("String", k, "\"\"")
            ndk { abiFilters.clear(); abiFilters += listOf("arm64-v8a", "armeabi-v7a") }   // teléfonos de los amigos
        }
    }

    // Firma de la APK para los amigos (archivo fuera del repositorio; las actualizaciones deben ir con la misma)
    val amigosKs = File(System.getProperty("user.home"), ".config/thecat/amigos.jks")
    signingConfigs {
        if (amigosKs.exists()) create("amigos") {
            storeFile = amigosKs
            storePassword = localProps.getProperty("amigos.pass") ?: ""
            keyAlias = "amigos"; keyPassword = localProps.getProperty("amigos.pass") ?: ""
        }
    }
    buildTypes {
        getByName("release") { signingConfigs.findByName("amigos")?.let { signingConfig = it } }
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
    // Avisos del teléfono cámara del auto (alarma, golpes, modo robo) y órdenes hacia él
    implementation("com.google.firebase:firebase-messaging:24.1.0")
    // Código QR para vincular Mini Cat
    implementation("com.google.zxing:core:3.5.3")
    // Abrir los resúmenes en la tele LG (websocket del protocolo de la tele)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")   // org.json real en las pruebas (Android solo trae una versión vacía)
}

tasks.withType<Test> { testLogging { showStandardStreams = true } }
