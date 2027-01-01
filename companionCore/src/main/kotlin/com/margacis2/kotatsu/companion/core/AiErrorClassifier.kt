package com.margacis2.kotatsu.companion.core

import kotlinx.serialization.Serializable
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException

enum class AiErrorCategory(val title: String) {
    HARDWARE_INCOMPATIBILITY("Hardware Incompatible"),
    BACKEND_INIT_FAILURE("Acceleration Backend Failed"),
    MODEL_LOAD_FAILURE("Model Loading Failed"),
    INSUFFICIENT_MEMORY("Insufficient Memory"),
    GPU_ALLOCATION_FAILURE("GPU Memory Allocation Failed"),
    THERMAL_THROTTLING("Device Overheating"),
    STORAGE_FAILURE("Insufficient Storage / Disk Error"),
    IMAGE_DECODE_FAILURE("Image Decoding Failed"),
    NETWORK_FAILURE("Network Unreachable"),
    SYNC_FAILURE("Cross-Device Sync Failed"),
    CANCELLED("Cancelled"),
    UNKNOWN_INTERNAL("Internal Error")
}

@Serializable
data class ClassifiedAiError(
    val category: AiErrorCategory,
    val userMessage: String,
    val detail: String = "",
    val recoveryActions: List<String> = emptyList()
)

object AiErrorClassifier {

    fun classify(
        throwable: Throwable? = null,
        rawMessage: String? = null,
        contextHint: String? = null
    ): ClassifiedAiError {
        if (throwable is CancellationException) {
            return ClassifiedAiError(
                category = AiErrorCategory.CANCELLED,
                userMessage = "Processing was cancelled cleanly.",
                recoveryActions = listOf("Retry when ready")
            )
        }

        val combined = buildString {
            append(throwable?.javaClass?.simpleName.orEmpty())
            append(" ")
            append(throwable?.message.orEmpty())
            append(" ")
            append(rawMessage.orEmpty())
            append(" ")
            append(contextHint.orEmpty())
        }.lowercase()

        val safeDetail = sanitizeForDiagnostics(rawMessage ?: throwable?.message ?: "")

        return when {
            "thermal" in combined || "overheat" in combined -> ClassifiedAiError(
                category = AiErrorCategory.THERMAL_THROTTLING,
                userMessage = "Device thermal throttling detected. Background AI was paused to protect hardware.",
                detail = safeDetail,
                recoveryActions = listOf("Let device cool down", "Use Low-Resource profile", "Offload to Paired PC")
            )

            "outofmemory" in combined || "oom" in combined || "insufficient ram" in combined ||
                "critically low ram" in combined || ("alloc" in combined && "host" in combined) -> ClassifiedAiError(
                category = AiErrorCategory.INSUFFICIENT_MEMORY,
                userMessage = "Not enough free RAM to finish this operation safely.",
                detail = safeDetail,
                recoveryActions = listOf("Close background apps", "Switch to compact/quantized model", "Use Low-Resource profile", "Run on Paired PC")
            )

            ("vram" in combined && "exhaust" in combined) ||
                (("dxgi" in combined || "cuda" in combined || "dml" in combined || "gpu" in combined) &&
                    ("out of memory" in combined || "alloc" in combined || "insufficient" in combined)) -> ClassifiedAiError(
                category = AiErrorCategory.GPU_ALLOCATION_FAILURE,
                userMessage = "GPU memory exhausted for this resolution/model; falling back to CPU or smaller scale.",
                detail = safeDetail,
                recoveryActions = listOf("Lower output resolution", "Fallback to CPU backend", "Switch to smaller model")
            )

            "nnapi" in combined || "directml" in combined || "execution provider" in combined ||
                "dxgi" in combined || "adddml" in combined || "addcuda" in combined || "vulkan" in combined -> ClassifiedAiError(
                category = AiErrorCategory.BACKEND_INIT_FAILURE,
                userMessage = "Selected hardware acceleration backend could not initialize cleanly.",
                detail = safeDetail,
                recoveryActions = listOf("Switch backend to CPU / XNNPACK", "Update graphics drivers or use PC offload")
            )

            "no space" in combined || "enospc" in combined || "storage" in combined || "disk" in combined ||
                "free " in combined && "mb" in combined -> ClassifiedAiError(
                category = AiErrorCategory.STORAGE_FAILURE,
                userMessage = "Not enough storage space to save models, caches, or exported archives.",
                detail = safeDetail,
                recoveryActions = listOf("Clear Image Cache", "Remove unused AI models", "Free device storage")
            )

            "decode" in combined || "corrupt" in combined || "invalid image" in combined || "bitmap" in combined && "null" in combined -> ClassifiedAiError(
                category = AiErrorCategory.IMAGE_DECODE_FAILURE,
                userMessage = "Could not decode page image cleanly. Previous valid image was preserved.",
                detail = safeDetail,
                recoveryActions = listOf("Reload chapter page", "Check downloaded CBZ integrity")
            )

            "sha-256" in combined || "missing" in combined && "model" in combined ||
                "onnx" in combined || "protobuf" in combined || "not downloaded" in combined -> ClassifiedAiError(
                category = AiErrorCategory.MODEL_LOAD_FAILURE,
                userMessage = "AI model files are incomplete or failed validation.",
                detail = safeDetail,
                recoveryActions = listOf("Verify / re-download model", "Select an installed model")
            )

            "requires ~" in combined || "incompatible" in combined || "unsupported" in combined && "abi" in combined -> ClassifiedAiError(
                category = AiErrorCategory.HARDWARE_INCOMPATIBILITY,
                userMessage = "This device does not meet the minimum hardware requirements for this model.",
                detail = safeDetail,
                recoveryActions = listOf("Select a Lightweight / Balanced model", "Offload processing to Paired PC")
            )

            "sync" in combined || "artifact" in combined || "conflict" in combined -> ClassifiedAiError(
                category = AiErrorCategory.SYNC_FAILURE,
                userMessage = "Cross-device artifact or progress synchronization could not complete.",
                detail = safeDetail,
                recoveryActions = listOf("Check Wi-Fi/Hotspot pairing", "Retry sync")
            )

            throwable is SocketTimeoutException || throwable is IOException ||
                "unreachable" in combined || "timeout" in combined || "connection refused" in combined ||
                "not connected" in combined -> ClassifiedAiError(
                category = AiErrorCategory.NETWORK_FAILURE,
                userMessage = "Network or paired PC connection was interrupted.",
                detail = safeDetail,
                recoveryActions = listOf("Verify Wi-Fi / Hotspot connection", "Switch to Phone mode for offline use")
            )

            else -> ClassifiedAiError(
                category = AiErrorCategory.UNKNOWN_INTERNAL,
                userMessage = safeDetail.ifBlank { "Unexpected internal error during processing." },
                detail = safeDetail,
                recoveryActions = listOf("Retry operation", "Check AI Diagnostics")
            )
        }
    }

    /**
     * Strips absolute filesystem user home paths and bearer tokens from user/diagnostic messages.
     */
    fun sanitizeForDiagnostics(raw: String): String {
        if (raw.isBlank()) return ""
        return raw
            .replace(Regex("""[A-Za-z]:\\Users\\[^\\\s]+"""), "<user-dir>")
            .replace(Regex("""/home/[^/\s]+"""), "<user-dir>")
            .replace(Regex("""/data/user/\d+/[^/\s]+"""), "<app-dir>")
            .replace(Regex("""Bearer\s+[A-Za-z0-9._\-]{8,}""", RegexOption.IGNORE_CASE), "Bearer <redacted>")
            .take(240)
            .trim()
    }
}
