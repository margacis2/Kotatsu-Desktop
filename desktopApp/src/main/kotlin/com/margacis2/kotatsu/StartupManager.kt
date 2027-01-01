package com.margacis2.kotatsu

import java.io.File

object StartupManager {
    private fun resolveLaunchCommand(): String? {
        // 1. jpackage sets this to the real installed .exe / binary path
        System.getProperty("jpackage.app-path")?.takeIf { File(it).exists() }?.let {
            return "\"$it\" --minimized"
        }

        val os = System.getProperty("os.name").lowercase()
        if (os.contains("win")) {
            val programFiles = System.getenv("ProgramFiles") ?: "C:\\Program Files"
            val localAppData = System.getenv("LOCALAPPDATA") ?: "${System.getProperty("user.home")}\\AppData\\Local"
            val candidates = listOf(
                "$programFiles\\Kotatsu Desktop\\Kotatsu Desktop.exe",
                "$programFiles\\KotatsuDesktop\\KotatsuDesktop.exe",
                "$localAppData\\Kotatsu Desktop\\Kotatsu Desktop.exe",
                "$localAppData\\KotatsuDesktop\\KotatsuDesktop.exe",
                "$localAppData\\Programs\\Kotatsu Desktop\\Kotatsu Desktop.exe",
                "$localAppData\\Programs\\KotatsuDesktop\\KotatsuDesktop.exe"
            )
            candidates.firstOrNull { File(it).exists() }?.let {
                return "\"$it\" --minimized"
            }

            // 2. Fallback if running from a packaged uber-JAR
            val codeSource = runCatching {
                File(StartupManager::class.java.protectionDomain.codeSource.location.toURI())
            }.getOrNull()
            if (codeSource != null && codeSource.isFile && codeSource.name.endsWith(".jar", ignoreCase = true)) {
                val javaw = File(System.getProperty("java.home"), "bin\\javaw.exe")
                if (javaw.exists()) {
                    return "\"${javaw.absolutePath}\" -jar \"${codeSource.absolutePath}\" --minimized"
                }
            }
        } else if (os.contains("linux")) {
            listOf(
                "/opt/kotatsudesktop/bin/KotatsuDesktop",
                "/opt/kotatsu-desktop/bin/KotatsuDesktop",
                "/usr/bin/kotatsudesktop"
            ).firstOrNull { File(it).exists() }?.let {
                return "\"$it\" --minimized"
            }
        }

        val cmd = ProcessHandle.current().info().command().orElse(null)
        return cmd?.takeIf { !it.endsWith("java.exe", ignoreCase = true) && !it.endsWith("/java") }
            ?.let { "\"$it\" --minimized" }
    }

    fun setAutoStartEnabled(enabled: Boolean): Result<String> = runCatching {
        val os = System.getProperty("os.name").lowercase()
        when {
            os.contains("win") -> {
                val appData = System.getenv("APPDATA")
                    ?: "${System.getProperty("user.home")}\\AppData\\Roaming"
                val startupDir = File(appData, "Microsoft\\Windows\\Start Menu\\Programs\\Startup").apply { mkdirs() }
                val vbsFile = File(startupDir, "KotatsuDesktop.vbs")

                // Clean up any old registry entry if present
                runCatching {
                    ProcessBuilder("reg", "delete", """HKCU\Software\Microsoft\Windows\CurrentVersion\Run""", "/v", "KotatsuDesktop", "/f")
                        .start().waitFor()
                }

                if (enabled) {
                    val cmd = resolveLaunchCommand()
                        ?: error("Could not locate installed Kotatsu-Redo (Fork) .exe or .jar")
                    val vbsEscaped = cmd.replace("\"", "\"\"")
                    vbsFile.writeText(
                        """
                        Set WshShell = CreateObject("WScript.Shell")
                        WshShell.Run "$vbsEscaped", 0, False
                        """.trimIndent()
                    )
                    "Auto-start enabled in Windows Startup folder!"
                } else {
                    if (vbsFile.exists()) vbsFile.delete()
                    "Auto-start disabled"
                }
            }
            os.contains("linux") -> {
                val autostartDir = File(System.getProperty("user.home"), ".config/autostart").apply { mkdirs() }
                val desktopFile = File(autostartDir, "kotatsu-desktop.desktop")
                if (enabled) {
                    val cmd = resolveLaunchCommand() ?: error("Could not locate Kotatsu-Redo (Fork) executable")
                    desktopFile.writeText(
                        """
                        [Desktop Entry]
                        Type=Application
                        Name=Kotatsu-Redo (Fork)
                        Exec=$cmd
                        X-GNOME-Autostart-enabled=true
                        """.trimIndent()
                    )
                    "Autostart entry created"
                } else {
                    desktopFile.delete()
                    "Autostart entry removed"
                }
            }
            else -> "Unsupported OS for auto-start"
        }
    }
}
