import java.util.Properties

plugins {
    id("com.android.application")
}

val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.reader()?.use { load(it) }
}
fun localProp(k: String) = "\"" + (localProps.getProperty(k) ?: "") + "\""

// Firebase (avisos del teléfono cámara del auto): proyecto en local.properties y cuenta de servicio en un JSON privado
fun firebaseSa(): Pair<String, String> {
    val path = localProps.getProperty("firebase.serviceAccount") ?: return "" to ""
    val f = File(path.replace("~", System.getProperty("user.home")))
    if (!f.exists()) return "" to ""
    @Suppress("UNCHECKED_CAST")
    val m = groovy.json.JsonSlurper().parse(f) as Map<String, Any>
    return (m["client_email"] as String) to (m["private_key"] as String).replace("\n", "\\n")
}

// Web app de Apps Script (sube fotos y audio a Drive): ~/.config/thecat/webapp.json, fuera del repo
fun webapp(k: String): String {
    val f = File(System.getProperty("user.home"), ".config/thecat/webapp.json")
    if (!f.exists()) return ""
    @Suppress("UNCHECKED_CAST")
    return ((groovy.json.JsonSlurper().parse(f) as Map<String, Any>)[k] as? String) ?: ""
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
        // Para la actualización desde Drive: cada versión publicada tiene un número mayor (commits del repo)
        versionCode = providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }.standardOutput.asText.get().trim().toInt()
        versionName = "1." + versionCode + " (" + providers.exec { commandLine("git", "log", "-1", "--format=%cd", "--date=format:%d-%m %H:%M") }.standardOutput.asText.get().trim() + ")"
        ndk { abiFilters += "arm64-v8a" }   // solo el G100: el lector de texto y el modelo pesan mucho por arquitectura
        val (saEmail, saKey) = firebaseSa()
        buildConfigField("String", "SHARE_KEY", localProp("minicat.shareKey"))   // firma de los mensajes con el Moto
        buildConfigField("String", "FCM_PROJECT", localProp("firebase.projectId"))
        buildConfigField("String", "FCM_API_KEY", localProp("firebase.apiKey"))
        buildConfigField("String", "FCM_SENDER", localProp("firebase.senderId"))
        buildConfigField("String", "FCM_APP_ID", localProp("firebase.appId.ayudante"))
        buildConfigField("String", "ABRP_API_KEY", localProp("abrp.apiKey"))   // 22-dic: el Sidekick manda a ABRP sin el Moto
        buildConfigField("String", "ABRP_TOKEN", localProp("abrp.token"))
        buildConfigField("String", "FCM_SA_EMAIL", "\"$saEmail\"")
        buildConfigField("String", "FCM_SA_KEY", "\"$saKey\"")
        buildConfigField("String", "WEBAPP_URL", "\"${webapp("url")}\"")
        buildConfigField("String", "WEBAPP_CLAVE", "\"${webapp("clave")}\"")
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("com.google.firebase:firebase-messaging:24.1.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")   // leer los números del tablero, sin internet
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")   // ver si la cabeza del conductor tapa el tablero
}
