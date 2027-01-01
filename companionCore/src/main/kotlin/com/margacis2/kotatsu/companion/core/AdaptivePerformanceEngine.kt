package com.margacis2.kotatsu.companion.core

import com.margacis2.kotatsu.companion.core.colorization.SharedColorizationCatalog
import com.margacis2.kotatsu.companion.core.colorization.SharedColorizationTier
import com.margacis2.kotatsu.companion.core.colorization.SharedModelSpec
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationCatalog
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationModelSpec
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationPurpose
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

@Serializable
data class RuntimePressureSignals(
    val availableRamMb: Long = 1024L,
    val totalRamMb: Long = 4096L,
    val freeStorageMb: Long = 2048L,
    val thermalState: ThermalState = ThermalState.NOMINAL,
    val batteryPercent: Int = 100,
    val isCharging: Boolean = true,
    val isPowerSaveMode: Boolean = false,
    val isAppInBackground: Boolean = false,
    val lowMemoryTrimCount: Int = 0
)

@Serializable
data class AdaptiveExecutionPlan(
    val detectedProfile: CapabilityProfile,
    val effectiveProfile: CapabilityProfile,
    val manualOverrideActive: Boolean,
    val preferredBackendOrder: List<AiBackendType>,
    val maxImageDecodeLongSidePx: Int,
    val preferCompactBitmapFormat: Boolean,
    val imageMemoryCacheMb: Int,
    val imageDiskCacheMb: Int,
    val prefetchPagesCount: Int,
    val aiColorLongSide: Int,
    val aiThreads: Int,
    val aiBatchSize: Int,
    val maxConcurrentAiJobs: Int,
    val allowBackgroundWork: Boolean,
    val preferQuantizedModels: Boolean,
    val adaptationReasons: List<String> = emptyList()
)

data class ModelCompatibilityAssessment(
    val modelId: String,
    val modelName: String,
    val compatible: Boolean,
    val estimatedPeakMemoryMb: Int,
    val recommendedBackend: AiBackendType,
    val fallbackBackends: List<AiBackendType>,
    val warnings: List<String> = emptyList(),
    val blockingReason: String? = null
)

/**
 * Thread-safe circuit breaker recording repeated backend initialization or execution failures per model
 * so incompatible GPU/NPU delegates are skipped instead of crashing inference repeatedly.
 */
object BackendFailureTracker {
    private val failedPairs = ConcurrentHashMap<String, Int>()

    private fun key(modelId: String, backend: AiBackendType): String = "$modelId::${backend.name}"

    fun recordFailure(modelId: String, backend: AiBackendType) {
        if (backend == AiBackendType.CPU) return
        failedPairs.compute(key(modelId, backend)) { _, prev -> (prev ?: 0) + 1 }
    }

    fun isMarkedUnsafe(modelId: String, backend: AiBackendType): Boolean {
        if (backend == AiBackendType.CPU) return false
        return (failedPairs[key(modelId, backend)] ?: 0) >= 1
    }

    fun filterUnsafe(modelId: String, chain: List<AiBackendType>): List<AiBackendType> {
        val filtered = chain.filter { !isMarkedUnsafe(modelId, it) }
        return if (AiBackendType.CPU in filtered) filtered else filtered + AiBackendType.CPU
    }

    fun reset(modelId: String? = null) {
        if (modelId == null) {
            failedPairs.clear()
        } else {
            val prefix = "$modelId::"
            failedPairs.keys.filter { it.startsWith(prefix) }.forEach { failedPairs.remove(it) }
        }
    }

    fun listMarkedUnsafe(): List<String> = failedPairs.keys.sorted()
}

/**
 * Central hardware-aware performance & AI compatibility coordinator shared by Android and Desktop.
 */
object AdaptivePerformanceEngine {

