plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.example.loranav"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.loranav"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)

    // Meshtastic SDK: PhoneAPI поверх BLE / USB-serial, protobuf из org.meshtastic:protobufs
    implementation(platform(libs.meshtastic.sdk.bom))
    implementation(libs.meshtastic.sdk.core)
    implementation(libs.meshtastic.sdk.transport.ble)
    implementation(libs.meshtastic.sdk.transport.serial)
    // USB-serial backend для AndroidUsbSerialPorts (compileOnly в SDK, добавляем хостом)
    implementation(libs.usb.serial.android)

    // Юнит-тесты чистой математики ядра (Scan360, RayFix, RssiCalibrationWizard, AzimuthEstimator)
    testImplementation("junit:junit:4.13.2")

    // Офлайн-карты: фоновая докачка регионов (CoroutineWorker + FGS dataSync)
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    // WebViewAssetLoader (app.local): раздача map.html/glyphs/sprite + same-origin
    implementation("androidx.webkit:webkit:1.18.0")
}