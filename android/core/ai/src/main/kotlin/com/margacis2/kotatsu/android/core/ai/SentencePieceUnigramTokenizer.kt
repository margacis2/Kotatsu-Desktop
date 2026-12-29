package com.margacis2.kotatsu.android.core.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.text.Normalizer

/**
 * Pure-Kotlin SentencePiece Unigram protobuf reader, Viterbi tokenizer, and Marian
 * vocabulary encoder/decoder for OPUS-MT ONNX models without extra native JNI libraries.
 */
class SentencePieceUnigramTokenizer private constructor(
    private val pieces: List<SpmPiece>,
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
            // Fallback single codepoint step when no vocabulary entry matches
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

        fun load(sourceSpmFile: File, targetSpmFile: File?, vocabJsonFile: File): SentencePieceUnigramTokenizer {
            val srcPieces = parseSpmModelProto(sourceSpmFile)
            val vocabObj = Json { ignoreUnknownKeys = true }.parseToJsonElement(vocabJsonFile.readText(Charsets.UTF_8)).jsonObject
            val vocab = HashMap<String, Int>(vocabObj.size * 2)
            val reverse = HashMap<Int, String>(vocabObj.size * 2)
            vocabObj.forEach { (tok, el) ->
                val id = el.jsonPrimitive.int
                vocab[tok] = id
                reverse.putIfAbsent(id, tok)
            }
            // Ensure target tokens also resolve cleanly in reverseVocab
            if (targetSpmFile != null && targetSpmFile.exists()) {
                val tgtPieces = parseSpmModelProto(targetSpmFile)
                tgtPieces.forEach { sp ->
                    val id = vocab[sp.text]
                    if (id != null) reverse[id] = sp.text
                }
            }
            val scoreMap = HashMap<String, Float>(srcPieces.size * 2)
            var maxLen = 1
            for (sp in srcPieces) {
                if (sp.type == 1 || sp.type == 6) { // NORMAL or USER_DEFINED
                    scoreMap[sp.text] = sp.score
                    if (sp.text.length > maxLen) maxLen = sp.text.length
                }
            }
            val unkId = vocab["<unk>"] ?: 1
            val eosId = vocab["</s>"] ?: 0
            return SentencePieceUnigramTokenizer(
                pieces = srcPieces,
                pieceScores = scoreMap,
                vocabMap = vocab,
                reverseVocab = reverse,
                maxPieceLen = maxLen.coerceIn(4, 48),
                unkId = unkId,
                eosId = eosId
            )
        }

        internal fun normalizeForSpm(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val nfkc = Normalizer.normalize(trimmed, Normalizer.Form.NFKC)
            val collapsed = nfkc.replace(Regex("\\s+"), " ").trim()
            return SPIECE_UNDERLINE + collapsed.replace(" ", SPIECE_UNDERLINE)
        }

        internal fun cleanDecodedEnglish(raw: String): String {
            var s = raw.replace(SPIECE_UNDERLINE, " ").trim()
            s = s.replace(Regex("\\s+([.,!?;:])"), "$1")
            s = s.replace(Regex("\\s+(['’](s|t|m|re|ve|ll|d)\\b)", RegexOption.IGNORE_CASE), "$1")
            s = s.replace(Regex("\\(\\s+"), "(").replace(Regex("\\s+\\)"), ")")
            s = s.replace(Regex("\\s{2,}"), " ").trim()
            return s
        }

        internal fun parseSpmModelProto(file: File): List<SpmPiece> {
            val bytes = file.readBytes()
            val out = ArrayList<SpmPiece>(32000)
            var pos = 0
            while (pos < bytes.size) {
                val (tag, nextPos) = readVarint(bytes, pos)
                pos = nextPos
                val field = (tag ushr 3).toInt()
                val wire = (tag and 7L).toInt()
                if (field == 1 && wire == 2) {
                    val (len, contentStart) = readVarint(bytes, pos)
                    val end = (contentStart + len.toInt()).coerceAtMost(bytes.size)
                    var q = contentStart
                    var piece = ""
                    var score = 0f
                    var type = 1
                    while (q < end) {
                        val (subTag, qAfterTag) = readVarint(bytes, q)
                        q = qAfterTag
                        val sf = (subTag ushr 3).toInt()
                        val sw = (subTag and 7L).toInt()
                        when {
                            sf == 1 && sw == 2 -> {
                                val (slen, strStart) = readVarint(bytes, q)
                                val strEnd = (strStart + slen.toInt()).coerceAtMost(end)
                                piece = String(bytes, strStart, strEnd - strStart, Charsets.UTF_8)
                                q = strEnd
                            }
                            sf == 2 && sw == 5 -> {
                                if (q + 4 <= end) {
                                    val bits = (bytes[q].toInt() and 0xFF) or
                                        ((bytes[q + 1].toInt() and 0xFF) shl 8) or
                                        ((bytes[q + 2].toInt() and 0xFF) shl 16) or
                                        ((bytes[q + 3].toInt() and 0xFF) shl 24)
                                    score = java.lang.Float.intBitsToFloat(bits)
                                }
                                q += 4
                            }
                            sf == 3 && sw == 0 -> {
                                val (tVal, qAfter) = readVarint(bytes, q)
                                type = tVal.toInt()
                                q = qAfter
                            }
                            else -> q = skipProtobufField(bytes, q, sw, end)
                        }
                    }
                    out.add(SpmPiece(piece, score, type))
                    pos = end
                } else {
                    pos = skipProtobufField(bytes, pos, wire, bytes.size)
                }
            }
            return out
        }

        private fun readVarint(b: ByteArray, start: Int): Pair<Long, Int> {
            var res = 0L
            var shift = 0
            var p = start
            while (p < b.size) {
                val v = b[p++].toInt() and 0xFF
                res = res or ((v and 0x7F).toLong() shl shift)
                if ((v and 0x80) == 0) break
                shift += 7
            }
            return res to p
        }

        private fun skipProtobufField(b: ByteArray, pos: Int, wire: Int, limit: Int): Int {
            return when (wire) {
                0 -> readVarint(b, pos).second.coerceAtMost(limit)
                1 -> (pos + 8).coerceAtMost(limit)
                5 -> (pos + 4).coerceAtMost(limit)
                2 -> {
                    val (len, start) = readVarint(b, pos)
                    (start + len.toInt()).coerceAtMost(limit)
                }
                else -> limit
            }
        }
    }
}
