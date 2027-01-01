package com.margacis2.kotatsu

import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.TrayState
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage

object DesktopNotifier {
    var composeTrayState: TrayState? = null
    private var fallbackTrayIcon: TrayIcon? = null

    fun notifyNewChapters(title: String, message: String) {
        val activeTray = composeTrayState
        if (activeTray != null) {
            runCatching {
                activeTray.sendNotification(
                    Notification(title = title, message = message, type = Notification.Type.Info)
                )
                return
            }
        }

        runCatching {
            if (!SystemTray.isSupported()) return
            val tray = SystemTray.getSystemTray()
            val icon = fallbackTrayIcon ?: run {
                val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB).apply {
                    val g = createGraphics()
                    g.color = java.awt.Color(0x67, 0x50, 0xA4)
                    g.fillOval(1, 1, 14, 14)
                    g.dispose()
                }
                TrayIcon(img, "Kotatsu-Redo (Fork)").apply {
                    isImageAutoSize = true
                    tray.add(this)
                }.also { fallbackTrayIcon = it }
            }
            icon.displayMessage(title, message, TrayIcon.MessageType.INFO)
        }
    }
}
