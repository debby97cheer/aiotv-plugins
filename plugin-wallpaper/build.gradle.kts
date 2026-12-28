plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.aiotvlauncher.plugin.wallpaper"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aiotvlauncher.plugin.wallpaper"
        minSdk = 21
        targetSdk = 34
        versionCode = 5
        versionName = "1.2.1"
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
    }
}

dependencies {
    // 严格遵守 SDK v1 协议：纯 View + compileOnly 宿主已有基础库，零 Compose 耦合
    compileOnly(project(":plugin-sdk"))
    compileOnly("com.squareup.okhttp3:okhttp:5.0.0")
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
