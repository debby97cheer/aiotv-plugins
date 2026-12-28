plugins {
    id("org.jetbrains.kotlin.jvm")
}
kotlin {
    jvmToolchain(17)
}
dependencies {
    compileOnly("com.squareup.okhttp3:okhttp:5.0.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")
    compileOnly("org.json:json:20240303")
    compileOnly("org.jsoup:jsoup:1.17.2")
}
