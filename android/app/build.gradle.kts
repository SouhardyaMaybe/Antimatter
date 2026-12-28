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

// CI versionCode increases every GitHub Actions workflow run: 10000 + run number.
// A committed gradle property can override it for local or special builds.
val providedVersionCode = providers.gradleProperty("antimatter.versionCode").orNull
val buildVersionCode = when {
    providedVersionCode != null ->
        providedVersionCode.toIntOrNull()
            ?: throw org.gradle.api.GradleException("antimatter.versionCode must be an integer")
    else ->
        providers.environmentVariable("GITHUB_RUN_NUMBER").orNull
            ?.toIntOrNull()
            ?.let { 10000 + it }
            ?: 1
}
if (buildVersionCode <= 0) {
    throw org.gradle.api.GradleException("versionCode must be positive, got $buildVersionCode")
}

// Every CI debug build is signed with the permanent Antimatter debug keystore
// supplied through environment variables after decoding GitHub Secrets into a
// temporary directory. If none are set (e.g. local non-CI invocation), AGP's
// default debug signing is left in place; partial configuration fails fast.
val debugSigningEnvNames = listOf(
    "ANTIMATTER_DEBUG_KEYSTORE",
    "ANTIMATTER_DEBUG_KEYSTORE_PASSWORD",
    "ANTIMATTER_DEBUG_KEY_ALIAS",
    "ANTIMATTER_DEBUG_KEY_PASSWORD",
)
val debugSigningValues = debugSigningEnvNames.associateWith { name ->
    providers.environmentVariable(name).orNull?.takeIf { it.isNotEmpty() }
}
val debugSigningPresent = debugSigningValues.values.any { it != null }
val debugSigningComplete = debugSigningValues.values.all { it != null }
if (debugSigningPresent && !debugSigningComplete) {
    val missing = debugSigningValues.filterValues { it == null }.keys.sorted()
    throw org.gradle.api.GradleException(
        "Incomplete permanent debug signing configuration; missing: ${missing.joinToString(", ")}"
    )
}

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
        versionCode = buildVersionCode
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += targetAbis
        }
    }

    signingConfigs {
        if (debugSigningComplete) {
            create("antimatterDebug") {
                storeFile = file(debugSigningValues.getValue("ANTIMATTER_DEBUG_KEYSTORE")!!)
                storeType = "PKCS12"
                storePassword = debugSigningValues.getValue("ANTIMATTER_DEBUG_KEYSTORE_PASSWORD")!!
                keyAlias = debugSigningValues.getValue("ANTIMATTER_DEBUG_KEY_ALIAS")!!
                keyPassword = debugSigningValues.getValue("ANTIMATTER_DEBUG_KEY_PASSWORD")!!
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            if (debugSigningComplete) {
                signingConfig = signingConfigs.getByName("antimatterDebug")
            }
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
    implementation("androidx.documentfile:documentfile:1.1.0")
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
