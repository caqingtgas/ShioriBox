plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(platform(libs.junit5.bom))
    testImplementation(libs.junit5.jupiter)
    testRuntimeOnly(libs.junit5.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    inputs.files(
        rootProject.file("THIRD_PARTY_NOTICES.md"),
        rootProject.file("app/src/main/assets/THIRD_PARTY_NOTICES.txt"),
        rootProject.file("scripts/fetch-runtime-pack.sh"),
    )
}
