package com.yuhuo.shengqiao

import com.yuhuo.shengqiao.sync.AudioPcmDecoder
import com.yuhuo.shengqiao.sync.AudioSegmenter
import com.yuhuo.shengqiao.sync.ChunkTranscript
import com.yuhuo.shengqiao.sync.KaldiFbank
import com.yuhuo.shengqiao.sync.OnnxSpeakerEmbedder
import com.yuhuo.shengqiao.sync.ParsedSegment
import com.yuhuo.shengqiao.sync.SpeakerAligner
import com.yuhuo.shengqiao.sync.SpeakerEmbedder
import com.yuhuo.shengqiao.sync.SpeakerModelStore
import com.yuhuo.shengqiao.sync.l2Normalize
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.sin

class SpeakerAlignerTest {

    @Test fun `kaldi fbank produces exact frame count zero mean per bin and scale invariance`() {
        val sr = 16000
        // Broadband deterministic signal so every Mel bin has well-above-EPS energy.
        val rng = java.util.Random(42L)
        val pcm1 = FloatArray(sr) { i ->
            val tone = 0.15 * sin(2.0 * PI * 440.0 * i / sr)
            val noise = 0.05 * (rng.nextDouble() * 2.0 - 1.0)
            (tone + noise).toFloat()
        }
        val pcm2 = FloatArray(sr) { i -> pcm1[i] * 3f }

        val (frames1, feats1) = KaldiFbank.compute(pcm1, globalMeanNorm = true)
        val (frames2, feats2) = KaldiFbank.compute(pcm2, globalMeanNorm = true)
        assertEquals(1 + (sr - 400) / 160, frames1)
        assertEquals(frames1 * 80, feats1.size)
        assertEquals(frames1, frames2)

        // Each mel bin has ~0 mean across frames and matches under constant waveform scaling.
        for (b in 0 until 80) {
            var sum = 0.0
            for (f in 0 until frames1) {
                val v1 = feats1[f * 80 + b]
                val v2 = feats2[f * 80 + b]
                assertTrue(v1.isFinite())
                assertEquals(v1, v2, 1e-3f)
                sum += v1
            }
            assertEquals(0.0, sum / frames1, 1e-4)
        }
    }

