plugins { id("com.android.application") }

android {
    namespace = "dev.freehands.runtimecheck"
    compileSdk = 36
    defaultConfig {
        minSdk = 34
        targetSdk = 36
    }
}

dependencies {
    implementation("agent-runtime-service:client-sdk")
}
