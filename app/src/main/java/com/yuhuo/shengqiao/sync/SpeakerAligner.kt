package com.yuhuo.shengqiao.sync

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.sqrt

internal interface SpeakerEmbedder : AutoCloseable {
    fun embed(pcm16k: FloatArray): FloatArray?
}

internal data class ChunkTranscript(
    val offsetMs: Long,
    val durationMs: Long,
    val segments: List<ParsedSegment>
)

/** On-device 3D-Speaker CAM++ ONNX Runtime speaker embedding extractor. */
internal class OnnxSpeakerEmbedder(modelFile: File) : SpeakerEmbedder {
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String

    init {
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        session = env.createSession(modelFile.absolutePath, opts)
        inputName = session.inputNames.first()
    }

    override fun embed(pcm16k: FloatArray): FloatArray? {
        val (numFrames, feats) = KaldiFbank.compute(pcm16k, globalMeanNorm = true)
        if (numFrames < MIN_FRAMES) return null
        val shape = longArrayOf(1L, numFrames.toLong(), KaldiFbank.NUM_BINS.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(feats), shape).use { inputTensor ->
            session.run(mapOf(inputName to inputTensor)).use { outputs ->
                val raw = outputs[0].value
                val vector = when (raw) {
                    is Array<*> -> (raw.firstOrNull() as? FloatArray)
                    is FloatArray -> raw
                    else -> null
                } ?: return null
                return l2Normalize(vector)
            }
        }
    }

    override fun close() {
        runCatching { session.close() }
    }

    companion object {
        private const val MIN_FRAMES = 25 // ~0.25 s minimum speech for a stable voiceprint
    }
}

/**
 * Aligns local per-chunk speaker labels into consistent global speaker IDs across all chunks
 * using speaker embedding centroids, overlap corroboration, and optimal Hungarian matching,
 * while deduplicating overlapping chunk boundaries cleanly at the overlap midpoint.
 */
internal object SpeakerAligner {
    const val DEFAULT_MATCH_THRESHOLD = 0.50f
    private const val MAX_SAMPLES_PER_SPEAKER_MS = 24_000L
    private const val MAX_SINGLE_SEGMENT_MS = 6_000L
    private const val MIN_PREFERRED_SEGMENT_MS = 800L

    private class GlobalSpeaker(
        val id: Int,
        var centroid: FloatArray?,
        var weightSec: Float
    ) {
        val label: String get() = "说话人${id + 1}"

        fun merge(emb: FloatArray?, extraWeightSec: Float) {
            if (emb == null) return
            val existing = centroid
            if (existing == null) {
                centroid = emb.copyOf()
                weightSec = extraWeightSec.coerceAtLeast(1f)
                return
            }
            val w1 = weightSec.coerceAtLeast(1f)
            val w2 = extraWeightSec.coerceAtLeast(1f)
            val combined = FloatArray(existing.size) { i -> existing[i] * w1 + emb[i] * w2 }
            centroid = l2Normalize(combined)
            weightSec = (w1 + w2).coerceAtMost(120f)
        }
    }