    @Test fun `overlapping mp3 and wav splitters preserve exact overlap offsets and valid headers`() {
        val dir = Files.createTempDirectory("overlap-split-test").toFile()
        try {
            // 1) WAV: 6 seconds split with maxDuration=3s, overlap=1s -> offsets 0, 2000, 4000
            val wav = File(dir, "six.wav").apply { writeBytes(AudioSegmenter.silentWav(6000)) }
            val wavChunks = AudioSegmenter.splitWav(wav, maxDurationSeconds = 3, maxBytes = 10 * 1024 * 1024, workDir = dir, overlapSeconds = 1)
            assertEquals(3, wavChunks.size)
            assertEquals(listOf(0L, 2000L, 4000L), wavChunks.map { it.offsetMs })
            assertEquals(listOf(3000L, 3000L, 2000L), wavChunks.map { it.durationMs })

            // 2) MP3: 160 frames (~4.18s) split with maxDuration=2s, overlap=1s
            val frame = ByteArray(417) { 0x33 }.apply {
                this[0] = 0xFF.toByte(); this[1] = 0xFB.toByte(); this[2] = 0x90.toByte(); this[3] = 0x00.toByte()
            }
            val mp3 = File(dir, "four.mp3")
            FileOutputStream(mp3).use { out -> repeat(160) { out.write(frame) } }
            val mp3Chunks = AudioSegmenter.splitMp3(mp3, maxDurationSeconds = 2, maxBytes = 10 * 1024 * 1024, workDir = dir, overlapSeconds = 1)
            assertTrue(mp3Chunks.size >= 3)
            assertEquals(0L, mp3Chunks[0].offsetMs)
            // Chunk 1 starts before Chunk 0 ends (overlapping!)
            val c0End = mp3Chunks[0].offsetMs + mp3Chunks[0].durationMs
            assertTrue("chunk1 offset ${mp3Chunks[1].offsetMs} should overlap chunk0 end $c0End", mp3Chunks[1].offsetMs < c0End - 800L)
            assertTrue(mp3Chunks[1].offsetMs > mp3Chunks[0].offsetMs)
            mp3Chunks.forEach { assertEquals(0L, it.file.length() % 417L) }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `wav pcm decoder crops exact millisecond windows downmixes stereo and resamples to 16k`() {
        val dir = Files.createTempDirectory("pcm-decode-test").toFile()
        try {
            // Generate 2 seconds of 32 kHz stereo PCM WAV: first second 0.5, second second -0.25
            val sr = 32000
            val ch = 2
            val totalFrames = sr * 2
            val dataBytes = totalFrames * ch * 2
            val wav = File(dir, "stereo32k.wav")
            val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII)); putInt(36 + dataBytes)
                put("WAVEfmt ".toByteArray(Charsets.US_ASCII)); putInt(16)
                putShort(1); putShort(ch.toShort()); putInt(sr); putInt(sr * ch * 2)
                putShort((ch * 2).toShort()); putShort(16)
                put("data".toByteArray(Charsets.US_ASCII)); putInt(dataBytes)
                for (i in 0 until totalFrames) {
                    val v: Short = if (i < sr) 16384 else (-8192).toShort()
                    putShort(v); putShort(v)
                }
            }
            wav.writeBytes(buf.array())

            val cropped = AudioPcmDecoder.decodeWavRanges(wav, listOf(1000L..1500L))
            assertEquals(8000, cropped.size)
            assertEquals(-0.25f, cropped[100], 0.01f)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `aligner unifies swapped speakers across 3 chunks handles new and returning speakers and deduplicates overlap`() {
        // Synthetic orthonormal voiceprints for 3 real speakers: A, B, C
        val embA = l2Normalize(floatArrayOf(1f, 0f, 0f, 0f))
        val embB = l2Normalize(floatArrayOf(0f, 1f, 0f, 0f))
        val embC = l2Normalize(floatArrayOf(0f, 0f, 1f, 0f))

        // Encode speaker identity in the decoded PCM value so our mock embedder returns their voiceprint + tiny noise
        val mockEmbedder = object : SpeakerEmbedder {
            override fun embed(pcm16k: FloatArray): FloatArray? {
                val code = pcm16k.firstOrNull()?.toInt() ?: return null
                return when (code) {
                    1 -> l2Normalize(floatArrayOf(0.98f, 0.05f, 0.01f, 0f))
                    2 -> l2Normalize(floatArrayOf(0.03f, 0.99f, -0.02f, 0f))
                    3 -> l2Normalize(floatArrayOf(-0.02f, 0.01f, 0.99f, 0f))
                    else -> null
                }
            }
            override fun close() = Unit
        }

        // Map ground-truth intervals to speaker codes:
        // Chunk 0 (0..100s): A speaks 2..15s & 90..98s (in overlap!), B speaks 20..40s
        // Chunk 1 (90..190s, 10s overlap with Chunk 0):
        //   MiniMax swaps labels! local "S1" = B (110..130s), local "S2" = A (90..98s & 135..150s), local "S3" = C (160..185s)
        // Chunk 2 (180..260s, 10s overlap with Chunk 1):
        //   B is SILENT! local "S1" = C (180..185s & 200..220s), local "S2" = A (225..250s)
        val groundTruth = listOf(
            (0L..18_000L) to 1f,
            (19_000L..45_000L) to 2f,
            (89_000L..99_000L) to 1f,
            (105_000L..132_000L) to 2f,
            (134_000L..155_000L) to 1f,
            (158_000L..188_000L) to 3f,
            (195_000L..222_000L) to 3f,
            (224_000L..255_000L) to 1f
        )
        val decoder: (List<LongRange>) -> FloatArray = { ranges ->
            val mid = ranges.first().let { (it.first + it.last) / 2 }
            val code = groundTruth.first { mid in it.first }.second
            FloatArray(1600) { code }
        }

        val c0 = ChunkTranscript(0L, 100_000L, listOf(
            ParsedSegment("A开场", 2_000L, 15_000L, "说话人1", 0),
            ParsedSegment("B回应", 20_000L, 40_000L, "说话人2", 1),
            ParsedSegment("A在边界前说完", 90_000L, 94_000L, "说话人1", 0),
            ParsedSegment("A在边界后半句", 95_500L, 99_000L, "说话人1", 0)
        ))
        val c1 = ChunkTranscript(90_000L, 100_000L, listOf(
            ParsedSegment("A在边界前说完", 90_000L, 94_000L, "说话人2", 1),
            ParsedSegment("A在边界后半句-完整", 95_500L, 99_000L, "说话人2", 1),
            ParsedSegment("B第二段发言", 110_000L, 130_000L, "说话人1", 0),
            ParsedSegment("A第二段发言", 135_000L, 150_000L, "说话人2", 1),
            ParsedSegment("C首次加入", 160_000L, 184_000L, "说话人3", 2)
        ))
        val c2 = ChunkTranscript(180_000L, 80_000L, listOf(
            ParsedSegment("C在第二边界重复", 180_000L, 184_000L, "说话人1", 0),
            ParsedSegment("C第三段继续", 200_000L, 220_000L, "说话人1", 0),
            ParsedSegment("A第三段总结", 225_000L, 250_000L, "说话人2", 1)
        ))

        val aligned = SpeakerAligner.alignAndMerge(listOf(c0, c1, c2), decoder, mockEmbedder)
        val texts = aligned.map { "${it.speaker}:${it.text}" }
        assertEquals(
            listOf(
                "说话人1:A开场",
                "说话人2:B回应",
                "说话人1:A在边界前说完",
                "说话人1:A在边界后半句-完整",
                "说话人2:B第二段发言",
                "说话人1:A第二段发言",
                "说话人3:C首次加入",
                "说话人3:C第三段继续",
                "说话人1:A第三段总结"
            ),
            texts
        )
    }

    @Test fun `speaker model store verifies sha256 caches locally and rejects corrupted bytes`() {
        val dir = Files.createTempDirectory("model-store-test").toFile()
        val payload = "synthetic-onnx-model-bytes-for-verification".toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it.toInt() and 255) }
        MockWebServer().use { server ->
            try {
                // 1) Corrupted response fails SHA-256 check and leaves no broken model file.
                val badPayload = payload.copyOf().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }
                assertEquals(payload.size, badPayload.size)
                server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(badPayload)))
                val store = SpeakerModelStore(
                    modelDir = dir,
                    modelUrl = server.url("/model.onnx").toString(),
                    expectedSize = payload.size.toLong(),
                    expectedSha256 = sha,
                    proxies = emptyList()
                )
                assertThrows(IllegalStateException::class.java) { store.ensureReady(useProxyFirst = false) }
                assertFalse(store.isReady())
                assertFalse(store.modelFile.exists())

                // 2) Valid response succeeds and subsequent calls reuse cached file without HTTP requests.
                server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
                val file = store.ensureReady(useProxyFirst = false)
                assertTrue(store.isReady())
                assertArrayEquals(payload, file.readBytes())
                val reqCountBefore = server.requestCount
                assertEquals(file, store.ensureReady(useProxyFirst = false))
                assertEquals(reqCountBefore, server.requestCount)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test fun `real campplus onnx model executes end to end and separates distinct harmonic voices`() {
        val scratchModel = File("/Users/hongmw/.gemini/antigravity-cli/brain/007ab1df-92ae-4001-8d35-a12a18275353/scratch/campplus_zh_en.onnx")
        Assume.assumeTrue("Local scratch CAM++ model not present on CI runner", scratchModel.isFile)

        fun synthVoice(f0: Double, formants: DoubleArray, seedPhase: Double): FloatArray {
            val sr = 16000
            val n = sr * 2
            return FloatArray(n) { i ->
                val t = i.toDouble() / sr
                val env = (0.5 + 0.5 * sin(2.0 * PI * 3.5 * t + seedPhase))
                var v = 0.0
                for ((idx, f) in formants.withIndex()) {
                    val amp = 1.0 / (idx + 1)
                    v += amp * sin(2.0 * PI * (f + 8.0 * sin(2.0 * PI * 4.0 * t)) * t + seedPhase)
                }
                v += 0.6 * sin(2.0 * PI * f0 * t)
                (v * env * 0.15).toFloat().coerceIn(-1f, 1f)
            }
        }

        OnnxSpeakerEmbedder(scratchModel).use { embedder ->
            val lowVoice1 = synthVoice(115.0, doubleArrayOf(350.0, 900.0, 2200.0), 0.1)
            val lowVoice2 = synthVoice(118.0, doubleArrayOf(360.0, 920.0, 2220.0), 1.4)
            val highVoice = synthVoice(290.0, doubleArrayOf(750.0, 2100.0, 3400.0), 0.7)

            val eLow1 = embedder.embed(lowVoice1)!!
            val eLow2 = embedder.embed(lowVoice2)!!
            val eHigh = embedder.embed(highVoice)!!

            assertEquals(192, eLow1.size)
            assertEquals(1.0f, SpeakerAligner.cosine(eLow1, eLow1), 1e-3f)
            val sameSim = SpeakerAligner.cosine(eLow1, eLow2)
            val diffSim = SpeakerAligner.cosine(eLow1, eHigh)
            assertTrue("Expected same-voice similarity ($sameSim) > different-voice similarity ($diffSim)", sameSim > diffSim + 0.15f)
            assertTrue("Expected same-voice similarity ($sameSim) >= 0.6", sameSim >= 0.6f)
        }
    }
}
