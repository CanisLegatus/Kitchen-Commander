# Environment audit

The initial workspace contained the product specification and no Git repository. The host was Arch Linux x86_64 with 16 logical processors, 7.1 GiB RAM, about 19 GiB swap, and 157 GiB available disk space. JDK 17.0.21.1, Git, GitHub CLI, SDK Manager, ADB/platform-tools 37.0.1, Android Platform 35 and Build Tools 35.0.0 were present. Gradle 8.10.2 was installed via SDKMAN. The Kotlin compiler comes from Gradle; a standalone Kotlin CLI is unnecessary. Native Sherpa and ONNX Runtime are prebuilt, so host NDK and CMake are optional.

The app uses Kotlin 2.2.21, AGP 8.8.2, Compose Multiplatform 1.9.3 with Material 3, SQLDelight 2.1.0, kotlinx.coroutines 1.10.2, kotlinx.serialization 1.9.0, and Sherpa-ONNX 2.0.3. Android minimum API 26, compile/target API 35, release ABI arm64-v8a.

GitHub CLI and SSH repository access were verified under the CanisLegatus account. ImageGen was available and produced both project visuals. No physical Android device was connected during the audit. The Android SDK emulator and system image were not initially installed. See [build instructions](build.md) for the native model and Android checks.

The stable Material 3 artifact for this Compose Multiplatform version keeps the official Expressive theme API internal. The UI uses the stable Material 3 theme with custom color, shape, typography and microphone-motion settings.