    fun alignAndMerge(
        chunks: List<ChunkTranscript>,
        decodeRanges: (List<LongRange>) -> FloatArray,
        embedder: SpeakerEmbedder?,
        matchThreshold: Float = DEFAULT_MATCH_THRESHOLD
    ): List<ParsedSegment> {
        if (chunks.isEmpty()) return emptyList()
        if (chunks.size == 1) return chunks.single().segments

        val hasSpeakers = chunks.any { c -> c.segments.any { it.speaker.isNotBlank() } }
        val globalBank = mutableListOf<GlobalSpeaker>()
        val merged = mutableListOf<ParsedSegment>()
        var prevEndMs = 0L

        for ((chunkIdx, chunk) in chunks.withIndex()) {
            val localOrderedSpeakers = linkedListSpeakers(chunk.segments)
            val localToGlobal = mutableMapOf<String, Int>()

            if (hasSpeakers && localOrderedSpeakers.isNotEmpty()) {
                val localEmbeddings = mutableMapOf<String, Pair<FloatArray?, Float>>()
                if (embedder != null) {
                    for (localSpk in localOrderedSpeakers) {
                        val spkSegs = chunk.segments.filter { it.speaker == localSpk && it.startMs >= 0 && it.endMs > it.startMs }
                        val ranges = selectCleanRanges(spkSegs)
                        val totalSec = ranges.sumOf { it.last - it.first } / 1000f
                        val emb = if (ranges.isNotEmpty()) {
                            val pcm = decodeRanges(ranges)
                            if (pcm.isNotEmpty()) embedder.embed(pcm) else null
                        } else null
                        localEmbeddings[localSpk] = emb to totalSec.coerceAtLeast(1f)
                    }
                }

                if (globalBank.isEmpty()) {
                    for (localSpk in localOrderedSpeakers) {
                        val (emb, weight) = localEmbeddings[localSpk] ?: (null to 1f)
                        val globalId = globalBank.size
                        globalBank += GlobalSpeaker(globalId, emb, weight)
                        localToGlobal[localSpk] = globalId
                    }
                } else {
                    val overlapStart = chunk.offsetMs
                    val overlapEnd = prevEndMs
                    val hasOverlap = chunkIdx > 0 && overlapEnd > overlapStart + 500L
                    val overlapMatrix = if (hasOverlap) {
                        computeOverlapRatio(merged, chunk.segments, localOrderedSpeakers, globalBank.size, overlapStart, overlapEnd)
                    } else null

                    val rows = localOrderedSpeakers.size
                    val cols = globalBank.size
                    val scores = Array(rows) { FloatArray(cols) { -1f } }
                    for (i in 0 until rows) {
                        val localSpk = localOrderedSpeakers[i]
                        val emb = localEmbeddings[localSpk]?.first
                        for (j in 0 until cols) {
                            val gEmb = globalBank[j].centroid
                            val sim = if (emb != null && gEmb != null) cosine(emb, gEmb) else -1f
                            val overlapRatio = overlapMatrix?.get(i)?.get(j) ?: 0f
                            scores[i][j] = when {
                                sim > -1f -> (sim + overlapRatio * 0.12f).coerceAtMost(1f)
                                overlapRatio >= 0.40f -> matchThreshold + overlapRatio * 0.30f
                                else -> -1f
                            }
                        }
                    }

                    val matchWeights = Array(rows) { i ->
                        FloatArray(cols) { j -> if (scores[i][j] >= matchThreshold) scores[i][j] else 0f }
                    }
                    val assignment = hungarianMaxWeight(matchWeights)
                    for (i in 0 until rows) {
                        val localSpk = localOrderedSpeakers[i]
                        val (emb, weight) = localEmbeddings[localSpk] ?: (null to 1f)
                        val matchedGlobal = assignment[i]
                        if (matchedGlobal >= 0 && scores[i][matchedGlobal] >= matchThreshold) {
                            localToGlobal[localSpk] = matchedGlobal
                            globalBank[matchedGlobal].merge(emb, weight)
                        } else {
                            val newId = globalBank.size
                            globalBank += GlobalSpeaker(newId, emb, weight)
                            localToGlobal[localSpk] = newId
                        }
                    }
                }
            }

            // Stitch overlapping boundaries cleanly at the overlap midpoint so both sides have full context.
            val overlapStart = chunk.offsetMs
            val overlapEnd = prevEndMs
            val hasOverlap = chunkIdx > 0 && overlapEnd > overlapStart + 500L
            val stitchMs = if (hasOverlap) (overlapStart + overlapEnd) / 2L else -1L
            if (hasOverlap) {
                while (merged.isNotEmpty()) {
                    val last = merged.last()
                    val mid = segmentMidpoint(last)
                    if (mid >= 0 && mid > stitchMs && last.startMs >= overlapStart - 2000L) {
                        merged.removeAt(merged.lastIndex)
                    } else break
                }
            }

            for (seg in chunk.segments) {
                if (hasOverlap) {
                    val mid = segmentMidpoint(seg)
                    if (mid in 0..stitchMs) continue
                }
                val remapped = if (seg.speaker.isNotBlank() && seg.speaker in localToGlobal) {
                    val gid = localToGlobal.getValue(seg.speaker)
                    seg.copy(speaker = "说话人${gid + 1}", speakerId = gid)
                } else seg
                merged += remapped
            }

            val chunkEnd = maxOf(
                chunk.offsetMs + chunk.durationMs,
                chunk.segments.maxOfOrNull { maxOf(it.endMs, it.startMs) } ?: 0L
            )
            prevEndMs = maxOf(prevEndMs, chunkEnd)
        }
        return merged
    }

    private fun linkedListSpeakers(segments: List<ParsedSegment>): List<String> {
        val seen = linkedSetOf<String>()
        for (s in segments) if (s.speaker.isNotBlank()) seen += s.speaker
        return seen.toList()
    }

    private fun selectCleanRanges(segments: List<ParsedSegment>): List<LongRange> {
        if (segments.isEmpty()) return emptyList()
        val preferred = segments
            .filter { (it.endMs - it.startMs) >= MIN_PREFERRED_SEGMENT_MS }
            .sortedByDescending { it.endMs - it.startMs }
        val pool = if (preferred.isNotEmpty()) preferred else segments.sortedByDescending { it.endMs - it.startMs }
        val chosen = mutableListOf<LongRange>()
        var accumulated = 0L
        for (seg in pool) {
            if (accumulated >= MAX_SAMPLES_PER_SPEAKER_MS || chosen.size >= 5) break
            val dur = (seg.endMs - seg.startMs).coerceAtMost(MAX_SINGLE_SEGMENT_MS)
            val take = minOf(dur, MAX_SAMPLES_PER_SPEAKER_MS - accumulated)
            if (take <= 0) continue
            // Center-crop overly long segments to avoid turn-boundary crosstalk at start/end.
            val start = if (seg.endMs - seg.startMs > take) seg.startMs + (seg.endMs - seg.startMs - take) / 2 else seg.startMs
            chosen += start..(start + take)
            accumulated += take
        }
        return chosen.sortedBy { it.first }
    }

