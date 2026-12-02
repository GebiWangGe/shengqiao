package com.yuhuo.shengqiao.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

fun hash(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

data class Recording(
    val id: String, val title: String, val path: String, val size: Long, val duration: Long,
    val created: Long, val transcript: String, val transcriptJson: String, val summary: String,
    val metadata: String, val available: Boolean = true,
    val sourceId: String = id, val contentSha256: String = "", val modifiedAt: Long = 0,
    val skipReason: String = "",
    val transcriptSource: String = "",
    val transcriptUpdatedAt: Long = 0
) {
    val hasText: Boolean get() = transcript.isNotBlank() || summary.isNotBlank()
    val transcriptHash: String by lazy { if (transcript.isBlank()) "" else hash(transcriptJson) }
    val metadataHash: String by lazy { hash(metadata) }
    val summaryHash: String by lazy { if (summary.isBlank()) "" else hash(summary) }
    internal val markdownFingerprints = java.util.concurrent.ConcurrentHashMap<String, String>()
    val extension: String get() = path.substringAfterLast('.', "mp3").lowercase()
}

data class Snapshot(val recordings: List<Recording>, val orphanSentences: Int, val deleted: Int)

internal data class RawRecord(
    val id: String, val title: String, val path: String, val size: Long, val duration: Long, val created: Long
)

internal data class RawSentence(
    val recordSha1: String, val content: String, val lyric: String, val timeLine: String,
    val speaker: String, val speakerId: Int, val segId: Long, val id: Long
)

/** Disk-backed streaming snapshot that keeps only one bucket of sentences in memory at a time. */
internal class StagedSnapshot(
    val headers: List<Recording>,
    val orphanSentences: Int,
    val deleted: Int,
    private val transcribedIds: Set<String>,
    private val summaries: Map<String, String>,
    private val rawSizes: Map<String, Long>,
    private val bucketDir: File,
    private val bucketCount: Int
) : AutoCloseable {
    fun hasTranscript(sourceId: String): Boolean = sourceId in transcribedIds

    fun forEachBucket(selected: Map<String, Recording>, consumer: (Recording) -> Unit) {
        val byBucket = Array(bucketCount) { mutableListOf<Recording>() }
        for (header in selected.values) byBucket[bucketFor(header.sourceId, bucketCount)] += header
        for (bucket in 0 until bucketCount) {
            val targets = byBucket[bucket]
            val bucketFile = File(bucketDir, "b-$bucket.bin")
            if (targets.isEmpty()) { bucketFile.delete(); continue }
            val sentences = mutableMapOf<String, MutableList<RawSentence>>()
            if (bucketFile.isFile) {
                DataInputStream(BufferedInputStream(FileInputStream(bucketFile), 32 * 1024)).use { input ->
                    while (true) {
                        val row = readSentence(input) ?: break
                        if (row.recordSha1 in selected) sentences.getOrPut(row.recordSha1) { mutableListOf() }.add(row)
                    }
                }
                bucketFile.delete()
            }
            for (header in targets) {
                val parts = sentences.remove(header.sourceId).orEmpty()
                val metadataSize = rawSizes[header.sourceId] ?: header.size
                consumer(MetadataParser.assemble(header, parts, summaries[header.sourceId].orEmpty(), metadataSize))
            }
        }
    }

    override fun close() { bucketDir.deleteRecursively() }

    companion object {
        fun bucketFor(id: String, count: Int): Int = Math.floorMod(id.hashCode(), count)

        fun writeSentence(out: DataOutputStream, s: RawSentence) {
            writeUtf(out, s.recordSha1); writeUtf(out, s.content); writeUtf(out, s.lyric)
            writeUtf(out, s.timeLine); writeUtf(out, s.speaker)
            out.writeInt(s.speakerId); out.writeLong(s.segId); out.writeLong(s.id)
        }

        private fun readSentence(input: DataInputStream): RawSentence? {
            val recordSha1 = readUtfOrNull(input) ?: return null
            return RawSentence(recordSha1, readUtf(input), readUtf(input), readUtf(input), readUtf(input),
                input.readInt(), input.readLong(), input.readLong())
        }

        private fun writeUtf(out: DataOutputStream, value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            out.writeInt(bytes.size)
            out.write(bytes)
        }

        private fun readUtfOrNull(input: DataInputStream): String? {
            val length = try { input.readInt() } catch (_: EOFException) { return null }
            val bytes = ByteArray(length)
            input.readFully(bytes)
            return String(bytes, Charsets.UTF_8)
        }

        private fun readUtf(input: DataInputStream): String =
            readUtfOrNull(input) ?: throw EOFException("分桶转写数据意外结束")
    }
}

object MetadataParser {
    private val sha1Pattern = Regex("[a-f0-9]{40}")
    private val allowedExtensions = setOf("mp3", "m4a", "wav", "amr", "aac")

    /** Streaming top-level key check without constructing an in-memory JSON DOM. */
    fun hasRequiredKeys(file: File): Boolean {
        var hasRecords = false
        var hasSentences = false
        JsonStream(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { stream ->
            stream.beginObject()
            while (stream.hasNextInObject()) {
                when (stream.nextName()) {
                    "mRecordFileList" -> { hasRecords = stream.peek() == '['; stream.skipValue() }
                    "sentenceList" -> { hasSentences = stream.peek() == '['; stream.skipValue() }
                    else -> stream.skipValue()
                }
            }
            stream.endObject()
        }
        return hasRecords && hasSentences
    }

    /** Two-pass streaming parse into disk buckets so peak heap stays bounded for huge exports. */
    internal fun stage(file: File, workDir: File, cancelled: AtomicBoolean = AtomicBoolean(false)): StagedSnapshot {
        val deleted = mutableSetOf<String>()
        val summaries = mutableMapOf<String, String>()
        val rawRecords = mutableListOf<RawRecord>()
        var hasRecordList = false
        JsonStream(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { stream ->
            stream.beginObject()
            while (stream.hasNextInObject()) {
                if (cancelled.get()) throw InterruptedIOException("刷新已停止")
                when (stream.nextName()) {
                    "mRecordFileList" -> {
                        require(stream.peek() == '[') { "录音机导出格式已变化，未找到录音列表" }
                        hasRecordList = true
                        stream.beginArray()
                        while (stream.hasNextInArray()) {
                            if (cancelled.get()) throw InterruptedIOException("刷新已停止")
                            if (stream.peek() != '{') { stream.skipValue(); continue }
                            var sha1 = ""; var path = ""; var displayName = ""; var fileName = ""
                            var duration = 0L; var created = 0L; var size = 0L
                            stream.beginObject()
                            while (stream.hasNextInObject()) {
                                when (stream.nextName()) {
                                    "sha1" -> sha1 = stream.nextStringOrEmpty().lowercase()
                                    "filePath" -> path = stream.nextStringOrEmpty()
                                    "displayName" -> displayName = stream.nextStringOrEmpty()
                                    "fileName" -> fileName = stream.nextStringOrEmpty()
                                    "duration" -> duration = stream.nextLongOrZero()
                                    "createTime" -> created = stream.nextLongOrZero()
                                    "size" -> size = stream.nextLongOrZero()
                                    else -> stream.skipValue()
                                }
                            }
                            stream.endObject()
                            val title = displayName.ifBlank { fileName.substringBeforeLast('.').ifBlank { "未命名录音" } }
                            rawRecords += RawRecord(sha1, title, path, size, duration, created)
                        }
                        stream.endArray()
                    }
                    "mDeleteLocalRecordList" -> {
                        if (stream.peek() != '[') { stream.skipValue(); continue }
                        stream.beginArray()
                        while (stream.hasNextInArray()) {
                            if (stream.peek() != '{') { stream.skipValue(); continue }
                            var sha1 = ""
                            stream.beginObject()
                            while (stream.hasNextInObject()) {
                                if (stream.nextName() == "sha1") sha1 = stream.nextStringOrEmpty().lowercase()
                                else stream.skipValue()
                            }
                            stream.endObject()
                            deleted += sha1
                        }
                        stream.endArray()
                    }
                    "mSumaryList" -> {
                        if (stream.peek() != '[') { stream.skipValue(); continue }
                        stream.beginArray()
                        while (stream.hasNextInArray()) {
                            if (stream.peek() != '{') { stream.skipValue(); continue }
                            var sha1 = ""; var body = ""
                            stream.beginObject()
                            while (stream.hasNextInObject()) {
                                when (stream.nextName()) {
                                    "sha1" -> sha1 = stream.nextStringOrEmpty().lowercase()
                                    "summaryResult" -> body = stream.nextStringOrEmpty()
                                    else -> stream.skipValue()
                                }
                            }
                            stream.endObject()
                            if (body.isNotBlank()) summaries[sha1] = body
                        }
                        stream.endArray()
                    }
                    else -> stream.skipValue()
                }
            }
            stream.endObject()
        }
        require(hasRecordList) { "录音机导出格式已变化，未找到录音列表" }

        val valid = linkedMapOf<String, RawRecord>()
        for (r in rawRecords) {
            if (!r.id.matches(sha1Pattern) || r.id in deleted || "/.trash/" in r.path) continue
            if (r.path.substringAfterLast('.', "").lowercase() !in allowedExtensions) continue
            valid[r.id] = r
        }
        summaries.keys.retainAll(valid.keys)

        val bucketDir = File(workDir, "scan-buckets-${UUID.randomUUID()}").apply { mkdirs() }
        val bucketCount = valid.size.coerceIn(1, 32)
        val outputs = arrayOfNulls<DataOutputStream>(bucketCount)
        val transcribedIds = mutableSetOf<String>()
        var orphan = 0
        try {
            JsonStream(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { stream ->
                stream.beginObject()
                while (stream.hasNextInObject()) {
                    if (cancelled.get()) throw InterruptedIOException("刷新已停止")
                    if (stream.nextName() != "sentenceList") { stream.skipValue(); continue }
                    if (stream.peek() != '[') { stream.skipValue(); continue }
                    stream.beginArray()
                    while (stream.hasNextInArray()) {
                        if (cancelled.get()) throw InterruptedIOException("刷新已停止")
                        if (stream.peek() != '{') { stream.skipValue(); continue }
                        var recordSha1 = ""; var content = ""; var lyric = ""; var timeLine = ""
                        var speaker = ""; var speakerId = 0; var segId = 0L; var rowId = 0L
                        stream.beginObject()
                        while (stream.hasNextInObject()) {
                            when (stream.nextName()) {
                                "recordSha1" -> recordSha1 = stream.nextStringOrEmpty().lowercase()
                                "content" -> content = stream.nextStringOrEmpty()
                                "lyric" -> lyric = stream.nextStringOrEmpty()
                                "timeLine" -> timeLine = stream.nextStringOrEmpty()
                                "speaker" -> speaker = stream.nextStringOrEmpty()
                                "speakerId" -> speakerId = stream.nextIntOrZero()
                                "segId" -> segId = stream.nextLongOrZero()
                                "id" -> rowId = stream.nextLongOrZero()
                                else -> stream.skipValue()
                            }
                        }
                        stream.endObject()
                        if (recordSha1 !in valid) {
                            orphan++
                        } else {
                            val sentence = RawSentence(recordSha1, content, lyric, timeLine, speaker, speakerId, segId, rowId)
                            val bucket = StagedSnapshot.bucketFor(recordSha1, bucketCount)
                            val out = outputs[bucket] ?: DataOutputStream(
                                BufferedOutputStream(FileOutputStream(File(bucketDir, "b-$bucket.bin")), 16 * 1024)
                            ).also { outputs[bucket] = it }
                            StagedSnapshot.writeSentence(out, sentence)
                            if (recordSha1 !in transcribedIds && hasSentenceText(content, lyric)) {
                                transcribedIds += recordSha1
                            }
                        }
                    }
                    stream.endArray()
                }
                stream.endObject()
            }
            outputs.forEach { it?.close() }
        } catch (e: Throwable) {
            outputs.forEach { runCatching { it?.close() } }
            bucketDir.deleteRecursively()
            throw e
        }

        val rawSizes = valid.mapValues { it.value.size }
        val headers = valid.values.sortedByDescending { it.created }.map { r ->
            Recording(r.id, r.title, r.path, r.size, r.duration, r.created, "", "", "", "")
        }
        return StagedSnapshot(headers, orphan, deleted.size, transcribedIds, summaries, rawSizes, bucketDir, bucketCount)
    }

    /** Convenience streaming file parse returning a materialized Snapshot (for tests and cached fallback). */
    fun parseFile(file: File, workDir: File = file.parentFile ?: File(".")): Snapshot {
        stage(file, workDir).use { staged ->
            val selected = staged.headers.associateBy { it.sourceId }
            val result = mutableListOf<Recording>()
            staged.forEachBucket(selected) { result += it }
            return Snapshot(result.sortedByDescending { it.created }, staged.orphanSentences, staged.deleted)
        }
    }

    fun parse(root: JSONObject): Snapshot {
        require(root.has("mRecordFileList")) { "录音机导出格式已变化，未找到录音列表" }
        val sentences = mutableMapOf<String, MutableList<RawSentence>>()
        root.optJSONArray("sentenceList")?.let { list ->
            for (i in 0 until list.length()) {
                val row = list.optJSONObject(i) ?: continue
                val key = row.optString("recordSha1").lowercase()
                sentences.getOrPut(key) { mutableListOf() }.add(
                    RawSentence(key, row.optString("content"), row.optString("lyric"),
                        row.optString("timeLine"), row.optString("speaker"),
                        row.optInt("speakerId"), row.optLong("segId"), row.optLong("id"))
                )
            }
        }
        val summaries = mutableMapOf<String, String>()
        root.optJSONArray("mSumaryList")?.let { list ->
            for (i in 0 until list.length()) {
                val row = list.optJSONObject(i) ?: continue
                val body = row.optString("summaryResult", "")
                if (body.isNotBlank()) summaries[row.optString("sha1").lowercase()] = body
            }
        }
        val deleted = mutableSetOf<String>()
        root.optJSONArray("mDeleteLocalRecordList")?.let { list ->
            for (i in 0 until list.length()) deleted += list.optJSONObject(i)?.optString("sha1")?.lowercase() ?: ""
        }
        val result = linkedMapOf<String, Recording>()
        val records = root.getJSONArray("mRecordFileList")
        for (i in 0 until records.length()) {
            val row = records.optJSONObject(i) ?: continue
            val id = row.optString("sha1").lowercase()
            val path = row.optString("filePath")
            if (!id.matches(sha1Pattern) || id in deleted || "/.trash/" in path) continue
            if (path.substringAfterLast('.', "").lowercase() !in allowedExtensions) continue
            val title = row.optString("displayName").ifBlank {
                row.optString("fileName").substringBeforeLast('.').ifBlank { "未命名录音" }
            }
            val header = Recording(id, title, path, row.optLong("size"), row.optLong("duration"),
                row.optLong("createTime"), "", "", "", "")
            result[id] = assemble(header, sentences[id].orEmpty(), summaries[id].orEmpty())
        }
        val orphan = sentences.filterKeys { it !in result }.values.sumOf { it.size }
        return Snapshot(result.values.sortedByDescending { it.created }, orphan, deleted.size)
    }

    internal fun assemble(header: Recording, rawParts: List<RawSentence>, summary: String,
                          metadataAudioBytes: Long = header.size): Recording {
        val parts = rawParts.sortedWith(compareBy(
            { timeline(it.timeLine).optLong(0, Long.MAX_VALUE) }, { it.segId }, { it.id }))
        val transcriptParts = JSONArray()
        val text = StringBuilder()
        for (part in parts) {
            val words = runCatching { JSONArray(part.lyric) }.getOrDefault(JSONArray())
            val content = part.content.ifBlank {
                (0 until words.length()).joinToString("") { words.optString(it) }
            }
            if (content.isBlank()) continue
            val times = timeline(part.timeLine)
            val start = if (times.length() > 0) times.optLong(0) else -1L
            val end = if (times.length() > 0) times.optLong(times.length() - 1) else -1L
            val speaker = part.speaker.ifBlank { "说话人${part.speakerId + 1}" }
            if (text.isNotEmpty()) text.append("\n\n")
            if (start >= 0) text.append("[").append(formatTime(start / 1000)).append("] ")
            text.append(speaker).append('\n').append(content)
            transcriptParts.put(JSONObject().put("text", content).put("speaker", speaker)
                .put("speakerId", part.speakerId).put("startMs", start).put("endMs", end)
                .put("timeline", times).put("words", words))
        }
        val sourceSha1 = header.sourceId
        val transcriptJson = JSONObject().put("schemaVersion", 1).put("sourceSha1", sourceSha1)
            .put("sentences", transcriptParts).toString()
        val metadata = JSONObject().put("schemaVersion", 1).put("source", "xiaomi-recorder")
            .put("sourceSha1", sourceSha1).put("title", header.title).put("durationSeconds", header.duration)
            .put("createdAt", header.created).put("audioBytes", metadataAudioBytes)
            .put("audioExtension", header.path.substringAfterLast('.').lowercase()).toString()
        return header.copy(transcript = text.toString(), transcriptJson = transcriptJson,
            summary = summary, metadata = metadata)
    }

    private fun hasSentenceText(content: String, lyric: String): Boolean {
        if (content.isNotBlank()) return true
        if (lyric.isBlank()) return false
        return runCatching {
            val words = JSONArray(lyric)
            (0 until words.length()).any { words.optString(it).isNotBlank() }
        }.getOrDefault(false)
    }

    private fun timeline(raw: String): JSONArray =
        runCatching { JSONArray(raw) }.getOrDefault(JSONArray())

    fun formatTime(seconds: Long): String = "%02d:%02d:%02d".format(
        seconds.coerceAtLeast(0) / 3600, seconds.coerceAtLeast(0) / 60 % 60, seconds.coerceAtLeast(0) % 60)
}
