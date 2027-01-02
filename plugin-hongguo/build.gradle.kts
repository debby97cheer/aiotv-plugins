plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.aiotvlauncher.plugin.hongguo"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aiotvlauncher.plugin.hongguo"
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
        freeCompilerArgs = freeCompilerArgs + "-Xfriend-paths=${rootProject.file("libs/host-api.jar").absolutePath}"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        resources.excludes += "/META-INF/*.version"
        resources.excludes += "/META-INF/*.kotlin_builtins"
        resources.excludes += "org/bouncycastle/pqc/**"
        resources.excludes += "org/bouncycastle/x509/**"
        resources.excludes += "META-INF/versions/**"
    }
}

dependencies {
    compileOnly(project(":plugin-sdk"))
    compileOnly(files("../libs/host-api.jar"))
    compileOnly(platform("androidx.compose:compose-bom:2025.11.01"))
    compileOnly("androidx.compose.ui:ui")
    compileOnly("androidx.compose.foundation:foundation")
    compileOnly("androidx.compose.material3:material3")
    compileOnly("androidx.compose.material:material-icons-extended")
    compileOnly("androidx.activity:activity-compose:1.9.3")
    compileOnly("androidx.core:core-ktx:1.13.1")
    compileOnly("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    compileOnly("io.coil-kt:coil-compose:2.6.0")
    compileOnly("com.squareup.okhttp3:okhttp:5.0.0")
    compileOnly("androidx.media3:media3-exoplayer:1.4.1")
    compileOnly("androidx.media3:media3-ui:1.4.1")
    compileOnly("org.jsoup:jsoup:1.17.2")
    compileOnly("com.google.zxing:core:3.5.3")
    implementation(project(":hongguo-core"))
}

