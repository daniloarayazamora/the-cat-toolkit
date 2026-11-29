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
        versionCode = 3
        versionName = "1.3"
        buildConfigField("String", "SHARE_KEY", localProp("minicat.shareKey"))   // cifrado del % compartido
        buildConfigField("String", "CHARGER_IP", localProp("charger.ip"))
        buildConfigField("String", "CHARGER_KEY", localProp("charger.key"))
        buildConfigField("String", "SHARED_ID", localProp("minicat.sharedId"))
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