    fun buildExecutionPlan(
        caps: UniversalHardwareCapabilities,
        pressure: RuntimePressureSignals = RuntimePressureSignals(
            availableRamMb = caps.availableRamMb,
            totalRamMb = caps.totalRamMb,
            freeStorageMb = caps.availableStorageMb,
            thermalState = caps.thermalState,
            batteryPercent = caps.batteryPercent,
            isCharging = caps.isCharging,
            isPowerSaveMode = caps.isPowerSaveMode
        ),
        profileOverride: String? = null,
        preferGpuAcceleration: Boolean = true,
        requestedColorLongSide: Int = 576
    ): AdaptiveExecutionPlan {
        val detected = CapabilityProfileClassifier.classify(caps)
        val effective = CapabilityProfileClassifier.resolveProfile(caps, profileOverride)
        val manualOverride = !profileOverride.isNullOrBlank() && !profileOverride.equals("AUTO", ignoreCase = true)
        val reasons = mutableListOf<String>()

        val lowRamNow = pressure.availableRamMb in 1..420 || pressure.lowMemoryTrimCount >= 3
        val criticalRamNow = pressure.availableRamMb in 1..180
        val hotNow = pressure.thermalState.severityRank >= ThermalState.SEVERE.severityRank
        val warmNow = pressure.thermalState == ThermalState.MODERATE
        val lowBattery = !pressure.isCharging && pressure.batteryPercent <= 15
        val storageTight = pressure.freeStorageMb in 0..512

        if (lowRamNow) reasons.add("Low available RAM (${pressure.availableRamMb} MB) — reducing buffers & decode size")
        if (hotNow) reasons.add("Thermal throttling (${pressure.thermalState.label}) — capping threads & background work")
        if (pressure.isPowerSaveMode) reasons.add("Power-save mode active — preferring compact execution")
        if (lowBattery) reasons.add("Low battery (${pressure.batteryPercent}%) — reducing background prefetch")
        if (storageTight) reasons.add("Low storage (${pressure.freeStorageMb} MB free) — shrinking disk cache target")
        if (pressure.isAppInBackground) reasons.add("App backgrounded — pausing non-essential heavy work")

        var decodeMaxSide = when (effective) {
            CapabilityProfile.LOW_RESOURCE -> 1440
            CapabilityProfile.ENTRY_LEVEL -> 1920
            CapabilityProfile.BALANCED -> 2560
            CapabilityProfile.HIGH_PERFORMANCE -> 3200
            CapabilityProfile.WORKSTATION_CLASS -> 4096
        }
        if (criticalRamNow) decodeMaxSide = min(decodeMaxSide, 1280)
        else if (lowRamNow) decodeMaxSide = min(decodeMaxSide, 1600)

        val memCacheMb = when {
            criticalRamNow -> 16
            lowRamNow -> 24
            effective == CapabilityProfile.LOW_RESOURCE -> 24
            effective == CapabilityProfile.ENTRY_LEVEL -> 36
            effective == CapabilityProfile.BALANCED -> 64
            effective == CapabilityProfile.HIGH_PERFORMANCE -> if (caps.platform == DevicePlatform.ANDROID) 96 else 192
            else -> if (caps.platform == DevicePlatform.ANDROID) 128 else 384
        }

        val maxStorageBudgetMb = ((pressure.freeStorageMb.coerceAtLeast(128L)) / 6L).toInt().coerceIn(64, 1024)
        val idealDiskMb = when (effective) {
            CapabilityProfile.LOW_RESOURCE -> 120
            CapabilityProfile.ENTRY_LEVEL -> 180
            CapabilityProfile.BALANCED -> 320
            CapabilityProfile.HIGH_PERFORMANCE -> 512
            CapabilityProfile.WORKSTATION_CLASS -> 1024
        }
        val diskCacheMb = min(idealDiskMb, maxStorageBudgetMb)

        var prefetch = when (effective) {
            CapabilityProfile.LOW_RESOURCE -> 1
            CapabilityProfile.ENTRY_LEVEL -> 2
            CapabilityProfile.BALANCED -> 3
            CapabilityProfile.HIGH_PERFORMANCE -> 4
            CapabilityProfile.WORKSTATION_CLASS -> 6
        }
        if (lowRamNow || lowBattery || pressure.isPowerSaveMode || hotNow) {
            prefetch = if (criticalRamNow || pressure.isAppInBackground) 0 else min(prefetch, 1)
        }

        var colorSide = when (effective) {
            CapabilityProfile.LOW_RESOURCE -> min(requestedColorLongSide, 384)
            CapabilityProfile.ENTRY_LEVEL -> min(requestedColorLongSide, 480)
            CapabilityProfile.BALANCED -> requestedColorLongSide.coerceIn(384, 576)
            CapabilityProfile.HIGH_PERFORMANCE -> requestedColorLongSide.coerceIn(448, 768)
            CapabilityProfile.WORKSTATION_CLASS -> requestedColorLongSide.coerceIn(512, 1024)
        }
        if (lowRamNow) colorSide = min(colorSide, 384)

        val maxPlatformThreads = if (caps.platform == DevicePlatform.ANDROID) 6 else 8
        var threads = when (effective) {
            CapabilityProfile.LOW_RESOURCE -> min(caps.cpuThreads, 2)
            CapabilityProfile.ENTRY_LEVEL -> min(caps.cpuThreads, 3)
            CapabilityProfile.BALANCED -> min(caps.cpuThreads, 4)
            CapabilityProfile.HIGH_PERFORMANCE -> min(caps.cpuThreads, maxPlatformThreads)
            CapabilityProfile.WORKSTATION_CLASS -> min(caps.cpuThreads, maxPlatformThreads)
        }.coerceAtLeast(1)
        if (hotNow || warmNow && effective == CapabilityProfile.LOW_RESOURCE) {
            threads = min(threads, 2)
        }

        val batchSize = when {
            criticalRamNow || lowRamNow || hotNow -> 1
            effective == CapabilityProfile.WORKSTATION_CLASS && caps.gpuVramMb >= 6144L -> 4
            effective == CapabilityProfile.HIGH_PERFORMANCE && (caps.directMlSupported || caps.cudaSupported || caps.gpuVramMb >= 3072L) -> 2
            else -> 1
        }

        val maxConcurrent = when {
            lowRamNow || hotNow || pressure.isPowerSaveMode -> 1
            effective == CapabilityProfile.WORKSTATION_CLASS -> 3
            effective == CapabilityProfile.HIGH_PERFORMANCE && caps.platform != DevicePlatform.ANDROID -> 2
            else -> 1
        }

        val allowBackground = !pressure.isAppInBackground &&
            !hotNow &&
            !criticalRamNow &&
            !(lowBattery && !pressure.isCharging) &&
            !caps.isBackgroundRestricted

        val backends = buildPreferredBackendChain(caps, preferGpuAcceleration && !hotNow, effective)

        return AdaptiveExecutionPlan(
            detectedProfile = detected,
            effectiveProfile = effective,
            manualOverrideActive = manualOverride,
            preferredBackendOrder = backends,
            maxImageDecodeLongSidePx = decodeMaxSide,
            preferCompactBitmapFormat = criticalRamNow || effective == CapabilityProfile.LOW_RESOURCE,
            imageMemoryCacheMb = memCacheMb,
            imageDiskCacheMb = diskCacheMb,
            prefetchPagesCount = prefetch,
            aiColorLongSide = colorSide,
            aiThreads = threads,
            aiBatchSize = batchSize,
            maxConcurrentAiJobs = maxConcurrent,
            allowBackgroundWork = allowBackground,
            preferQuantizedModels = effective == CapabilityProfile.LOW_RESOURCE ||
                effective == CapabilityProfile.ENTRY_LEVEL ||
                caps.totalRamMb <= 4200L ||
                caps.platform == DevicePlatform.ANDROID,
            adaptationReasons = reasons
        )
    }

