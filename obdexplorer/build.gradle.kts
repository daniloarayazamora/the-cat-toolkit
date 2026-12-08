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
        versionCode = 5
        versionName = "1.4"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}

dependencies { testImplementation("junit:junit:4.13.2") }
