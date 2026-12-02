package com.yuhuo.shengqiao.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class SyncMark(val audio: String = "", val text: String = "", val summary: String = "",
                    val metadata: String = "", val time: Long = 0, val error: String = "", val remoteId: String = "",
                    val obsidian: String = "")

data class DeletedRecord(
    val id: String,
    val sourceId: String,
    val path: String,
    val size: Long,
    val modifiedAt: Long,
    val contentSha256: String,
    val title: String,
    val transcriptHash: String,
    val summaryHash: String,
    val metadataHash: String,
    val deletedAt: Long = System.currentTimeMillis()
) {
    /** True when the source recording still matches the deleted version and should remain hidden. */
    fun matchesUnchanged(r: Recording): Boolean {
        // Never resurrect an unavailable or temporarily skipped source file as a new item.
        if (!r.available || r.skipReason.isNotEmpty()) return true
        if (title != r.title) return false
        if (transcriptHash != REMOTE_TRANSCRIPT_SENTINEL && transcriptHash != r.transcriptHash) return false
        if (summaryHash != r.summaryHash) return false
        if (metadataHash != r.metadataHash) return false
        if (contentSha256 != r.contentSha256) return false
        return true
    }

    companion object {
        const val REMOTE_TRANSCRIPT_SENTINEL = "<remote>"
    }
}

internal data class HomeSnapshot(
    val records: List<Recording>,
    val marks: Map<String, SyncMark>,
    val states: Map<String, String>,
    val transcriptLengths: Map<String, Int>,
    val summaryIds: Set<String>,
    val transcriptSources: Map<String, String> = emptyMap()
)

internal data class ScanOutcome(
    val totalCount: Int,
    val transcribedCount: Int,
    val deferredCount: Int,
    val eligibleIds: List<String>,
    val fingerprints: Map<String, String>
)

internal fun recordingFingerprint(r: Recording): String = hash(
    listOf(
        r.id, r.sourceId, r.title, r.path, r.size, r.duration, r.created,
        r.available, r.contentSha256, r.modifiedAt, r.skipReason,
        r.transcriptHash, r.transcriptSource, r.summaryHash, r.metadataHash
    ).joinToString("\n")
)

