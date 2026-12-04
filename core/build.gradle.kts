plugins {
    id("org.jetbrains.kotlin.jvm")
}

// shared by the Android and the desktop app: GitHub API, encryption, folder sync
kotlin {
    jvmToolchain(17)
}

dependencies {
    // part of Android itself: the Android app excludes it
    implementation("org.json:json:20240303")
}
