plugins {
    id("com.android.application")
}

// The Cat Casa: cámara de vigilancia del teléfono de la casa (Moto G8 Power, Android 11 sin Google).
// 18-dic: MediaPipe (detector de personas en el teléfono, sin servicios de Google ni internet); solo arm64.
android {
    namespace = "cl.faith.thecat.casacam"
    compileSdk = 37

    defaultConfig {
        applicationId = "cl.faith.thecat.casacam"
        minSdk = 30
        targetSdk = 30          // el teléfono tiene Android 11; sin las restricciones de servicios de Android 12+
        versionCode = 10
        versionName = "2.8"
        ndk { abiFilters += "arm64-v8a" }
    }

    androidResources { noCompress += "tflite" }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("com.google.mediapipe:tasks-vision:0.10.35")
}
