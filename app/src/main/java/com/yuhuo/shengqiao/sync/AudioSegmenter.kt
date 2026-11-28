package com.yuhuo.shengqiao.sync

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

internal data class AudioChunk(
    val file: File,
    val offsetMs: Long,
    val durationMs: Long,
    val mimeType: String,
    val extension: String,
    val temporary: Boolean
)

/** Lossless audio splitter for long recordings without bundling FFmpeg. */
internal object AudioSegmenter {
    fun mimeType(extension: String): String = when (extension.lowercase()) {
        "mp3" -> "audio/mpeg"
        "m4a", "mp4" -> "audio/mp4"
        "wav" -> "audio/wav"
        "aac" -> "audio/aac"
        "amr" -> "audio/amr"
        "ogg", "opus" -> "audio/ogg"
        else -> "application/octet-stream"
    }

    /** Generate a short valid 16kHz mono PCM WAV in memory for API connection testing. */
    fun silentWav(durationMs: Int = 500): ByteArray {
        val sampleRate = 16000
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val dataSize = byteRate * durationMs / 1000
        return ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataSize)
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort((channels * bitsPerSample / 8).toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }.array()
    }

    fun prepare(
        sourceFile: File,
        extension: String,
        durationSeconds: Long,
        maxDurationSeconds: Long,
        maxBytes: Long,
        workDir: File,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        overlapSeconds: Long = 0L
    ): List<AudioChunk> {
        val ext = extension.lowercase().ifBlank { sourceFile.extension.lowercase().ifBlank { "mp3" } }
        val fileSize = sourceFile.length()
        check(fileSize > 0) { "音频文件为空，无法转写" }
        val needsSplitBySize = fileSize > maxBytes
        val needsSplitByDuration = durationSeconds > 0 && durationSeconds > maxDurationSeconds
        if (!needsSplitBySize && !needsSplitByDuration) {
            // When metadata duration is unknown, still verify actual MP3/WAV length against maxDurationSeconds.
            if (durationSeconds > 0 || (ext != "mp3" && ext != "wav")) {
                return listOf(AudioChunk(sourceFile, 0L, durationSeconds.coerceAtLeast(0L) * 1000L,
                    mimeType(ext), ext, temporary = false))
            }
        }
        val safeOverlap = overlapSeconds.coerceIn(0L, (maxDurationSeconds / 4L).coerceAtLeast(0L))
        return when (ext) {
            "mp3" -> splitMp3(sourceFile, maxDurationSeconds, maxBytes, workDir, cancelled, safeOverlap)
            "wav" -> splitWav(sourceFile, maxDurationSeconds, maxBytes, workDir, cancelled, safeOverlap)
            "m4a", "aac", "mp4" -> splitM4a(sourceFile, maxDurationSeconds, maxBytes, workDir, cancelled, safeOverlap)
            else -> error("此录音格式（$ext）超出单次转写限制，暂不支持自动分段")
        }
    }

    internal fun splitMp3(
        sourceFile: File,
        maxDurationSeconds: Long,
        maxBytes: Long,
        workDir: File,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        overlapSeconds: Long = 0L
    ): List<AudioChunk> {
        val maxDurationMs = maxDurationSeconds * 1000.0
        val overlapMs = overlapSeconds.coerceAtLeast(0L) * 1000.0
        val chunks = mutableListOf<AudioChunk>()
        var currentFile: File? = null
        var currentOut: BufferedOutputStream? = null
        var chunkBytes = 0L
        var chunkDurationMs = 0.0
        var totalDurationMs = 0.0
        var chunkStartMs = 0L

        data class BufferedFrame(val bytes: ByteArray, val startMs: Double, val durationMs: Double)
        val tailFrames = ArrayDeque<BufferedFrame>()
        var tailDurationMs = 0.0

        fun openNext(seedOverlap: Boolean) {
            val file = File(workDir, "chunk-${chunks.size}.mp3")
            val out = BufferedOutputStream(FileOutputStream(file), 64 * 1024)
            currentFile = file
            currentOut = out
            chunkBytes = 0L
            chunkDurationMs = 0.0
            if (seedOverlap && overlapMs > 0.0 && tailFrames.isNotEmpty()) {
                chunkStartMs = tailFrames.first().startMs.toLong()
                for (f in tailFrames) {
                    if (chunkBytes + f.bytes.size > maxBytes / 2) break
                    out.write(f.bytes)
                    chunkBytes += f.bytes.size
                    chunkDurationMs += f.durationMs
                }
            } else {
                chunkStartMs = totalDurationMs.toLong()
            }
        }

        fun closeCurrent() {
            val out = currentOut ?: return
            val file = currentFile ?: return
            out.flush()
            out.close()
            currentOut = null
            currentFile = null
            if (chunkBytes > 0) {
                chunks += AudioChunk(file, chunkStartMs, chunkDurationMs.toLong(), "audio/mpeg", "mp3", temporary = true)
            } else {
                file.delete()
            }
        }

        try {
            BufferedInputStream(FileInputStream(sourceFile), 64 * 1024).use { input ->
                // Skip optional ID3v2 header at file start.
                input.mark(10)
                val id3 = ByteArray(10)
                val headRead = readFullyOrEof(input, id3, 10)
                if (headRead == 10 && id3[0] == 'I'.code.toByte() && id3[1] == 'D'.code.toByte() && id3[2] == '3'.code.toByte()) {
                    val tagSize = ((id3[6].toInt() and 0x7F) shl 21) or
                        ((id3[7].toInt() and 0x7F) shl 14) or
                        ((id3[8].toInt() and 0x7F) shl 7) or
                        (id3[9].toInt() and 0x7F)
                    val footer = if ((id3[5].toInt() and 0x10) != 0) 10 else 0
                    skipExact(input, (tagSize + footer).toLong())
                } else {
                    input.reset()
                }

                val header = ByteArray(4)
                var frameBuffer = ByteArray(4096)
                var b0 = input.read()
                while (b0 >= 0) {
                    if (cancelled.get()) throw InterruptedIOException("远程转写已停止")
                    if (b0 != 0xFF) { b0 = input.read(); continue }
                    input.mark(3)
                    val b1 = input.read()
                    if (b1 < 0) break
                    if ((b1 and 0xE0) != 0xE0) {
                        input.reset()
                        b0 = input.read()
                        continue
                    }
                    val b2 = input.read()
                    val b3 = input.read()
                    if (b2 < 0 || b3 < 0) break
                    header[0] = b0.toByte(); header[1] = b1.toByte(); header[2] = b2.toByte(); header[3] = b3.toByte()
                    val frame = parseMp3Header(header)
                    if (frame == null) {
                        input.reset()
                        b0 = input.read()
                        continue
                    }
                    val bodyLen = frame.frameBytes - 4
                    if (bodyLen > frameBuffer.size) frameBuffer = ByteArray(bodyLen)
                    val got = readFullyOrEof(input, frameBuffer, bodyLen)
                    if (got < bodyLen) break

                    if (currentOut == null) openNext(seedOverlap = false)
                    if (chunkBytes > 0 && (chunkBytes + frame.frameBytes > maxBytes || chunkDurationMs + frame.durationMs > maxDurationMs)) {
                        closeCurrent()
                        openNext(seedOverlap = true)
                    }
                    currentOut!!.write(header, 0, 4)
                    currentOut!!.write(frameBuffer, 0, bodyLen)
                    if (overlapMs > 0.0) {
                        val copy = ByteArray(frame.frameBytes)
                        System.arraycopy(header, 0, copy, 0, 4)
                        System.arraycopy(frameBuffer, 0, copy, 4, bodyLen)
                        tailFrames.addLast(BufferedFrame(copy, totalDurationMs, frame.durationMs))
                        tailDurationMs += frame.durationMs
                        while (tailFrames.size > 1 && tailDurationMs - tailFrames.first().durationMs >= overlapMs) {
                            tailDurationMs -= tailFrames.removeFirst().durationMs
                        }
                    }
                    chunkBytes += frame.frameBytes
                    chunkDurationMs += frame.durationMs
                    totalDurationMs += frame.durationMs
                    b0 = input.read()
                }
            }
            closeCurrent()
        } catch (e: Throwable) {
            runCatching { currentOut?.close() }
            currentFile?.delete()
            chunks.forEach { if (it.temporary) it.file.delete() }
            throw e
        }
        check(chunks.isNotEmpty()) { "未能解析 MP3 音频帧，无法分段转写" }
        // If everything actually fit within one chunk and the original file is within limits, reuse original directly.
        if (chunks.size == 1 && sourceFile.length() <= maxBytes && totalDurationMs <= maxDurationMs) {
            chunks.single().file.delete()
            return listOf(AudioChunk(sourceFile, 0L, totalDurationMs.toLong(), "audio/mpeg", "mp3", temporary = false))
        }
        return chunks
    }

    internal fun splitWav(
        sourceFile: File,
        maxDurationSeconds: Long,
        maxBytes: Long,
        workDir: File,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        overlapSeconds: Long = 0L
    ): List<AudioChunk> {
        val chunks = mutableListOf<AudioChunk>()
        try {
            java.io.RandomAccessFile(sourceFile, "r").use { raf ->
                val riff = ByteArray(12)
                check(raf.read(riff) == 12 &&
                    String(riff, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                    String(riff, 8, 4, Charsets.US_ASCII) == "WAVE") { "WAV 文件头无效" }
                var audioFormat = 1
                var channels = 1
                var sampleRate = 16000
                var byteRate = 32000
                var blockAlign = 2
                var bitsPerSample = 16
                var foundFmt = false
                var dataStart = -1L
                var dataSize = -1L
                val chunkHead = ByteArray(8)
                while (raf.read(chunkHead) == 8) {
                    val tag = String(chunkHead, 0, 4, Charsets.US_ASCII)
                    val len = ByteBuffer.wrap(chunkHead, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                    if (tag == "fmt ") {
                        val fmt = ByteArray(len.toInt().coerceAtLeast(16))
                        check(raf.read(fmt) == len.toInt()) { "WAV 格式块不完整" }
                        val buf = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                        audioFormat = buf.short.toInt() and 0xFFFF
                        channels = buf.short.toInt() and 0xFFFF
                        sampleRate = buf.int
                        byteRate = buf.int
                        blockAlign = buf.short.toInt() and 0xFFFF
                        bitsPerSample = buf.short.toInt() and 0xFFFF
                        foundFmt = true
                        if (len % 2L == 1L) raf.seek(raf.filePointer + 1)
                    } else if (tag == "data") {
                        dataStart = raf.filePointer
                        dataSize = len
                        break
                    } else {
                        raf.seek(raf.filePointer + len + (len % 2L))
                    }
                }
                check(foundFmt && audioFormat == 1 && byteRate > 0 && blockAlign > 0 && dataStart >= 0 && dataSize > 0) {
                    "仅支持标准 PCM WAV 分段"
                }
                val totalDurationMs = dataSize * 1000L / byteRate
                if (sourceFile.length() <= maxBytes && totalDurationMs <= maxDurationSeconds * 1000L) {
                    return listOf(AudioChunk(sourceFile, 0L, totalDurationMs, "audio/wav", "wav", temporary = false))
                }
                val maxChunkData = minOf(maxBytes - 44L, byteRate.toLong() * maxDurationSeconds)
                    .let { (it / blockAlign) * blockAlign }
                check(maxChunkData >= blockAlign) { "WAV 分段大小限制无效" }
                val overlapBytes = (byteRate.toLong() * overlapSeconds.coerceAtLeast(0L))
                    .coerceAtMost(maxChunkData / 3L)
                    .let { (it / blockAlign) * blockAlign }
                var offsetBytes = 0L
                val ioBuf = ByteArray(64 * 1024)
                while (offsetBytes < dataSize) {
                    if (cancelled.get()) throw InterruptedIOException("远程转写已停止")
                    val partSize = minOf(dataSize - offsetBytes, maxChunkData)
                    raf.seek(dataStart + offsetBytes)
                    val outFile = File(workDir, "chunk-${chunks.size}.wav")
                    BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { out ->
                        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                            put("RIFF".toByteArray(Charsets.US_ASCII))
                            putInt((36 + partSize).toInt())
                            put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
                            putInt(16)
                            putShort(1)
                            putShort(channels.toShort())
                            putInt(sampleRate)
                            putInt(byteRate)
                            putShort(blockAlign.toShort())
                            putShort(bitsPerSample.toShort())
                            put("data".toByteArray(Charsets.US_ASCII))
                            putInt(partSize.toInt())
                        }.array()
                        out.write(header)
                        var left = partSize
                        while (left > 0) {
                            if (cancelled.get()) throw InterruptedIOException("远程转写已停止")
                            val n = raf.read(ioBuf, 0, minOf(ioBuf.size.toLong(), left).toInt())
                            if (n < 0) break
                            out.write(ioBuf, 0, n)
                            left -= n
                        }
                    }
                    chunks += AudioChunk(outFile, offsetBytes * 1000L / byteRate, partSize * 1000L / byteRate,
                        "audio/wav", "wav", temporary = true)
                    val endBytes = offsetBytes + partSize
                    if (endBytes >= dataSize) break
                    offsetBytes = (endBytes - overlapBytes).coerceAtLeast(offsetBytes + blockAlign)
                }
            }
        } catch (e: Throwable) {
            chunks.forEach { if (it.temporary) it.file.delete() }
            throw e
        }
        return chunks
    }

    private fun splitM4a(
        sourceFile: File,
        maxDurationSeconds: Long,
        maxBytes: Long,
        workDir: File,
        cancelled: AtomicBoolean,
        overlapSeconds: Long = 0L
    ): List<AudioChunk> {
        val extractor = MediaExtractor()
        val chunks = mutableListOf<AudioChunk>()
        var muxer: MediaMuxer? = null
        var currentFile: File? = null
        try {
            extractor.setDataSource(sourceFile.path)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                if (candidate.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    trackIndex = i; format = candidate; break
                }
            }
            check(trackIndex >= 0 && format != null) { "未找到音频轨道，无法分段转写" }
            extractor.selectTrack(trackIndex)

            val maxDurationUs = maxDurationSeconds * 1_000_000L
            val overlapUs = overlapSeconds.coerceAtLeast(0L) * 1_000_000L
            // Reserve 5% overhead for MP4/M4A moov box framing.
            val safeByteLimit = (maxBytes * 95L) / 100L
            val bufferSize = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceIn(64 * 1024, 1024 * 1024)
            } else 256 * 1024
            val sampleBuffer = ByteBuffer.allocate(bufferSize)
            val info = MediaCodec.BufferInfo()

            var muxTrack = -1
            var chunkStartUs = 0L
            var lastPtsUs = 0L
            var chunkBytes = 0L

            fun openMuxer(startUs: Long) {
                val file = File(workDir, "chunk-${chunks.size}.m4a")
                val m = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxTrack = m.addTrack(format)
                m.start()
                muxer = m
                currentFile = file
                chunkStartUs = startUs
                lastPtsUs = startUs
                chunkBytes = 0L
            }

            fun closeMuxer() {
                val m = muxer ?: return
                val file = currentFile ?: return
                muxer = null; currentFile = null
                if (chunkBytes > 0) {
                    m.stop(); m.release()
                    val durMs = ((lastPtsUs - chunkStartUs).coerceAtLeast(0L)) / 1000L
                    chunks += AudioChunk(file, chunkStartUs / 1000L, durMs, "audio/mp4", "m4a", temporary = true)
                } else {
                    runCatching { m.release() }
                    file.delete()
                }
            }

            while (true) {
                if (cancelled.get()) throw InterruptedIOException("远程转写已停止")
                val sampleSize = extractor.readSampleData(sampleBuffer, 0)
                if (sampleSize < 0) break
                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                if (muxer == null) openMuxer(ptsUs)
                if (chunkBytes > 0 && (chunkBytes + sampleSize > safeByteLimit || ptsUs - chunkStartUs >= maxDurationUs)) {
                    val splitPts = ptsUs
                    val prevStart = chunkStartUs
                    closeMuxer()
                    if (overlapUs > 0L) {
                        val targetUs = (splitPts - overlapUs).coerceAtLeast(prevStart + 1_000_000L)
                        extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        val rewoundPts = extractor.sampleTime.coerceAtLeast(0L)
                        if (rewoundPts > prevStart && rewoundPts < splitPts) {
                            openMuxer(rewoundPts)
                            continue
                        }
                        extractor.seekTo(splitPts, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    }
                    openMuxer(ptsUs)
                }
                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = (ptsUs - chunkStartUs).coerceAtLeast(0L)
                info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0)
                    MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                muxer!!.writeSampleData(muxTrack, sampleBuffer, info)
                chunkBytes += sampleSize
                lastPtsUs = ptsUs
                extractor.advance()
            }
            closeMuxer()
        } catch (e: Throwable) {
            runCatching { muxer?.release() }
            currentFile?.delete()
            chunks.forEach { if (it.temporary) it.file.delete() }
            throw e
        } finally {
            runCatching { extractor.release() }
        }
        check(chunks.isNotEmpty()) { "未能切分 M4A 音频，无法分段转写" }
        return chunks
    }

    private data class Mp3Frame(val frameBytes: Int, val durationMs: Double)

    private val bitrateV1L3 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
    private val bitrateV2L3 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
    private val bitrateV1L2 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 0)
    private val bitrateV1L1 = intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448, 0)
    private val bitrateV2L1 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256, 0)
    private val sampleRatesV1 = intArrayOf(44100, 48000, 32000)
    private val sampleRatesV2 = intArrayOf(22050, 24000, 16000)
    private val sampleRatesV25 = intArrayOf(11025, 12000, 8000)

    private fun parseMp3Header(h: ByteArray): Mp3Frame? {
        val b1 = h[1].toInt() and 0xFF
        val b2 = h[2].toInt() and 0xFF
        val versionBits = (b1 ushr 3) and 0x03
        val layerBits = (b1 ushr 1) and 0x03
        val bitrateIdx = (b2 ushr 4) and 0x0F
        val sampleRateIdx = (b2 ushr 2) and 0x03
        val padding = (b2 ushr 1) and 0x01
        if (versionBits == 1 || layerBits == 0 || bitrateIdx == 0 || bitrateIdx == 15 || sampleRateIdx == 3) return null
        val sampleRate = when (versionBits) {
            3 -> sampleRatesV1[sampleRateIdx]
            2 -> sampleRatesV2[sampleRateIdx]
            0 -> sampleRatesV25[sampleRateIdx]
            else -> return null
        }
        val mpeg1 = versionBits == 3
        val kbps = when (layerBits) {
            1 -> if (mpeg1) bitrateV1L3[bitrateIdx] else bitrateV2L3[bitrateIdx]
            2 -> if (mpeg1) bitrateV1L2[bitrateIdx] else bitrateV2L3[bitrateIdx]
            3 -> if (mpeg1) bitrateV1L1[bitrateIdx] else bitrateV2L1[bitrateIdx]
            else -> return null
        }
        if (kbps <= 0) return null
        val samples = when (layerBits) {
            3 -> 384
            2 -> 1152
            1 -> if (mpeg1) 1152 else 576
            else -> return null
        }
        val frameBytes = if (layerBits == 3) {
            (12 * kbps * 1000 / sampleRate + padding) * 4
        } else {
            (samples / 8) * (kbps * 1000) / sampleRate + padding
        }
        if (frameBytes < 4) return null
        return Mp3Frame(frameBytes, samples * 1000.0 / sampleRate)
    }

    private fun readFullyOrEof(input: java.io.InputStream, buffer: ByteArray, length: Int): Int {
        var read = 0
        while (read < length) {
            val n = input.read(buffer, read, length - read)
            if (n < 0) break
            read += n
        }
        return read
    }

    private fun skipExact(input: java.io.InputStream, count: Long) {
        var remaining = count
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped <= 0) {
                if (input.read() < 0) break
                remaining--
            } else remaining -= skipped
        }
    }
}