    private fun buildPreferredBackendChain(
        caps: UniversalHardwareCapabilities,
        allowHardwareAccel: Boolean,
        profile: CapabilityProfile
    ): List<AiBackendType> {
        val chain = mutableListOf<AiBackendType>()
        if (allowHardwareAccel) {
            when (caps.platform) {
                DevicePlatform.ANDROID -> {
                    if (caps.cpuArchitecture.contains("arm", ignoreCase = true) ||
                        caps.onnxProviders.any { it.contains("XNNPACK", true) }
                    ) {
                        chain.add(AiBackendType.XNNPACK)
                    }
                    if (caps.nnapiSupported && profile != CapabilityProfile.LOW_RESOURCE) {
                        chain.add(AiBackendType.NNAPI)
                    }
                    if (caps.vulkanSupported && caps.onnxProviders.any { it.contains("VULKAN", true) }) {
                        chain.add(AiBackendType.VULKAN)
                    }
                }
                DevicePlatform.WINDOWS, DevicePlatform.DESKTOP_OTHER -> {
                    if (caps.cudaSupported && caps.onnxProviders.any { it.contains("CUDA", true) }) {
                        chain.add(AiBackendType.CUDA)
                    }
                    if (caps.directMlSupported) {
                        chain.add(AiBackendType.DIRECTML)
                    }
                    if (caps.vulkanSupported && caps.onnxProviders.any { it.contains("VULKAN", true) }) {
                        chain.add(AiBackendType.VULKAN)
                    }
                }
            }
        }
        chain.add(AiBackendType.CPU)
        return chain.distinct()
    }

