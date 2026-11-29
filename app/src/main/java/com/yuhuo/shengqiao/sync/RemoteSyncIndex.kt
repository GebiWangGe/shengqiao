package com.yuhuo.shengqiao.sync

import com.yuhuo.shengqiao.data.Recording
import com.yuhuo.shengqiao.data.SyncMark
import com.yuhuo.shengqiao.data.hash
import org.json.JSONException
import org.json.JSONObject

/** A compact destination-wide receipt used to avoid probing every remote file on each run. */
class RemoteSyncIndex(private val deferWrites: Boolean = false, val allowFastPath: Boolean = true) {
    companion object {
        const val PATH = ".shengqiao-index.json"
        private const val MAX_BYTES = 16 * 1024 * 1024
        private const val SCHEMA_VERSION = 1
    }

    private val records = JSONObject()
    private var loaded = false
    private var dirty = false
    private var writer: WebDav? = null

    @Synchronized fun hasPendingChanges(): Boolean = dirty

    @Synchronized fun entry(dav: WebDav, id: String): JSONObject? {
        load(dav)
        if (dirty) writer = dav
        return records.optJSONObject(id)?.let { JSONObject(it.toString()) }
    }

    fun matches(entry: JSONObject, r: Recording, directory: String, audioBytes: Long,
                sourceModifiedAt: Long, audioHash: String, noteDestination: String): Boolean =
        mismatchReason(entry, r, directory, audioBytes, sourceModifiedAt, audioHash, noteDestination) == null

    fun mismatchReason(entry: JSONObject, r: Recording, directory: String, audioBytes: Long,
                       sourceModifiedAt: Long, audioHash: String, noteDestination: String): String? {
        val transcriptJsonHash = r.transcriptHash
        val transcriptTextHash = if (transcriptJsonHash.isEmpty()) "" else hash(r.transcript)
        val noteFingerprint = if (r.transcript.isNotBlank()) MarkdownExport.fingerprint(r, noteDestination) else ""
        if (entry.optInt("schemaVersion") != 1) return "schemaVersion"
        if (entry.optString("recordingId") != r.id) return "recordingId"
        if (entry.optString("remoteDirectory") != directory) return "remoteDirectory"
        if (entry.optString("title") != r.title) return "title"
        if (entry.optString("sourceSha1") != r.sourceId) return "sourceSha1"
        if (entry.optString("contentSha256") != audioHash) return "contentSha256"
        if (entry.optLong("sourceModifiedAt", -1) != sourceModifiedAt) return "sourceModifiedAt"
        val indexedNames = entry.optJSONObject("files") ?: return "files"
        val names = RemoteNames.files(r)
        for (key in listOf("audio", "transcriptText", "transcriptJson", "summary"))
            if (indexedNames.optString(key) != names.optString(key)) return "files.$key"
        if (indexedNames.optString("metadata") != "metadata.json") return "files.metadata"
        if (indexedNames.optString("manifest") != "manifest.json") return "files.manifest"
        val hashes = entry.optJSONObject("hashes") ?: return "hashes"
        if (hashes.optString("audio") != audioHash) return "hashes.audio"
        if (hashes.optString("transcriptJson") != transcriptJsonHash) return "hashes.transcriptJson"
        if (hashes.optString("transcriptText") != transcriptTextHash) return "hashes.transcriptText"
        if (hashes.optString("summary") != r.summaryHash) return "hashes.summary"
        if (hashes.optString("metadata") != r.metadataHash) return "hashes.metadata"
        val sizes = entry.optJSONObject("bytes") ?: return "bytes"
        if (sizes.optLong("audio", -1) != audioBytes) return "bytes.audio"
        if (sizes.optLong("transcriptJson", -1) != (if (transcriptJsonHash.isEmpty()) 0L else r.transcriptJson.toByteArray(Charsets.UTF_8).size.toLong())) return "bytes.transcriptJson"
        if (sizes.optLong("transcriptText", -1) != (if (transcriptTextHash.isEmpty()) 0L else r.transcript.toByteArray(Charsets.UTF_8).size.toLong())) return "bytes.transcriptText"
        if (sizes.optLong("summary", -1) != (if (r.summaryHash.isEmpty()) 0L else r.summary.toByteArray(Charsets.UTF_8).size.toLong())) return "bytes.summary"
        if (sizes.optLong("metadata", -1) != r.metadata.toByteArray(Charsets.UTF_8).size.toLong()) return "bytes.metadata"
        val notes = entry.optJSONObject("obsidian") ?: return "obsidian"
        if (noteFingerprint.isEmpty()) return if (notes.optString("fingerprint").isEmpty()) null else "obsidian.extra"
        if (notes.optString("destination") != noteDestination) return "obsidian.destination"
        if (notes.optString("fingerprint") != noteFingerprint) return "obsidian.fingerprint"
        if (notes.optString("path").isBlank()) return "obsidian.path"
        if (!notes.optString("sha256").matches(Regex("[a-f0-9]{64}"))) return "obsidian.sha256"
        if (notes.optLong("bytes", -1) < 0) return "obsidian.bytes"
        return null
    }

    fun completedMark(entry: JSONObject, r: Recording, previous: SyncMark, directory: String,
                      noteDestination: String): SyncMark {
        val noteFingerprint = if (r.transcript.isNotBlank()) MarkdownExport.fingerprint(r, noteDestination) else ""
        return previous.copy(audio = r.contentSha256, text = r.transcriptHash, summary = r.summaryHash,
            metadata = r.metadataHash, time = entry.optLong("completedAt", previous.time), error = "",
            remoteId = directory, obsidian = noteFingerprint)
    }

    @Synchronized fun put(dav: WebDav, id: String, entry: JSONObject) {
        require(id.matches(Regex("[a-f0-9]{40}|[a-f0-9]{64}"))) { "远程索引录音 ID 无效" }
        load(dav)
        records.put(id, JSONObject(entry.toString()))
        writer = dav
        dirty = true
        if (!deferWrites) flush(dav)
    }

    @Synchronized fun remove(dav: WebDav, id: String): Boolean {
        require(id.matches(Regex("[a-f0-9]{40}|[a-f0-9]{64}"))) { "远程索引录音 ID 无效" }
        load(dav)
        if (!records.has(id)) return false
        records.remove(id)
        writer = dav
        dirty = true
        if (!deferWrites) flush(dav)
        return true
    }

    @Synchronized fun flush() {
        if (!dirty) return
        flush(writer ?: error("远程索引尚未连接到服务器"))
    }

    @Synchronized fun flush(dav: WebDav) {
        if (!dirty) return
        dav.putText(PATH, JSONObject().put("schemaVersion", SCHEMA_VERSION).put("records", records).toString())
        writer = dav
        dirty = false
    }

    private fun load(dav: WebDav) {
        if (loaded) return
        val root = try { dav.readJson(PATH, MAX_BYTES) } catch (_: JSONException) { null }
        catch (e: DavHttpException) { if (e.status == 403) null else throw e }
        val existing = root?.takeIf { it.optInt("schemaVersion") == SCHEMA_VERSION }?.optJSONObject("records")
        if (existing != null) {
            val keys = existing.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val item = existing.optJSONObject(id) ?: continue
                if (id.matches(Regex("[a-f0-9]{40}|[a-f0-9]{64}")) &&
                    item.optString("recordingId") == id && item.optInt("schemaVersion") == SCHEMA_VERSION) {
                    records.put(id, JSONObject(item.toString()))
                }
            }
        }
        writer = dav
        loaded = true
    }
}
