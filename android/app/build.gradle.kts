plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services") apply false
}
// google-services.json が配置されている場合だけ Firebase 用プラグインを適用する。
// 未配置でもコンパイルは通り、起動時に案内画面を出す（CIのスモークビルド用）。
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

android {
    namespace = "com.pluteus.syncalarm"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.pluteus.syncalarm"
        minSdk = 26
        targetSdk = 34
        versionCode = 64
        versionName = "3.43"
        // WebRTCライブラリのネイティブ部分は実機アーキテクチャのみに絞ってAPKを小さく保つ
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        create("ci") {
            val ks = file("debug.keystore")
            if (ks.exists()) {
                storeFile = ks
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
                storeType = "PKCS12"
            }
        }
    }
    buildTypes {
        debug {
            if (file("debug.keystore").exists()) {
                signingConfig = signingConfigs.getByName("ci")
            }
        }
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = true }
}

// APKファイル名にバージョンを付ける（Drive上の更新判定を正確にするため）
android.applicationVariants.all {
    val variant = this
    outputs.all {
        (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
            "sync-alarm-" + variant.versionName + ".apk"
    }
}

dependencies {
    implementation(platform("com.google.firebase:firebase-bom:33.3.0"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-firestore")
    implementation("com.google.android.gms:play-services-auth:21.2.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")
    implementation("com.google.android.gms:play-services-ads:23.3.0")
    implementation("com.google.mlkit:face-detection:16.1.7") // ポータル表示のアイトラッキング
    // 端末内ファイルの同期は Firestore への分割保存経由（CloudFiles.kt）

}
