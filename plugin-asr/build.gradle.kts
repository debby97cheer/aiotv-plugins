plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.aiotvlauncher.plugin.asr"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aiotvlauncher.plugin.asr"
        minSdk = 21
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        resources.excludes += "/META-INF/*.version"
        resources.excludes += "/META-INF/*.kotlin_builtins"
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    compileOnly(project(":plugin-sdk"))
    implementation("com.github.k2-fsa:sherpa-onnx:v1.12.29")
}
