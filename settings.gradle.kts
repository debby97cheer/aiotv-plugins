pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://dl.google.com/dl/android/maven2/")
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        gradlePluginPortal()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://dl.google.com/dl/android/maven2/")
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        mavenCentral()
        maven("https://jitpack.io") {
            content { includeGroup("com.github.k2-fsa") }
        }
    }
}
rootProject.name = "aiotv-plugins"
include(":plugin-sdk")
include(":hongguo-core")
include(":plugin-store")
include(":plugin-anime")
include(":plugin-live")
include(":plugin-music")
include(":plugin-bili")
include(":plugin-acfun")
include(":plugin-douyin")
include(":plugin-hongguo")
include(":plugin-drama")
include(":plugin-reader")
include(":plugin-wallpaper")
include(":plugin-ltx")
include(":plugin-tv")
include(":plugin-boxmanager")
include(":plugin-fnnas")
include(":plugin-xhs")
include(":plugin-asr")
include(":plugin-kids")
