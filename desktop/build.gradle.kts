import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.jetbrains.compose)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":domain"))
    implementation(project(":engine"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.jna)
    implementation(libs.jna.platform)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

compose.desktop {
    application {
        mainClass = "hamsafar.desktop.MainKt"

        // Modest heap (the engine holds bounded buffers; the UI is small) and
        // the --add-opens the socket-protection spike needs to reach the fd
        // of a java.net.Socket. Documented in docs/WINDOWS.md "SocketProtector".
        jvmArgs += listOf(
            "-Xmx256m",
            "-XX:MaxMetaspaceSize=128m",
            "-XX:+UseSerialGC",
            "--add-opens=java.base/java.net=ALL-UNNAMED",
            "--add-opens=java.base/java.io=ALL-UNNAMED",
            "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
        )

        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "Shahrah"
            packageVersion = "0.1.0"
            vendor = "Shahrah"
            description = "Shahrah - per-process routing through local SOCKS5/HTTP proxies"
            copyright = "Apache-2.0. Bundles the unmodified Wintun DLL, see NOTICE."
            // Files copied into the installed app directory (the verified
            // wintun.dll lands here during CI; see .github/workflows/windows.yml).
            appResourcesRootDir.set(project.layout.projectDirectory.dir("appResources"))
            windows {
                menu = true
                shortcut = true
                // Stable upgrade code and identity so MSI upgrades replace
                // the previous install instead of stacking.
                dirChooser = true
                perUserInstall = false
                upgradeUuid = "8f0d3c1e-6a54-4c8e-9d21-5b7a2f4c9e10"
                iconFile.set(project.file("icons/shahrah.ico"))
            }
            // Only the modules the app actually needs: keeps the runtime small.
            modules(
                "java.base", "java.logging", "java.net.http", "java.naming",
                "java.prefs", "java.sql", "java.desktop", "jdk.crypto.ec",
                "jdk.localedata", "jdk.unsupported", "java.management"
            )
        }
    }
}
