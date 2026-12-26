package com.kishore.kotatsu.companion.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Lightweight built-in icon vectors replacing `material-icons-extended` to keep APK size minimal.
 */
object AppIcons {
    private fun vec(name: String, block: androidx.compose.ui.graphics.vector.ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply(block).build()

    private fun androidx.compose.ui.graphics.vector.ImageVector.Builder.fillPath(d: String) {
        // Not using SVG string parser; explicit path builders below keep zero reflection/parser overhead
    }

    val Home: ImageVector by lazy {
        vec("Home") {
            path(fill = SolidColor(Color.Black), pathFillType = PathFillType.NonZero) {
                moveTo(10f, 20f); lineTo(10f, 14f); lineTo(14f, 14f); lineTo(14f, 20f)
                lineTo(19f, 20f); lineTo(19f, 12f); lineTo(22f, 12f); lineTo(12f, 3f)
                lineTo(2f, 12f); lineTo(5f, 12f); lineTo(5f, 20f); close()
            }
        }
    }

    val Library: ImageVector by lazy {
        vec("Library") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(4f, 6f); lineTo(2f, 6f); lineTo(2f, 20f); lineTo(4f, 22f)
                lineTo(18f, 22f); lineTo(18f, 20f); lineTo(4f, 20f); close()
                moveTo(20f, 2f); lineTo(8f, 2f); curveTo(6.9f, 2f, 6f, 2.9f, 6f, 4f)
                lineTo(6f, 16f); curveTo(6f, 17.1f, 6.9f, 18f, 8f, 18f)
                lineTo(20f, 18f); curveTo(21.1f, 18f, 22f, 17.1f, 22f, 16f)
                lineTo(22f, 4f); curveTo(22f, 2.9f, 21.1f, 2f, 20f, 2f); close()
            }
        }
    }

    val SwapTransfers: ImageVector by lazy {
        vec("SwapTransfers") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(6.99f, 11f); lineTo(3f, 15f); lineTo(6.99f, 19f); lineTo(6.99f, 16f)
                lineTo(14f, 16f); lineTo(14f, 14f); lineTo(6.99f, 14f); close()
                moveTo(21f, 9f); lineTo(17.01f, 5f); lineTo(17.01f, 8f); lineTo(10f, 8f)
                lineTo(10f, 10f); lineTo(17.01f, 10f); lineTo(17.01f, 13f); close()
            }
        }
    }

    val Palette: ImageVector by lazy {
        vec("Palette") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 3f); curveTo(7.03f, 3f, 3f, 7.03f, 3f, 12f)
                curveTo(3f, 16.97f, 7.03f, 21f, 12f, 21f)
                curveTo(12.83f, 21f, 13.5f, 20.33f, 13.5f, 19.5f)
                curveTo(13.5f, 19.11f, 13.35f, 18.76f, 13.11f, 18.49f)
                curveTo(12.88f, 18.23f, 12.73f, 17.88f, 12.73f, 17.5f)
                curveTo(12.73f, 16.67f, 13.4f, 16f, 14.23f, 16f)
                lineTo(16f, 16f); curveTo(19.31f, 16f, 22f, 13.31f, 22f, 10f)
                curveTo(22f, 6.13f, 17.52f, 3f, 12f, 3f); close()
            }
        }
    }

    val Settings: ImageVector by lazy {
        vec("Settings") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(19.14f, 12.94f); curveTo(19.18f, 12.64f, 19.2f, 12.33f, 19.2f, 12f)
                curveTo(19.2f, 11.68f, 19.18f, 11.36f, 19.13f, 11.06f)
                lineTo(21.16f, 9.48f); curveTo(21.34f, 9.34f, 21.39f, 9.07f, 21.28f, 8.87f)
                lineTo(19.36f, 5.55f); curveTo(19.24f, 5.33f, 18.99f, 5.26f, 18.77f, 5.33f)
                lineTo(16.38f, 6.29f); curveTo(15.88f, 5.91f, 15.35f, 5.59f, 14.76f, 5.35f)
                lineTo(14.4f, 2.81f); curveTo(14.36f, 2.57f, 14.16f, 2.4f, 13.92f, 2.4f)
                lineTo(10.08f, 2.4f); curveTo(9.84f, 2.4f, 9.65f, 2.57f, 9.61f, 2.81f)
                lineTo(9.25f, 5.35f); curveTo(8.66f, 5.59f, 8.12f, 5.92f, 7.63f, 6.29f)
                lineTo(5.24f, 5.33f); curveTo(5.02f, 5.25f, 4.77f, 5.33f, 4.65f, 5.55f)
                lineTo(2.74f, 8.87f); curveTo(2.62f, 9.08f, 2.66f, 9.34f, 2.86f, 9.48f)
                lineTo(4.89f, 11.06f); curveTo(4.84f, 11.36f, 4.8f, 11.69f, 4.8f, 12f)
                curveTo(4.8f, 12.31f, 4.82f, 12.64f, 4.87f, 12.94f)
                lineTo(2.84f, 14.52f); curveTo(2.66f, 14.66f, 2.61f, 14.93f, 2.72f, 15.13f)
                lineTo(4.64f, 18.45f); curveTo(4.76f, 18.67f, 5.01f, 18.74f, 5.23f, 18.67f)
                lineTo(7.62f, 17.71f); curveTo(8.12f, 18.09f, 8.65f, 18.41f, 9.24f, 18.65f)
                lineTo(9.6f, 21.19f); curveTo(9.65f, 21.43f, 9.84f, 21.6f, 10.08f, 21.6f)
                lineTo(13.92f, 21.6f); curveTo(14.16f, 21.6f, 14.36f, 21.43f, 14.39f, 21.19f)
                lineTo(14.75f, 18.65f); curveTo(15.34f, 18.41f, 15.88f, 18.09f, 16.37f, 17.71f)
                lineTo(18.76f, 18.67f); curveTo(18.98f, 18.75f, 19.23f, 18.67f, 19.35f, 18.45f)
                lineTo(21.27f, 15.13f); curveTo(21.39f, 14.91f, 21.34f, 14.66f, 21.15f, 14.52f)
                close()
                moveTo(12f, 15.6f); curveTo(10.02f, 15.6f, 8.4f, 13.98f, 8.4f, 12f)
                curveTo(8.4f, 10.02f, 10.02f, 8.4f, 12f, 8.4f)
                curveTo(13.98f, 8.4f, 15.6f, 10.02f, 15.6f, 12f)
                curveTo(15.6f, 13.98f, 13.98f, 15.6f, 12f, 15.6f); close()
            }
        }
    }

    val QrCodeScanner: ImageVector by lazy {
        vec("QrCodeScanner") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(3f, 8f); lineTo(3f, 4f); lineTo(7f, 4f)
                moveTo(17f, 4f); lineTo(21f, 4f); lineTo(21f, 8f)
                moveTo(3f, 16f); lineTo(3f, 20f); lineTo(7f, 20f)
                moveTo(17f, 20f); lineTo(21f, 20f); lineTo(21f, 16f)
                moveTo(8f, 8f); lineTo(11f, 8f); lineTo(11f, 11f); lineTo(8f, 11f); close()
                moveTo(13f, 8f); lineTo(16f, 8f); lineTo(16f, 11f); lineTo(13f, 11f); close()
                moveTo(8f, 13f); lineTo(11f, 13f); lineTo(11f, 16f); lineTo(8f, 16f); close()
                moveTo(13f, 13f); lineTo(16f, 16f)
            }
        }
    }

    val ArrowBack: ImageVector by lazy {
        vec("ArrowBack") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(20f, 11f); lineTo(7.83f, 11f); lineTo(13.42f, 5.41f)
                lineTo(12f, 4f); lineTo(4f, 12f); lineTo(12f, 20f)
                lineTo(13.41f, 18.59f); lineTo(7.83f, 13f); lineTo(20f, 13f); close()
            }
        }
    }

    val ArrowForward: ImageVector by lazy {
        vec("ArrowForward") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 4f); lineTo(10.59f, 5.41f); lineTo(16.17f, 11f)
                lineTo(4f, 11f); lineTo(4f, 13f); lineTo(16.17f, 13f)
                lineTo(10.59f, 18.59f); lineTo(12f, 20f); lineTo(20f, 12f); close()
            }
        }
    }

    val Search: ImageVector by lazy {
        vec("Search") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round
            ) {
                moveTo(11f, 4f); curveTo(7.13f, 4f, 4f, 7.13f, 4f, 11f)
                curveTo(4f, 14.87f, 7.13f, 18f, 11f, 18f)
                curveTo(14.87f, 18f, 18f, 14.87f, 18f, 11f)
                curveTo(18f, 7.13f, 14.87f, 4f, 11f, 4f)
                moveTo(16.5f, 16.5f); lineTo(20.5f, 20.5f)
            }
        }
    }

    val Sync: ImageVector by lazy {
        vec("Sync") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4f, 12f); curveTo(4f, 7.58f, 7.58f, 4f, 12f, 4f)
                curveTo(15.2f, 4f, 17.95f, 5.88f, 19.2f, 8.6f)
                moveTo(19.5f, 4f); lineTo(19.5f, 9f); lineTo(14.5f, 9f)
                moveTo(20f, 12f); curveTo(20f, 16.42f, 16.42f, 20f, 12f, 20f)
                curveTo(8.8f, 20f, 6.05f, 18.12f, 4.8f, 15.4f)
                moveTo(4.5f, 20f); lineTo(4.5f, 15f); lineTo(9.5f, 15f)
            }
        }
    }

    val PlayArrow: ImageVector by lazy {
        vec("PlayArrow") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(8f, 5f); lineTo(8f, 19f); lineTo(19f, 12f); close()
            }
        }
    }

    val Pause: ImageVector by lazy {
        vec("Pause") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(6f, 19f); lineTo(10f, 19f); lineTo(10f, 5f); lineTo(6f, 5f); close()
                moveTo(14f, 5f); lineTo(14f, 19f); lineTo(18f, 19f); lineTo(18f, 5f); close()
            }
        }
    }

    val Download: ImageVector by lazy {
        vec("Download") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(5f, 20f); lineTo(19f, 20f); lineTo(19f, 18f); lineTo(5f, 18f); close()
                moveTo(19f, 9f); lineTo(15f, 9f); lineTo(15f, 3f); lineTo(9f, 3f)
                lineTo(9f, 9f); lineTo(5f, 9f); lineTo(12f, 16f); close()
            }
        }
    }

    val Send: ImageVector by lazy {
        vec("Send") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(2.01f, 21f); lineTo(23f, 12f); lineTo(2.01f, 3f)
                lineTo(2f, 10f); lineTo(17f, 12f); lineTo(2f, 14f); close()
            }
        }
    }

    val BookmarkFilled: ImageVector by lazy {
        vec("BookmarkFilled") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(17f, 3f); lineTo(7f, 3f); curveTo(5.9f, 3f, 5f, 3.9f, 5f, 5f)
                lineTo(5f, 21f); lineTo(12f, 18f); lineTo(19f, 21f)
                lineTo(19f, 5f); curveTo(19f, 3.9f, 18.1f, 3f, 17f, 3f); close()
            }
        }
    }

    val BookmarkOutline: ImageVector by lazy {
        vec("BookmarkOutline") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(17f, 4f); lineTo(7f, 4f); lineTo(7f, 20f)
                lineTo(12f, 17.5f); lineTo(17f, 20f); close()
            }
        }
    }

    val Check: ImageVector by lazy {
        vec("Check") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2.4f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(5f, 12f); lineTo(10f, 17f); lineTo(19f, 7f)
            }
        }
    }

    val Close: ImageVector by lazy {
        vec("Close") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2.2f,
                strokeLineCap = StrokeCap.Round
            ) {
                moveTo(6f, 6f); lineTo(18f, 18f)
                moveTo(18f, 6f); lineTo(6f, 18f)
            }
        }
    }

    val Delete: ImageVector by lazy {
        vec("Delete") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(6f, 19f); curveTo(6f, 20.1f, 6.9f, 21f, 8f, 21f)
                lineTo(16f, 21f); curveTo(17.1f, 21f, 18f, 20.1f, 18f, 19f)
                lineTo(18f, 7f); lineTo(6f, 7f); close()
                moveTo(19f, 4f); lineTo(15.5f, 4f); lineTo(14.5f, 3f)
                lineTo(9.5f, 3f); lineTo(8.5f, 4f); lineTo(5f, 4f)
                lineTo(5f, 6f); lineTo(19f, 6f); close()
            }
        }
    }

    val Desktop: ImageVector by lazy {
        vec("Desktop") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(3f, 4f); lineTo(21f, 4f); lineTo(21f, 16f); lineTo(3f, 16f); close()
                moveTo(8f, 20f); lineTo(16f, 20f)
                moveTo(12f, 16f); lineTo(12f, 20f)
            }
        }
    }

    val BookOpen: ImageVector by lazy {
        vec("BookOpen") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(2f, 5f); curveTo(5f, 4f, 9f, 4.5f, 12f, 6.5f)
                curveTo(15f, 4.5f, 19f, 4f, 22f, 5f)
                lineTo(22f, 19f); curveTo(19f, 18f, 15f, 18.5f, 12f, 20f)
                curveTo(9f, 18.5f, 5f, 18f, 2f, 19f); close()
                moveTo(12f, 6.5f); lineTo(12f, 20f)
            }
        }
    }

    val Add: ImageVector by lazy {
        vec("Add") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2.4f,
                strokeLineCap = StrokeCap.Round
            ) {
                moveTo(12f, 5f); lineTo(12f, 19f)
                moveTo(5f, 12f); lineTo(19f, 12f)
            }
        }
    }

    val Grid: ImageVector by lazy {
        vec("Grid") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(4f, 4f); lineTo(11f, 4f); lineTo(11f, 11f); lineTo(4f, 11f); close()
                moveTo(13f, 4f); lineTo(20f, 4f); lineTo(20f, 11f); lineTo(13f, 11f); close()
                moveTo(4f, 13f); lineTo(11f, 13f); lineTo(11f, 20f); lineTo(4f, 20f); close()
                moveTo(13f, 13f); lineTo(20f, 13f); lineTo(20f, 20f); lineTo(13f, 20f); close()
            }
        }
    }

    val ListView: ImageVector by lazy {
        vec("ListView") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2.2f,
                strokeLineCap = StrokeCap.Round
            ) {
                moveTo(8f, 6f); lineTo(20f, 6f)
                moveTo(8f, 12f); lineTo(20f, 12f)
                moveTo(8f, 18f); lineTo(20f, 18f)
                moveTo(4f, 6f); lineTo(4.01f, 6f)
                moveTo(4f, 12f); lineTo(4.01f, 12f)
                moveTo(4f, 18f); lineTo(4.01f, 18f)
            }
        }
    }

    val Sun: ImageVector by lazy {
        vec("Sun") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round
            ) {
                moveTo(12f, 8f); curveTo(9.79f, 8f, 8f, 9.79f, 8f, 12f)
                curveTo(8f, 14.21f, 9.79f, 16f, 12f, 16f)
                curveTo(14.21f, 16f, 16f, 14.21f, 16f, 12f)
                curveTo(16f, 9.79f, 14.21f, 8f, 12f, 8f)
                moveTo(12f, 2f); lineTo(12f, 4f); moveTo(12f, 20f); lineTo(12f, 22f)
                moveTo(2f, 12f); lineTo(4f, 12f); moveTo(20f, 12f); lineTo(22f, 12f)
            }
        }
    }

    val FlashOn: ImageVector by lazy {
        vec("FlashOn") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(7f, 2f); lineTo(17f, 2f); lineTo(13.5f, 9f)
                lineTo(17.5f, 9f); lineTo(9f, 22f); lineTo(11f, 13f)
                lineTo(7f, 13f); close()
            }
        }
    }

    val Warning: ImageVector by lazy {
        vec("Warning") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(1f, 21f); lineTo(23f, 21f); lineTo(12f, 2f); close()
                moveTo(13f, 18f); lineTo(11f, 18f); lineTo(11f, 16f); lineTo(13f, 16f); close()
                moveTo(13f, 14f); lineTo(11f, 14f); lineTo(11f, 10f); lineTo(13f, 10f); close()
            }
        }
    }
}
