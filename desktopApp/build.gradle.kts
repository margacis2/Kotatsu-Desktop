import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.zxing.core)

    implementation(compose.desktop.currentOs)

    implementation("org.jetbrains.compose.material3:material3:1.13.0")
    implementation(libs.kotlinx.coroutinesSwing)

    implementation(libs.compose.uiToolingPreview)
    // Coil 3 for loading manga covers & pages using your OkHttpClient
    implementation("io.coil-kt.coil3:coil-compose:3.7.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.7.0")
    implementation("org.jetbrains.compose.material:material-icons-extended:1.7.3")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:5.5.1")
    implementation("org.jsoup:jsoup:1.24.1")
    implementation("org.json:json:20261213")
    compileOnly("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    testImplementation(kotlin("test"))

}

configurations.matching { it.name.contains("proguard", ignoreCase = true) }.all {
    resolutionStrategy {
        force("org.jetbrains.kotlin:kotlin-metadata-jvm:2.5.0")
    }
}

configurations.matching { it.name.endsWith("RuntimeClasspath", ignoreCase = true) }.all {
    exclude(group = "com.microsoft.onnxruntime", module = "onnxruntime")
}

tasks.withType<Jar> {
    manifest {
        attributes["SplashScreen-Image"] = "splash.png"
    }
}

compose.desktop {
    application {
        mainClass = "com.margacis2.kotatsu.MainKt"
        jvmArgs(
            "-Dfile.encoding=UTF-8",
            "-splash:\$APPDIR/resources/splash.png"
        )

        buildTypes.release.proguard {
            // ProGuard 7.10.0 cannot parse Kotlin 2.5.0 KmEffectType metadata in kotlin-stdlib
            isEnabled.set(false)
            version.set("7.10.0")
            configurationFiles.from(project.file("proguard-rules.pro"))
        }
        nativeDistributions {
            outputBaseDir.set(project.layout.buildDirectory.dir("compose/releases"))
            appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))
            targetFormats(
                TargetFormat.Msi,
                TargetFormat.Exe,
                TargetFormat.Deb,
                TargetFormat.Rpm
            )
            packageName = "KotatsuDesktop"
            packageVersion = "1.0.5"
            vendor = "margacis2 (Kotatsu-Redo Fork)"
            description = "Kotatsu-Redo (Fork) - Unofficial Desktop Manga & Manhwa Reader"

            modules(
                "java.base",
                "java.desktop",
                "java.instrument",
                "java.logging",
                "java.management",
                "jdk.management",
                "java.naming",
                "java.net.http",
                "java.sql",
                "java.xml",
                "jdk.accessibility",
                "jdk.charsets",
                "jdk.crypto.ec",
                "jdk.crypto.mscapi",
                "jdk.httpserver",
                "jdk.unsupported",
                "jdk.zipfs"
            )
            windows {
                iconFile.set(project.file("src/main/resources/app_icon.ico"))
                menuGroup = "Kotatsu-Redo (Fork)"
                shortcut = true
                menu = true
                perUserInstall = false
                dirChooser = true
                installationPath = "KotatsuRedoFork"
                upgradeUuid = "c4a9e7b2-6f1d-4c83-a254-7e9b3d10f862"
            }

            linux {
                iconFile.set(project.file("src/main/resources/app_icon.png"))
                packageName = "kotatsu-desktop"
                debMaintainer = "margacis2"
                menuGroup = "Utility"
                appCategory = "Graphics"
            }
        }
    }
}