class Store(context: Context, name: String = "shengqiao.db") : SQLiteOpenHelper(context, name, null, 6) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE recordings(id TEXT PRIMARY KEY,title TEXT,path TEXT,size INTEGER,
            duration INTEGER,created INTEGER,transcript TEXT,transcript_json TEXT,summary TEXT,
            metadata TEXT,available INTEGER,seen INTEGER,source_id TEXT,content_sha256 TEXT,modified_at INTEGER,
            skip_reason TEXT,transcript_source TEXT DEFAULT '',transcript_updated_at INTEGER DEFAULT 0)""")
        db.execSQL("""CREATE TABLE sync_marks(destination TEXT,id TEXT,audio TEXT,text TEXT,
            summary TEXT,metadata TEXT,time INTEGER,error TEXT,remote_id TEXT,obsidian TEXT,PRIMARY KEY(destination,id))""")
        db.execSQL(CREATE_DELETED_TABLE)
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) {
            db.execSQL("ALTER TABLE recordings ADD COLUMN source_id TEXT")
            db.execSQL("ALTER TABLE recordings ADD COLUMN content_sha256 TEXT")
            db.execSQL("ALTER TABLE recordings ADD COLUMN modified_at INTEGER DEFAULT 0")
            db.execSQL("UPDATE recordings SET source_id=id")
            db.execSQL("ALTER TABLE sync_marks ADD COLUMN remote_id TEXT")
            db.execSQL("UPDATE sync_marks SET remote_id=id")
            db.execSQL("UPDATE sync_marks SET metadata=''")
        }
        if (old < 3) db.execSQL("ALTER TABLE sync_marks ADD COLUMN obsidian TEXT")
        if (old < 4) db.execSQL("ALTER TABLE recordings ADD COLUMN skip_reason TEXT")
        if (old < 5) db.execSQL(CREATE_DELETED_TABLE)
        if (old < 6) {
            db.execSQL("ALTER TABLE recordings ADD COLUMN transcript_source TEXT DEFAULT ''")
            db.execSQL("ALTER TABLE recordings ADD COLUMN transcript_updated_at INTEGER DEFAULT 0")
        }
    }

    companion object {
        private const val CREATE_DELETED_TABLE = """CREATE TABLE IF NOT EXISTS deleted_recordings(
            id TEXT PRIMARY KEY,source_id TEXT,path TEXT,size INTEGER,modified_at INTEGER,
            content_sha256 TEXT,title TEXT,transcript_hash TEXT,summary_hash TEXT,metadata_hash TEXT,deleted_at INTEGER)"""
    }

    @Synchronized fun replaceSnapshot(snapshot: Snapshot): List<Recording> {
        val previous = recordings()
        val bySource = previous.associateBy { it.sourceId }
        val byHash = previous.filter { it.contentSha256.isNotEmpty() }.associateBy { it.contentSha256 }.toMutableMap()
        val deleted = deletedRecords()
        val deletedBySource = deleted.associateBy { it.sourceId }.toMutableMap()
        val deletedByHash = deleted.filter { it.contentSha256.isNotEmpty() }.associateBy { it.contentSha256 }.toMutableMap()
        // v1 already stored actual uploaded SHA-256. It can identify a renamed source
        // even if the very first v2 scan sees a changed Xiaomi ID and an obsolete path.
        readableDatabase.rawQuery("SELECT id,audio FROM sync_marks WHERE length(audio)=64", null).use { c ->
            val byId = previous.associateBy { it.id }
            while (c.moveToNext()) byId[c.getString(0)]?.let {
                val digest = c.getString(1)
                if (it.contentSha256.isEmpty() || it.contentSha256 == digest) byHash.putIfAbsent(digest, it)
            }
        }
        val resolved = linkedMapOf<String, Recording>()
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("UPDATE recordings SET seen=0,available=0")
            for (r in snapshot.recordings.sortedWith(compareByDescending<Recording> { it.available }
                .thenByDescending { bySource.containsKey(it.sourceId) }
                .thenByDescending { it.created }.thenByDescending { it.transcript.isNotBlank() })) {
                // Content identity takes priority over Xiaomi IDs. Keep the original canonical
                // ID (and every destination's receipts) when the source name/path/ID changes.
                val existing = byHash[r.contentSha256] ?: bySource[r.sourceId]
                if (existing == null) {
                    val tombstone = deletedByHash[r.contentSha256] ?: deletedBySource[r.sourceId]
                    if (tombstone != null) {
                        if (tombstone.matchesUnchanged(r)) continue
                        // Source changed (renamed / transcript or summary updated / bytes edited): resurrect as new.
                        db.delete("deleted_recordings", "id=?", arrayOf(tombstone.id))
                        deletedBySource.remove(tombstone.sourceId)
                        if (tombstone.contentSha256.isNotEmpty()) deletedByHash.remove(tombstone.contentSha256)
                    }
                }
                var canonical = r.copy(id = existing?.id ?: r.id)
                val renamedSameContent = existing != null && existing.sourceId != r.sourceId &&
                    r.contentSha256.isNotEmpty() && byHash[r.contentSha256] != null
                if (existing != null && TranscriptSource.isRemote(existing.transcriptSource)) {
                    // Remote API transcript takes precedence over later Xiaomi SoundRecorder scans.
                    canonical = canonical.copy(
                        transcript = existing.transcript,
                        transcriptJson = existing.transcriptJson,
                        transcriptSource = existing.transcriptSource,
                        transcriptUpdatedAt = existing.transcriptUpdatedAt,
                        summary = if (renamedSameContent) r.summary.ifBlank { existing.summary } else r.summary
                    )
                } else if (renamedSameContent && r.transcript.isBlank()) {
                    canonical = canonical.copy(transcript = existing.transcript, transcriptJson = existing.transcriptJson,
                        transcriptSource = existing.transcriptSource, transcriptUpdatedAt = existing.transcriptUpdatedAt,
                        summary = r.summary.ifBlank { existing.summary })
                }
                if (existing != null && existing.id != r.id && previous.any { it.id == r.id }) {
                    // Collapse aliases discovered during the first content-hash scan. Keep
                    // successful destination receipts, including their original remote directory.
                    // Existing separate remote copies are never deleted implicitly.
                    db.execSQL("INSERT OR IGNORE INTO sync_marks SELECT destination,?,audio,text,summary,metadata,time,error,COALESCE(NULLIF(remote_id,''),id),obsidian FROM sync_marks WHERE id=?",
                        arrayOf(canonical.id, r.id))
                    db.delete("recordings", "id=?", arrayOf(r.id))
                    db.delete("sync_marks", "id=?", arrayOf(r.id))
                }
                if (resolved.containsKey(canonical.id)) continue
                resolved[canonical.id] = canonical
                if (r.contentSha256.isNotEmpty()) {
                    byHash.entries.removeAll { it.value.id == canonical.id && it.key != r.contentSha256 }
                    byHash[r.contentSha256] = canonical
                }
                val values = ContentValues().apply {
                    put("id", canonical.id); put("title", canonical.title); put("path", canonical.path); put("size", canonical.size)
                    put("duration", canonical.duration); put("created", canonical.created); put("transcript", canonical.transcript)
                    put("transcript_json", canonical.transcriptJson); put("summary", canonical.summary)
                    put("metadata", canonical.metadata); put("available", if (canonical.available) 1 else 0); put("seen", 1)
                    put("source_id", canonical.sourceId); put("content_sha256", canonical.contentSha256); put("modified_at", canonical.modifiedAt)
                    put("skip_reason", canonical.skipReason)
                    put("transcript_source", canonical.transcriptSource); put("transcript_updated_at", canonical.transcriptUpdatedAt)
                }
                db.insertWithOnConflict("recordings", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            // Retain disappeared items and their successful upload receipts for traceability.
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return resolved.values.toList()
    }

    /** Lightweight headers without transcript/JSON blobs for scanner verification and identity resolution. */
    @Synchronized internal fun recordingHeaders(): List<Recording> {
        val result = mutableListOf<Recording>()
        val columns = arrayOf("id", "title", "path", "size", "duration", "created",
            "available", "source_id", "content_sha256", "modified_at", "skip_reason",
            "transcript_source", "transcript_updated_at")
        readableDatabase.query("recordings", columns, null, null, null, null, "created DESC").use { c ->
            fun s(name: String) = c.getString(c.getColumnIndexOrThrow(name)).orEmpty()
            fun l(name: String) = c.getLong(c.getColumnIndexOrThrow(name))
            while (c.moveToNext()) result += Recording(s("id"), s("title"), s("path"), l("size"),
                l("duration"), l("created"), "", "", "", "", l("available") == 1L,
                s("source_id").ifBlank { s("id") }, s("content_sha256"), l("modified_at"), s("skip_reason"),
                s("transcript_source"), l("transcript_updated_at"))
        }
        return result
    }

    /** Include deleted tombstones' cached audio hashes so unchanged deleted files are not re-hashed on every scan. */
    @Synchronized internal fun scannerPriors(): List<Recording> {
        val active = recordingHeaders()
        val seenSources = active.mapTo(mutableSetOf()) { it.sourceId }
        val extra = deletedRecords().filter { it.sourceId !in seenSources }.map { d ->
            Recording(d.id, d.title, d.path, d.size, 0, 0, "", "", "", "",
                available = true, sourceId = d.sourceId, contentSha256 = d.contentSha256, modifiedAt = d.modifiedAt)
        }
        return active + extra
    }

    @Synchronized fun deletedRecords(): List<DeletedRecord> {
        val result = mutableListOf<DeletedRecord>()
        readableDatabase.query("deleted_recordings", null, null, null, null, null, "deleted_at DESC").use { c ->
            fun s(name: String) = c.getString(c.getColumnIndexOrThrow(name)).orEmpty()
            fun l(name: String) = c.getLong(c.getColumnIndexOrThrow(name))
            while (c.moveToNext()) result += DeletedRecord(s("id"), s("source_id"), s("path"),
                l("size"), l("modified_at"), s("content_sha256"), s("title"),
                s("transcript_hash"), s("summary_hash"), s("metadata_hash"), l("deleted_at"))
        }
        return result
    }

    /** Remove a recording and its receipts from the app while recording its fingerprint to suppress re-import. */
    @Synchronized fun markDeleted(r: Recording) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val tombstoneTranscriptHash = if (TranscriptSource.isRemote(r.transcriptSource))
                DeletedRecord.REMOTE_TRANSCRIPT_SENTINEL else r.transcriptHash
            val values = ContentValues().apply {
                put("id", r.id); put("source_id", r.sourceId); put("path", r.path)
                put("size", r.size); put("modified_at", r.modifiedAt); put("content_sha256", r.contentSha256)
                put("title", r.title); put("transcript_hash", tombstoneTranscriptHash)
                put("summary_hash", r.summaryHash); put("metadata_hash", r.metadataHash)
                put("deleted_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("deleted_recordings", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.delete("recordings", "id=?", arrayOf(r.id))
            db.delete("sync_marks", "id=?", arrayOf(r.id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** Atomically overwrite a recording's transcript with a remote API result without touching system files. */
    @Synchronized fun saveRemoteTranscript(
        id: String,
        transcript: String,
        transcriptJson: String,
        source: String,
        updatedAt: Long = System.currentTimeMillis()
    ): Recording? {
        require(TranscriptSource.isRemote(source)) { "无效的远程转写来源标记：$source" }
        require(transcript.isNotBlank()) { "远程转写内容不能为空" }
        val target = recording(id) ?: return null
        val values = ContentValues().apply {
            put("transcript", transcript)
            put("transcript_json", transcriptJson)
            put("transcript_source", source)
            put("transcript_updated_at", updatedAt)
        }
        writableDatabase.update("recordings", values, "id=?", arrayOf(target.id))
        return recording(target.id)
    }

    /** Persist a disk-staged snapshot one recording at a time without keeping full transcripts in RAM. */
    @Synchronized internal fun replaceSnapshotStreaming(
        staged: StagedSnapshot,
        verified: List<Recording>
    ): ScanOutcome {
        val previous = recordingHeaders()
        val previousIds = previous.mapTo(mutableSetOf()) { it.id }
        val bySource = previous.associateBy { it.sourceId }
        val byHash = previous.filter { it.contentSha256.isNotEmpty() }.associateBy { it.contentSha256 }.toMutableMap()
        val deleted = deletedRecords()
        val deletedBySource = deleted.associateBy { it.sourceId }.toMutableMap()
        val deletedByHash = deleted.filter { it.contentSha256.isNotEmpty() }.associateBy { it.contentSha256 }.toMutableMap()
        readableDatabase.rawQuery("SELECT id,audio FROM sync_marks WHERE length(audio)=64", null).use { c ->
            val byId = previous.associateBy { it.id }
            while (c.moveToNext()) byId[c.getString(0)]?.let {
                val digest = c.getString(1)
                if (it.contentSha256.isEmpty() || it.contentSha256 == digest) byHash.putIfAbsent(digest, it)
            }
        }
        data class Plan(
            val header: Recording,
            val preserveRemoteFromId: String?,
            val inheritSummaryOnRemote: Boolean,
            val inheritFromId: String?,
            val tombstone: DeletedRecord?
        )
        val resolvedIds = linkedSetOf<String>()
        val selectedBySource = linkedMapOf<String, Plan>()
        val aliasesToCollapse = mutableListOf<Pair<String, String>>()
        for (r in verified.sortedWith(compareByDescending<Recording> { it.available }
            .thenByDescending { bySource.containsKey(it.sourceId) }
            .thenByDescending { it.created }.thenByDescending { staged.hasTranscript(it.sourceId) })) {
            val existing = byHash[r.contentSha256] ?: bySource[r.sourceId]
            val tombstone = if (existing == null) deletedByHash[r.contentSha256] ?: deletedBySource[r.sourceId] else null
            val canonical = r.copy(id = existing?.id ?: r.id)
            val renamedSameContent = existing != null && existing.sourceId != r.sourceId &&
                r.contentSha256.isNotEmpty() && byHash[r.contentSha256] != null
            val preserveRemoteFromId = if (existing != null && TranscriptSource.isRemote(existing.transcriptSource))
                existing.id else null
            val inheritFromId = if (preserveRemoteFromId == null && renamedSameContent && !staged.hasTranscript(r.sourceId))
                existing.id else null
            if (existing != null && existing.id != r.id && r.id in previousIds) {
                aliasesToCollapse += canonical.id to r.id
            }
            if (!resolvedIds.add(canonical.id)) continue
            selectedBySource[canonical.sourceId] = Plan(
                canonical, preserveRemoteFromId, renamedSameContent, inheritFromId, tombstone
            )
            if (tombstone == null && r.contentSha256.isNotEmpty()) {
                byHash.entries.removeAll { it.value.id == canonical.id && it.key != r.contentSha256 }
                byHash[r.contentSha256] = canonical
            }
        }

        val db = writableDatabase
        var total = 0
        var transcribed = 0
        var deferred = 0
        val eligibleIds = mutableListOf<String>()
        val fingerprints = mutableMapOf<String, String>()
        db.beginTransaction()
        try {
            db.execSQL("UPDATE recordings SET seen=0,available=0")
            for ((canonicalId, alias) in aliasesToCollapse) {
                db.execSQL("INSERT OR IGNORE INTO sync_marks SELECT destination,?,audio,text,summary,metadata,time,error,COALESCE(NULLIF(remote_id,''),id),obsidian FROM sync_marks WHERE id=?",
                    arrayOf(canonicalId, alias))
                db.delete("recordings", "id=?", arrayOf(alias))
                db.delete("sync_marks", "id=?", arrayOf(alias))
            }
            val selectedHeaders = selectedBySource.mapValues { it.value.header }
            staged.forEachBucket(selectedHeaders) { assembled ->
                val plan = selectedBySource.getValue(assembled.sourceId)
                val tombstone = plan.tombstone
                if (tombstone != null) {
                    if (tombstone.matchesUnchanged(assembled)) return@forEachBucket
                    db.delete("deleted_recordings", "id=?", arrayOf(tombstone.id))
                }
                var canonical = assembled
                if (plan.preserveRemoteFromId != null) {
                    db.query("recordings", arrayOf("transcript", "transcript_json", "transcript_source", "transcript_updated_at", "summary"),
                        "id=?", arrayOf(plan.preserveRemoteFromId), null, null, null).use { c ->
                        if (c.moveToFirst()) {
                            canonical = canonical.copy(
                                transcript = c.getString(0).orEmpty(),
                                transcriptJson = c.getString(1).orEmpty(),
                                transcriptSource = c.getString(2).orEmpty(),
                                transcriptUpdatedAt = c.getLong(3),
                                summary = if (plan.inheritSummaryOnRemote) canonical.summary.ifBlank { c.getString(4).orEmpty() } else canonical.summary
                            )
                        }
                    }
                } else if (plan.inheritFromId != null && canonical.transcript.isBlank()) {
                    db.query("recordings", arrayOf("transcript", "transcript_json", "transcript_source", "transcript_updated_at", "summary"),
                        "id=?", arrayOf(plan.inheritFromId), null, null, null).use { c ->
                        if (c.moveToFirst()) {
                            canonical = canonical.copy(
                                transcript = c.getString(0).orEmpty(),
                                transcriptJson = c.getString(1).orEmpty(),
                                transcriptSource = c.getString(2).orEmpty(),
                                transcriptUpdatedAt = c.getLong(3),
                                summary = canonical.summary.ifBlank { c.getString(4).orEmpty() }
                            )
                        }
                    }
                }
                val values = ContentValues().apply {
                    put("id", canonical.id); put("title", canonical.title); put("path", canonical.path); put("size", canonical.size)
                    put("duration", canonical.duration); put("created", canonical.created); put("transcript", canonical.transcript)
                    put("transcript_json", canonical.transcriptJson); put("summary", canonical.summary)
                    put("metadata", canonical.metadata); put("available", if (canonical.available) 1 else 0); put("seen", 1)
                    put("source_id", canonical.sourceId); put("content_sha256", canonical.contentSha256); put("modified_at", canonical.modifiedAt)
                    put("skip_reason", canonical.skipReason)
                    put("transcript_source", canonical.transcriptSource); put("transcript_updated_at", canonical.transcriptUpdatedAt)
                }
                db.insertWithOnConflict("recordings", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                total++
                if (canonical.transcript.isNotBlank()) transcribed++
                if (canonical.skipReason.isNotEmpty()) deferred++
                if (canonical.available && canonical.skipReason.isEmpty()) eligibleIds += canonical.id
                fingerprints[canonical.id] = recordingFingerprint(canonical)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        // Keep eligibleIds ordered by created DESC to match prior batch order.
        val order = selectedBySource.values.sortedByDescending { it.header.created }.map { it.header.id }
        val eligibleSet = eligibleIds.toSet()
        return ScanOutcome(total, transcribed, deferred, order.filter { it in eligibleSet }, fingerprints)
    }

    /** Fallback when recorder is busy and no cached backup.json exists yet: update file availability only. */
    @Synchronized internal fun updateVerifiedHeaders(verified: List<Recording>): ScanOutcome {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (r in verified) {
                val values = ContentValues().apply {
                    put("size", r.size); put("available", if (r.available) 1 else 0)
                    put("content_sha256", r.contentSha256); put("modified_at", r.modifiedAt)
                    put("skip_reason", r.skipReason)
                }
                db.update("recordings", values, "id=?", arrayOf(r.id))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        var total = 0; var transcribed = 0; var deferred = 0
        val eligibleIds = mutableListOf<String>()
        val fingerprints = mutableMapOf<String, String>()
        readableDatabase.query("recordings", null, null, null, null, null, "created DESC").use { c ->
            fun s(name: String) = c.getString(c.getColumnIndexOrThrow(name)).orEmpty()
            fun l(name: String) = c.getLong(c.getColumnIndexOrThrow(name))
            while (c.moveToNext()) {
                val id = s("id")
                val full = Recording(id, s("title"), s("path"), l("size"), l("duration"), l("created"),
                    s("transcript"), s("transcript_json"), s("summary"), s("metadata"),
                    l("available") == 1L, s("source_id").ifBlank { id }, s("content_sha256"),
                    l("modified_at"), s("skip_reason"), s("transcript_source"), l("transcript_updated_at"))
                total++
                if (full.transcript.isNotBlank()) transcribed++
                if (full.skipReason.isNotEmpty()) deferred++
                if (full.available && full.skipReason.isEmpty()) eligibleIds += id
                fingerprints[id] = recordingFingerprint(full)
            }
        }
        return ScanOutcome(total, transcribed, deferred, eligibleIds, fingerprints)
    }

    /** Compute display states row-by-row and drop large transcript/JSON strings before returning to the UI. */
    @Synchronized internal fun loadHomeSnapshot(
        destination: String,
        obsidianDestination: String,
        resolveState: (Recording, SyncMark, String) -> String
    ): HomeSnapshot {
        val marks = marks(destination)
        val records = mutableListOf<Recording>()
        val states = linkedMapOf<String, String>()
        val transcriptLengths = mutableMapOf<String, Int>()
        val summaryIds = mutableSetOf<String>()
        val transcriptSources = mutableMapOf<String, String>()
        readableDatabase.query("recordings", null, null, null, null, null, "created DESC").use { c ->
            fun s(name: String) = c.getString(c.getColumnIndexOrThrow(name)).orEmpty()
            fun l(name: String) = c.getLong(c.getColumnIndexOrThrow(name))
            while (c.moveToNext()) {
                val id = s("id")
                val full = Recording(id, s("title"), s("path"), l("size"), l("duration"), l("created"),
                    s("transcript"), s("transcript_json"), s("summary"), s("metadata"),
                    l("available") == 1L, s("source_id").ifBlank { id }, s("content_sha256"),
                    l("modified_at"), s("skip_reason"), s("transcript_source"), l("transcript_updated_at"))
                val mark = marks[id] ?: SyncMark()
                states[id] = resolveState(full, mark, obsidianDestination)
                if (full.transcript.isNotBlank()) transcriptLengths[id] = full.transcript.length
                if (full.summary.isNotBlank()) summaryIds += id
                if (full.transcriptSource.isNotEmpty()) transcriptSources[id] = full.transcriptSource
                records += full.copy(transcript = "", transcriptJson = "", summary = "", metadata = "")
            }
        }
        return HomeSnapshot(records, marks, states, transcriptLengths, summaryIds, transcriptSources)
    }

    /** Return recording IDs that still need syncing without retaining full transcripts across the whole list. */
    @Synchronized internal fun pendingSyncIds(
        destination: String, obsidianDestination: String, textOnly: Boolean = false,
        rules: SyncRules = SyncRules(), onlyPending: Boolean = true
    ): List<String> {
        val marks = marks(destination)
        val pending = mutableListOf<String>()
        readableDatabase.query("recordings", null, "seen=1 AND available=1 AND (skip_reason IS NULL OR skip_reason='')",
            null, null, null, "created DESC").use { c ->
            fun s(name: String) = c.getString(c.getColumnIndexOrThrow(name)).orEmpty()
            fun l(name: String) = c.getLong(c.getColumnIndexOrThrow(name))
            while (c.moveToNext()) {
                val id = s("id")
                val full = Recording(id, s("title"), s("path"), l("size"), l("duration"), l("created"),
                    s("transcript"), s("transcript_json"), s("summary"), s("metadata"),
                    true, s("source_id").ifBlank { id }, s("content_sha256"), l("modified_at"), "",
                    s("transcript_source"), l("transcript_updated_at"))
                if ((!textOnly || full.hasText) && rules.rejection(full) == null &&
                    (!onlyPending || state(full, marks[id] ?: SyncMark(), obsidianDestination, textOnly) != "已同步")) pending += id
            }
        }
        return pending
    }

    @Synchronized fun recordings(): List<Recording> {
        return readRecordings(null, null)
    }
    @Synchronized fun recording(id: String): Recording? = readRecordings("id=? OR source_id=?", arrayOf(id, id)).firstOrNull()
    private fun readRecordings(selection: String?, args: Array<String>?): List<Recording> {
        val result = mutableListOf<Recording>()
        readableDatabase.query("recordings", null, selection, args, null, null, "created DESC").use { c ->
            fun s(name: String) = c.getString(c.getColumnIndexOrThrow(name)).orEmpty()
            fun l(name: String) = c.getLong(c.getColumnIndexOrThrow(name))
            while (c.moveToNext()) result += Recording(s("id"), s("title"), s("path"), l("size"),
                l("duration"), l("created"), s("transcript"), s("transcript_json"), s("summary"),
                s("metadata"), l("available") == 1L, s("source_id").ifBlank { s("id") },
                s("content_sha256"), l("modified_at"), s("skip_reason"),
                s("transcript_source"), l("transcript_updated_at"))
        }
        return result
    }

    @Synchronized fun mark(destination: String, id: String): SyncMark {
        readableDatabase.query("sync_marks", null, "destination=? AND id=?", arrayOf(destination, id),
            null, null, null).use { c ->
            if (!c.moveToFirst()) return SyncMark()
            fun s(name: String) = c.getString(c.getColumnIndexOrThrow(name)).orEmpty()
            return SyncMark(s("audio"), s("text"), s("summary"), s("metadata"),
                c.getLong(c.getColumnIndexOrThrow("time")), s("error"), s("remote_id"), s("obsidian"))
        }
    }

    @Synchronized fun marks(destination: String): Map<String, SyncMark> {
        val result = mutableMapOf<String, SyncMark>()
        readableDatabase.query("sync_marks", null, "destination=?", arrayOf(destination), null, null, null).use { c ->
            fun s(name: String) = c.getString(c.getColumnIndexOrThrow(name)).orEmpty()
            while (c.moveToNext()) result[s("id")] = SyncMark(s("audio"), s("text"), s("summary"),
                s("metadata"), c.getLong(c.getColumnIndexOrThrow("time")), s("error"), s("remote_id"), s("obsidian"))
        }
        return result
    }

    @Synchronized fun saveMark(destination: String, id: String, mark: SyncMark) {
        writableDatabase.insertWithOnConflict("sync_marks", null, ContentValues().apply {
            put("destination", destination); put("id", id); put("audio", mark.audio); put("text", mark.text)
            put("summary", mark.summary); put("metadata", mark.metadata); put("time", mark.time)
            put("error", mark.error); put("remote_id", mark.remoteId)
            put("obsidian", mark.obsidian)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun removeDestination(destination: String) {
        writableDatabase.delete("sync_marks", "destination=?", arrayOf(destination))
    }

    fun state(r: Recording, mark: SyncMark, obsidianDestination: String = "", textOnly: Boolean = false): String =
        SyncStatus.state(r, mark, obsidianDestination, textOnly)
}
