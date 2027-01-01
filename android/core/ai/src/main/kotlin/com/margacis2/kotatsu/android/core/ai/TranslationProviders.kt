package com.margacis2.kotatsu.android.core.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import com.margacis2.kotatsu.android.core.common.AndroidSettings
import com.margacis2.kotatsu.android.core.common.AndroidTranslationMode
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.companion.core.translation.PcTranslateCapabilitiesDto
import com.margacis2.kotatsu.companion.core.translation.PcTranslateChapterRequest
import com.margacis2.kotatsu.companion.core.translation.PcTranslateJobStatusDto
import com.margacis2.kotatsu.companion.core.translation.PcTranslatePageRequest
import com.margacis2.kotatsu.companion.core.translation.PcTranslatePageResponse
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationCatalog
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationModelSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Offline Neural Machine Translation powered by Helsinki-NLP / Xenova OPUS-MT INT8 ONNX
 * models (Japanese, Korean, Chinese -> English) with KV-cache decoding and dialogue context.
 */
class OpusMtOnnxTranslator(
    private val modelManager: TranslationModelManager
) {
    private val mutex = Mutex()
    private var loadedModelId: String = ""
    private var encSession: OrtSession? = null
    private var decSession: OrtSession? = null
    private var tokenizer: SentencePieceUnigramTokenizer? = null
    private var activeSpec: SharedTranslationModelSpec? = null

    @Volatile
    internal var lastStageProfile: OrtStageProfileSnapshot = OrtStageProfileSnapshot()
        private set

    private var trInitNs: Long = 0L
    private var trPreNs: Long = 0L
    private var trInferNs: Long = 0L
    private var trPostNs: Long = 0L
    private var trReqCount: Int = 0
    private var trTokCount: Int = 0

    init {
        modelManager.registerUnloadHook { id ->
            if (loadedModelId == id) closeSessions()
        }
    }

    fun canTranslateLanguage(langCode: String, disabledModelIds: Set<String> = emptySet()): Boolean {
        val modelId = SharedTranslationCatalog.resolveTranslatorIdForLanguage(langCode) ?: return false
        if (modelId in disabledModelIds) return false
        return modelManager.isModelReady(modelId)
    }

    suspend fun translateItems(
        items: List<TranslationInputItem>,
        sourceLanguage: String,
        chapterContextHistory: List<String>,
        threads: Int,
        disabledModelIds: Set<String> = emptySet()
    ): Result<TranslationBatchOutput> = withContext(Dispatchers.IO) {
        runCatching {
            val lang = LanguageScriptDetector.normalizeLang(sourceLanguage)
            if (lang == "en") {
                return@runCatching TranslationBatchOutput(
                    providerId = "passthrough_en",
                    translatedByIndex = items.associate { it.regionIndex to it.sourceText.trim() }
                )
            }
            val modelId = SharedTranslationCatalog.resolveTranslatorIdForLanguage(lang)
                ?: error("Unsupported offline source language '$sourceLanguage'. Configure Online or PC translation for this language.")
            if (modelId in disabledModelIds) {
                error("Offline translator ($modelId) is deactivated. Tap Activate in AI Studio -> Translator.")
            }
            val spec = modelManager.validateInstalledModelFiles(modelId).getOrThrow()

            val outMap = LinkedHashMap<Int, String>(items.size)
            mutex.withLock {
                trInitNs = 0L
                trPreNs = 0L
                trInferNs = 0L
                trPostNs = 0L
                trReqCount = 0
                trTokCount = 0
                ensureLoaded(spec, threads)
                val tok = tokenizer!!
                val enc = encSession!!
                val dec = decSession!!

                val recentContext = chapterContextHistory.takeLast(2)
                for ((pos, item) in items.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val clean = item.sourceText.trim()
                    if (clean.isEmpty()) continue
                    if (LanguageScriptDetector.detectLanguageFromText(clean, lang) == "en") {
                        outMap[item.regionIndex] = clean
                        continue
                    }
                    trReqCount++

                    // Translate main line; if ultra-short fragment (<= 3 CJK chars), condition with immediate prior utterance separated by line marker
                    val prevUtterance = if (pos > 0) items[pos - 1].sourceText.trim() else recentContext.lastOrNull().orEmpty()
                    val translated = if (clean.length <= 4 && prevUtterance.isNotBlank()) {
                        val rawJoined = runSingleMarianInference(enc, dec, tok, spec, "$prevUtterance / $clean")
                        val tail = rawJoined.substringAfterLast('/').trim()
                        if (tail.isNotBlank() && tail.length < rawJoined.length) tail
                        else runSingleMarianInference(enc, dec, tok, spec, clean)
                    } else {
                        runSingleMarianInference(enc, dec, tok, spec, clean)
                    }
                    val postT0 = System.nanoTime()
                    outMap[item.regionIndex] = postProcessTranslation(clean, translated)
                    trPostNs += (System.nanoTime() - postT0)
                }
                lastStageProfile = OrtStageProfileSnapshot(
                    modelId = spec.id,
                    modelVersion = spec.expectedSizeBytes.toString(),
                    executionProvider = "CPUExecutionProvider",
                    initMs = trInitNs / 1_000_000.0,
                    preprocessMs = trPreNs / 1_000_000.0,
                    inferMs = trInferNs / 1_000_000.0,
                    postprocessMs = trPostNs / 1_000_000.0,
                    count = trReqCount,
                    tokensOrUnits = trTokCount
                )
            }
            TranslationBatchOutput(providerId = spec.id, translatedByIndex = outMap)
        }
    }

    fun closeSessions() {
        val acquired = mutex.tryLock()
        try {
            if (acquired) closeSessionsLocked()
        } finally {
            if (acquired) mutex.unlock()
        }
    }

    private fun closeSessionsLocked() {
        runCatching { encSession?.close() }
        runCatching { decSession?.close() }
        encSession = null
        decSession = null
        tokenizer = null
        activeSpec = null
        loadedModelId = ""
    }

    private fun ensureLoaded(spec: SharedTranslationModelSpec, threads: Int) {
        if (loadedModelId == spec.id && encSession != null && decSession != null && tokenizer != null) {
            return
        }
        val t0 = System.nanoTime()
        closeSessionsLocked()
        val encFile = modelManager.componentFile(spec, "encoder") ?: error("Missing ${spec.name} encoder")
        val decFile = modelManager.componentFile(spec, "decoder") ?: error("Missing ${spec.name} decoder")
        val srcSpm = modelManager.componentFile(spec, "source_spm") ?: error("Missing ${spec.name} source.spm")
        val tgtSpm = modelManager.componentFile(spec, "target_spm")
        val vocabFile = modelManager.componentFile(spec, "vocab") ?: error("Missing ${spec.name} vocab.json")

        val env = OrtEnvironment.getEnvironment()
        // Disable XNNPACK EP for Marian encoder/decoder: dynamic-sequence transformer Softmax hits
        // a native SIGSEGV inside ARM64 xnn_f32_rmax_ukernel__neon on ONNX Runtime 1.32.
        encSession = OrtTranslationSupport.createSessionWithFallback(
            env = env,
            modelPath = encFile.absolutePath,
            modelId = "${spec.id}_enc",
            threads = threads,
            allowXnnpack = false
        )
        decSession = OrtTranslationSupport.createSessionWithFallback(
            env = env,
            modelPath = decFile.absolutePath,
            modelId = "${spec.id}_dec",
            threads = threads,
            allowXnnpack = false
        )
        tokenizer = SentencePieceUnigramTokenizer.load(srcSpm, tgtSpm, vocabFile)
        activeSpec = spec
        loadedModelId = spec.id
        trInitNs += (System.nanoTime() - t0)
    }

    private fun runSingleMarianInference(
        enc: OrtSession,
        dec: OrtSession,
        tok: SentencePieceUnigramTokenizer,
        spec: SharedTranslationModelSpec,
        text: String
    ): String {
        val env = OrtEnvironment.getEnvironment()
        val preT0 = System.nanoTime()
        val inputIds = tok.encode(text, maxTokens = 160)
        val encLen = inputIds.size
        val attnMask = LongArray(encLen) { 1L }
        trPreNs += (System.nanoTime() - preT0)

        var encHidden: FloatArray
        var encHiddenShape: LongArray
        OnnxTensor.createTensor(env, OrtTranslationSupport.directLongBuffer(inputIds), longArrayOf(1L, encLen.toLong())).use { tIds ->
            OnnxTensor.createTensor(env, OrtTranslationSupport.directLongBuffer(attnMask), longArrayOf(1L, encLen.toLong())).use { tMask ->
                val infT0 = System.nanoTime()
                enc.run(mapOf("input_ids" to tIds, "attention_mask" to tMask)).use { res ->
                    trInferNs += (System.nanoTime() - infT0)
                    val outT = (res.get("last_hidden_state").orElse(res.get(0))) as OnnxTensor
                    encHiddenShape = outT.info.shape
                    val fb = outT.floatBuffer
                    encHidden = FloatArray(fb.remaining()).also { fb.get(it) }
                }
            }
        }

        val eosId = spec.eosTokenId.toInt()
        val padId = spec.padTokenId.toInt()
        val startId = spec.decoderStartTokenId.toInt()
        val generated = mutableListOf(startId)
        val numLayers = detectLayerCount(dec)
        val kvShape = (dec.inputInfo["past_key_values.0.decoder.key"]?.info as? TensorInfo)?.shape
        val numHeads = kvShape?.getOrNull(1)?.takeIf { it > 0L } ?: 8L
        val headDim = kvShape?.getOrNull(3)?.takeIf { it > 0L } ?: 64L

        val emptyPastFloat = FloatArray(0)
        var pastDecoderKeys = Array(numLayers) { emptyPastFloat to longArrayOf(1L, numHeads, 0L, headDim) }
        var pastDecoderVals = Array(numLayers) { emptyPastFloat to longArrayOf(1L, numHeads, 0L, headDim) }
        var pastEncoderKeys = Array(numLayers) { emptyPastFloat to longArrayOf(1L, numHeads, encLen.toLong(), headDim) }
        var pastEncoderVals = Array(numLayers) { emptyPastFloat to longArrayOf(1L, numHeads, encLen.toLong(), headDim) }

        val maxOutTokens = min(128, (encLen * 2 + 24).coerceAtLeast(32))
        val initEncShape = longArrayOf(1L, numHeads, encLen.toLong(), headDim)
        val initEncZeros = OrtTranslationSupport.directFloatBuffer(FloatArray((numHeads * encLen * headDim).toInt()))
        val tEncKeyInit = Array(numLayers) { OnnxTensor.createTensor(env, initEncZeros.duplicate(), initEncShape) }
        val tEncValInit = Array(numLayers) { OnnxTensor.createTensor(env, initEncZeros.duplicate(), initEncShape) }
        val cachedEncKeyTensors = arrayOfNulls<OnnxTensor>(numLayers)
        val cachedEncValTensors = arrayOfNulls<OnnxTensor>(numLayers)
        val decKeyBufs = arrayOfNulls<java.nio.FloatBuffer>(numLayers)
        val decValBufs = arrayOfNulls<java.nio.FloatBuffer>(numLayers)
        val decKeyLens = IntArray(numLayers)
        val decValLens = IntArray(numLayers)
        val curTokenBuf = ByteBuffer.allocateDirect(8).order(java.nio.ByteOrder.nativeOrder()).asLongBuffer()
        val falseBuf = ByteBuffer.allocateDirect(1).apply { put(0.toByte()); rewind() }
        val trueBuf = ByteBuffer.allocateDirect(1).apply { put(1.toByte()); rewind() }
        val tUseCacheFalse = OnnxTensor.createTensor(env, falseBuf, longArrayOf(1L), ai.onnxruntime.OnnxJavaType.BOOL)
        val tUseCacheTrue = OnnxTensor.createTensor(env, trueBuf, longArrayOf(1L), ai.onnxruntime.OnnxJavaType.BOOL)

        try {
            OnnxTensor.createTensor(env, OrtTranslationSupport.directLongBuffer(attnMask), longArrayOf(1L, encLen.toLong())).use { tEncMask ->
                OnnxTensor.createTensor(env, OrtTranslationSupport.directFloatBuffer(encHidden), encHiddenShape).use { tEncHidden ->
                    for (step in 0 until maxOutTokens) {
                        val useCache = step > 0
                        val stepResources = mutableListOf<OnnxTensor>()
                        try {
                            val feed = LinkedHashMap<String, OnnxTensor>(numLayers * 4 + 4)
                            feed["encoder_attention_mask"] = tEncMask
                            feed["encoder_hidden_states"] = tEncHidden

                            curTokenBuf.clear()
                            curTokenBuf.put(0, generated.last().toLong())
                            curTokenBuf.limit(1)
                            val tDecIds = OnnxTensor.createTensor(env, curTokenBuf, longArrayOf(1L, 1L))
                                .also { stepResources.add(it) }
                            feed["input_ids"] = tDecIds
                            feed["use_cache_branch"] = if (useCache) tUseCacheTrue else tUseCacheFalse

                            for (layer in 0 until numLayers) {
                                val (dkDataShape, dkBuf) = if (decKeyLens[layer] == 0) {
                                    longArrayOf(1L, numHeads, 0L, headDim) to OrtTranslationSupport.obtainReusableFloatBuffer(decKeyBufs[layer], 0)
                                } else {
                                    pastDecoderKeys[layer].second to OrtTranslationSupport.obtainReusableFloatBuffer(decKeyBufs[layer], decKeyLens[layer]).also { it.rewind() }
                                }
                                decKeyBufs[layer] = dkBuf
                                val (dvDataShape, dvBuf) = if (decValLens[layer] == 0) {
                                    longArrayOf(1L, numHeads, 0L, headDim) to OrtTranslationSupport.obtainReusableFloatBuffer(decValBufs[layer], 0)
                                } else {
                                    pastDecoderVals[layer].second to OrtTranslationSupport.obtainReusableFloatBuffer(decValBufs[layer], decValLens[layer]).also { it.rewind() }
                                }
                                decValBufs[layer] = dvBuf

                                feed["past_key_values.$layer.decoder.key"] = OnnxTensor.createTensor(env, dkBuf, dkDataShape).also { stepResources.add(it) }
                                feed["past_key_values.$layer.decoder.value"] = OnnxTensor.createTensor(env, dvBuf, dvDataShape).also { stepResources.add(it) }
                                feed["past_key_values.$layer.encoder.key"] = if (useCache) (cachedEncKeyTensors[layer] ?: tEncKeyInit[layer]) else tEncKeyInit[layer]
                                feed["past_key_values.$layer.encoder.value"] = if (useCache) (cachedEncValTensors[layer] ?: tEncValInit[layer]) else tEncValInit[layer]
                            }

                            var pickedToken = eosId
                            val decInfT0 = System.nanoTime()
                            dec.run(feed).use { res ->
                                trInferNs += (System.nanoTime() - decInfT0)
                                val postT0 = System.nanoTime()
                                val logitsT = res.get("logits").orElse(res.get(0)) as OnnxTensor
                                val lb = logitsT.floatBuffer
                                val totalFloats = lb.remaining()
                                val vocabLen = (logitsT.info as? TensorInfo)?.shape?.lastOrNull()?.toInt() ?: totalFloats
                                val offset = (totalFloats - vocabLen).coerceAtLeast(0)

                                val banned = OnnxOcrEngine.forbiddenTrigramNextTokens(generated)
                                pickedToken = argmaxTokenBuffer(lb, offset, vocabLen, padId, startId, banned)

                                for (layer in 0 until numLayers) {
                                    val pk = res.get("present.$layer.decoder.key").orElse(null) as? OnnxTensor
                                    val pv = res.get("present.$layer.decoder.value").orElse(null) as? OnnxTensor
                                    if (pk != null && pv != null) {
                                        val pkFb = pk.floatBuffer
                                        val pkCnt = pkFb.remaining()
                                        decKeyBufs[layer] = OrtTranslationSupport.obtainReusableFloatBuffer(decKeyBufs[layer], pkCnt).also {
                                            it.put(pkFb)
                                            it.rewind()
                                        }
                                        decKeyLens[layer] = pkCnt
                                        pastDecoderKeys[layer] = emptyPastFloat to pk.info.shape

                                        val pvFb = pv.floatBuffer
                                        val pvCnt = pvFb.remaining()
                                        decValBufs[layer] = OrtTranslationSupport.obtainReusableFloatBuffer(decValBufs[layer], pvCnt).also {
                                            it.put(pvFb)
                                            it.rewind()
                                        }
                                        decValLens[layer] = pvCnt
                                        pastDecoderVals[layer] = emptyPastFloat to pv.info.shape
                                    }
                                    if (!useCache) {
                                        val pek = res.get("present.$layer.encoder.key").orElse(null) as? OnnxTensor
                                        val pev = res.get("present.$layer.encoder.value").orElse(null) as? OnnxTensor
                                        if (pek != null && pev != null) {
                                            val ekFb = pek.floatBuffer
                                            val ekBuf = ByteBuffer.allocateDirect(ekFb.remaining() * 4).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
                                            ekBuf.put(ekFb); ekBuf.rewind()
                                            cachedEncKeyTensors[layer] = OnnxTensor.createTensor(env, ekBuf, pek.info.shape)

                                            val evFb = pev.floatBuffer
                                            val evBuf = ByteBuffer.allocateDirect(evFb.remaining() * 4).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
                                            evBuf.put(evFb); evBuf.rewind()
                                            cachedEncValTensors[layer] = OnnxTensor.createTensor(env, evBuf, pev.info.shape)
                                        }
                                    }
                                }
                                trPostNs += (System.nanoTime() - postT0)
                            }

                            if (pickedToken == eosId || pickedToken == padId) break
                            generated.add(pickedToken)
                        } finally {
                            stepResources.forEach { runCatching { it.close() } }
                        }
                    }
                }
            }
        } finally {
            tEncKeyInit.forEach { runCatching { it.close() } }
            tEncValInit.forEach { runCatching { it.close() } }
            cachedEncKeyTensors.forEach { runCatching { it?.close() } }
            cachedEncValTensors.forEach { runCatching { it?.close() } }
            runCatching { tUseCacheFalse.close() }
            runCatching { tUseCacheTrue.close() }
        }
        trTokCount += (generated.size - 1).coerceAtLeast(0)
        val decPostT0 = System.nanoTime()
        val decoded = tok.decode(generated, padId, startId)
        trPostNs += (System.nanoTime() - decPostT0)
        return decoded
    }

    private fun argmaxTokenBuffer(
        lb: java.nio.FloatBuffer,
        offset: Int,
        vocabLen: Int,
        padId: Int,
        startId: Int,
        banned: Set<Int>
    ): Int {
        var bestIdx = 0
        var bestVal = Float.NEGATIVE_INFINITY
        val hasBanned = banned.isNotEmpty()
        for (i in 0 until vocabLen) {
            if (i == padId || i == startId || i == 1) continue
            if (hasBanned && i in banned) continue
            val v = lb.get(offset + i)
            if (v > bestVal) {
                bestVal = v
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun detectLayerCount(dec: OrtSession): Int {
        var maxIdx = -1
        for (name in dec.inputNames) {
            if (name.startsWith("past_key_values.")) {
                val idx = name.removePrefix("past_key_values.").substringBefore('.').toIntOrNull()
                if (idx != null && idx > maxIdx) maxIdx = idx
            }
        }
        return (maxIdx + 1).coerceIn(1, 16)
    }

    private fun tensorToArray(t: OnnxTensor): Pair<FloatArray, LongArray> {
        val fb = t.floatBuffer
        val arr = FloatArray(fb.remaining()).also { fb.get(it) }
        return arr to t.info.shape
    }

    private fun argmaxToken(
        logits: FloatArray,
        padId: Int,
        startId: Int,
        banned: Set<Int>
    ): Int {
        var bestIdx = 0
        var bestVal = Float.NEGATIVE_INFINITY
        for (i in logits.indices) {
            if (i == padId || i == startId || i == 1) continue // never emit pad/start/<unk>
            if (i in banned) continue
            if (logits[i] > bestVal) {
                bestVal = logits[i]
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun postProcessTranslation(src: String, translated: String): String {
        var out = translated.trim()
        if (out.isEmpty()) return ""
        // Preserve emphatic manga punctuation when MT softens trailing punctuation
        if ((src.endsWith("?!") || src.endsWith("！？")) && !out.endsWith("?!") && !out.endsWith("!?")) {
            out = out.trimEnd('.', '?', '!') + "?!"
        } else if ((src.endsWith("…") || src.endsWith("...")) && !out.endsWith("...") && !out.endsWith("…")) {
            out = out.trimEnd('.') + "..."
        }
        return out
    }
}

data class OnlineApiTestResult(
    val endpoint: String,
    val model: String,
    val httpCode: Int,
    val latencyMs: Long,
    val preview: String
)

/**
 * Consent-gated optional OpenAI-compatible online translator.
 * Reads API keys exclusively from SecureTokenVault, sends OCR text batches cleanly with page
 * dialogue context (never images unless configured, never logs OCR content or secrets).
 */
class OnlineApiTranslator(
    private val secretLookup: (String) -> String
) {
    constructor(db: KotatsuAndroidDatabase) : this({ key -> db.loadTranslationSecret(key) })

    private val json = Json { ignoreUnknownKeys = true }
    private val mediaJson = "application/json; charset=utf-8".toMediaType()
    private val client = com.margacis2.kotatsu.android.core.network.AndroidNetworkStack.sharedPoolClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    fun isConfigured(settings: AndroidSettings): Boolean =
        settings.onlineTranslateEnabled &&
            settings.onlineTranslateConsentGranted &&
            normalizeEndpoint(settings.onlineTranslateEndpoint).isNotBlank() &&
            secretLookup(KotatsuAndroidDatabase.SECRET_ONLINE_API_KEY).isNotBlank()

    suspend fun testConnection(
        settings: AndroidSettings,
        apiKeyOverride: String? = null
    ): Result<OnlineApiTestResult> = withContext(Dispatchers.IO) {
        runCatching {
            val apiKey = (apiKeyOverride ?: secretLookup(KotatsuAndroidDatabase.SECRET_ONLINE_API_KEY)).trim()
            require(apiKey.isNotBlank()) { "Online translation API key is empty. Enter and save your API key first." }
            val endpoint = normalizeEndpoint(settings.onlineTranslateEndpoint)
            require(endpoint.isNotBlank()) { "Invalid endpoint URL. Use http:// or https:// (e.g. https://api.openai.com/v1/chat/completions)." }
            val model = settings.onlineTranslateModel.trim().ifBlank { "gpt-4o-mini" }

            val payloadObj = buildJsonObject {
                put("model", model)
                put("temperature", 0.0)
                put("max_tokens", 24)
                putJsonArray("messages") {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", "Reply strictly with JSON: {\"ok\":true}")
                    })
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", "ping")
                    })
                }
            }
            val t0 = System.currentTimeMillis()
            val req = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $apiKey")
                .header("Content-Type", "application/json")
                .post(json.encodeToString(JsonObject.serializer(), payloadObj).toRequestBody(mediaJson))
                .build()
            val (code, body) = executeWithSingleRetry(req)
            val latencyMs = System.currentTimeMillis() - t0
            checkHttpError(code, body)
            val content = extractAssistantContent(body)
            OnlineApiTestResult(
                endpoint = endpoint,
                model = model,
                httpCode = code,
                latencyMs = latencyMs,
                preview = content.take(80).ifBlank { "OK" }
            )
        }
    }

    suspend fun translateItems(
        items: List<TranslationInputItem>,
        sourceLanguage: String,
        targetLanguage: String,
        chapterContextHistory: List<String>,
        settings: AndroidSettings
    ): Result<TranslationBatchOutput> = withContext(Dispatchers.IO) {
        runCatching {
            require(settings.onlineTranslateEnabled && settings.onlineTranslateConsentGranted) {
                "Online translation consent is disabled. Enable & grant consent in Translation Settings."
            }
            val apiKey = secretLookup(KotatsuAndroidDatabase.SECRET_ONLINE_API_KEY).trim()
            require(apiKey.isNotBlank()) { "Online translation API key is empty. Add your key in Settings." }
            val endpoint = normalizeEndpoint(settings.onlineTranslateEndpoint)
            require(endpoint.isNotBlank()) {
                "Invalid online API endpoint URL. Enter a valid http:// or https:// endpoint."
            }
            val model = settings.onlineTranslateModel.trim().ifBlank { "gpt-4o-mini" }
            val targetLangEnum = com.margacis2.kotatsu.android.core.common.AndroidTranslationTargetLanguage.fromCode(targetLanguage)
            val targetLangLabel = "${targetLangEnum.label} (${targetLangEnum.code})"

            val payloadObj = buildJsonObject {
                put("model", model)
                put("temperature", 0.2)
                putJsonArray("messages") {
                    add(buildJsonObject {
                        put("role", "system")
                        put(
                            "content",
                            "You are a professional manga translator converting speech bubbles from $sourceLanguage into natural conversational $targetLangLabel. Preserve character names, honorifics where appropriate, tone, and punctuation. Do not invent missing dialogue. Reply strictly as JSON: {\"translations\":[{\"index\":0,\"text\":\"...\"}]}"
                        )
                    })
                    add(buildJsonObject {
                        put("role", "user")
                        val ctx = if (chapterContextHistory.isEmpty()) "" else "Previous dialogue context:\n" + chapterContextHistory.takeLast(4).joinToString("\n") + "\n\n"
                        val lines = items.joinToString("\n") { "${it.regionIndex}: ${it.sourceText}" }
                        put("content", "${ctx}Translate these manga regions into $targetLangLabel preserving exact region index:\n$lines")
                    })
                }
            }

            val req = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $apiKey")
                .header("Content-Type", "application/json")
                .post(json.encodeToString(JsonObject.serializer(), payloadObj).toRequestBody(mediaJson))
                .build()

            val (code, body) = executeWithSingleRetry(req)
            checkHttpError(code, body)
            val content = extractAssistantContent(body)
            val parsedMap = parseTranslatedContent(content, items)
            require(parsedMap.isNotEmpty()) { "Online provider returned an unrecognized translation format." }
            TranslationBatchOutput(
                providerId = "online_$model",
                translatedByIndex = parsedMap
            )
        }
    }

    private suspend fun executeWithSingleRetry(req: Request): Pair<Int, String> {
        var lastCode = 0
        var lastBody = ""
        for (attempt in 0..1) {
            try {
                client.newCall(req).execute().use { resp ->
                    val code = resp.code
                    val body = resp.body.string()
                    if (attempt == 0 && (code == 429 || code == 502 || code == 503 || code == 504)) {
                        lastCode = code
                        lastBody = body
                    } else {
                        return code to body
                    }
                }
            } catch (ioe: java.io.IOException) {
                if (attempt == 1) throw ioe
            }
            delay(800L)
        }
        return lastCode to lastBody
    }

    private fun checkHttpError(code: Int, body: String) {
        if (code in 200..299) return
        val errSnippet = runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            root["error"]?.let { errEl ->
                if (errEl is JsonObject) errEl["message"]?.jsonPrimitive?.content
                else errEl.jsonPrimitive.content
            }
        }.getOrNull()?.take(140)?.takeIf { it.isNotBlank() }

        val suffix = if (errSnippet != null) " ($errSnippet)" else ""
        when {
            code == 400 -> error("Online API bad request (HTTP 400) — check endpoint and model name$suffix.")
            code == 401 -> error("Online API rejected credentials (HTTP 401). Check your API key$suffix.")
            code == 403 -> error("Online API access forbidden (HTTP 403). Check key permissions or quota$suffix.")
            code == 429 -> error("Online translation rate-limited (HTTP 429). Try again shortly$suffix.")
            code in 500..599 -> error("Online API server error (HTTP $code). Provider may be temporarily unavailable$suffix.")
            else -> error("Online API failed: HTTP $code$suffix")
        }
    }

    private fun extractAssistantContent(body: String): String {
        val root = try {
            json.parseToJsonElement(body).jsonObject
        } catch (_: Throwable) {
            error("Online API returned malformed JSON.")
        }
        val choices = root["choices"]?.jsonArray
            ?: error("Online API response missing 'choices' array.")
        val first = choices.firstOrNull()?.jsonObject
            ?: error("Online API returned empty 'choices'.")
        val content = first["message"]?.jsonObject?.get("content")?.jsonPrimitive?.content?.trim().orEmpty()
        if (content.isBlank()) {
            error("Online API returned empty message content.")
        }
        return content
    }

    companion object {
        fun normalizeEndpoint(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return ""
            return when {
                trimmed.endsWith("/chat/completions") -> trimmed
                trimmed.endsWith("/v1") -> "$trimmed/chat/completions"
                else -> trimmed
            }
        }
    }

    internal fun parseTranslatedContent(rawContent: String, items: List<TranslationInputItem>): Map<Int, String> {
        val out = LinkedHashMap<Int, String>()
        val clean = rawContent.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        runCatching {
            val obj = json.parseToJsonElement(clean).jsonObject
            val arr: JsonArray = obj["translations"]?.jsonArray ?: return@runCatching
            arr.forEach { el ->
                val itemObj = el.jsonObject
                val idx = itemObj["index"]?.jsonPrimitive?.intOrNull ?: return@forEach
                val txt = (itemObj["text"] ?: itemObj["english"] ?: itemObj["translation"])?.jsonPrimitive?.content
                    ?.trim().orEmpty()
                if (txt.isNotBlank()) out[idx] = txt
            }
        }
        if (out.isNotEmpty()) return out

        // Line-based index: text fallback
        val lines = clean.lines().map { it.trim() }.filter { it.isNotBlank() }
        for (line in lines) {
            val m = Regex("^(\\d+)\\s*[:.)\\-]\\s*(.+)$").matchEntire(line)
            if (m != null) {
                val idx = m.groupValues[1].toIntOrNull()
                val txt = m.groupValues[2].trim()
                if (idx != null && txt.isNotBlank()) out[idx] = txt
            }
        }
        if (out.isEmpty() && items.size == 1 && lines.isNotEmpty()) {
            out[items.first().regionIndex] = lines.joinToString(" ")
        }
        return out
    }
}

/**
 * Optional PC / Local Server Translation Backend Client adhering to the documented
 * /api/v1/translate endpoint contract. Never exposes tokens in logs.
 */
class PcServerTranslationClient(
    private val secretLookup: (String) -> String
) {
    constructor(db: KotatsuAndroidDatabase) : this({ key -> db.loadTranslationSecret(key) })
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mediaJson = "application/json; charset=utf-8".toMediaType()
    private val httpClient = com.margacis2.kotatsu.android.core.network.AndroidNetworkStack.sharedPoolClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun isConfigured(settings: AndroidSettings): Boolean =
        settings.pcTranslateEnabled && resolveBaseUrl(settings).isNotBlank()

    fun resolveBaseUrl(settings: AndroidSettings): String {
        val explicit = settings.pcTranslateEndpoint.trim().trimEnd('/')
        if (explicit.startsWith("http://") || explicit.startsWith("https://")) return explicit
        return ""
    }

    suspend fun testConnection(settings: AndroidSettings): Result<PcTranslateCapabilitiesDto> = withContext(Dispatchers.IO) {
        runCatching {
            val base = resolveBaseUrl(settings)
            require(base.isNotBlank()) { "PC/Server endpoint URL is empty. Enter http://<PC-LAN-IP>:8780." }
            val token = secretLookup(KotatsuAndroidDatabase.SECRET_PC_SERVER_TOKEN)
            val req = Request.Builder()
                .url("$base/api/v1/translate/capabilities")
                .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
                .get()
                .build()
            try {
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.code == 401 || resp.code == 403) error("Authentication rejected (HTTP ${resp.code}). Verify bearer token.")
                    if (!resp.isSuccessful) error("Server returned HTTP ${resp.code}")
                    json.decodeFromString<PcTranslateCapabilitiesDto>(resp.body.string())
                }
            } catch (ioe: java.io.IOException) {
                throw wrapLocalhostHint(base, ioe)
            }
        }
    }

    suspend fun startChapterJob(
        requestDto: PcTranslateChapterRequest,
        settings: AndroidSettings
    ): Result<PcTranslateJobStatusDto> = withContext(Dispatchers.IO) {
        runCatching {
            val base = resolveBaseUrl(settings)
            require(base.isNotBlank()) { "PC/Server translation endpoint is not configured." }
            val token = secretLookup(KotatsuAndroidDatabase.SECRET_PC_SERVER_TOKEN)
            val req = Request.Builder()
                .url("$base/api/v1/translate/chapter")
                .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
                .post(json.encodeToString(requestDto).toRequestBody(mediaJson))
                .build()
            try {
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.code == 401 || resp.code == 403) error("PC/Server auth failed (HTTP ${resp.code})")
                    if (!resp.isSuccessful) error("PC/Server chapter job error: HTTP ${resp.code}")
                    json.decodeFromString<PcTranslateJobStatusDto>(resp.body.string())
                }
            } catch (ioe: java.io.IOException) {
                throw wrapLocalhostHint(base, ioe)
            }
        }
    }

    suspend fun getChapterJobStatus(
        jobId: String,
        settings: AndroidSettings
    ): Result<PcTranslateJobStatusDto> = withContext(Dispatchers.IO) {
        runCatching {
            val base = resolveBaseUrl(settings)
            require(base.isNotBlank()) { "PC/Server translation endpoint is not configured." }
            val token = secretLookup(KotatsuAndroidDatabase.SECRET_PC_SERVER_TOKEN)
            val req = Request.Builder()
                .url("$base/api/v1/translate/jobs/$jobId")
                .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) error("PC/Server auth failed (HTTP ${resp.code})")
                if (resp.code == 404) error("Job '$jobId' not found on PC server.")
                if (!resp.isSuccessful) error("PC/Server job status error: HTTP ${resp.code}")
                json.decodeFromString<PcTranslateJobStatusDto>(resp.body.string())
            }
        }
    }

    suspend fun cancelChapterJob(
        jobId: String,
        settings: AndroidSettings
    ): Result<PcTranslateJobStatusDto> = withContext(Dispatchers.IO) {
        runCatching {
            val base = resolveBaseUrl(settings)
            require(base.isNotBlank()) { "PC/Server translation endpoint is not configured." }
            val token = secretLookup(KotatsuAndroidDatabase.SECRET_PC_SERVER_TOKEN)
            val req = Request.Builder()
                .url("$base/api/v1/translate/jobs/$jobId")
                .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
                .delete()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) error("PC/Server auth failed (HTTP ${resp.code})")
                if (!resp.isSuccessful) error("PC/Server cancel failed: HTTP ${resp.code}")
                json.decodeFromString<PcTranslateJobStatusDto>(resp.body.string())
            }
        }
    }

    private fun wrapLocalhostHint(base: String, ioe: java.io.IOException): IllegalStateException {
        val hint = if (base.contains("127.0.0.1") || base.contains("localhost", ignoreCase = true)) {
            " Note: localhost/127.0.0.1 refers to the Android phone itself — enter your PC's Wi-Fi/Hotspot IPv4 shown in Desktop Companion tab."
        } else ""
        return IllegalStateException("Cannot reach PC server ($base): ${ioe.message ?: "connection failed"}.$hint", ioe)
    }

    suspend fun translatePageRemote(
        requestDto: PcTranslatePageRequest,
        settings: AndroidSettings
    ): Result<PcTranslatePageResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val base = resolveBaseUrl(settings)
            require(base.isNotBlank()) { "PC/Server translation endpoint is not configured." }
            val token = secretLookup(KotatsuAndroidDatabase.SECRET_PC_SERVER_TOKEN)
            val req = Request.Builder()
                .url("$base/api/v1/translate/page")
                .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
                .post(json.encodeToString(requestDto).toRequestBody(mediaJson))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) error("PC/Server auth failed (HTTP ${resp.code})")
                if (!resp.isSuccessful) error("PC/Server translation error: HTTP ${resp.code}")
                val parsed = json.decodeFromString<PcTranslatePageResponse>(resp.body.string())
                if (!parsed.success) error(parsed.errorMessage ?: "PC/Server reported failure")
                if (parsed.imageWidth > 0 && parsed.imageHeight > 0 &&
                    (parsed.imageWidth != requestDto.imageWidth || parsed.imageHeight != requestDto.imageHeight)
                ) {
                    error("PC/Server returned mismatched image dimensions (${parsed.imageWidth}x${parsed.imageHeight})")
                }
                parsed
            }
        }
    }

    suspend fun translateTextBatchViaServer(
        items: List<TranslationInputItem>,
        sourceLanguage: String,
        targetLanguage: String,
        settings: AndroidSettings
    ): Result<TranslationBatchOutput> = withContext(Dispatchers.IO) {
        runCatching {
            val base = resolveBaseUrl(settings)
            require(base.isNotBlank()) { "PC/Server translation endpoint is not configured." }
            val token = secretLookup(KotatsuAndroidDatabase.SECRET_PC_SERVER_TOKEN)
            val bodyJson = buildJsonObject {
                put("sourceLanguage", sourceLanguage)
                put("targetLanguage", targetLanguage)
                putJsonArray("items") {
                    items.forEach { itItem ->
                        add(buildJsonObject {
                            put("index", itItem.regionIndex)
                            put("text", itItem.sourceText)
                        })
                    }
                }
            }
            val req = Request.Builder()
                .url("$base/api/v1/translate/text")
                .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
                .post(json.encodeToString(JsonObject.serializer(), bodyJson).toRequestBody(mediaJson))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) error("PC/Server auth failed (HTTP ${resp.code})")
                if (!resp.isSuccessful) error("PC/Server text error: HTTP ${resp.code}")
                val root = json.parseToJsonElement(resp.body.string()).jsonObject
                val map = LinkedHashMap<Int, String>()
                root["translations"]?.jsonArray?.forEach { el ->
                    val o = el.jsonObject
                    val idx = o["index"]?.jsonPrimitive?.intOrNull ?: return@forEach
                    val txt = o["text"]?.jsonPrimitive?.content?.trim().orEmpty()
                    if (txt.isNotBlank()) map[idx] = txt
                }
                require(map.isNotEmpty()) { "PC/Server returned empty translations." }
                TranslationBatchOutput(providerId = "pc_server", translatedByIndex = map)
            }
        }
    }
}

