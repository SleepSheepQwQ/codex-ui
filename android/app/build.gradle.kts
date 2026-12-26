plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.codexui"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.codexui"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "1.1.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // WebView shell only: no AndroidX, no Compose, no network library.
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.24")
}
