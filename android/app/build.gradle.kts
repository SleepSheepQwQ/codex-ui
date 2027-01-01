plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// The emulator and physical device must use the same app/test APK pair.
// A separate application ID keeps existing installs and their preferences intact.
val previewDebug = providers.gradleProperty("codexPreview").orNull

android {
    namespace = "dev.codexui"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.codexui"
        minSdk = 26
        targetSdk = 34
        versionCode = 30
        versionName = "1.1.29"
        manifestPlaceholders["appLabel"] = "Codex UI"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Use the same schema-checked frames as the JVM tests, never in the shipped APK.
    sourceSets.getByName("androidTest").assets.srcDir("src/test/resources")

    if (previewDebug == "perf") {
        testBuildType = "performance"
        sourceSets.getByName("androidTest").java.srcDir("src/perfTest/java")
    }
    buildTypes {
        getByName("debug") {
            if (previewDebug in listOf("true", "layout", "demo", "markdown", "instant", "agentfix")) {
                applicationIdSuffix = if (previewDebug == "true") ".preview" else ".preview.$previewDebug"
                versionNameSuffix = "-preview"
                manifestPlaceholders["appLabel"] = when (previewDebug) {
                    "agentfix" -> "Codex UI Agent Fix"
                    "instant" -> "Codex UI Instant"
                    "markdown" -> "Codex UI Markdown"
                    "demo" -> "Codex UI Demo"
                    "layout" -> "Codex UI Layout"
                    else -> "Codex UI Preview"
                }
            }
        }
        release {
            isMinifyEnabled = false
        }
        // Only the isolated emulator baseline uses this release-like target.
        // Keep the tested Instant pair and its signing/packaging path unchanged.
        if (previewDebug == "perf") create("performance") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            applicationIdSuffix = ".preview.perf"
            versionNameSuffix = "-preview"
            manifestPlaceholders["appLabel"] = "Codex UI Perf"
        }
    }
    buildFeatures {
        compose = true
    }
    packaging.resources.merges += "META-INF/LICENSE.txt"
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.6")
    implementation("androidx.compose.ui:ui:1.7.4")
    implementation("androidx.compose.ui:ui-tooling-preview:1.7.4")
    implementation("androidx.compose.material3:material3:1.3.0")
    implementation("androidx.compose.material:material-icons-extended:1.7.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.commonmark:commonmark:0.32.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.32.0")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.24")

    debugImplementation("androidx.compose.ui:ui-tooling:1.7.4")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.7.4")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
