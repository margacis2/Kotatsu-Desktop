package com.margacis2.kotatsu

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.NavigateBefore
import androidx.compose.material.icons.automirrored.rounded.NavigateNext
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest

data class PreviewImageItem(
    val title: String,
    val imageUrl: String,
    val refererUrl: String = ""
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ImagePreviewDialog(
    images: List<PreviewImageItem>,
    initialIndex: Int = 0,
    onDismiss: () -> Unit
) {
    if (images.isEmpty()) return
    var currentIndex by remember { mutableStateOf(initialIndex.coerceIn(0, images.lastIndex)) }
    val current = images[currentIndex]

    var zoomScale by remember(currentIndex) { mutableStateOf(1f) }
    var panOffset by remember(currentIndex) { mutableStateOf(Offset.Zero) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    val focusRequester = remember { FocusRequester() }
    val entryAnim = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
        entryAnim.animateTo(1f, animationSpec = tween(220, easing = FastOutSlowInEasing))
    }

    fun applyZoom(newZoom: Float, anchor: Offset? = null) {
        val clamped = newZoom.coerceIn(1f, 6f)
        if (clamped == 1f) {
            zoomScale = 1f
            panOffset = Offset.Zero
            return
        }
        if (anchor != null && viewportSize.width > 0 && viewportSize.height > 0) {
            val center = Offset(viewportSize.width / 2f, viewportSize.height / 2f)
            val deltaFromCenter = anchor - center
            val ratio = clamped / zoomScale
            panOffset = (panOffset - deltaFromCenter) * ratio + deltaFromCenter
        }
        zoomScale = clamped
    }

    val isTextInputFocused = LocalIsTextInputFocused.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.88f * entryAnim.value))
                .focusRequester(focusRequester)
                .focusable()
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown) {
                        when {
                            event.key == Key.Escape -> {
                                onDismiss()
                                true
                            }
                            !isTextInputFocused && (event.key == Key.Backspace || (event.key == Key.DirectionLeft && event.isAltPressed)) -> {
                                onDismiss()
                                true
                            }
                            event.key == Key.DirectionLeft && currentIndex > 0 -> {
                                currentIndex--
                                true
                            }
                            event.key == Key.DirectionRight && currentIndex < images.lastIndex -> {
                                currentIndex++
                                true
                            }
                            event.isCtrlPressed && (event.key == Key.Equals || event.key == Key.NumPadAdd) -> {
                                applyZoom(zoomScale + 0.35f)
                                true
                            }
                            event.isCtrlPressed && (event.key == Key.Minus || event.key == Key.NumPadSubtract) -> {
                                applyZoom(zoomScale - 0.35f)
                                true
                            }
                            event.isCtrlPressed && event.key == Key.Zero -> {
                                applyZoom(1f)
                                true
                            }
                            else -> false
                        }
                    } else false
                }
                .onSizeChanged { viewportSize = it }
                .onPointerEvent(PointerEventType.Scroll) { event ->
                    val change = event.changes.firstOrNull() ?: return@onPointerEvent
                    val delta = change.scrollDelta.y
                    if (delta != 0f) {
                        val factor = if (delta < 0f) 1.15f else 0.87f
                        applyZoom(zoomScale * factor, anchor = change.position)
                    }
                }
                .pointerInput(currentIndex) {
                    detectTapGestures(
                        onDoubleTap = { tap ->
                            if (zoomScale > 1.05f) applyZoom(1f) else applyZoom(2.2f, anchor = tap)
                        }
                    )
                }
                .pointerInput(currentIndex, zoomScale) {
                    if (zoomScale > 1f) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            panOffset += dragAmount
                        }
                    }
                }
        ) {
            val platformContext = LocalPlatformContext.current
            val request = remember(current.imageUrl, current.refererUrl, platformContext) {
                ImageRequest.Builder(platformContext)
                    .data(current.imageUrl)
                    .apply {
                        if (current.refererUrl.isNotBlank()) {
                            httpHeaders(
                                NetworkHeaders.Builder()
                                    .set("Referer", current.refererUrl)
                                    .build()
                            )
                        }
                    }
                    .build()
            }

            AsyncImage(
                model = request,
                contentDescription = current.title,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(48.dp)
                    .graphicsLayer {
                        val s = (0.92f + 0.08f * entryAnim.value) * zoomScale
                        scaleX = s
                        scaleY = s
                        translationX = panOffset.x
                        translationY = panOffset.y
                        alpha = entryAnim.value
                    }
            )

            // Top bar
            Surface(
                color = Color(0xCC161616),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(16.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = current.title + if (images.size > 1) " (${currentIndex + 1}/${images.size})" else "",
                        color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 460.dp)
                    )
                    IconButton(onClick = { applyZoom(zoomScale - 0.35f) }, enabled = zoomScale > 1f) {
                        Icon(Icons.Rounded.ZoomOut, "Zoom out", tint = Color.White)
                    }
                    Text("${(zoomScale * 100).toInt()}%", color = Color.LightGray, style = MaterialTheme.typography.labelMedium)
                    IconButton(onClick = { applyZoom(zoomScale + 0.35f) }, enabled = zoomScale < 6f) {
                        Icon(Icons.Rounded.ZoomIn, "Zoom in", tint = Color.White)
                    }
                    IconButton(onClick = { applyZoom(1f) }, enabled = zoomScale > 1f) {
                        Icon(Icons.Rounded.CenterFocusWeak, "Reset zoom", tint = Color.White)
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, "Close (Esc)", tint = Color.White)
                    }
                }
            }

            if (images.size > 1) {
                if (currentIndex > 0) {
                    IconButton(
                        onClick = { currentIndex-- },
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(16.dp)
                            .background(Color(0xAA181818), CircleShape)
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.NavigateBefore, "Previous image", tint = Color.White)
                    }
                }
                if (currentIndex < images.lastIndex) {
                    IconButton(
                        onClick = { currentIndex++ },
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(16.dp)
                            .background(Color(0xAA181818), CircleShape)
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.NavigateNext, "Next image", tint = Color.White)
                    }
                }
            }
        }
    }
}
