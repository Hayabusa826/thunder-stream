import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.net.URI
import java.util.zip.ZipInputStream

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.compose")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(17)
}

val libVlcWindowsVersion = "3.0.21"
val vlcRuntimeRoot = layout.projectDirectory.dir("vlc-runtime")
val vlcWindowsX64Dir = vlcRuntimeRoot.dir("windows-x64")

val downloadLibVlcWindows by tasks.registering {
    group = "setup"
    description = "Downloads official VideoLAN.LibVLC.Windows x64 native runtime (libvlc.dll + plugins)."
    outputs.dir(vlcWindowsX64Dir)

    doLast {
        val targetDir = vlcWindowsX64Dir.asFile
        val dllCheck = targetDir.resolve("libvlc.dll")
        val pluginsCheck = targetDir.resolve("plugins")
        if (dllCheck.exists() && pluginsCheck.exists() && (pluginsCheck.listFiles()?.isNotEmpty() == true)) {
            logger.lifecycle("LibVLC Windows x64 runtime already present at ${targetDir.absolutePath}")
            return@doLast
        }
        targetDir.mkdirs()
        val nupkgUrl = "https://api.nuget.org/v3-flatcontainer/videolan.libvlc.windows/$libVlcWindowsVersion/videolan.libvlc.windows.$libVlcWindowsVersion.nupkg"
        val cacheFile = layout.buildDirectory.file("downloads/VideoLAN.LibVLC.Windows.$libVlcWindowsVersion.nupkg").get().asFile
        cacheFile.parentFile.mkdirs()

        if (!cacheFile.exists() || cacheFile.length() < 10_000_000L) {
            logger.lifecycle("Downloading official VideoLAN.LibVLC.Windows $libVlcWindowsVersion from NuGet...")
            URI(nupkgUrl).toURL().openStream().use { input ->
                cacheFile.outputStream().use { output -> input.copyTo(output) }
            }
        }

        val prefix = "build/x64/"
        var extracted = 0
        ZipInputStream(cacheFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name.replace('\\', '/')
                if (name.startsWith(prefix) && !entry.isDirectory) {
                    val rel = name.removePrefix(prefix)
                    // Skip unused locale translation files to keep package lean & fast
                    if (!rel.startsWith("locale/")) {
                        val outFile = targetDir.resolve(rel)
                        outFile.parentFile.mkdirs()
                        outFile.outputStream().use { out -> zis.copyTo(out) }
                        extracted++
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        logger.lifecycle("Extracted $extracted LibVLC x64 runtime files into ${targetDir.absolutePath}")
    }
}

tasks.named("processResources") {
    dependsOn(downloadLibVlcWindows)
}

tasks.matching { it.name == "prepareAppResources" }.configureEach {
    dependsOn(downloadLibVlcWindows)
}

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Native Windows x64 BitTorrent engine (same libtorrent4j version as Android)
    implementation("org.libtorrent4j:libtorrent4j-windows:2.1.0-39")

    // Official JVM LibVLC bindings for full-format streaming playback
    implementation("uk.co.caprica:vlcj:4.8.3")

    testImplementation("junit:junit:4.13.2")
}

compose.desktop {
    application {
        mainClass = "com.thunderstream.desktop.MainKt"

        jvmArgs(
            "-Dfile.encoding=UTF-8",
            "-Dsun.java2d.uiScale.enabled=true",
            "-Dsun.java2d.d3d=false",
            "-Dskiko.renderApi=OPENGL",
            "-Dskiko.vsync.enabled=false",
            "-Dskiko.rendering.windows.waitForFrameVsyncOnRedrawImmediately=false",
            "-Dawt.useSystemAAFontSettings=lcd"
        )

        nativeDistributions {
            targetFormats(TargetFormat.Exe, TargetFormat.Msi)
            packageName = "ThunderStream"
            packageVersion = "1.0.1"
            description = "ThunderStream - Magnet, BitTorrent, eD2k & HTTP Downloader with Streaming Player"
            vendor = "ThunderStream"
            includeAllModules = false
            modules(
                "java.base",
                "java.desktop",
                "java.logging",
                "java.naming",
                "java.net.http",
                "java.prefs",
                "java.sql",
                "jdk.crypto.ec",
                "jdk.unsupported"
            )

            appResourcesRootDir.set(vlcRuntimeRoot)

            windows {
                iconFile.set(project.file("src/main/resources/icon.ico"))
                menuGroup = "ThunderStream"
                shortcut = true
                dirChooser = true
                perUserInstall = true
                upgradeUuid = "9b2a7d41-6f3c-4e1a-8c55-2c9f1d0e8a42"
            }
        }
    }
}
