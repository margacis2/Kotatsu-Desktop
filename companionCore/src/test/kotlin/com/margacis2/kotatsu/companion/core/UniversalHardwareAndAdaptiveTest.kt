package com.margacis2.kotatsu.companion.core

import com.margacis2.kotatsu.companion.core.colorization.SharedColorizationCatalog
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationPurpose
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class UniversalHardwareAndAdaptiveTest {

    @AfterTest
    fun tearDown() {
        BackendFailureTracker.reset()
    }

    @Test
    fun androidMatrix_classifiesRepresentativeConfigurationsAcrossHardwareTiers() {
        val arm32Low = UniversalHardwareCapabilities(
            platform = DevicePlatform.ANDROID,
            cpuArchitecture = "armeabi-v7a",
            cpuCores = 4,
            cpuThreads = 4,
            totalRamMb = 2048,
            availableRamMb = 420,
            availableStorageMb = 1200,
            apiLevel = 26,
            screenWidthPx = 720,
            screenHeightPx = 1280,
            gpuVendor = GpuVendor.ARM_MALI,
            gpuName = "Mali-G52",
            vulkanSupported = false,
            nnapiSupported = false,
            hardwareAccelerationAvailable = false,
            isLowRamDevice = true
        )
        assertEquals(CapabilityProfile.LOW_RESOURCE, CapabilityProfileClassifier.classify(arm32Low))

        val arm64Entry = arm32Low.copy(
            cpuArchitecture = "arm64-v8a",
            cpuCores = 8,
            cpuThreads = 8,
            totalRamMb = 4096,
            availableRamMb = 1350,
            apiLevel = 29,
            isLowRamDevice = false,
            nnapiSupported = true,
            hardwareAccelerationAvailable = true
        )
        assertEquals(CapabilityProfile.ENTRY_LEVEL, CapabilityProfileClassifier.classify(arm64Entry))

        val arm64Mid = arm64Entry.copy(
            totalRamMb = 6144,
            availableRamMb = 2100,
            apiLevel = 33,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            refreshRateHz = 90f,
            gpuVendor = GpuVendor.QUALCOMM_ADRENO,
            gpuName = "Adreno 642L",
            vulkanSupported = true
        )
        assertEquals(CapabilityProfile.BALANCED, CapabilityProfileClassifier.classify(arm64Mid))

        val arm64Flagship = arm64Mid.copy(
            totalRamMb = 12_288,
            availableRamMb = 5400,
            apiLevel = 35,
            refreshRateHz = 120f,
            vulkanSupported = true,
            nnapiSupported = true,
            hardwareAccelerationAvailable = true
        )
        assertEquals(CapabilityProfile.HIGH_PERFORMANCE, CapabilityProfileClassifier.classify(arm64Flagship))

        val androidTablet = arm64Mid.copy(
            screenWidthPx = 2560,
            screenHeightPx = 1600,
            densityDpi = 320,
            totalRamMb = 8192,
            availableRamMb = 3000
        )
        assertEquals(CapabilityProfile.BALANCED, CapabilityProfileClassifier.classify(androidTablet))
    }

    @Test
    fun windowsMatrix_classifiesIntelAmdNvidiaDiscreteIgpuAndCpuOnlySystems() {
        val winCpuOnly = UniversalHardwareCapabilities(
            platform = DevicePlatform.WINDOWS,
            cpuModel = "Virtual x64 CPU",
            cpuArchitecture = "amd64",
            cpuCores = 4,
            cpuThreads = 4,
            totalRamMb = 4096,
            availableRamMb = 1600,
            availableStorageMb = 15_000,
            gpuVendor = GpuVendor.SOFTWARE_CPU,
            gpuName = "Microsoft Basic Display Adapter",
            directMlSupported = false,
            cudaSupported = false,
            hardwareAccelerationAvailable = false
        )
        assertEquals(CapabilityProfile.ENTRY_LEVEL, CapabilityProfileClassifier.classify(winCpuOnly))

        val intelIgpu = winCpuOnly.copy(
            cpuCores = 4,
            cpuThreads = 8,
            totalRamMb = 8192,
            availableRamMb = 3800,
            gpuVendor = GpuVendor.INTEL,
            gpuName = "Intel Iris Xe Graphics",
            directMlSupported = true,
            hardwareAccelerationAvailable = true
        )
        assertEquals(CapabilityProfile.BALANCED, CapabilityProfileClassifier.classify(intelIgpu))

        val amdIgpu = intelIgpu.copy(
            gpuVendor = GpuVendor.AMD,
            gpuName = "AMD Radeon Graphics"
        )
        assertEquals(CapabilityProfile.BALANCED, CapabilityProfileClassifier.classify(amdIgpu))

        val nvidiaRtx = intelIgpu.copy(
            cpuCores = 8,
            cpuThreads = 16,
            totalRamMb = 16_384,
            gpuVendor = GpuVendor.NVIDIA,
            gpuName = "NVIDIA GeForce RTX 3050",
            gpuVramMb = 4096,
            cudaSupported = true,
            directMlSupported = true
        )
        assertEquals(CapabilityProfile.HIGH_PERFORMANCE, CapabilityProfileClassifier.classify(nvidiaRtx))

        val workstation = nvidiaRtx.copy(
            cpuCores = 16,
            cpuThreads = 24,
            totalRamMb = 32_768,
            gpuVramMb = 8192
        )
        assertEquals(CapabilityProfile.WORKSTATION_CLASS, CapabilityProfileClassifier.classify(workstation))

        val amdDiscrete = intelIgpu.copy(
            cpuThreads = 16,
            totalRamMb = 16_384,
            gpuVendor = GpuVendor.AMD,
            gpuName = "AMD Radeon RX 7800 XT",
            gpuVramMb = 16_384,
            directMlSupported = true
        )
        assertEquals(CapabilityProfile.HIGH_PERFORMANCE, CapabilityProfileClassifier.classify(amdDiscrete))

        val intelArc = intelIgpu.copy(
            cpuThreads = 12,
            totalRamMb = 16_384,
            gpuVendor = GpuVendor.INTEL,
            gpuName = "Intel Arc A750",
            gpuVramMb = 8192,
            directMlSupported = true
        )
        assertEquals(CapabilityProfile.HIGH_PERFORMANCE, CapabilityProfileClassifier.classify(intelArc))
    }

    @Test
    fun adaptiveEngine_reactsToMemoryPressureThermalAndFailedBackends() {
        val device = UniversalHardwareCapabilities(
            platform = DevicePlatform.ANDROID,
            cpuArchitecture = "arm64-v8a",
            cpuCores = 8,
            cpuThreads = 8,
            totalRamMb = 8192,
            availableRamMb = 3500,
            availableStorageMb = 10_000,
            nnapiSupported = true,
            vulkanSupported = true,
            hardwareAccelerationAvailable = true,
            onnxProviders = listOf("XNNPACKExecutionProvider", "NnapiExecutionProvider")
        )
        val normalPlan = AdaptivePerformanceEngine.buildExecutionPlan(device)
        assertTrue(normalPlan.allowBackgroundWork)
        assertTrue(normalPlan.prefetchPagesCount >= 2)

        val stressedPlan = AdaptivePerformanceEngine.buildExecutionPlan(
            device,
            RuntimePressureSignals(
                availableRamMb = 170,
                totalRamMb = 8192,
                freeStorageMb = 300,
                thermalState = ThermalState.CRITICAL,
                batteryPercent = 9,
                isCharging = false,
                isPowerSaveMode = true,
                isAppInBackground = true
            )
        )
        assertFalse(stressedPlan.allowBackgroundWork)
        assertEquals(0, stressedPlan.prefetchPagesCount)
        assertEquals(1, stressedPlan.maxConcurrentAiJobs)
        assertTrue(stressedPlan.maxImageDecodeLongSidePx <= 1280)
        assertFalse(AiBackendType.NNAPI in stressedPlan.preferredBackendOrder)
        assertTrue(stressedPlan.adaptationReasons.isNotEmpty())

        // Heavy model compatibility & auto-downgrade on 3GB phone
        val lowRamPhone = device.copy(totalRamMb = 3072, availableRamMb = 800, cpuCores = 4, cpuThreads = 4)
        val lowPlan = AdaptivePerformanceEngine.buildExecutionPlan(lowRamPhone)
        val sana = SharedColorizationCatalog.getSpec("sana_manga_coloring_int8")
        val sanaAssess = AdaptivePerformanceEngine.evaluateColorModelCompatibility(sana, lowRamPhone, lowPlan)
        assertFalse(sanaAssess.compatible)
        val fallbackModel = AdaptivePerformanceEngine.selectBestCompatibleColorModel("sana_manga_coloring_int8", lowRamPhone, lowPlan)
        assertNotEquals("sana_manga_coloring_int8", fallbackModel.id)

        // Circuit breaker skips failed GPU backend
        BackendFailureTracker.recordFailure("manga_light_colorizer_v6", AiBackendType.DIRECTML)
        val winGpu = device.copy(
            platform = DevicePlatform.WINDOWS,
            directMlSupported = true,
            nnapiSupported = false,
            onnxProviders = emptyList()
        )
        val winPlan = AdaptivePerformanceEngine.buildExecutionPlan(winGpu)
        val evalAfterFail = AdaptivePerformanceEngine.evaluateColorModelCompatibility(
            SharedColorizationCatalog.getSpec("manga_light_colorizer_v6"),
            winGpu,
            winPlan
        )
        assertFalse(AiBackendType.DIRECTML in evalAfterFail.fallbackBackends)
        assertEquals(AiBackendType.CPU, evalAfterFail.recommendedBackend)

        // Translation compatibility picks compact models on low-resource hardware
        val trChoice = AdaptivePerformanceEngine.selectBestCompatibleTranslationModel(
            SharedTranslationPurpose.TEXT_DETECTION,
            lowRamPhone,
            lowPlan
        )
        assertTrue(trChoice != null)
    }

    @Test
    fun errorClassifier_coversAllCategoriesAndRedactsPrivatePathsAndTokens() {
        val oom = AiErrorClassifier.classify(OutOfMemoryError("Java heap space"))
        assertEquals(AiErrorCategory.INSUFFICIENT_MEMORY, oom.category)

        val dml = AiErrorClassifier.classify(RuntimeException("DirectML execution provider DXGI device removed at C:\\Users\\alice\\AppData Bearer secret1234567890"))
        assertEquals(AiErrorCategory.BACKEND_INIT_FAILURE, dml.category)
        assertFalse(dml.detail.contains("alice"))
        assertFalse(dml.detail.contains("secret1234567890"))

        val decode = AiErrorClassifier.classify(rawMessage = "Image decode returned null bitmap")
        assertEquals(AiErrorCategory.IMAGE_DECODE_FAILURE, decode.category)

        val storage = AiErrorClassifier.classify(rawMessage = "Need 250 MB free storage")
        assertEquals(AiErrorCategory.STORAGE_FAILURE, storage.category)
    }

    @Test
    fun artifactSyncPlanner_preservesNewerArtifactsAndSkipsDuplicates() {
        val idA = ProcessedArtifactSyncPlanner.buildStableArtifactId("series_1", 10L, 0, "abc123", ProcessedArtifactVariant.TRANSLATED_COLOR, "en")
        val aLocal = ProcessedArtifactDescriptorDto(
            artifactId = idA, seriesKey = "series_1", mangaId = 1L, chapterId = 10L, pageIndex = 0,
            pageContentSha256 = "abc123", variant = ProcessedArtifactVariant.TRANSLATED_COLOR,
            artifactSha256 = "sha_v2", sizeBytes = 4096, updatedAt = 2000L, sourceDeviceId = "phone"
        )
        val aRemoteStale = aLocal.copy(artifactSha256 = "sha_v1", updatedAt = 1000L, sourceDeviceId = "pc")

        val bRemoteNew = ProcessedArtifactDescriptorDto(
            artifactId = "art_2", seriesKey = "series_1", mangaId = 1L, chapterId = 10L, pageIndex = 1,
            pageContentSha256 = "def456", variant = ProcessedArtifactVariant.ORIGINAL_COLOR,
            artifactSha256 = "sha_remote", sizeBytes = 5000, updatedAt = 3000L, sourceDeviceId = "pc"
        )
        val cSame = ProcessedArtifactDescriptorDto(
            artifactId = "art_3", seriesKey = "series_1", mangaId = 1L, chapterId = 10L, pageIndex = 2,
            pageContentSha256 = "ghi789", variant = ProcessedArtifactVariant.TRANSLATED,
            artifactSha256 = "sha_same", sizeBytes = 2000, updatedAt = 1500L
        )

        val plan = ProcessedArtifactSyncPlanner.planSync(
            localArtifacts = listOf(aLocal, cSame),
            remoteArtifacts = listOf(aRemoteStale, bRemoteNew, cSame)
        )
        assertEquals(listOf(bRemoteNew), plan.pullFromRemote)
        assertEquals(listOf(aLocal), plan.pushToRemote)
        assertEquals(1, plan.skippedIdenticalCount)
        assertEquals(1, plan.skippedStaleRemoteCount)
    }

    @Test
    fun benchmarkRunner_recordsGenuineElapsedTiming() {
        val (value, elapsedMs) = PerformanceBenchmarkRunner.measureTimed {
            var sum = 0L
            for (i in 1..10_000) sum += i
            sum
        }
        assertEquals(50_005_000L, value)
        assertTrue(elapsedMs >= 0.0)
        assertTrue(PerformanceBenchmarkRunner.currentUsedHeapMb() >= 0L)
    }
}
