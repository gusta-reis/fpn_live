plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.fpn.live"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.fpn.live"
        minSdk = 30
        targetSdk = 34
        versionCode = 3
        versionName = "0.3.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Video streaming over SRT with Camera2 + MediaCodec hardware encoder
    implementation("com.github.pedroSG94.RootEncoder:library:2.5.9")

    // OBS WebSocket v5 client
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Lightweight embedded HTTP server for OBS Dock (/dock) and Config UI (/config)
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
