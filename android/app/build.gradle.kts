plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.chuanwen.jiayuektv"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.chuanwen.jiayuektv"
        minSdk = 21
        targetSdk = 35
        versionCode = 6
        versionName = "1.0.7" //

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // 按 ABI 拆分两个版本：armv7 / arm64
    flavorDimensions += "abi"
    productFlavors {
        create("armv7") {
            dimension = "abi"
            ndk { abiFilters += listOf("armeabi-v7a") }
        }
        create("arm64") {
            dimension = "abi"
            ndk { abiFilters += listOf("arm64-v8a") }
        }
        // 临时加入 x86：仅调试用（x86 模拟器/调试环境），正式发布不打 x86 包
        create("x86") {
            dimension = "abi"
            ndk { abiFilters += listOf("x86") }
        }
    }


    // 仅在本地存在 release keystore 时才配置 release 签名；
    // 否则 release 回退到 debug 签名，保证 CI 能正常配置并构建 Debug APK。
    val releaseStore = rootProject.file("keystore/release.jks")
    // 固定调试证书（随仓库提交）：AGP 默认用 ~/.android/debug.keystore，
    // CI 每次构建随机生成、签名不一致，导致新版本无法覆盖安装旧版本。
    val debugStore = rootProject.file("keystore/debug.p12")
    signingConfigs {
        // 低版本 Android（5.x/6.x）只认 v1 签名，显式开启 v1+v2 保证老电视能安装
        getByName("debug") {
            if (debugStore.exists()) {
                storeFile = debugStore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
            enableV1Signing = true
            enableV2Signing = true
        }
        if (releaseStore.exists()) {
            create("release") {
                storeFile = releaseStore
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {

    implementation(libs.appcompat)
    implementation(libs.material)
    implementation(libs.activity)
    implementation(libs.constraintlayout)
        // 播放内核（HLS + 音轨切换，Android 原生解码器直解）
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    // VLC 直连内核（全格式直解，AV1/H265/MKV 硬解失败自动软解；可选内核，设置页切换）
    implementation("org.videolan.android:libvlc-all:3.7.0")
    // 二维码生成（扫码点歌）
    implementation("com.google.zxing:core:3.5.3")
    // WebSocket 控制通道（接收手机/平板端 control 消息）
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation(libs.junit)
    androidTestImplementation(libs.ext.junit)
    androidTestImplementation(libs.espresso.core)
}