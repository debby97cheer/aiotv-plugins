plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.aiotvlauncher.plugin.tv"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aiotvlauncher.plugin.tv"
        minSdk = 21
        targetSdk = 34
        versionCode = 5
        versionName = "1.0.4"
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
    // 严格遵守 SDK v1 协议：纯 View + compileOnly 宿主已有同版本依赖，零冲突、超轻量
    compileOnly(project(":plugin-sdk"))
    compileOnly("androidx.core:core-ktx:1.13.1")
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    compileOnly("com.squareup.okhttp3:okhttp:5.0.0")
    compileOnly("androidx.media3:media3-exoplayer:1.4.1")
    compileOnly("androidx.media3:media3-exoplayer-hls:1.4.1")
    compileOnly("androidx.media3:media3-ui:1.4.1")
    compileOnly("androidx.media3:media3-datasource-okhttp:1.4.1")
}
