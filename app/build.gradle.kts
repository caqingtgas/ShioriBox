import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

val signingPropsFile = rootProject.file("keystore.properties")
val signingProps = if (signingPropsFile.isFile) {
    Properties().apply { signingPropsFile.inputStream().use(::load) }
} else null

android {
    namespace = "io.github.caqingtgas.shioribox"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.caqingtgas.shioribox"
        minSdk = 26
        // Sideload container compatibility: targetSdk 28 allows execve() of Bionic Wine/Box64 binaries in app filesDir.
        @Suppress("ExpiredTargetSdkVersion")
        targetSdk = 28
        versionCode = 25
        versionName = "0.4.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        if (signingProps != null) {
            val storePath = signingProps.getProperty("storeFile")?.trim().orEmpty()
            val storePwd = signingProps.getProperty("storePassword")?.trim().orEmpty()
            val alias = signingProps.getProperty("keyAlias")?.trim().orEmpty()
            val keyPwd = signingProps.getProperty("keyPassword")?.trim().orEmpty()
            require(storePath.isNotEmpty() && storePwd.isNotEmpty() && alias.isNotEmpty() && keyPwd.isNotEmpty()) {
                "keystore.properties 缺少必要的签名字段（storeFile / storePassword / keyAlias / keyPassword）"
            }
            val ksFile = rootProject.file(storePath)
            require(ksFile.isFile) { "keystore.properties 指向的签名证书不存在：${ksFile.absolutePath}" }
            create("release") {
                storeFile = ksFile
                storePassword = storePwd
                keyAlias = alias
                keyPassword = keyPwd
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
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

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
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
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
}