tasks.matching { it.name == "createDistributable" || it.name == "createReleaseDistributable" }.configureEach {
    val subDirName = if (name == "createReleaseDistributable") "main-release" else "main"
    val appDirProvider = project.layout.buildDirectory.dir("compose/releases/$subDirName/app/KotatsuDesktop")
    doLast {
        if (!System.getProperty("os.name").lowercase().contains("win")) return@doLast
        val appDir = appDirProvider.get().asFile
        val requiredFiles = listOf(
            "KotatsuDesktop.exe",
            "runtime/release",
            "runtime/bin/server/jvm.dll",
            "runtime/bin/jli.dll",
            "runtime/bin/java.dll",
            "runtime/bin/vcruntime140.dll",
            "runtime/bin/vcruntime140_1.dll",
            "runtime/bin/msvcp140.dll",
            "runtime/lib/modules",
            "app/KotatsuDesktop.cfg",
            "app/skiko-windows-x64.dll"
        )
        val missing = requiredFiles.filter { rel ->
            val f = File(appDir, rel)
            !f.isFile || f.length() == 0L
        }
        if (missing.isNotEmpty()) {
            throw GradleException("Windows runtime verification failed! Missing/empty in $appDir: ${missing.joinToString()}")
        }
        val relText = File(appDir, "runtime/release").readText()
        if (!relText.contains("java.instrument")) {
            throw GradleException("Windows runtime verification failed! java.instrument module is missing from runtime/release.")
        }
        if (!relText.contains("jdk.accessibility")) {
            throw GradleException("Windows runtime verification failed! jdk.accessibility module is missing from runtime/release (causes AccessBridge AWTError / 'Failed to launch JVM' on laptops with .accessibility.properties).")
        }
        val cfgText = File(appDir, "app/KotatsuDesktop.cfg").readText()
        if (!cfgText.contains("app.mainclass=com.margacis2.kotatsu.MainKt")) {
            throw GradleException("Windows launcher verification failed! KotatsuDesktop.cfg does not point to com.margacis2.kotatsu.MainKt.")
        }
        if (!cfgText.contains("jpackage.app-version=1.0.5")) {
            throw GradleException("Windows launcher verification failed! KotatsuDesktop.cfg app-version is not 1.0.5.")
        }
        // Verify PE x64 (0x8664) architecture for native launcher, JVM, and Skiko
        listOf("KotatsuDesktop.exe", "runtime/bin/server/jvm.dll", "app/skiko-windows-x64.dll").forEach { rel ->
            val bytes = File(appDir, rel).readBytes()
            val peOff = ByteBuffer.wrap(bytes, 0x3C, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val machine = ByteBuffer.wrap(bytes, peOff + 4, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            if (machine != 0x8664) {
                throw GradleException("Windows runtime verification failed! $rel is not x64 (PE machine=0x${machine.toString(16)})")
            }
        }
        logger.lifecycle("Verified complete Windows x64 runtime bundle in $appDir (${requiredFiles.size} critical files OK).")
    }
}

tasks.matching { it.name == "packageMsi" || it.name == "packageReleaseMsi" }.configureEach {
    val subDirName = if (name == "packageReleaseMsi") "main-release" else "main"
    val msiDirProvider = project.layout.buildDirectory.dir("compose/releases/$subDirName/msi")
    doLast {
        if (!System.getProperty("os.name").lowercase().contains("win")) return@doLast
        val msiDir = msiDirProvider.get().asFile
        val msiFile = msiDir.listFiles { f -> f.isFile && f.extension.equals("msi", ignoreCase = true) }
            ?.maxByOrNull { it.lastModified() }
            ?: return@doLast

        val psLines = listOf(
            "\$ErrorActionPreference = 'Stop'",
            "\$msiPath = \$env:KOTATSU_MSI_PATH",
            "\$installer = New-Object -ComObject WindowsInstaller.Installer",
            "\$db = \$installer.GetType().InvokeMember('OpenDatabase', 'InvokeMethod', \$null, \$installer, @(\$msiPath, 1))",
            "try {",
            "  \$pView = \$db.GetType().InvokeMember('OpenView', 'InvokeMethod', \$null, \$db, @(\"UPDATE `Property` SET `Value`='Kotatsu-Redo (Fork)' WHERE `Property`='ProductName'\"))",
            "  \$pView.GetType().InvokeMember('Execute', 'InvokeMethod', \$null, \$pView, \$null) | Out-Null",
            "  \$pView.GetType().InvokeMember('Close', 'InvokeMethod', \$null, \$pView, \$null) | Out-Null",
            "  [System.Runtime.InteropServices.Marshal]::ReleaseComObject(\$pView) | Out-Null",
            "  \$sView = \$db.GetType().InvokeMember('OpenView', 'InvokeMethod', \$null, \$db, @('SELECT `Shortcut`, `Name` FROM `Shortcut`'))",
            "  \$sView.GetType().InvokeMember('Execute', 'InvokeMethod', \$null, \$sView, \$null) | Out-Null",
            "  \$updates = @()",
            "  while (\$true) {",
            "    \$rec = \$sView.GetType().InvokeMember('Fetch', 'InvokeMethod', \$null, \$sView, \$null)",
            "    if (\$null -eq \$rec) { break }",
            "    \$id = \$rec.GetType().InvokeMember('StringData', 'GetProperty', \$null, \$rec, @(1))",
            "    \$name = \$rec.GetType().InvokeMember('StringData', 'GetProperty', \$null, \$rec, @(2))",
            "    [System.Runtime.InteropServices.Marshal]::ReleaseComObject(\$rec) | Out-Null",
            "    if (\$name -like '*|KotatsuDesktop') { \$updates += ,@(\$id, (\$name.Split('|')[0] + '|Kotatsu-Redo (Fork)')) }",
            "    elseif (\$name -eq 'KotatsuDesktop') { \$updates += ,@(\$id, 'Kotatsu-Redo (Fork)') }",
            "  }",
            "  \$sView.GetType().InvokeMember('Close', 'InvokeMethod', \$null, \$sView, \$null) | Out-Null",
            "  [System.Runtime.InteropServices.Marshal]::ReleaseComObject(\$sView) | Out-Null",
            "  foreach (\$u in \$updates) {",
            "    \$uId = \$u[0]",
            "    \$uName = \$u[1]",
            "    \$uSql = \"UPDATE `Shortcut` SET `Name`='\" + \$uName + \"' WHERE `Shortcut`='\" + \$uId + \"'\"",
            "    \$uView = \$db.GetType().InvokeMember('OpenView', 'InvokeMethod', \$null, \$db, @(\$uSql))",
            "    \$uView.GetType().InvokeMember('Execute', 'InvokeMethod', \$null, \$uView, \$null) | Out-Null",
            "    \$uView.GetType().InvokeMember('Close', 'InvokeMethod', \$null, \$uView, \$null) | Out-Null",
            "    [System.Runtime.InteropServices.Marshal]::ReleaseComObject(\$uView) | Out-Null",
            "  }",
            "  \$newProductCode = '{' + [guid]::NewGuid().ToString().ToUpper() + '}'",
            "  \$pcView = \$db.GetType().InvokeMember('OpenView', 'InvokeMethod', \$null, \$db, @(\"UPDATE `Property` SET `Value`='\$newProductCode' WHERE `Property`='ProductCode'\"))",
            "  \$pcView.GetType().InvokeMember('Execute', 'InvokeMethod', \$null, \$pcView, \$null) | Out-Null",
            "  \$pcView.GetType().InvokeMember('Close', 'InvokeMethod', \$null, \$pcView, \$null) | Out-Null",
            "  [System.Runtime.InteropServices.Marshal]::ReleaseComObject(\$pcView) | Out-Null",
            "  \$pvView = \$db.GetType().InvokeMember('OpenView', 'InvokeMethod', \$null, \$db, @(\"SELECT `Value` FROM `Property` WHERE `Property`='ProductVersion'\"))",
            "  \$pvView.GetType().InvokeMember('Execute', 'InvokeMethod', \$null, \$pvView, \$null) | Out-Null",
            "  \$pvRec = \$pvView.GetType().InvokeMember('Fetch', 'InvokeMethod', \$null, \$pvView, \$null)",
            "  \$pVer = \$pvRec.GetType().InvokeMember('StringData', 'GetProperty', \$null, \$pvRec, @(1))",
            "  [System.Runtime.InteropServices.Marshal]::ReleaseComObject(\$pvRec) | Out-Null",
            "  \$pvView.GetType().InvokeMember('Close', 'InvokeMethod', \$null, \$pvView, \$null) | Out-Null",
            "  [System.Runtime.InteropServices.Marshal]::ReleaseComObject(\$pvView) | Out-Null",
            "  \$uv = \$db.GetType().InvokeMember('OpenView', 'InvokeMethod', \$null, \$db, @(\"SELECT `UpgradeCode`, `VersionMin` FROM `Upgrade` WHERE `ActionProperty`='JP_DOWNGRADABLE_FOUND'\"))",
            "  \$uv.GetType().InvokeMember('Execute', 'InvokeMethod', \$null, \$uv, \$null) | Out-Null",
            "  \$urec = \$uv.GetType().InvokeMember('Fetch', 'InvokeMethod', \$null, \$uv, \$null)",
            "  \$uCode = \$urec.GetType().InvokeMember('StringData', 'GetProperty', \$null, \$urec, @(1))",
            "  \$uVerMin = \$urec.GetType().InvokeMember('StringData', 'GetProperty', \$null, \$urec, @(2))",
            "  [System.Runtime.InteropServices.Marshal]::ReleaseComObject(\$urec) | Out-Null",
            "  \$uv.GetType().InvokeMember('Close', 'InvokeMethod', \$null, \$uv, \$null) | Out-Null",
            "  [System.Runtime.InteropServices.Marshal]::ReleaseComObject(\$uv) | Out-Null",
            "  \$insUpgradableSql = 'INSERT INTO `Upgrade` (`UpgradeCode`, `VersionMax`, `Attributes`, `ActionProperty`) VALUES (''' + \$uCode + ''', ''' + \$pVer + ''', 769, ''JP_UPGRADABLE_FOUND'')'",
            "  \$insUpgradeSql = 'INSERT INTO `Upgrade` (`UpgradeCode`, `VersionMin`, `Attributes`, `ActionProperty`) VALUES (''' + \$uCode + ''', ''' + \$uVerMin + ''', 2, ''JP_DOWNGRADABLE_FOUND'')'",
            "  \$guardSqls = @(",
            "    'DELETE FROM `Property` WHERE `Property`=''WixUIRMOption''',",
            "    'DELETE FROM `Property` WHERE `Property`=''REBOOT''',",
            "    'INSERT INTO `Property` (`Property`, `Value`) VALUES (''REBOOT'', ''ReallySuppress'')',",
            "    'DELETE FROM `Property` WHERE `Property`=''MSIRESTARTMANAGERCONTROL''',",
            "    'INSERT INTO `Property` (`Property`, `Value`) VALUES (''MSIRESTARTMANAGERCONTROL'', ''Disable'')',",
            "    'DELETE FROM `Upgrade` WHERE `ActionProperty`=''JP_UPGRADABLE_FOUND''',",
            "    \$insUpgradableSql,",
            "    'DELETE FROM `Upgrade` WHERE `ActionProperty`=''JP_DOWNGRADABLE_FOUND''',",
            "    \$insUpgradeSql,",
            "    'INSERT INTO `CustomAction` (`Action`, `Type`, `Target`) VALUES (''JpPreventDowngrading'', 19, ''A newer version of [ProductName] is already installed. Downgrading to an older version is not supported.'')',",
            "    'INSERT INTO `InstallUISequence` (`Action`, `Condition`, `Sequence`) VALUES (''JpPreventDowngrading'', ''JP_DOWNGRADABLE_FOUND'', 27)',",
            "    'INSERT INTO `InstallExecuteSequence` (`Action`, `Condition`, `Sequence`) VALUES (''JpPreventDowngrading'', ''JP_DOWNGRADABLE_FOUND'', 27)',",
            "    'INSERT INTO `CustomAction` (`Action`, `Type`, `Source`, `Target`) VALUES (''KotatsuSetTaskkillPath'', 51, ''KOTATSU_TASKKILL_EXE'', ''[System64Folder]taskkill.exe'')',",
            "    'INSERT INTO `CustomAction` (`Action`, `Type`, `Source`, `Target`) VALUES (''KotatsuStopRunningApp'', 114, ''KOTATSU_TASKKILL_EXE'', ''/F /T /IM KotatsuDesktop.exe'')',",
            "    'INSERT INTO `InstallUISequence` (`Action`, `Sequence`) VALUES (''KotatsuSetTaskkillPath'', 785)',",
            "    'INSERT INTO `InstallUISequence` (`Action`, `Sequence`) VALUES (''KotatsuStopRunningApp'', 790)',",
            "    'INSERT INTO `InstallExecuteSequence` (`Action`, `Sequence`) VALUES (''KotatsuSetTaskkillPath'', 785)',",
            "    'INSERT INTO `InstallExecuteSequence` (`Action`, `Sequence`) VALUES (''KotatsuStopRunningApp'', 790)'",
            "  )",
            "  foreach (\$gSql in \$guardSqls) {",
            "    \$gView = \$db.GetType().InvokeMember('OpenView', 'InvokeMethod', \$null, \$db, @(\$gSql))",
            "    \$gView.GetType().InvokeMember('Execute', 'InvokeMethod', \$null, \$gView, \$null) | Out-Null",
            "    \$gView.GetType().InvokeMember('Close', 'InvokeMethod', \$null, \$gView, \$null) | Out-Null",
            "    [System.Runtime.InteropServices.Marshal]::ReleaseComObject(\$gView) | Out-Null",
            "  }",
            "  \$si = \$db.GetType().InvokeMember('SummaryInformation', 'GetProperty', \$null, \$db, @(5))",
            "  \$si.GetType().InvokeMember('Property', 'SetProperty', \$null, \$si, @(3, 'Kotatsu-Redo (Fork)'))",
            "  \$si.GetType().InvokeMember('Property', 'SetProperty', \$null, \$si, @(4, 'Kotatsu-Redo (Fork)'))",
            "  \$newPkgCode = '{' + [guid]::NewGuid().ToString().ToUpper() + '}'",
            "  \$si.GetType().InvokeMember('Property', 'SetProperty', \$null, \$si, @(9, \$newPkgCode))",
            "  \$si.GetType().InvokeMember('Persist', 'InvokeMethod', \$null, \$si, \$null) | Out-Null",
            "  [System.Runtime.InteropServices.Marshal]::ReleaseComObject(\$si) | Out-Null",
            "  \$db.GetType().InvokeMember('Commit', 'InvokeMethod', \$null, \$db, \$null) | Out-Null",
            "} finally {",
            "  [System.Runtime.InteropServices.Marshal]::ReleaseComObject(\$db) | Out-Null",
            "  [System.Runtime.InteropServices.Marshal]::ReleaseComObject(\$installer) | Out-Null",
            "}"
        )
        val encodedPs = Base64.getEncoder().encodeToString(
            psLines.joinToString("\r\n").toByteArray(Charsets.UTF_16LE)
        )

        val proc = ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-EncodedCommand", encodedPs).apply {
            environment()["KOTATSU_MSI_PATH"] = msiFile.absolutePath
            redirectErrorStream(true)
        }.start()
        val output = proc.inputStream.bufferedReader().readText()
        val exitCode = proc.waitFor()
        if (exitCode != 0) {
            throw RuntimeException("Failed to polish MSI display metadata (exit=$exitCode): $output")
        }
    }
}

val universalSkikoRuntimes: Configuration = configurations.create("universalSkikoRuntimes") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    val skikoVer = "0.156.1"
    universalSkikoRuntimes("org.jetbrains.skiko:skiko-awt-runtime-windows-x64:$skikoVer")
    universalSkikoRuntimes("org.jetbrains.skiko:skiko-awt-runtime-windows-arm64:$skikoVer")
    universalSkikoRuntimes("org.jetbrains.skiko:skiko-awt-runtime-linux-x64:$skikoVer")
    universalSkikoRuntimes("org.jetbrains.skiko:skiko-awt-runtime-linux-arm64:$skikoVer")
    universalSkikoRuntimes("org.jetbrains.skiko:skiko-awt-runtime-macos-x64:$skikoVer")
    universalSkikoRuntimes("org.jetbrains.skiko:skiko-awt-runtime-macos-arm64:$skikoVer")
}

