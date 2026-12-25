import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

val signingPropsFile = rootProject.file("keystore.properties")
val signingProps = if (signingPropsFile.exists()) {
    Properties().apply { signingPropsFile.inputStream().use(::load) }
} else null

val telemetryPropsFile = rootProject.file("telemetry.properties")
val telemetryProps = if (telemetryPropsFile.exists()) {
    Properties().apply { telemetryPropsFile.inputStream().use(::load) }
} else null

fun readTelemetryProperty(vararg keys: String): String {
    val props = telemetryProps ?: return ""
    for (key in keys) {
        val value = props.getProperty(key)?.trim()
        if (!value.isNullOrEmpty()) return value
    }
    return ""
}

fun escapeBuildConfig(value: String): String =
    value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\r", "\\r")
        .replace("\n", "\\n")

android {
    namespace = "io.github.caqingtgas.shioribox"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.caqingtgas.shioribox"
        minSdk = 26
        // Sideload container compatibility: targetSdk 28 allows execve() of Bionic Wine/Box64 binaries in app filesDir.
        @Suppress("ExpiredTargetSdkVersion")
        targetSdk = 28
        versionCode = 20
        versionName = "0.2.13"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        if (signingProps != null) {
            create("release") {
                storeFile = rootProject.file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isMinifyEnabled = false
            val defaultTelemetryUrl = readTelemetryProperty(
                "telemetry.url",
                "TELEMETRY_URL",
                "telemetryUrl",
                "url",
            )
            val defaultTelemetryToken = readTelemetryProperty(
                "telemetry.token",
                "TELEMETRY_TOKEN",
                "telemetryToken",
                "token",
            )
            buildConfigField("boolean", "TELEMETRY_CAPABLE", "true")
            buildConfigField("String", "DEFAULT_TELEMETRY_URL", "\"${escapeBuildConfig(defaultTelemetryUrl)}\"")
            buildConfigField("String", "DEFAULT_TELEMETRY_TOKEN", "\"${escapeBuildConfig(defaultTelemetryToken)}\"")
        }
        release {
            isMinifyEnabled = false
            buildConfigField("boolean", "TELEMETRY_CAPABLE", "false")
            buildConfigField("String", "DEFAULT_TELEMETRY_URL", "\"\"")
            buildConfigField("String", "DEFAULT_TELEMETRY_TOKEN", "\"\"")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (signingProps != null) {
                signingConfig = signingConfigs.getByName("release")
            }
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
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*"
            )
        }
    }
}

dependencies {
    implementation(project(":core-vn"))
    implementation(project(":core-runtime"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.windowsize)
    implementation(libs.androidx.compose.material.icons)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    testImplementation(libs.junit4)
}
