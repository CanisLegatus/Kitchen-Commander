plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    kotlin("plugin.compose")
    id("com.android.library")
    id("org.jetbrains.compose")
    id("app.cash.sqldelight")
}
kotlin {
    jvmToolchain(17)
    androidTarget()
    jvm()
    sourceSets {
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.components.resources)
        }
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}
android {
    namespace = "kitchen.shared"
    compileSdk = 35
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
sqldelight { databases { create("KitchenDb") { packageName.set("kitchen.db") } } }

compose.resources { packageOfResClass = "kitchen.resources" }

tasks.withType<Test>().configureEach {
    val nativeVoice = providers.environmentVariable("KC_VOICE_PYTHON")
    inputs.property("nativeVoice", nativeVoice.isPresent)
    if (nativeVoice.isPresent) {
        inputs.files(
            rootProject.file("scripts/smoke-voice.py"),
            rootProject.file("app/src/main/assets/voice/ru-ipa.tsv"),
        )
    }
}
