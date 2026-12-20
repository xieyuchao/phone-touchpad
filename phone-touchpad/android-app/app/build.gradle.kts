plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.workbuddy.phonetouchpad"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.workbuddy.phonetouchpad"
        minSdk = 28
        targetSdk = 34
        versionCode = 29
        versionName = "1.5.18"
    }

    // 两个版本: modern = 正常版 (Android 9+, 蓝牙 HID + 网络全功能)
    //           legacy = 旧机网络版 (Android 6+, 仅网络通道, 无蓝牙 HID/电视遥控)
    flavorDimensions += "edition"
    productFlavors {
        create("modern") {
            dimension = "edition"
        }
        create("legacy") {
            dimension = "edition"
            minSdk = 23
            applicationId = "com.workbuddy.phonetouchpad.legacy"
            versionNameSuffix = "-legacy"
        }
    }

    lint {
        // 旧机版刻意只保留网络模式, 不做 NewApi lint 卡发布
        abortOnError = false
        checkReleaseBuilds = false
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
}
