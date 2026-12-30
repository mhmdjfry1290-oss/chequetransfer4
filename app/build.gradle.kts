plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ir.sazgaran.chequescanner"
    compileSdk = 34

    defaultConfig {
        applicationId = "ir.sazgaran.chequescanner"
        minSdk = 26
        targetSdk = 34
        // هر بار که پروتکل با برنامه ویندوزی عوض شد versionCode را یکی بالا ببرید
        versionCode = 5
        versionName = "1.4"
    }

    // کلید امضای ثابت داخل مخزن خصوصی: هر APK جدید روی نسخه قبلی نصب می‌شود (بدون حذف اپ)
    signingConfigs {
        create("sazgaran") {
            storeFile = file("sazgaran-scanner.keystore")
            storePassword = "sazgaran-scanner"
            keyAlias = "sazgaran"
            keyPassword = "sazgaran-scanner"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("sazgaran")
        }
        debug {
            signingConfig = signingConfigs.getByName("sazgaran")
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    // مدل داخل خود اپ (بدون نیاز به اینترنت یا Google Play)
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    // خواندن متن چاپی چک (شناسه صیادی و شماره چک) وقتی بارکد/QR خوانا نیست
    implementation("com.google.mlkit:text-recognition:16.0.1")
    // ارقام فارسی روی چک (مدل fas.traineddata را workflow گیت‌هاب در assets/tessdata می‌گذارد)
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")
}
