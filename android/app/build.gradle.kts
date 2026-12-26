plugins { id("com.android.application") }

android {
    namespace = "ch.plum.dishonoredrecomp"
    compileSdk = 35
    ndkVersion = "27.3.13750724"
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "ch.plum.dishonoredrecomp"
        minSdk = 29
        targetSdk = 35
        versionCode = 14
        versionName = "0.1.13"
        ndk { abiFilters += "arm64-v8a" }
    }
    // libdishonoredrecomp.so (clean-room runtime + Lazy JIT or local self-built AOT bundle)
    // is built via ./build.sh and never committed.
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/libvulkan_turnip.so"
        }
    }
    buildTypes {
        getByName("debug") { isDebuggable = true }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