tasks.register<Jar>("packageUniversalJar") {
    group = "compose desktop"
    description = "Builds a cross-platform Java 21+ uber JAR bundling Skiko natives for Windows, Linux, and macOS (x64 & ARM64)."
    dependsOn("packageUberJarForCurrentOS")

    val pkgVersion = "1.0.5"
    val jarsDir = project.layout.buildDirectory.dir("compose/jars")
    archiveFileName.set("KotatsuDesktop-Universal-Java21-$pkgVersion.jar")
    destinationDirectory.set(jarsDir)
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    isZip64 = true

    manifest {
        attributes(
            "Main-Class" to "com.margacis2.kotatsu.MainKt",
            "Implementation-Title" to "Kotatsu-Redo (Fork)",
            "Implementation-Version" to pkgVersion
        )
    }

    from(provider {
        val dir = jarsDir.get().asFile
        val baseJar = dir.listFiles { f ->
            f.isFile && f.extension.equals("jar", true) &&
                !f.name.contains("Universal", ignoreCase = true) &&
                f.name.endsWith("-$pkgVersion.jar")
        }?.maxByOrNull { it.lastModified() }
            ?: throw GradleException("Base uber JAR for $pkgVersion not found in $dir")
        zipTree(baseJar)
    }) {
        exclude("META-INF/MANIFEST.MF", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    }

    from(provider {
        universalSkikoRuntimes.resolve().map { jarFile -> zipTree(jarFile) }
    }) {
        exclude("META-INF/MANIFEST.MF", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/versions/**")
    }

    doLast {
        val outJar = archiveFile.get().asFile
        val entries = ZipFile(outJar).use { zf ->
            zf.entries().asSequence().map { it.name }.toSet()
        }
        val required = listOf(
            "skiko-windows-x64.dll",
            "skiko-windows-arm64.dll",
            "libskiko-linux-x64.so",
            "libskiko-linux-arm64.so",
            "libskiko-macos-x64.dylib",
            "libskiko-macos-arm64.dylib",
            "com/margacis2/kotatsu/MainKt.class"
        )
        val missing = required.filter { it !in entries }
        if (missing.isNotEmpty()) {
            throw GradleException("Universal JAR verification failed! Missing: ${missing.joinToString()}")
        }
        logger.lifecycle("Verified Universal Java 21 JAR (${outJar.length()} bytes) with all 6 OS Skiko natives: ${outJar.absolutePath}")
    }
}

