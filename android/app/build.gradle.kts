plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val onnx = "1.20.0"

// Android installs an update only if its number is higher and its key is the
// same. GitHub Actions supplies both; see "Android updates" in the README.
val buildNumber = (findProperty("buildNumber") as String? ?: "1").toInt()
val keystore: String? = System.getenv("ANDROID_KEYSTORE_FILE")

android {
    namespace = "com.chrisnewman.videophotorip"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.chrisnewman.videophotorip"
        minSdk = 29
        targetSdk = 35
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Phones are ARM. The emulator test passes -Pabis=x86_64.
        ndk { abiFilters += (findProperty("abis") as String? ?: "arm64-v8a,armeabi-v7a").split(",") }
    }
    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = file(keystore)
            // Not a secret: the key file itself is what must stay private.
            storePassword = "videophotorip"
            keyAlias = "videophotorip"
            keyPassword = "videophotorip"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            // Without the real key the app still installs, but not as an update.
            signingConfig = signingConfigs.getByName(if (keystore != null) "release" else "debug")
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
