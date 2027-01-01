package com.margacis2.kotatsu.ai.translation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.text.Normalizer

/**
 * Pure-Kotlin SentencePiece Unigram protobuf reader, Viterbi tokenizer, and Marian
 * vocabulary encoder/decoder for OPUS-MT ONNX models on JVM Desktop.
 */
class DesktopSentencePieceTokenizer private constructor(
    private val pieceScores: Map<String, Float>,
    private val vocabMap: Map<String, Int>,
    private val reverseVocab: Map<Int, String>,
    private val maxPieceLen: Int,
    private val unkId: Int,
    private val eosId: Int
) {
    data class SpmPiece(val text: String, val score: Float, val type: Int)

    fun encode(rawText: String, maxTokens: Int = 192): LongArray {
        val normalized = normalizeForSpm(rawText)
        if (normalized.isEmpty()) return longArrayOf(eosId.toLong())

        val segmented = viterbiSegment(normalized)
        val ids = ArrayList<Long>(segmented.size + 1)
        for (piece in segmented) {
            val id = vocabMap[piece] ?: unkId
            ids.add(id.toLong())
            if (ids.size >= maxTokens - 1) break
        }
        ids.add(eosId.toLong())
        return ids.toLongArray()
    }

    fun decode(tokenIds: List<Int>, padTokenId: Int, decoderStartId: Int): String {
        val sb = StringBuilder()
        for (id in tokenIds) {
            if (id == eosId || id == padTokenId || id == decoderStartId) continue
            val tok = reverseVocab[id] ?: continue
            if (tok == "<unk>" || tok == "</s>" || tok == "<s>" || tok == "<pad>") continue
            sb.append(tok)
        }
        return cleanDecodedEnglish(sb.toString())
    }

    internal fun viterbiSegment(text: String): List<String> {
        val n = text.length
        if (n == 0) return emptyList()
        val bestScore = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }
        val bestPrev = IntArray(n + 1) { -1 }
        val bestPiece = arrayOfNulls<String>(n + 1)
        bestScore[0] = 0f

        for (i in 0 until n) {
            if (bestScore[i].isInfinite() && bestScore[i] < 0f) continue
            val endLimit = minOf(n, i + maxPieceLen)
            var matched = false
            for (j in (i + 1)..endLimit) {
                val sub = text.substring(i, j)
                val sc = pieceScores[sub]
                if (sc != null) {
                    val cand = bestScore[i] + sc
                    if (cand > bestScore[j]) {
                        bestScore[j] = cand
                        bestPrev[j] = i
                        bestPiece[j] = sub
                    }
                    matched = true
                }
            }
            val cpLen = Character.charCount(text.codePointAt(i))
            val singleEnd = minOf(n, i + cpLen)
            val single = text.substring(i, singleEnd)
            val unkPenalty = -25.0f
            if (!matched || bestScore[i] + unkPenalty > bestScore[singleEnd]) {
                val sc = pieceScores[single] ?: unkPenalty
                val cand = bestScore[i] + sc
                if (cand > bestScore[singleEnd]) {
                    bestScore[singleEnd] = cand
                    bestPrev[singleEnd] = i
                    bestPiece[singleEnd] = single
                }
            }
        }

        val out = ArrayList<String>()
        var cur = n
        while (cur > 0) {
            val prev = bestPrev[cur].takeIf { it >= 0 } ?: (cur - 1)
            val p = bestPiece[cur] ?: text.substring(prev, cur)
            out.add(p)
            cur = prev
        }
        out.reverse()
        return out
    }

    companion object {
        private const val SPIECE_UNDERLINE = "\u2581"
        private val tokenizerJson = Json { ignoreUnknownKeys = true }

        fun load(sourceSpmFile: File, targetSpmFile: File?, vocabJsonFile: File): DesktopSentencePieceTokenizer {
            val srcPieces = parseSpmModelProto(sourceSpmFile)
            val vocabObj = tokenizerJson.parseToJsonElement(vocabJsonFile.readText(Charsets.UTF_8)).jsonObject
            val vocab = HashMap<String, Int>(vocabObj.size * 2)
            val reverse = HashMap<Int, String>(vocabObj.size * 2)
            vocabObj.forEach { (tok, el) ->
                val id = el.jsonPrimitive.int
                vocab[tok] = id
                reverse.putIfAbsent(id, tok)
            }
            if (targetSpmFile != null && targetSpmFile.exists()) {
                parseSpmModelProto(targetSpmFile).forEach { sp ->
                    val id = vocab[sp.text]
                    if (id != null && !reverse.containsKey(id)) reverse[id] = sp.text
                }
            }
            val scoreMap = HashMap<String, Float>(srcPieces.size * 2)
            var maxLen = 1
            for (p in srcPieces) {
                if (p.type == 1 || p.type == 4) {
                    if (p.text.isNotEmpty() && vocab.containsKey(p.text)) {
                        scoreMap[p.text] = p.score
                        if (p.text.length > maxLen) maxLen = p.text.length
                    }
                }
            }
            val unkId = vocab["<unk>"] ?: 1
            val eosId = vocab["</s>"] ?: 0
            return DesktopSentencePieceTokenizer(
                pieceScores = scoreMap,
                vocabMap = vocab,
                reverseVocab = reverse,
                maxPieceLen = maxLen.coerceAtMost(32),
                unkId = unkId,
                eosId = eosId
            )
        }

        internal fun normalizeForSpm(raw: String): String {
            val nfkc = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
            if (nfkc.isEmpty()) return ""
            val collapsed = nfkc.replace(Regex("\\s+"), " ")
            return SPIECE_UNDERLINE + collapsed.replace(" ", SPIECE_UNDERLINE)
        }

        internal fun cleanDecodedEnglish(raw: String): String {
            var s = raw.replace(SPIECE_UNDERLINE, " ").trim()
            s = s.replace(Regex("\\s+([,.!?;:…])"), "$1")
            s = s.replace(Regex("\\s+('(?:s|t|re|ve|ll|d|m)\\b)"), "$1")
            s = s.replace(Regex("\\s{2,}"), " ")
            return s.trim()
        }

        internal fun parseSpmModelProto(file: File): List<SpmPiece> {
            val data = file.readBytes()
            val pieces = ArrayList<SpmPiece>(32000)
            var pos = 0
            val len = data.size

            fun readVarint(): Long {
                var result = 0L
                var shift = 0
                while (pos < len) {
                    val b = data[pos++].toInt() and 0xFF
                    result = result or ((b and 0x7F).toLong() shl shift)
                    if ((b and 0x80) == 0) return result
                    shift += 7
                    if (shift > 63) break
                }
                return result
            }

            fun skipField(wireType: Int) {
                when (wireType) {
                    0 -> readVarint()
                    1 -> pos = minOf(len, pos + 8)
                    2 -> {
                        val l = readVarint().toInt()
                        pos = minOf(len, pos + l)
                    }
                    5 -> pos = minOf(len, pos + 4)
                    else -> pos = len
                }
            }

            fun parsePiece(endOffset: Int): SpmPiece? {
                var text = ""
                var score = -10f
                var type = 1
                while (pos < endOffset) {
                    val tag = readVarint().toInt()
                    val fieldNum = tag ushr 3
                    val wireType = tag and 7
                    when (fieldNum) {
                        1 -> if (wireType == 2) {
                            val l = readVarint().toInt()
                            val safeEnd = minOf(endOffset, pos + l)
                            text = String(data, pos, safeEnd - pos, Charsets.UTF_8)
                            pos = safeEnd
                        } else skipField(wireType)
                        2 -> if (wireType == 5 && pos + 4 <= endOffset) {
                            val bits = (data[pos].toInt() and 0xFF) or
                                ((data[pos + 1].toInt() and 0xFF) shl 8) or
                                ((data[pos + 2].toInt() and 0xFF) shl 16) or
                                ((data[pos + 3].toInt() and 0xFF) shl 24)
                            score = java.lang.Float.intBitsToFloat(bits)
                            pos += 4
                        } else skipField(wireType)
                        3 -> if (wireType == 0) type = readVarint().toInt() else skipField(wireType)
                        else -> skipField(wireType)
                    }
                }
                return if (text.isNotEmpty()) SpmPiece(text, score, type) else null
            }

            while (pos < len) {
                val tag = readVarint().toInt()
                val fieldNum = tag ushr 3
                val wireType = tag and 7
                if (fieldNum == 1 && wireType == 2) {
                    val msgLen = readVarint().toInt()
                    val end = minOf(len, pos + msgLen)
                    parsePiece(end)?.let(pieces::add)
                    pos = end
                } else {
                    skipField(wireType)
                }
            }
            return pieces
        }
    }
}
