package com.yuhuo.shengqiao.sync

import com.yuhuo.shengqiao.data.Recording
import com.yuhuo.shengqiao.data.SyncMark

/** Deletes synced remote files (main DAV directory, Obsidian note/receipt, and remote index entry) without touching local phone audio. */
object RemoteDelete {
    private val idPattern = Regex("[a-f0-9]{40}|[a-f0-9]{64}")

    fun deleteRecording(
        r: Recording,
        mark: SyncMark,
        mainDav: WebDav,
        obsidianDav: WebDav,
        obsidianDestination: String,
        remoteIndex: RemoteSyncIndex = RemoteSyncIndex(deferWrites = false)
    ) {
        val directory = mark.remoteId.ifBlank { r.id }
        require(r.id.matches(idPattern) && directory.matches(idPattern)) { "录音标识格式无效，已停止远程删除" }

        if (mainDav.textOnly) {
            val obsidian = ObsidianSync(obsidianDav, obsidianDestination)
            obsidian.delete(r.id)
            if (directory != r.id) obsidian.delete(directory)
            return
        }

        val manifest = mainDav.readManifest(directory)
        if (manifest != null) {
            check(manifest.optString("recordingId", manifest.optString("sourceSha1")) in setOf(r.id, directory)) {
                "远程目录已属于另一条录音，已停止删除以避免误删"
            }
        }
        val journal = mainDav.readJson("$directory/.rename.json")
        if (journal != null) {
            check(journal.optString("directory") == directory) { "远程改名记录不匹配，已停止删除" }
        }

        val filesToDelete = linkedSetOf<String>()
        if (manifest != null) {
            val current = RemoteNames.current(manifest)
            for (key in listOf("audio", "transcriptText", "transcriptJson", "summary")) {
                val name = current.optString(key)
                if (name.isNotBlank()) filesToDelete += RemoteNames.basename(name)
            }
        }
        if (journal != null) {
            val moves = journal.optJSONArray("moves")
            if (moves != null) {
                for (i in 0 until moves.length()) {
                    val row = moves.optJSONObject(i) ?: continue
                    for (field in listOf("from", "to", "temporary")) {
                        val name = row.optString(field)
                        if (name.isNotBlank()) filesToDelete += RemoteNames.basename(name)
                    }
                }
            }
        }
        val expected = RemoteNames.files(r)
        for (key in listOf("audio", "transcriptText", "transcriptJson", "summary")) {
            val name = expected.optString(key)
            if (name.isNotBlank()) filesToDelete += RemoteNames.basename(name)
        }
        filesToDelete += "metadata.json"
        filesToDelete += ".rename.json"
        filesToDelete += "manifest.json"

        // Delete known files first for DAV servers that reject DELETE on non-empty collections.
        for (name in filesToDelete) mainDav.delete("$directory/$name")
        // Delete the directory collection itself (404 is treated as already removed).
        mainDav.delete("$directory/")

        val obsidian = ObsidianSync(obsidianDav, obsidianDestination)
        obsidian.delete(r.id)
        if (directory != r.id) obsidian.delete(directory)

        remoteIndex.remove(mainDav, r.id)
        if (directory != r.id) remoteIndex.remove(mainDav, directory)
    }
}
