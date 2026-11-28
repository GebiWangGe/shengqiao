package com.yuhuo.shengqiao.sync

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Decodes selected millisecond ranges from local audio files into 16 kHz mono float PCM in [-1, 1]. */
internal object AudioPcmDecoder {
    private const val TARGET_RATE = KaldiFbank.SAMPLE_RATE
    private const val MAX_TOTAL_SAMPLES = TARGET_RATE * 30 // cap per speaker embedding decode at 30 s

    fun decodeRanges(file: File, extension: String, ranges: List<LongRange>): FloatArray {
        val sorted = ranges.filter { it.last > it.first }.sortedBy { it.first }
        if (sorted.isEmpty()) return FloatArray(0)
        val ext = extension.lowercase().ifBlank { file.extension.lowercase() }
        return if (ext == "wav") decodeWavRanges(file, sorted)
        else decodeMediaCodecRanges(file, sorted)
    }

    /** Pure-Kotlin PCM WAV reader so unit tests and WAV files run without Android MediaCodec. */
    internal fun decodeWavRanges(file: File, ranges: List<LongRange>): FloatArray {
        RandomAccessFile(file, "r").use { raf ->
            val riff = ByteArray(12)
            if (raf.read(riff) != 12 || String(riff, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                String(riff, 8, 4, Charsets.US_ASCII) != "WAVE") return FloatArray(0)
            var audioFormat = 0
            var channels = 1
            var sampleRate = TARGET_RATE
            var bitsPerSample = 16
            var blockAlign = 2
            var dataStart = -1L
            var dataSize = 0L
            val head = ByteArray(8)
            while (raf.read(head) == 8) {
                val tag = String(head, 0, 4, Charsets.US_ASCII)
                val len = ByteBuffer.wrap(head, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                if (tag == "fmt ") {
                    val fmt = ByteArray(len.toInt().coerceAtLeast(16))
                    if (raf.read(fmt) != fmt.size) return FloatArray(0)
                    val buf = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                    audioFormat = buf.short.toInt() and 0xFFFF
                    channels = buf.short.toInt() and 0xFFFF
                    sampleRate = buf.int
                    buf.int // byteRate
                    blockAlign = buf.short.toInt() and 0xFFFF
                    bitsPerSample = buf.short.toInt() and 0xFFFF
                    if (len % 2L == 1L) raf.seek(raf.filePointer + 1)
                } else if (tag == "data") {
                    dataStart = raf.filePointer
                    dataSize = len
                    break
                } else {
                    raf.seek(raf.filePointer + len + (len % 2L))
                }
            }
            if (audioFormat != 1 || bitsPerSample != 16 || dataStart < 0 || channels <= 0 || sampleRate <= 0) {
                return FloatArray(0)
            }
            val collected = FloatBufferList(MAX_TOTAL_SAMPLES)
            for (range in ranges) {
                if (collected.size >= MAX_TOTAL_SAMPLES) break
                val startFrame = (range.first.coerceAtLeast(0L) * sampleRate / 1000L)
                val endFrame = (range.last.coerceAtLeast(range.first) * sampleRate / 1000L)
                val startByte = (startFrame * blockAlign).coerceAtMost(dataSize)
                val endByte = (endFrame * blockAlign).coerceAtMost(dataSize)
                val bytesToRead = (endByte - startByte).toInt()
                if (bytesToRead <= 0) continue
                raf.seek(dataStart + startByte)
                val raw = ByteArray(bytesToRead)
                var got = 0
                while (got < bytesToRead) {
                    val n = raf.read(raw, got, bytesToRead - got)
                    if (n < 0) break
                    got += n
                }
                val mono = pcm16ToMonoFloat(raw, got, channels)
                val resampled = resampleLinear(mono, sampleRate, TARGET_RATE)
                collected.append(resampled)
            }
            return collected.toArray()
        }
    }

    private fun decodeMediaCodecRanges(file: File, ranges: List<LongRange>): FloatArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val collected = FloatBufferList(MAX_TOTAL_SAMPLES)
        try {
            extractor.setDataSource(file.path)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    trackIndex = i; format = f; break
                }
            }
            if (trackIndex < 0 || format == null) return FloatArray(0)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return FloatArray(0)
            extractor.selectTrack(trackIndex)

            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else TARGET_RATE
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            val info = MediaCodec.BufferInfo()
            for (range in ranges) {
                if (collected.size >= MAX_TOTAL_SAMPLES) break
                val startUs = range.first.coerceAtLeast(0L) * 1000L
                val endUs = range.last.coerceAtLeast(range.first) * 1000L
                val seekUs = (startUs - 200_000L).coerceAtLeast(0L)
                extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                decoder.flush()

                var inputEos = false
                var outputEos = false
                var idleRounds = 0
                while (!outputEos && collected.size < MAX_TOTAL_SAMPLES && idleRounds < 200) {
                    if (!inputEos) {
                        val inIdx = decoder.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val inBuf = decoder.getInputBuffer(inIdx)!!
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            val pts = extractor.sampleTime
                            if (sampleSize < 0 || pts > endUs + 200_000L) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = decoder.dequeueOutputBuffer(info, 10_000L)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFmt = decoder.outputFormat
                            if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            idleRounds = 0
                        }
                        outIdx >= 0 -> {
                            idleRounds = 0
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEos = true
                            if (info.size > 0) {
                                val outBuf = decoder.getOutputBuffer(outIdx)!!
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val bytes = ByteArray(info.size)
                                outBuf.get(bytes)
                                val bufStartUs = info.presentationTimeUs
                                val frameCount = bytes.size / (2 * channels.coerceAtLeast(1))
                                val bufDurUs = frameCount * 1_000_000L / sampleRate.coerceAtLeast(1)
                                val bufEndUs = bufStartUs + bufDurUs
                                if (bufEndUs > startUs && bufStartUs < endUs && frameCount > 0) {
                                    val mono = pcm16ToMonoFloat(bytes, bytes.size, channels)
                                    val cropStart = (((startUs - bufStartUs).coerceAtLeast(0L) * sampleRate) / 1_000_000L)
                                        .toInt().coerceIn(0, mono.size)
                                    val cropEnd = (((endUs - bufStartUs).coerceAtMost(bufDurUs) * sampleRate) / 1_000_000L)
                                        .toInt().coerceIn(cropStart, mono.size)
                                    if (cropEnd > cropStart) {
                                        val sliced = if (cropStart == 0 && cropEnd == mono.size) mono
                                        else mono.copyOfRange(cropStart, cropEnd)
                                        collected.append(resampleLinear(sliced, sampleRate, TARGET_RATE))
                                    }
                                }
                                if (bufStartUs > endUs + 50_000L) outputEos = true
                            }
                            decoder.releaseOutputBuffer(outIdx, false)
                        }
                        else -> idleRounds++
                    }
                }
            }
        } catch (_: Exception) {
            // Return whatever clean samples were decoded; caller handles empty gracefully.
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
        return collected.toArray()
    }

    internal fun pcm16ToMonoFloat(bytes: ByteArray, length: Int, channels: Int): FloatArray {
        val ch = channels.coerceAtLeast(1)
        val frameBytes = 2 * ch
        val frames = length / frameBytes
        if (frames <= 0) return FloatArray(0)
        val out = FloatArray(frames)
        val inv = 1f / (32768f * ch)
        var pos = 0
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until ch) {
                val lo = bytes[pos].toInt() and 0xFF
                val hi = bytes[pos + 1].toInt()
                val sample = ((hi shl 8) or lo).toShort()
                sum += sample.toFloat()
                pos += 2
            }
            out[i] = (sum * inv).coerceIn(-1f, 1f)
        }
        return out
    }

    internal fun resampleLinear(input: FloatArray, fromRate: Int, toRate: Int): FloatArray {
        if (input.isEmpty() || fromRate == toRate || fromRate <= 0) return input
        val outLen = ((input.size.toLong() * toRate) / fromRate).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        val ratio = fromRate.toDouble() / toRate
        val last = input.size - 1
        for (i in 0 until outLen) {
            val pos = i * ratio
            val idx = pos.toInt().coerceAtMost(last)
            val next = (idx + 1).coerceAtMost(last)
            val frac = (pos - idx).toFloat()
            out[i] = input[idx] + (input[next] - input[idx]) * frac
        }
        return out
    }

    private class FloatBufferList(private val limit: Int) {
        private var data = FloatArray(minOf(limit, TARGET_RATE * 4))
        var size = 0
            private set

        fun append(src: FloatArray) {
            if (src.isEmpty() || size >= limit) return
            val take = minOf(src.size, limit - size)
            val needed = size + take
            if (needed > data.size) {
                val grown = maxOf(data.size * 2, needed).coerceAtMost(limit)
                data = data.copyOf(grown)
            }
            System.arraycopy(src, 0, data, size, take)
            size += take
        }

        fun toArray(): FloatArray = data.copyOf(size)
    }
}
