package com.margacis2.kotatsu.companion.core

import kotlinx.serialization.Serializable

enum class DevicePlatform {
    ANDROID,
    WINDOWS,
    DESKTOP_OTHER
}

enum class CapabilityProfile(val label: String, val summary: String) {
    LOW_RESOURCE("Low-Resource", "Strict memory/cache caps, sequential CPU inference, lightweight models"),
    ENTRY_LEVEL("Entry-Level", "Conservative buffers, quantized/compact models, low concurrency"),
    BALANCED("Balanced", "Adaptive prefetch, hardware acceleration where stable, standard caches"),
    HIGH_PERFORMANCE("High-Performance", "High-res decoding, accelerated GPU/NPU backends, parallel queues"),
    WORKSTATION_CLASS("Workstation-Class", "Maximum batch & cache headroom, heavy GPU/DirectML/CUDA models")
}

enum class GpuVendor(val label: String) {
    NVIDIA("NVIDIA"),
    AMD("AMD"),
    INTEL("Intel"),
    QUALCOMM_ADRENO("Qualcomm Adreno"),
    ARM_MALI("ARM Mali"),
    IMAGINATION_POWERVR("PowerVR"),
    SOFTWARE_CPU("Software / CPU"),
    UNKNOWN("Unknown")
}

enum class AiBackendType(val label: String) {
    CPU("CPU"),
    XNNPACK("XNNPACK (ARM/SIMD CPU)"),
    NNAPI("Android NNAPI"),
    VULKAN("Vulkan"),
    DIRECTML("DirectML (DX12 GPU)"),
    CUDA("NVIDIA CUDA"),
    OPENCL("OpenCL"),
    REMOTE_PC("Paired PC Offload")
}

enum class ThermalState(val label: String, val severityRank: Int) {
    NOMINAL("Nominal", 0),
    LIGHT("Warm", 1),
    MODERATE("Moderate Load", 2),
    SEVERE("Hot (Throttled)", 3),
    CRITICAL("Overheated", 4),
    UNKNOWN("Unknown", 0)
}

@Serializable
data class UniversalHardwareCapabilities(
    val platform: DevicePlatform,
    val cpuModel: String = "CPU",
    val cpuArchitecture: String = "unknown",
    val cpuCores: Int = 1,
    val cpuThreads: Int = 1,
    val cpuFeatures: List<String> = emptyList(),
    val totalRamMb: Long = 2048L,
    val availableRamMb: Long = 512L,
    val totalStorageMb: Long = 16_384L,
    val availableStorageMb: Long = 2048L,
    val osVersionName: String = "",
    val apiLevel: Int = 0,
    val screenWidthPx: Int = 1080,
    val screenHeightPx: Int = 1920,
    val densityDpi: Int = 320,
    val refreshRateHz: Float = 60f,
    val gpuVendor: GpuVendor = GpuVendor.UNKNOWN,
    val gpuName: String = "Integrated Graphics",
    val gpuVramMb: Long = 0L,
    val openGlEsVersion: String = "",
    val vulkanSupported: Boolean = false,
    val vulkanVersion: String = "",
    val nnapiSupported: Boolean = false,
    val directMlSupported: Boolean = false,
    val cudaSupported: Boolean = false,
    val openClSupported: Boolean = false,
    val hardwareAccelerationAvailable: Boolean = false,
    val onnxProviders: List<String> = emptyList(),
    val thermalState: ThermalState = ThermalState.UNKNOWN,
    val batteryPercent: Int = 100,
    val isCharging: Boolean = true,
    val isPowerSaveMode: Boolean = false,
    val isBackgroundRestricted: Boolean = false,
    val isLowRamDevice: Boolean = false,
    val supportedImageFormats: List<String> = listOf("PNG", "JPEG", "WEBP")
) {
    fun detectedBackends(): List<AiBackendType> {
        val list = mutableListOf<AiBackendType>()
        if (cudaSupported || onnxProviders.any { it.contains("CUDA", true) }) list.add(AiBackendType.CUDA)
        if (directMlSupported || onnxProviders.any { it.contains("DML", true) || it.contains("DIRECTML", true) }) list.add(AiBackendType.DIRECTML)
        if (vulkanSupported) list.add(AiBackendType.VULKAN)
        if (openClSupported) list.add(AiBackendType.OPENCL)
        if (nnapiSupported) list.add(AiBackendType.NNAPI)
        if (platform == DevicePlatform.ANDROID || onnxProviders.any { it.contains("XNNPACK", true) }) list.add(AiBackendType.XNNPACK)
        list.add(AiBackendType.CPU)
        return list.distinct()
    }
}

