import java.io.File

plugins {
    id("com.android.application")
}

// Web app de Apps Script (sube a Drive): ~/.config/thecat/webapp.json, fuera del repo
fun webapp(k: String): String {
    val f = File(System.getProperty("user.home"), ".config/thecat/webapp.json")
    if (!f.exists()) return ""
    return Regex("\"" + k + "\"\\s*:\\s*\"([^\"]*)\"").find(f.readText())?.groupValues?.get(1) ?: ""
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
        versionCode = 6
        versionName = "1.5"
        buildConfigField("String", "WEBAPP_URL", "\"${webapp("url")}\"")
        buildConfigField("String", "WEBAPP_CLAVE", "\"${webapp("clave")}\"")
    }
    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
