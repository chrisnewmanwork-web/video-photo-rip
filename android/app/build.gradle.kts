plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val onnx = "1.20.0"

android {
    namespace = "com.chrisnewman.videophotorip"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.chrisnewman.videophotorip"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Phones are ARM. The emulator test passes -Pabis=x86_64.
        ndk { abiFilters += (findProperty("abis") as String? ?: "arm64-v8a,armeabi-v7a").split(",") }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            // Installable by hand. A Play Store release would need its own key.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // The same model file as the Windows app.
    sourceSets["main"].assets.srcDir("../../videophotorip/models")
    androidResources { noCompress += "onnx" }
}

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:$onnx")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:$onnx")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