object CapabilityProfileClassifier {
    /**
     * Pure capability-driven profile classification from live runtime metrics.
     * Never matches or hardcodes specific commercial device or GPU model names.
     */
    fun classify(caps: UniversalHardwareCapabilities): CapabilityProfile {
        val totalRam = caps.totalRamMb.coerceAtLeast(256L)
        val availRam = caps.availableRamMb.coerceAtLeast(64L)
        val effectiveGpuAccel = caps.hardwareAccelerationAvailable &&
            (caps.cudaSupported || caps.directMlSupported || caps.vulkanSupported || caps.nnapiSupported)

        if (caps.isLowRamDevice || totalRam <= 2600L || availRam <= 260L) {
            return CapabilityProfile.LOW_RESOURCE
        }
        if (caps.isPowerSaveMode && !caps.isCharging && caps.platform == DevicePlatform.ANDROID) {
            return if (totalRam <= 4500L) CapabilityProfile.LOW_RESOURCE else CapabilityProfile.ENTRY_LEVEL
        }

        return when (caps.platform) {
            DevicePlatform.ANDROID -> when {
                totalRam <= 4200L || caps.cpuArchitecture == "armeabi-v7a" -> CapabilityProfile.ENTRY_LEVEL
                totalRam >= 10_240L && availRam >= 3200L && caps.cpuCores >= 8 && effectiveGpuAccel ->
                    CapabilityProfile.HIGH_PERFORMANCE
                totalRam >= 6144L && caps.cpuCores >= 6 -> CapabilityProfile.BALANCED
                else -> CapabilityProfile.ENTRY_LEVEL
            }
            DevicePlatform.WINDOWS, DevicePlatform.DESKTOP_OTHER -> when {
                totalRam >= 24_576L && caps.cpuThreads >= 12 &&
                    (caps.gpuVramMb >= 6144L || (caps.cudaSupported && caps.gpuVramMb >= 4096L)) ->
                    CapabilityProfile.WORKSTATION_CLASS
                totalRam >= 12_288L && caps.cpuThreads >= 8 &&
                    (caps.gpuVramMb >= 3072L || caps.directMlSupported || caps.cudaSupported) ->
                    CapabilityProfile.HIGH_PERFORMANCE
                totalRam >= 6144L && caps.cpuThreads >= 4 -> CapabilityProfile.BALANCED
                else -> CapabilityProfile.ENTRY_LEVEL
            }
        }
    }

    fun resolveProfile(caps: UniversalHardwareCapabilities, overrideName: String?): CapabilityProfile {
        val clean = overrideName?.trim().orEmpty()
        if (clean.isNotBlank() && !clean.equals("AUTO", ignoreCase = true)) {
            CapabilityProfile.entries.firstOrNull { it.name.equals(clean, ignoreCase = true) }?.let { return it }
            // Backwards compatibility with legacy 3-tier profile setting names
            when (clean.uppercase()) {
                "BATTERY_SAVER" -> return CapabilityProfile.LOW_RESOURCE
                "PERFORMANCE" -> return CapabilityProfile.HIGH_PERFORMANCE
            }
        }
        return classify(caps)
    }

    fun inferGpuVendor(rawName: String): GpuVendor {
        val low = rawName.lowercase()
        return when {
            "nvidia" in low || "geforce" in low || "rtx" in low || "gtx" in low || "quadro" in low -> GpuVendor.NVIDIA
            "amd" in low || "radeon" in low || "vega" in low -> GpuVendor.AMD
            "intel" in low || "uhd" in low || "iris" in low || "arc" in low -> GpuVendor.INTEL
            "adreno" in low || "qualcomm" in low -> GpuVendor.QUALCOMM_ADRENO
            "mali" in low || "immortalis" in low -> GpuVendor.ARM_MALI
            "powervr" in low || "rogue" in low -> GpuVendor.IMAGINATION_POWERVR
            "swiftshader" in low || "llvmpipe" in low || "microsoft basic" in low -> GpuVendor.SOFTWARE_CPU
            else -> GpuVendor.UNKNOWN
        }
    }
}
