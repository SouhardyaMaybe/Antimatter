plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Default builds ship arm64-v8a only. The instrumented-test job overrides this
// with -Pantimatter.abis=x86_64 because GitHub-hosted runners are x86_64.
val targetAbis = (providers.gradleProperty("antimatter.abis").orNull ?: "arm64-v8a")
    .split(",")
    .map { it.trim() }
    .filter { it.isNotEmpty() }

android {
    namespace = "me.shadow.antimatter"

    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "me.shadow.antimatter"
        minSdk = 26
        targetSdk = 28
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += targetAbis
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    lint {
        // targetSdk 28 is a hard requirement of the Antimatter spec, so the
        // Play Store target-SDK freshness check does not apply here.
        disable += "ExpiredTargetSdkVersion"
    }

    sourceSets {
        getByName("main") {
            kotlin.directories += "build/generated/uniffi/main/kotlin"
        }
        getByName("androidTest") {
            kotlin.directories += "src/androidTest/kotlin"
        }
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("net.java.dev.jna:jna:5.19.1@aar")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    androidTestImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
