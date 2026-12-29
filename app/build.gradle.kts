plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The Thor is arm64. -Pabi=x86_64 builds a variant for testing in the Android emulator.
val abi = (findProperty("abi") as String?) ?: "arm64-v8a"

android {
    namespace = "dev.dualwield.emu"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "dev.dualwield.emu"
        minSdk = 29
        targetSdk = 34
        versionCode = 17
        versionName = "0.1.16"
        ndk { abiFilters += abi }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_static" } }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    buildFeatures { aidl = true }
    buildTypes {
        release {
            isMinifyEnabled = false
            // Sideload build: signed with the local debug key so it installs directly.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    // libadrenotools loads its hook libraries from nativeLibraryDir, so they must be extracted.
    packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/libcore_*.so" } }
    androidResources { noCompress += "zip" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint { checkReleaseBuilds = false }
}
kotlin { jvmToolchain(17) }

dependencies {
    // .7z games, which frontends such as iiSU list as well
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")
}
