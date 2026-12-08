plugins {
    id("com.android.application")
}

android {
    namespace = "cl.faith.thecat.obd"
    compileSdk = 37

    defaultConfig {
        applicationId = "cl.faith.thecat.obd"
        minSdk = 26
        targetSdk = 37
        versionCode = 9
        versionName = "1.8"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.activity:activity:1.9.3")
    val camerax = "1.4.2"
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
}

dependencies { testImplementation("junit:junit:4.13.2") }
