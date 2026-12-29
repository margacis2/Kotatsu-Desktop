package com.margacis2.kotatsu.android.feature.devices

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.margacis2.kotatsu.android.core.design.AppIcons
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun QrScannerScreen(
    onQrDetected: (String) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasCameraPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    var torchEnabled by remember { mutableStateOf(false) }
    var cameraRef by remember { mutableStateOf<Camera?>(null) }
    var statusText by remember { mutableStateOf("Point camera at the Kotatsu Windows pairing QR, or pick a screenshot via Scan QR from Image") }
    var multiCandidates by remember { mutableStateOf<List<String>?>(null) }
    val detectedLock = remember { AtomicBoolean(false) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCameraPerm = granted
        if (!granted) statusText = "Camera permission denied. Tap Scan QR from Image to select a saved screenshot."
    }

    fun handleSelectedImageUri(uri: Uri) {
        scope.launch {
            statusText = "Decoding QR from image locally..."
            when (val res = QrCodeDecoder.decodeFromImageUri(context, uri)) {
                is QrImageScanOutcome.Single -> {
                    if (detectedLock.compareAndSet(false, true)) onQrDetected(res.rawText)
                }
                is QrImageScanOutcome.Multiple -> {
                    multiCandidates = res.candidates
                    statusText = "Multiple QR codes found — choose one."
                }
                is QrImageScanOutcome.Failed -> {
                    statusText = res.message
                }
            }
        }
    }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) handleSelectedImageUri(uri)
    }
    val docPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) handleSelectedImageUri(uri)
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPerm) permLauncher.launch(Manifest.permission.CAMERA)
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        if (hasCameraPerm) {
            val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
            DisposableEffect(Unit) {
                onDispose { analyzerExecutor.shutdown() }
            }

            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    val previewView = PreviewView(ctx)
                    val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                    cameraProviderFuture.addListener({
                        val provider = cameraProviderFuture.get()
                        val preview = Preview.Builder().build().also {
                            it.setSurfaceProvider(previewView.surfaceProvider)
                        }
                        val analysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                        analysis.setAnalyzer(analyzerExecutor) { proxy ->
                            QrCodeDecoder.decodeCameraFrame(proxy)?.let { text ->
                                if (detectedLock.compareAndSet(false, true)) {
                                    previewView.post { onQrDetected(text) }
                                }
                            }
                            proxy.close()
                        }
                        runCatching {
                            provider.unbindAll()
                            cameraRef = provider.bindToLifecycle(
                                lifecycleOwner,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview,
                                analysis
                            )
                        }
                    }, ContextCompat.getMainExecutor(ctx))
                    previewView
                }
            )
        }

        Canvas(modifier = Modifier.fillMaxSize()) {
            val boxSize = minOf(size.width, size.height) * 0.68f
            val left = (size.width - boxSize) / 2f
            val top = (size.height - boxSize) / 2f
            drawRect(Color.Black.copy(alpha = 0.56f))
            drawRoundRect(
                color = Color.Transparent,
                topLeft = Offset(left, top),
                size = Size(boxSize, boxSize),
                cornerRadius = CornerRadius(24f, 24f),
                blendMode = BlendMode.Clear
            )
            drawRoundRect(
                color = Color(0xFFFF6B4A),
                topLeft = Offset(left, top),
                size = Size(boxSize, boxSize),
                cornerRadius = CornerRadius(24f, 24f),
                style = Stroke(width = 6f)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onClose,
                modifier = Modifier.background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
            ) {
                Icon(AppIcons.Close, "Close Scanner", tint = Color.White)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = {
                        runCatching {
                            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        }.onFailure {
                            docPicker.launch(arrayOf("image/png", "image/jpeg", "image/webp"))
                        }
                    },
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                ) {
                    Text("Scan QR from Image", color = Color.White)
                }
                IconButton(
                    onClick = {
                        torchEnabled = !torchEnabled
                        cameraRef?.cameraControl?.enableTorch(torchEnabled)
                    },
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                ) {
                    Icon(AppIcons.FlashOn, "Torch", tint = if (torchEnabled) Color(0xFFFFCA80) else Color.White)
                }
            }
        }

        Surface(
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(24.dp),
            color = Color.Black.copy(alpha = 0.78f),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(statusText, color = Color.White, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(14.dp))
        }
    }

    if (multiCandidates != null) {
        val options = multiCandidates!!
        AlertDialog(
            onDismissRequest = { multiCandidates = null },
            title = { Text("Multiple QR Codes Found") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Select the Kotatsu pairing QR code to verify:", style = MaterialTheme.typography.bodySmall)
                    options.forEach { raw ->
                        OutlinedButton(
                            onClick = {
                                multiCandidates = null
                                if (detectedLock.compareAndSet(false, true)) onQrDetected(raw)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(raw.take(64))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { multiCandidates = null }) { Text("Cancel") }
            }
        )
    }
}
