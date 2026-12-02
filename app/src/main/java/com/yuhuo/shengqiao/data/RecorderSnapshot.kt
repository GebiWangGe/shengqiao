package com.yuhuo.shengqiao.data

import android.os.ParcelFileDescriptor
import com.yuhuo.shengqiao.bridge.IRecorderBridge
import com.yuhuo.shengqiao.bridge.BridgeClient
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

data class LoadedSnapshot(val snapshot: Snapshot, val cached: Boolean)

internal data class SnapshotFile(val file: File?, val cached: Boolean, val temporary: Boolean) {
    fun commit(directory: File) {
        if (temporary && file != null && file.exists()) {
            android.system.Os.rename(file.path, File(directory, "source-snapshot.json").path)
        }
    }
    fun cleanup() {
        if (temporary) file?.delete()
    }
}

object RecorderSnapshot {
    /** Stream the backup JSON directly to disk so large exports never allocate an in-memory String. */
    @Synchronized internal fun exportToFile(bridge: IRecorderBridge, directory: File): SnapshotFile {
        val cached = File(directory, "source-snapshot.json")
        fun prior() = SnapshotFile(cached.takeIf { it.exists() }, cached = true, temporary = false)
        // Never start a system backup during recording/playback: it can stop Recorder.
        if (JSONObject(bridge.status()).optBoolean("recorderBusy")) return prior()
        val descriptor = try { bridge.exportMetadata() } catch (e: Exception) {
            // A recording may start between the status check and export's guard.
            if (BridgeClient.alive(bridge) && JSONObject(bridge.status()).optBoolean("recorderBusy")) return prior()
            throw e
        }
        val temporary = File(directory, "source-snapshot.partial")
        try {
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            }
            return SnapshotFile(temporary, cached = false, temporary = true)
        } catch (e: Throwable) {
            temporary.delete()
            throw e
        }
    }

    @Synchronized fun load(bridge: IRecorderBridge, previous: List<Recording>, directory: File): LoadedSnapshot {
        val exported = exportToFile(bridge, directory)
        try {
            val file = exported.file ?: return LoadedSnapshot(Snapshot(previous, 0, 0), true)
            val parsed = MetadataParser.parseFile(file, directory)
            exported.commit(directory)
            return LoadedSnapshot(parsed, exported.cached)
        } catch (e: Throwable) {
            exported.cleanup()
            throw e
        }
    }
}