/**
 * Hybrid Translator Router coordinating Offline ONNX OPUS-MT, consented Online API,
 * and optional PC/Server backend with clear error diagnostics and zero fabricated translations.
 */
class HybridTranslatorRouter(
    val offlineTranslator: OpusMtOnnxTranslator,
    val onlineTranslator: OnlineApiTranslator,
    val pcClient: PcServerTranslationClient
) : TranslatorEngine {

    override suspend fun translateBatch(
        items: List<TranslationInputItem>,
        sourceLanguage: String,
        targetLanguage: String,
        chapterContextHistory: List<String>,
        settings: AndroidSettings,
        threads: Int
    ): Result<TranslationBatchOutput> {
        if (items.isEmpty()) {
            return Result.success(TranslationBatchOutput("none", emptyMap()))
        }
        val normLang = LanguageScriptDetector.normalizeLang(sourceLanguage)
        if (normLang == "en") {
            return Result.success(
                TranslationBatchOutput(
                    providerId = "english_passthrough",
                    translatedByIndex = items.associate { it.regionIndex to it.sourceText.trim() }
                )
            )
        }

        val normTarget = targetLanguage.trim().lowercase().ifBlank { "en" }
        val isEnglishTarget = normTarget == "en"
        return when (settings.translationMode) {
            AndroidTranslationMode.OFFLINE -> {
                if (!isEnglishTarget) {
                    return Result.failure(
                        IllegalStateException(
                            "Offline OPUS-MT models only output English (en). For '$normTarget', switch to Hybrid/Online mode with Free Online Translator, Paid API, or Desktop M2M100."
                        )
                    )
                }
                offlineTranslator.translateItems(items, normLang, chapterContextHistory, threads, settings.disabledTranslationModelIds)
            }
            AndroidTranslationMode.ONLINE -> {
                if (settings.freeOnlineTranslateEnabled && !onlineTranslator.isConfigured(settings)) {
                    val freeRes = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        com.margacis2.kotatsu.companion.core.translation.FreeOnlineTranslator.translateBatch(
                            items = items.map { it.regionIndex to it.sourceText },
                            sourceLanguage = normLang,
                            targetLanguage = targetLanguage,
                            preferredProviderId = settings.freeOnlineTranslateProvider
                        ).map { (pId, map) -> TranslationBatchOutput(pId, map) }
                    }
                    if (freeRes.isSuccess) return freeRes
                    if (isEnglishTarget && settings.onlineTranslateAllowOfflineFallback && offlineTranslator.canTranslateLanguage(normLang, settings.disabledTranslationModelIds)) {
                        return offlineTranslator.translateItems(items, normLang, chapterContextHistory, threads, settings.disabledTranslationModelIds)
                            .map { out -> out.copy(providerId = "offline_fallback(${out.providerId})") }
                    }
                    return freeRes
                }
                val onlineRes = onlineTranslator.translateItems(items, normLang, targetLanguage, chapterContextHistory, settings)
                if (onlineRes.isSuccess) onlineRes
                else if (settings.freeOnlineTranslateEnabled) {
                    val freeRes = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        com.margacis2.kotatsu.companion.core.translation.FreeOnlineTranslator.translateBatch(
                            items = items.map { it.regionIndex to it.sourceText },
                            sourceLanguage = normLang,
                            targetLanguage = targetLanguage,
                            preferredProviderId = settings.freeOnlineTranslateProvider
                        ).map { (pId, map) -> TranslationBatchOutput(pId, map) }
                    }
                    if (freeRes.isSuccess) freeRes else onlineRes
                } else if (isEnglishTarget && settings.onlineTranslateAllowOfflineFallback && offlineTranslator.canTranslateLanguage(normLang, settings.disabledTranslationModelIds)) {
                    offlineTranslator.translateItems(items, normLang, chapterContextHistory, threads, settings.disabledTranslationModelIds).map { out ->
                        out.copy(providerId = "offline_fallback(${out.providerId})")
                    }
                } else {
                    onlineRes
                }
            }
            AndroidTranslationMode.PC_SERVER -> {
                val pcRes = pcClient.translateTextBatchViaServer(items, normLang, targetLanguage, settings)
                if (pcRes.isSuccess) pcRes
                else if (isEnglishTarget && settings.pcTranslateAllowOfflineFallback && offlineTranslator.canTranslateLanguage(normLang, settings.disabledTranslationModelIds)) {
                    offlineTranslator.translateItems(items, normLang, chapterContextHistory, threads, settings.disabledTranslationModelIds).map { out ->
                        out.copy(providerId = "offline_fallback(${out.providerId})")
                    }
                } else {
                    pcRes
                }
            }
            AndroidTranslationMode.HYBRID -> {
                // 1. Optional Free Online Translator when explicitly enabled for OCR text
                if (settings.freeOnlineTranslateEnabled) {
                    val freeRes = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        com.margacis2.kotatsu.companion.core.translation.FreeOnlineTranslator.translateBatch(
                            items = items.map { it.regionIndex to it.sourceText },
                            sourceLanguage = normLang,
                            targetLanguage = targetLanguage,
                            preferredProviderId = settings.freeOnlineTranslateProvider
                        ).map { (pId, map) -> TranslationBatchOutput(pId, map) }
                    }
                    if (freeRes.isSuccess) return freeRes
                }
                // 2. Local OPUS-MT ONNX model when target is English and installed for the detected script
                if (isEnglishTarget && offlineTranslator.canTranslateLanguage(normLang, settings.disabledTranslationModelIds)) {
                    val localRes = offlineTranslator.translateItems(items, normLang, chapterContextHistory, threads, settings.disabledTranslationModelIds)
                    if (localRes.isSuccess) return localRes
                }
                // 3. Fallback to optional PC server if enabled
                if (pcClient.isConfigured(settings)) {
                    val pcRes = pcClient.translateTextBatchViaServer(items, normLang, targetLanguage, settings)
                    if (pcRes.isSuccess) return pcRes
                }
                // 4. Fallback to consented Online API if enabled & key present
                if (onlineTranslator.isConfigured(settings)) {
                    val onlineRes = onlineTranslator.translateItems(items, normLang, targetLanguage, chapterContextHistory, settings)
                    if (onlineRes.isSuccess) return onlineRes
                    return onlineRes
                }
                val modelId = LanguageScriptDetector.requiredTranslatorModelId(normLang)
                val spec = modelId?.let { SharedTranslationCatalog.getSpec(it) }
                Result.failure(
                    IllegalStateException(
                        if (!isEnglishTarget) {
                            "Target '$normTarget' requires Free Online OCR Translator, Paid API, or PC Server (M2M100 418M). Local OPUS-MT models only output English."
                        } else if (spec != null) {
                            "${spec.name} is not downloaded and Free Online / Paid Online / PC translator is not enabled."
                        } else {
                            "No offline model for '$normLang'. Enable Free Online OCR Translator or Paid Online API in Settings."
                        }
                    )
                )
            }
        }
    }

    override fun closeSessions() {
        offlineTranslator.closeSessions()
    }
}
