plugins {
    id("com.android.application")
}

android {
    namespace = "com.echoportal"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.echoportal"
        minSdk = 30          // LineageOS 18.1 = Android 11
        targetSdk = 30
        versionCode = 1
        versionName = "0.1"
        // First-gen Spot is armeabi-v7a; keep the debug APK small and avoid unused ORT ABIs.
        ndk { abiFilters += "armeabi-v7a" }
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Offline "Jarvis" wake word: openWakeWord ONNX models run on the Spot; no key or account.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.18.0")
}
