plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val withRuntime = providers.gradleProperty("agentRuntimeDir").isPresent

android {
    namespace = "dev.freehands"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "dev.freehands"
        minSdk = 33
        // 37 turns on the local network permission; the app only talks to this phone.
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += setOf("arm64-v8a", "x86_64") }
    }

    if (withRuntime) {
        flavorDimensions += "integration"
        productFlavors.create("runtime") {
            dimension = "integration"
            minSdk = 34
        }
    }

    buildFeatures {
        aidl = true
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }

    packaging {
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES")
    }

    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    if (withRuntime) implementation("com.kylinos.ai.capability:service-sdk")
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    // Wireless debugging from the phone itself (Apache-2.0 option of its dual licence).
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.10.0")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.87")

    // The realtime connection: WebRTC built from Google's source (MIT packaging, BSD code).
    implementation("io.github.webrtc-sdk:android:150.7871.10")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")  // the platform's own is only a stub in unit tests
}
