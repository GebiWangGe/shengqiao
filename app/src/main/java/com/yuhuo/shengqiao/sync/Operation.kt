package com.yuhuo.shengqiao.sync

data class TaskState(val running: Boolean = false, val starting: Boolean = false,
    val message: String = "", val failed: Boolean = false, val currentId: String = "",
    val progress: Int = 0, val total: Int = 0, val bytes: Long = 0, val byteTotal: Long = 0) {
    val busy get() = running || starting
}
data class ItemResult(val message: String, val failed: Boolean, val time: Long = System.currentTimeMillis())

object Operation {
    @Volatile var scan = TaskState()
    @Volatile var sync = TaskState()
    @Volatile var transcribe = TaskState()
    @Volatile var last = TaskState()
    @Volatile var queuedIds = emptySet<String>()
    @Volatile var manualIds = emptySet<String>()
    @Volatile var results = emptyMap<String, ItemResult>()
    @Volatile var transcribeQueuedIds = emptySet<String>()
    @Volatile var transcribeResults = emptyMap<String, ItemResult>()
    @Volatile var currentWasSynced = false
    val running get() = scan.running || sync.running || transcribe.running
    val starting get() = scan.starting || sync.starting || transcribe.starting
    private val foreground get() = when {
        transcribe.busy -> transcribe
        sync.busy -> sync
        scan.busy -> scan
        else -> last
    }
    val failed get() = foreground.failed
    val message get() = listOfNotNull(
        scan.takeIf { it.busy }?.message,
        sync.takeIf { it.busy }?.message,
        transcribe.takeIf { it.busy }?.message
    ).joinToString("\n").ifEmpty { last.message }
    val currentId get() = sync.currentId
    val transcribeId get() = transcribe.currentId
    val action get() = when {
        sync.busy -> "sync"
        transcribe.busy -> "transcribe"
        else -> "scan"
    }
    val byteTotal get() = if (sync.busy) sync.byteTotal else transcribe.byteTotal
    val bytes get() = if (sync.busy) sync.bytes else transcribe.bytes
    fun prepare(action: String, id: String?) {
        when (action) {
            "scan" -> scan = scan.copy(starting = true, failed = false, message = "正在准备刷新录音…")
            "transcribe" -> {
                if (id != null) {
                    transcribeQueuedIds = transcribeQueuedIds + id
                    transcribeResults = transcribeResults - id
                }
                if (!transcribe.busy) {
                    transcribe = TaskState(starting = true, currentId = id.orEmpty(), message = "正在准备远程转写…")
                }
            }
            else -> {
                if (id != null) { manualIds = manualIds + id; queuedIds = queuedIds + id; results = results - id }
                if (!sync.busy) {
                    currentWasSynced = false
                    sync = TaskState(starting = true, message = if (id == null) "正在准备同步…" else "正在准备单条同步…")
                }
            }
        }
    }
}
