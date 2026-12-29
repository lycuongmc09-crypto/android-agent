plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.agenthub"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.agenthub"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "0.3.0"

        // Shizuku provider authority uses ${applicationId}.shizuku (see manifest).
        buildConfigField("String", "SHIZUKU_PROVIDER_AUTHORITY", "\"dev.agenthub.shizuku\"")
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // Shizuku: optional elevated (shell/root) identity for shell commands.
    // The hub works without it (Accessibility + app-sandbox shell fallback).
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // No AndroidX / Compose / networking libs: framework + Kotlin stdlib only.
    // HTTP server is java.net.ServerSocket; JSON is a tiny hand-written parser.
    testImplementation("junit:junit:4.13.2")
}