    private fun computeOverlapRatio(
        prevSegments: List<ParsedSegment>,
        curSegments: List<ParsedSegment>,
        localSpeakers: List<String>,
        globalCount: Int,
        overlapStart: Long,
        overlapEnd: Long
    ): Array<FloatArray> {
        val prevInWindow = prevSegments.filter { it.speakerId in 0 until globalCount && it.endMs > overlapStart && it.startMs < overlapEnd }
        val curInWindow = curSegments.filter { it.speaker.isNotBlank() && it.endMs > overlapStart && it.startMs < overlapEnd }
        val overlapMs = Array(localSpeakers.size) { LongArray(globalCount) }
        val localTotal = LongArray(localSpeakers.size)
        val localIndex = localSpeakers.withIndex().associate { it.value to it.index }

        for (cur in curInWindow) {
            val li = localIndex[cur.speaker] ?: continue
            val cs = maxOf(cur.startMs, overlapStart)
            val ce = minOf(cur.endMs, overlapEnd)
            if (ce <= cs) continue
            localTotal[li] += (ce - cs)
            for (prev in prevInWindow) {
                val ps = maxOf(prev.startMs, overlapStart)
                val pe = minOf(prev.endMs, overlapEnd)
                val inter = minOf(ce, pe) - maxOf(cs, ps)
                if (inter > 0) overlapMs[li][prev.speakerId] += inter
            }
        }
        return Array(localSpeakers.size) { i ->
            FloatArray(globalCount) { j ->
                val denom = localTotal[i]
                if (denom >= 1000L) (overlapMs[i][j].toFloat() / denom).coerceIn(0f, 1f) else 0f
            }
        }
    }

    private fun segmentMidpoint(seg: ParsedSegment): Long = when {
        seg.startMs >= 0 && seg.endMs >= seg.startMs -> (seg.startMs + seg.endMs) / 2L
        seg.startMs >= 0 -> seg.startMs
        else -> -1L
    }

    internal fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0
        for (i in a.indices) dot += a[i].toDouble() * b[i].toDouble()
        return dot.toFloat().coerceIn(-1f, 1f)
    }

    /**
     * Exact Kuhn-Munkres (Hungarian) maximum-weight bipartite matching for small R x C matrices.
     * Returns an IntArray of length R where result[i] is the assigned column index in 0 until C, or -1.
     */
    internal fun hungarianMaxWeight(weights: Array<FloatArray>): IntArray {
        val rows = weights.size
        if (rows == 0) return IntArray(0)
        val cols = weights[0].size
        if (cols == 0) return IntArray(rows) { -1 }

        val n = maxOf(rows, cols)
        var maxVal = 0.0
        for (r in 0 until rows) for (c in 0 until cols) maxVal = maxOf(maxVal, weights[r][c].toDouble())
        val cost = Array(n + 1) { DoubleArray(n + 1) }
        for (i in 1..n) {
            for (j in 1..n) {
                val w = if (i <= rows && j <= cols) weights[i - 1][j - 1].toDouble() else 0.0
                cost[i][j] = maxVal - w
            }
        }

        val u = DoubleArray(n + 1)
        val v = DoubleArray(n + 1)
        val p = IntArray(n + 1)
        val way = IntArray(n + 1)
        for (i in 1..n) {
            p[0] = i
            var j0 = 0
            val minv = DoubleArray(n + 1) { Double.POSITIVE_INFINITY }
            val used = BooleanArray(n + 1)
            do {
                used[j0] = true
                val i0 = p[j0]
                var delta = Double.POSITIVE_INFINITY
                var j1 = 0
                for (j in 1..n) {
                    if (!used[j]) {
                        val cur = cost[i0][j] - u[i0] - v[j]
                        if (cur < minv[j]) {
                            minv[j] = cur
                            way[j] = j0
                        }
                        if (minv[j] < delta) {
                            delta = minv[j]
                            j1 = j
                        }
                    }
                }
                for (j in 0..n) {
                    if (used[j]) {
                        u[p[j]] += delta
                        v[j] -= delta
                    } else {
                        minv[j] -= delta
                    }
                }
                j0 = j1
            } while (p[j0] != 0)
            do {
                val j1 = way[j0]
                p[j0] = p[j1]
                j0 = j1
            } while (j0 != 0)
        }

        val result = IntArray(rows) { -1 }
        for (j in 1..n) {
            val r = p[j] - 1
            val c = j - 1
            if (r in 0 until rows && c in 0 until cols) result[r] = c
        }
        return result
    }
}

internal fun l2Normalize(vec: FloatArray): FloatArray {
    var sumSq = 0.0
    for (x in vec) sumSq += x.toDouble() * x.toDouble()
    val norm = sqrt(sumSq)
    if (norm <= 1e-12) return vec.copyOf()
    return FloatArray(vec.size) { i -> (vec[i] / norm).toFloat() }
}