    fun evaluateColorModelCompatibility(
        spec: SharedModelSpec,
        caps: UniversalHardwareCapabilities,
        plan: AdaptiveExecutionPlan
    ): ModelCompatibilityAssessment {
        val estMemMb = estimateColorModelMemoryMb(spec)
        val totalRamMb = caps.totalRamMb.coerceAtLeast(512L)
        val warnings = mutableListOf<String>()
        var blocking: String? = null

        if (totalRamMb < spec.minRamGb * 850L) {
            blocking = "Requires ~${spec.minRamGb} GB RAM (device has ${totalRamMb / 1024} GB)."
        } else if (caps.availableRamMb in 1 until (estMemMb / 2).toLong() && caps.platform == DevicePlatform.ANDROID) {
            warnings.add("Tight free RAM (${caps.availableRamMb} MB vs ~${estMemMb} MB peak); consider closing other apps or using PC offload.")
        }

        // Known operator constraints: Sana diffusion is CPU/GPU-heavy INT8 & ColorUNet/Lab often fail NNAPI dynamic ops
        val rawChain = plan.preferredBackendOrder.filter { backend ->
            when (backend) {
                AiBackendType.NNAPI -> spec.id == "mini_unet_mobilenet_v3" || spec.id == "manga_colorization_v2_fp32"
                AiBackendType.DIRECTML -> spec.id != "sana_manga_coloring_int8" || caps.gpuVramMb >= 4096L
                AiBackendType.CUDA -> caps.gpuVramMb >= (estMemMb / 2).coerceAtLeast(2048)
                else -> true
            }
        }
        val safeChain = BackendFailureTracker.filterUnsafe(spec.id, rawChain)
        if (safeChain.firstOrNull() == AiBackendType.CPU && plan.preferredBackendOrder.firstOrNull() != AiBackendType.CPU) {
            warnings.add("Hardware accelerator bypassed/unsupported for ${spec.name}; running safe CPU fallback.")
        }

        return ModelCompatibilityAssessment(
            modelId = spec.id,
            modelName = spec.name,
            compatible = blocking == null,
            estimatedPeakMemoryMb = estMemMb,
            recommendedBackend = safeChain.firstOrNull() ?: AiBackendType.CPU,
            fallbackBackends = safeChain,
            warnings = warnings,
            blockingReason = blocking
        )
    }

    fun evaluateTranslationModelCompatibility(
        spec: SharedTranslationModelSpec,
        caps: UniversalHardwareCapabilities,
        plan: AdaptiveExecutionPlan
    ): ModelCompatibilityAssessment {
        val estMemMb = ((spec.expectedSizeBytes / (1024L * 1024L)) * 2 + 160L).toInt().coerceAtLeast(180)
        val totalRamMb = caps.totalRamMb.coerceAtLeast(512L)
        val warnings = mutableListOf<String>()
        val blocking = if (totalRamMb < spec.minRamGb * 850L) {
            "Requires ~${spec.minRamGb} GB RAM for ${spec.name}."
        } else null

        // Transformer/CTC seq2seq shapes are safest on XNNPACK / CPU / DirectML FP32+INT8 rather than mobile NNAPI
        val rawChain = plan.preferredBackendOrder.filter { backend ->
            backend != AiBackendType.NNAPI
        }
        val safeChain = BackendFailureTracker.filterUnsafe(spec.id, rawChain)
        return ModelCompatibilityAssessment(
            modelId = spec.id,
            modelName = spec.name,
            compatible = blocking == null,
            estimatedPeakMemoryMb = estMemMb,
            recommendedBackend = safeChain.firstOrNull() ?: AiBackendType.CPU,
            fallbackBackends = safeChain,
            warnings = warnings,
            blockingReason = blocking
        )
    }

    fun selectBestCompatibleColorModel(
        requestedModelId: String,
        caps: UniversalHardwareCapabilities,
        plan: AdaptiveExecutionPlan
    ): SharedModelSpec {
        val requested = SharedColorizationCatalog.getSpec(requestedModelId)
        val reqEval = evaluateColorModelCompatibility(requested, caps, plan)
        if (reqEval.compatible && (!plan.preferQuantizedModels || requested.tier != SharedColorizationTier.HIGH_QUALITY || caps.totalRamMb >= requested.minRamGb * 1024L)) {
            return requested
        }
        return SharedColorizationCatalog.models
            .sortedBy { it.expectedSizeBytes }
            .firstOrNull { evaluateColorModelCompatibility(it, caps, plan).compatible }
            ?: requested
    }

    fun selectBestCompatibleTranslationModel(
        purpose: SharedTranslationPurpose,
        caps: UniversalHardwareCapabilities,
        plan: AdaptiveExecutionPlan
    ): SharedTranslationModelSpec? {
        val candidates = SharedTranslationCatalog.models.filter { it.purpose == purpose }
        val sorted = if (plan.preferQuantizedModels) {
            candidates.sortedBy { it.expectedSizeBytes }
        } else {
            candidates.sortedByDescending { if (it.isDefault) 1 else 0 }
        }
        return sorted.firstOrNull { evaluateTranslationModelCompatibility(it, caps, plan).compatible }
            ?: candidates.minByOrNull { it.expectedSizeBytes }
    }

    fun estimateColorModelMemoryMb(spec: SharedModelSpec): Int {
        val fileMb = (spec.expectedSizeBytes / (1024L * 1024L)).toInt().coerceAtLeast(16)
        return when (spec.id) {
            "sana_manga_coloring_int8" -> 3200
            "ddcolor_artistic_large_512", "ddcolor_paper_large_512" -> 1150
            "colorunet_manga_61m_ref" -> 720
            "manga_light_colorizer_v6", "manga_light_colorizer_v6_sam" -> 640
            "mini_unet_mobilenet_v3" -> 180
            else -> (fileMb * 3 + 180).coerceAtLeast(256)
        }
    }
}
