plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.compose")
}
val targetAbi = providers.gradleProperty("kcAbi").orElse("arm64-v8a")
val voiceFiles = rootProject.layout.projectDirectory.dir(".cache/voice")
val prepareVoice by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("bash", "scripts/prepare-voice.sh")
    inputs.file(rootProject.file("scripts/prepare-voice.sh"))
    outputs.dir(voiceFiles)
}
android {
    namespace = "kitchen.android"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.github.canislegatus.kitchencommander"
        minSdk = 26
        targetSdk = 35
        versionCode = providers.gradleProperty("kitchenVersionCode").get().toInt()
        versionName = providers.gradleProperty("kitchenVersionName").get()
        ndk { abiFilters.add(targetAbi.get()) }
    }
    val signingPath = providers.environmentVariable("KC_KEYSTORE").orNull
    if (signingPath != null) {
        signingConfigs.create("kitchen") {
            storeFile = file(signingPath)
            storePassword = providers.environmentVariable("KC_STORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("KC_KEY_ALIAS").get()
            keyPassword = providers.environmentVariable("KC_KEY_PASSWORD").get()
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName(if (signingPath == null) "debug" else "kitchen")
        }
    }
    sourceSets["main"].assets.srcDir(voiceFiles.dir("assets"))
    androidResources { noCompress.add("onnx") }
    packaging.jniLibs.excludes.addAll(listOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so"))
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
tasks.named("preBuild") { dependsOn(prepareVoice) }
dependencies {
    implementation(project(":shared"))
    implementation(files(voiceFiles.file("sherpa.aar")).also { it.builtBy(prepareVoice) })
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("app.cash.sqldelight:android-driver:2.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
