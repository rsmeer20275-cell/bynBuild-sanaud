plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lynx.proxyvpn"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.lynx.proxyvpn"
        minSdk = 24
        targetSdk = 34
        versionCode = 8
        versionName = "3.0.0"
    }

    signingConfigs {
        create("lynx") {
            storeFile = file("lynx.keystore")
            storePassword = "lynx_vpn_keystore_2026"
            keyAlias = "lynx_key"
            keyPassword = "lynx_vpn_keystore_2026"
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("lynx")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("lynx")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
