plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.example.loranav"
    compileSdk = 36

    // Фаза 0 диагностики: BuildConfig.DEBUG гейтит Choreographer-skips лог
    // и инжект window.LN_DEBUG в WebView (см. MainActivity.frameDiagStart).
    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.example.loranav"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    testOptions {
        /* Юнит-тесты ядра гоняют NavigatorEngine на JVM: его диагностика
           использует android.util.Log, который в unit-тестах «не мокирован»
           и бросает RuntimeException. Возврат default-значений вместо
           исключения: Log в движке — только диагностика, не логика. */
        unitTests.isReturnDefaultValues = true
    }

    /* Убрать resValues = true и resValue в buildTypes: два объявления одного
       ресурса app_name (по одному на debug и release) конфликтуют, а
       манифесту нужен ОДИН источник android:label.

       Схема «debug и release ставятся на телефон одновременно»:
        - applicationIdSuffix = ".debug" → разные package id, система считает
          их разными приложениями (уже было);
        - manifestPlaceholders["APP_NAME_SUFFIX"] → разный лейбл на экране.
       */
    /* Убрать resValues = true и resValue в buildTypes: два объявления одного
       ресурса app_name (по одному на debug и release) конфликтуют, а
       манифесту нужен ОДИН источник android:label.

       Схема «debug и release ставятся на телефон одновременно»:
        - applicationIdSuffix = ".debug" → разные package id, система считает
          их разными приложениями (уже было);
        - manifestPlaceholders["APP_NAME_LABEL"] → разный лейбл на экране.
       */
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            manifestPlaceholders["APP_NAME_LABEL"] = "Lora Navigator Debug"
        }
        release {
            isMinifyEnabled = false
            manifestPlaceholders["APP_NAME_LABEL"] = "Lora Navigator"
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

    // Офлайн-карты (Block 05): CoroutineWorker + FGS dataSync для докачки Terrarium DEM
    implementation(libs.androidx.work.runtime.ktx)

    // Meshtastic SDK: PhoneAPI поверх BLE / USB-serial, protobuf из org.meshtastic:protobufs
    implementation(platform(libs.meshtastic.sdk.bom))
    implementation(libs.meshtastic.sdk.core)
    implementation(libs.meshtastic.sdk.transport.ble)
    implementation(libs.meshtastic.sdk.transport.serial)
    // USB-serial backend для AndroidUsbSerialPorts (compileOnly в SDK, добавляем хостом)
    implementation(libs.usb.serial.android)

    // Юнит-тесты чистой математики ядра (Scan360, RayFix, RssiCalibrationWizard, AzimuthEstimator)
    testImplementation("junit:junit:4.13.2")

    // Фаза 7: org.json для чистых JVM-тестов OsmIndexBuilder (в Android
    // org.json встроен в платформу, на host-JVM нужен артефакт org.json:json).
    testImplementation("org.json:json:20231013")

    // Instrumented tests (androidTest) - реальный LruCache, BitmapFactory
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test:core:1.5.0")
    androidTestImplementation("junit:junit:4.13.2")
}