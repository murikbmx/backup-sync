import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

val buildNumber = (System.getenv("BUILD_NUMBER") ?: "1").toInt()

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation("org.json:json:20240303") // MegaListener reads MEGA's answers
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    // Windows: RegisterApplicationRestart, so that the installer of a new version starts the app again
    implementation("net.java.dev.jna:jna:5.15.0")
    // Windows: DPAPI (CryptProtectData) for the token, the password and the MEGA session
    implementation("net.java.dev.jna:jna-platform:5.15.0")
}

// the texts of the Android app (values/ English, values-ru/ Russian) are read by the desktop app too
tasks.processResources {
    from(rootProject.file("app/src/main/res")) {
        include("values/strings.xml", "values-ru/strings.xml")
        into("android-strings")
    }
}

compose.desktop {
    application {
        mainClass = "io.github.murikbmx.backupsync.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.Msi)
            packageName = "BackupSync"
            packageVersion = "1.0.$buildNumber"
            description = "Syncs a backup folder with a private GitHub repo"
            vendor = "murikbmx"
            // HTTPS (EC ciphers), XML for the texts
            modules("jdk.crypto.ec", "java.xml", "jdk.unsupported")
            linux {
                packageName = "backup-sync"
                iconFile.set(project.file("icons/icon.png"))
                shortcut = true
                menuGroup = "Utility"
                appCategory = "Utility"
            }
            windows {
                iconFile.set(project.file("icons/icon.ico"))
                menu = true
                menuGroup = "Backup Sync"
                shortcut = true
                perUserInstall = true
                dirChooser = false
                // the same for every version: a new msi updates the installed one
                upgradeUuid = "6b0f3c55-4c1e-4f7e-9a51-6d1c2b7a9e3d"
            }
        }
    }
}
