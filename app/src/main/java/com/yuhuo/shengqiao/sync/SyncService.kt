package com.yuhuo.shengqiao.sync

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.*
import com.yuhuo.shengqiao.BuildConfig
import com.yuhuo.shengqiao.MainActivity
import com.yuhuo.shengqiao.R
import com.yuhuo.shengqiao.bridge.BridgeClient
import com.yuhuo.shengqiao.bridge.IRecorderBridge
import com.yuhuo.shengqiao.data.*
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** In-process instrumentation substitution only; this service is not exported. */
internal object SyncDependencies {
    var bridge: IRecorderBridge? = null
    var database: String? = null
    var directory: File? = null
    fun bridge() = if (BuildConfig.DEBUG) bridge ?: BridgeClient.get() else BridgeClient.get()
    fun store(context: Context) = Store(context, if (BuildConfig.DEBUG) database ?: "shengqiao.db" else "shengqiao.db")
    fun directory(context: Context) = if (BuildConfig.DEBUG) directory ?: context.filesDir else context.filesDir
}

/** One scanner and one prioritised uploader. Only the uploader writes remote files. */
class SyncService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val scanner = Executors.newSingleThreadExecutor()
    private val uploader = Executors.newSingleThreadExecutor()
    private val transcriber = Executors.newSingleThreadExecutor()
    private val queue = UploadQueue()
    private val transcribeQueue = ArrayDeque<String>()
    private var activeTranscribeId: String? = null
    private var activeTranscribeCancel: AtomicBoolean? = null
    @Volatile private var activeTranscribeAbort: (() -> Unit)? = null
    private var transcribeStopped = false
    private var remoteIndex = RemoteSyncIndex(deferWrites = true)
    private var scanCancelled = AtomicBoolean(false)
    private lateinit var settings: Settings
    private lateinit var trace: WebDavTrace
    private var wakeLock: PowerManager.WakeLock? = null
    private var latestStartId = 0
    private var destroyed = false
    private var lastNotify = 0L
    private var batchWaiting = false
    private var batchIndexing = false
    private var batchIndexCancelled = AtomicBoolean(false)
    @Volatile private var batchIndexAbort: (() -> Unit)? = null
    private var pendingBatchIndexIds: List<String>? = null
    private var batchIds: Set<String>? = null
    private val batchHitIds = mutableSetOf<String>()
    private var skipped = 0
    private var preparationError = ""
    private var syncStopped = false
    private var preparedDestination = ""
    private var indexFlushStarted = false
    private var indexFlushAttempted = false
    private var indexFlushCancel = AtomicBoolean(false)
    @Volatile private var indexFlushAbort: (() -> Unit)? = null
    private var indexWarning = ""
    private val outcomes = linkedMapOf<String, Outcome>()
    private val requestedDuringScan = mutableSetOf<String>()
    private val uploadedVersions = mutableMapOf<String, String>()
    private val refreshedVersions = mutableMapOf<String, String>()
    private data class Outcome(val success: Boolean, val missing: Boolean = false, val message: String = "",
                               val version: String = "", val stale: Boolean = false)

    override fun onBind(intent: Intent?) = null
    override fun onCreate() {
        super.onCreate()
        settings = Settings(this); trace = WebDavTrace(this, "task-diagnostic.log")
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("sync", "同步进度", NotificationManager.IMPORTANCE_LOW))
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AutoSync.cancelForManual()
        latestStartId = startId
        startForeground(1, notification())
        if (wakeLock == null) wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "shengqiao:sync").apply { acquire(60 * 60 * 1000L) }
        settings.info("operationInProgress", "true")
        when (intent?.action) {
            "stop-scan" -> { scanCancelled.set(true); scanState(Operation.scan.copy(message = "正在停止刷新…")) }
            "stop-sync" -> stopUploads()
            "stop-transcribe" -> stopTranscribes()
            "stop" -> { scanCancelled.set(true); stopUploads(); stopTranscribes() }
            "transcribe" -> {
                val id = intent.getStringExtra("id")
                if (!id.isNullOrBlank()) {
                    transcribeStopped = false
                    Operation.transcribeResults = Operation.transcribeResults - id
                    if (activeTranscribeId != id && id !in transcribeQueue) transcribeQueue.addLast(id)
                    settings.info("transcribeInProgress", "true")
                    if (!Operation.transcribe.running) {
                        transcribeState(TaskState(running = true, starting = false,
                            currentId = activeTranscribeId ?: id, message = "正在准备远程转写…"))
                    }
                    trace.append("[转写] 已加入后台转写队列：$id")
                    pumpTranscribe()
                }
            }
            "sync" -> {
                val id = intent.getStringExtra("id")
                if (syncStopped || !Operation.sync.running) {
                    outcomes.clear(); preparationError = ""; skipped = 0; syncStopped = false
                    batchHitIds.clear()
                    remoteIndex = RemoteSyncIndex(deferWrites = true)
                    preparedDestination = ""; indexFlushStarted = false; indexFlushAttempted = false; indexWarning = ""
                    batchIndexing = false; batchIndexCancelled = AtomicBoolean(false); pendingBatchIndexIds = null
                }
                if (id == null) {
                    if (!batchWaiting && batchIds == null) {
                        batchWaiting = true
                        syncState(Operation.sync.copy(running = true, starting = false, message = "正在刷新本地录音和转写清单；单条同步可优先执行"))
                        requestScan()
                    }
                } else {
                    if (Operation.scan.busy) requestedDuringScan.add(id)
                    Operation.results = Operation.results - id
                    queue.single(id)
                    trace.append("[单条] 已接受优先请求；不执行全量扫描")
                    syncState(Operation.sync.copy(running = true, starting = false))
                    pump()
                }
            }
            else -> requestScan()
        }
        publishQueue(); changed(); stopIfIdle()
        return START_NOT_STICKY
    }

    private fun requestScan() {
        if (Operation.scan.running) return
        scanCancelled = AtomicBoolean(false)
        val token = scanCancelled
        scanState(TaskState(running = true, message = "正在准备刷新录音…"))
        trace.append("[刷新] 开始独立扫描")
        scanner.execute {
            var outcome: ScanOutcome? = null
            var error: Exception? = null
            try {
                val directory = SyncDependencies.directory(this)
                SyncDependencies.store(this).use { store ->
                    post { scanState(Operation.scan.copy(message = "正在导出本机录音与转写…")) }
                    val bridge = SyncDependencies.bridge()
                    val previousHeaders = store.scannerPriors()
                    val exported = RecorderSnapshot.exportToFile(bridge, directory)
                    try {
                        val file = exported.file
                        val orphanSentences: Int
                        if (file != null) {
                            MetadataParser.stage(file, directory, token).use { staged ->
                                val verified = if (settings.load().textOnly) staged.headers else RecordingScanner.verify(staged.headers, previousHeaders, bridge, token, exported.cached) { index, total ->
                                    post { scanState(Operation.scan.copy(message = "刷新本地录音状态 $index/$total")) }
                                }
                                if (token.get()) throw InterruptedIOException("刷新已停止")
                                check(BridgeClient.alive(bridge)) { "读取服务已断开，保留上次本地列表" }
                                outcome = store.replaceSnapshotStreaming(staged, verified)
                                orphanSentences = staged.orphanSentences
                            }
                            exported.commit(directory)
                        } else {
                            val activeHeaders = store.recordingHeaders()
                            val verified = if (settings.load().textOnly) activeHeaders else RecordingScanner.verify(activeHeaders, activeHeaders, bridge, token, true) { index, total ->
                                post { scanState(Operation.scan.copy(message = "刷新本地录音状态 $index/$total")) }
                            }
                            if (token.get()) throw InterruptedIOException("刷新已停止")
                            check(BridgeClient.alive(bridge)) { "读取服务已断开，保留上次本地列表" }
                            outcome = store.updateVerifiedHeaders(verified)
                            orphanSentences = 0
                        }
                        val summary = outcome!!
                        settings.info("lastScan", System.currentTimeMillis().toString())
                        settings.info("scanNote", "${summary.totalCount} 条录音 · ${summary.transcribedCount} 条有转写" +
                            (if (summary.deferredCount > 0) " · ${summary.deferredCount} 条暂缓" else "") +
                            (if (exported.cached) " · 使用上次清单，新录音 / 新转写待录制结束后刷新" else "") +
                            (if (orphanSentences > 0) " · $orphanSentences 条转写片段待配对" else ""))
                    } catch (e: Throwable) {
                        exported.cleanup()
                        throw e
                    }
                    val selected = settings.load()
                    outcome = outcome!!.copy(eligibleIds = store.pendingSyncIds(
                        selected.destination, selected.obsidianDestination, selected.textOnly,
                        selected.rules, onlyPending = false))
                }
            } catch (e: Exception) { error = e }
            post {
                val cancelled = token.get()
                val state = TaskState(message = if (cancelled) "刷新已停止" else error?.let { "刷新失败：${message(it)}" }
                    ?: "已刷新 · ${settings.getInfo("scanNote")}", failed = error != null && !cancelled)
                scanState(state); complete("scan", state); trace.append("[刷新] ${state.message}")
                if (batchWaiting) {
                    batchWaiting = false
                    if (outcome != null && !cancelled && error == null) {
                        val eligible = outcome!!.eligibleIds
                        skipped = outcome!!.totalCount - eligible.size; batchIds = eligible.toSet()
                        if (eligible.isEmpty()) queue.batch(emptyList()) else pendingBatchIndexIds = eligible
                    } else preparationError = if (cancelled) "刷新已停止，批量同步未开始" else "批量同步未开始：${message(error ?: IllegalStateException("刷新失败"))}"
                }
                // Include content arriving after a manual upload began during this scan.
                val fresh = outcome?.fingerprints.orEmpty()
                requestedDuringScan.forEach { id ->
                    val prior = uploadedVersions[id]
                    val current = fresh[id]
                    if (queue.active?.id == id && current != null) refreshedVersions[id] = current
                    if (prior != null && current != null && current != prior && queue.active?.id != id && id !in queue.pendingIds)
                        queue.single(id)
                }
                requestedDuringScan.clear()
                if (queue.busy) syncState(Operation.sync.copy(running = true, starting = false))
                publishQueue(); pump(); changed(); stopIfIdle()
            }
        }
    }

    /** Load the remote index once, repair local receipts for hits, and queue only actual deltas. */
    private fun startBatchIndexFilter(ids: List<String>) {
        batchIndexing = true
        batchIndexCancelled = AtomicBoolean(false)
        val token = batchIndexCancelled
        syncState(Operation.sync.copy(running = true, starting = false, currentId = "", message = "正在比较远程增量索引…"))
        uploader.execute {
            val needed = mutableListOf<String>()
            val hits = mutableListOf<Pair<String, Outcome>>()
            var absentEntries = 0
            var changedEntries = 0
            val mismatchReasons = linkedMapOf<String, Int>()
            var changedFiles = 0
            var failure: Exception? = null
            try {
                val config = settings.load()
                check(config.configured) { "请先配置 WebDAV / NAS" }
                val network = getSystemService(ConnectivityManager::class.java)
                val capabilities = network.getNetworkCapabilities(network.activeNetwork)
                check(capabilities != null) { "网络未连接，已保留本地数据" }
                check(!config.wifiOnly || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    "已启用仅 Wi-Fi 同步，请连接 Wi-Fi 后重试"
                }
                val dav = WebDav(config, token)
                batchIndexAbort = { dav.abort() }
                TransferGate.manual {
                    if (config.textOnly) {
                        needed += ids
                        return@manual
                    }
                    // The first lookup fetches the complete index; subsequent lookups are in-memory.
                    NetworkRetry.run(token, onRetry = { attempt, e ->
                        trace.append("[索引重试] ${e.javaClass.simpleName}；第 ${attempt + 1} 次尝试")
                    }) { remoteIndex.entry(dav, ids.first()) }
                    val bridge = SyncDependencies.bridge()
                    SyncDependencies.store(this).use { store ->
                        for (id in ids) {
                            if (token.get()) throw InterruptedIOException("同步已停止")
                            val r = store.recording(id)
                            if (r == null) { needed += id; continue }
                            val mark = store.mark(config.destination, r.id)
                            val directory = mark.remoteId.ifBlank { r.id }
                            val entry = remoteIndex.entry(dav, r.id)
                            if (entry == null) {
                                absentEntries++
                                needed += r.id
                            } else {
                                val reason = remoteIndex.mismatchReason(entry, r, directory, r.size, r.modifiedAt,
                                    r.contentSha256, config.obsidianDestination)
                                if (reason == null) {
                                    val unchanged = runCatching { bridge.fileInfo(r.path).contentEquals(longArrayOf(r.size, r.modifiedAt)) }
                                        .getOrDefault(false)
                                    if (!unchanged) {
                                        changedFiles++
                                        needed += r.id
                                        continue
                                    }
                                    val completed = remoteIndex.completedMark(entry, r, mark, directory, config.obsidianDestination)
                                    store.saveMark(config.destination, r.id, completed)
                                    hits += r.id to Outcome(true, r.transcript.isBlank(), version = recordingFingerprint(r))
                                } else {
                                    changedEntries++
                                    mismatchReasons[reason] = (mismatchReasons[reason] ?: 0) + 1
                                    needed += r.id
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) { failure = e }
            post {
                batchIndexing = false
                batchIndexAbort = null
                if (!syncStopped && !token.get()) {
                    batchHitIds.clear()
                    hits.forEach { (id, outcome) ->
                        outcomes[id] = outcome
                        batchHitIds += id
                        Operation.results = Operation.results - id
                    }
                    if (failure != null) {
                        preparationError = "远程增量索引检查失败：${message(failure!!)}"
                        trace.append("[索引] 批量对比失败：${message(failure!!)}")
                    } else {
                        queue.batch(needed.distinct())
                        val reasonDetail = if (mismatchReasons.isEmpty()) "" else "（" +
                            mismatchReasons.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key}:${it.value}" } + "）"
                        trace.append("[索引] 命中 ${hits.size} 条；缺少索引 ${absentEntries} 条；本地内容或远程收据不同 ${changedEntries} 条$reasonDetail；文件状态变化 ${changedFiles} 条；${needed.size} 条进入增量同步")
                    }
                }
                publishQueue(); changed(); pump(); stopIfIdle()
            }
        }
    }

    private fun pump() {
        if (queue.active != null) { publishQueue(); return }
        val ticket = queue.take()
        if (ticket == null) {
            val batchRecordIds = pendingBatchIndexIds
            if (batchRecordIds != null) {
                pendingBatchIndexIds = null
                startBatchIndexFilter(batchRecordIds)
            } else finishUploads()
            return
        }
        indexFlushAttempted = false
        Operation.currentWasSynced = false
        syncState(TaskState(running = true, currentId = ticket.id, message = if (ticket.manual) "优先同步 · 正在读取此条录音…" else "批量同步 · 正在读取录音…"))
        publishQueue()
        uploader.execute {
            var result = Outcome(false, message = "同步未完成，请重试")
            var mark = SyncMark()
            var config: DavConfig? = null
            var recordingId = ""
            var recordingTitle = ""
            var recordingVersion = ""
            var stage = "准备同步"
            var networkFailure = ""
            try { SyncDependencies.store(this).use { store ->
                try {
                    if (ticket.cancelled.get()) throw InterruptedIOException()
                    config = settings.load()
                    check(config!!.configured) { "请先配置 WebDAV / NAS" }
                    val r = store.recording(ticket.id) ?: error("此条录音已不在本地清单，请刷新后重试")
                    recordingId = r.id; recordingTitle = r.title; recordingVersion = recordingFingerprint(r)
                    config!!.rules.rejection(r, manual = ticket.manual)?.let { error(it) }
                    check(r.available && r.skipReason.isEmpty()) { r.skipReason.ifEmpty { "源录音暂不可用，请刷新后重试" } }
                    val network = getSystemService(ConnectivityManager::class.java)
                    val capabilities = network.getNetworkCapabilities(network.activeNetwork)
                    check(capabilities != null) { "网络未连接，已保留本地数据" }
                    check(!config!!.wifiOnly || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) { "已启用仅 Wi-Fi 同步，请连接 Wi-Fi 后重试" }
                    val bridge = SyncDependencies.bridge()
                    TransferGate.manual {
                        NetworkRetry.run(ticket.cancelled, onRetry = { attempt, e ->
                            trace.append("[重试] ${r.title.take(80)}；阶段：$stage；${e.javaClass.simpleName}" +
                                (if (networkFailure.isNotEmpty()) "；$networkFailure" else "") +
                                "；第 ${attempt + 1} 次尝试")
                            progress(ticket, "连接中断，正在重试…", 0, 0)
                        }) {
                            networkFailure = ""
                            val diagnostic: (String) -> Unit = { detail ->
                                if (detail.startsWith("请求失败：") && networkFailure.isEmpty()) networkFailure = detail
                            }
                            val client = WebDav(config!!, ticket.cancelled, diagnostic)
                            val notes = WebDav(config!!.obsidianConfig, ticket.cancelled, diagnostic)
                            ticket.abort = { client.abort(); notes.abort() }
                            mark = store.mark(config!!.destination, r.id)
                            Operation.currentWasSynced = store.state(r, mark, config!!.obsidianDestination, config!!.textOnly) == "已同步"
                            val destinationKey = "${config!!.destination}\n${config!!.obsidianDestination}"
                            val ensurePrepared = {
                                if (preparedDestination != destinationKey) {
                                    stage = "检查主同步目录"; progress(ticket, "连接 WebDAV…", 0, 0); client.prepare()
                                    stage = "检查 Obsidian 目录"; notes.prepare()
                                    preparedDestination = destinationKey
                                }
                            }
                            SyncEngine(bridge, client, ticket.cancelled, ObsidianSync(notes, config!!.obsidianDestination)) { step, done, total ->
                                stage = step
                                progress(ticket, step, done, total)
                            }.upload(r, mark, remoteIndex, ensurePrepared) { receipt ->
                                mark = receipt; store.saveMark(config!!.destination, r.id, receipt)
                            }
                        }
                    }
                    val latestVersion = if (ticket.manual) store.recording(r.id)?.let(::recordingFingerprint) else null
                    result = Outcome(true, r.transcript.isBlank(), version = recordingVersion,
                        stale = ticket.manual && latestVersion != null && latestVersion != recordingVersion)
                } catch (e: Exception) {
                    if (!ticket.cancelled.get()) {
                        trace.append("[失败] ${recordingTitle.take(80)}；阶段：$stage；${e.javaClass.simpleName}" +
                            if (networkFailure.isNotEmpty()) "；$networkFailure" else "")
                    }
                    if (!ticket.cancelled.get() && recordingId.isNotEmpty() && config != null) {
                        mark = store.mark(config!!.destination, recordingId)
                        store.saveMark(config!!.destination, recordingId, mark.copy(error = message(e)))
                    }
                    result = Outcome(false, message = message(e), version = recordingVersion)
                }
            } } catch (e: Exception) { result = Outcome(false, message = message(e), version = recordingVersion) }
            post {
                ticket.abort = null
                val preempted = ticket.preempted; val cancelled = ticket.cancelled.get()
                queue.finish(ticket)
                val refreshed = refreshedVersions.remove(ticket.id)
                if (!cancelled) {
                    if (result.version.isNotEmpty()) uploadedVersions[ticket.id] = result.version
                    if (result.stale || ticket.manual && refreshed != null && refreshed != result.version) {
                        queue.single(ticket.id); trace.append("[单条] 来源内容已更新，继续补同步最新版本")
                    } else {
                        batchHitIds.remove(ticket.id)
                        outcomes[ticket.id] = result
                        val text = if (result.success) "单条同步完成" + if (result.missing) " · 缺少转写，后续可补同步" else " · 音频与转写已核对"
                            else "同步失败：${result.message}"
                        Operation.results = Operation.results + (ticket.id to ItemResult(text, !result.success))
                        trace.append("[${if (ticket.manual) "单条" else "批量"}] ${if (result.success) "此条已完成" else result.message}")
                    }
                } else trace.append(if (preempted) "[调度] 暂停当前批量文件，先执行单条；批量稍后整份重试" else "[同步] 当前上传已停止")
                publishQueue(); changed(); pump(); stopIfIdle()
            }
        }
    }
    private fun progress(ticket: UploadQueue.Ticket, step: String, done: Long, total: Long) = post {
        if (queue.active !== ticket || ticket.cancelled.get()) return@post
        syncState(TaskState(running = true, currentId = ticket.id, bytes = done, byteTotal = total,
            message = "${if (ticket.manual) "单条优先同步" else "批量同步"} · $step"))
    }
    private fun finishUploads() {
        if (batchWaiting || batchIndexing || queue.busy || !Operation.sync.busy) return
        if (remoteIndex.hasPendingChanges() && !indexFlushAttempted) {
            if (indexFlushStarted) return
            indexFlushStarted = true; indexFlushAttempted = true
            val stoppedNow = syncStopped
            syncState(Operation.sync.copy(currentId = "", message = "正在保存远程增量索引…"))
            val index = remoteIndex
            val flushToken = AtomicBoolean(false)
            indexFlushCancel = flushToken
            uploader.execute {
                val failure = runCatching {
                    val config = settings.load()
                    check(config.configured) { "请先配置 WebDAV / NAS" }
                    val runFlush = {
                        val dav = WebDav(config, flushToken)
                        indexFlushAbort = { dav.abort() }
                        index.flush(dav)
                    }
                    if (stoppedNow) {
                        runFlush()
                    } else {
                        TransferGate.manual {
                            NetworkRetry.run(flushToken, onRetry = { attempt, e ->
                                trace.append("[索引重试] ${e.javaClass.simpleName}；第 ${attempt + 1} 次尝试")
                            }) { runFlush() }
                        }
                    }
                }.exceptionOrNull()
                post {
                    indexFlushAbort = null
                    if (index !== remoteIndex) return@post
                    indexFlushStarted = false
                    if (failure == null) {
                        indexWarning = ""
                        trace.append("[索引] 已保存远程增量索引")
                    } else if (!stoppedNow) {
                        indexWarning = "远程索引缓存未更新，下次同步会重新核对"
                        trace.append("[索引] 更新失败：${failure.message?.take(160) ?: failure.javaClass.simpleName}")
                    } else {
                        trace.append("[索引] 停止后保存失败：${failure.message?.take(160) ?: failure.javaClass.simpleName}")
                    }
                    finishUploads()
                    stopIfIdle()
                }
            }
            return
        }
        val selected = batchIds?.let { ids -> outcomes.filterKeys { it in ids } } ?: outcomes
        val ok = selected.values.count { it.success }; val missing = selected.values.count { it.success && it.missing }
        val failures = selected.values.count { !it.success }
        val hitOk = selected.count { (id, outcome) -> outcome.success && id in batchHitIds }
        val syncedNow = selected.count { (id, outcome) -> outcome.success && id !in batchHitIds }
        val message = when {
            syncStopped -> "同步已停止，已完成的文件会保留"
            preparationError.isNotEmpty() -> preparationError
            batchIds != null -> formatBatchSummary(ok, syncedNow, hitOk, skipped, failures)
            failures > 0 -> "单条同步失败：${selected.values.first { !it.success }.message}"
            else -> "单条同步完成 · $ok 条已同步" + if (missing > 0) " · $missing 条缺少转写" else ""
        }
        val state = TaskState(failed = failures > 0 || preparationError.isNotEmpty() && !syncStopped && !preparationError.startsWith("刷新已停止"),
            message = message + if (indexWarning.isNotEmpty()) " · $indexWarning" else "")
        batchIds = null; syncState(state); complete("sync", state)
    }
    private fun pumpTranscribe() {
        if (activeTranscribeId != null) { publishQueue(); return }
        val id = transcribeQueue.removeFirstOrNull()
        if (id == null) {
            finishTranscribes()
            return
        }
        val token = AtomicBoolean(false)
        activeTranscribeId = id
        activeTranscribeCancel = token
        transcribeState(TaskState(running = true, currentId = id, message = "远程转写 · 正在准备音频…"))
        publishQueue()
        transcriber.execute {
            var recordingId = id
            var recordingTitle = ""
            var providerName = ""
            var failure: Exception? = null
            var workDir: File? = null
            try {
                if (token.get()) throw InterruptedIOException("远程转写已停止")
                val config = settings.loadTranscription()
                check(config.configured) { "请先在设置中配置远程转写 API" }
                providerName = config.provider.shortName
                val network = getSystemService(ConnectivityManager::class.java)
                val capabilities = network.getNetworkCapabilities(network.activeNetwork)
                check(capabilities != null) { "网络未连接，请联网后重试" }
                val r = SyncDependencies.store(this).use { it.recording(id) }
                    ?: error("此条录音已不在本地清单，请刷新后重试")
                recordingId = r.id
                recordingTitle = r.title
                check(r.available && r.skipReason.isEmpty()) { r.skipReason.ifEmpty { "源音频暂不可用，无法发起远程转写" } }

                val dashScopeClient = if (config.provider == TranscriptionProvider.DASHSCOPE) DashScopeTranscriber(config, token) else null
                val remoteClient = if (dashScopeClient == null) RemoteTranscriber(config, token) else null
                val modelStore = SpeakerModelStore(this)
                activeTranscribeAbort = {
                    dashScopeClient?.abort()
                    remoteClient?.abort()
                    modelStore.abort()
                }

                val bridge = SyncDependencies.bridge()
                val before = bridge.fileInfo(r.path)
                check(before[0] > 0) { "源音频不存在或为空，请刷新录音列表" }

                val dir = File(cacheDir, "transcribe-work-${UUID.randomUUID()}").apply { mkdirs() }
                workDir = dir
                val ext = r.extension.ifBlank { "mp3" }
                val sourceFile = File(dir, "source.$ext")
                transcribeProgress(id, token, "$providerName · 正在读取音频", 0, before[0])
                ParcelFileDescriptor.AutoCloseInputStream(bridge.openAudio(r.path)).use { input ->
                    BufferedOutputStream(FileOutputStream(sourceFile), 64 * 1024).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (token.get()) throw InterruptedIOException("远程转写已停止")
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                        }
                    }
                }
                if (token.get()) throw InterruptedIOException("远程转写已停止")
                val result = if (dashScopeClient != null) {
                    dashScopeClient.transcribeFile(sourceFile, ext, r.sourceId) { step, done, total ->
                        transcribeProgress(id, token, step, done, total)
                    }
                } else {
                    transcribeProgress(id, token, "$providerName · 正在检查音频分段…", 0, 0)
                    val overlapSec = if (config.provider.supportsVerbose) 10L else 0L
                    val chunks = AudioSegmenter.prepare(
                        sourceFile = sourceFile,
                        extension = ext,
                        durationSeconds = r.duration,
                        maxDurationSeconds = config.provider.maxDurationSeconds,
                        maxBytes = config.provider.maxBytes,
                        workDir = dir,
                        cancelled = token,
                        overlapSeconds = overlapSec
                    )
                    val useProxy = settings.getInfo("updateProxy", "true") == "true"
                    // Ensure offline CAM++ model is ready before spending MiniMax quota on multi-chunk diarized audio.
                    var readyModel: File? = null
                    if (chunks.size > 1 && config.provider == TranscriptionProvider.MINIMAX) {
                        readyModel = modelStore.ensureReady(useProxy, token) { done, total ->
                            transcribeProgress(id, token, "$providerName · 首次下载离线声纹对齐模型", done, total)
                        }
                    }
                    if (chunks.size > 1) {
                        trace.append("[转写] ${r.title.take(60)} 将分 ${chunks.size} 段上传（$providerName，重叠 ${overlapSec}s）")
                    }
                    remoteClient!!.transcribeChunks(
                        chunks = chunks,
                        sourceSha1 = r.sourceId,
                        alignChunks = { chunkTranscripts ->
                            val hasSpeakers = chunkTranscripts.any { c -> c.segments.any { it.speaker.isNotBlank() } }
                            if (!hasSpeakers) {
                                SpeakerAligner.alignAndMerge(chunkTranscripts, { FloatArray(0) }, embedder = null)
                            } else {
                                val modelFile = readyModel ?: modelStore.ensureReady(useProxy, token) { done, total ->
                                    transcribeProgress(id, token, "$providerName · 首次下载离线声纹对齐模型", done, total)
                                }
                                OnnxSpeakerEmbedder(modelFile).use { embedder ->
                                    SpeakerAligner.alignAndMerge(
                                        chunks = chunkTranscripts,
                                        decodeRanges = { ranges -> AudioPcmDecoder.decodeRanges(sourceFile, ext, ranges) },
                                        embedder = embedder
                                    ).also {
                                        trace.append("[转写] 已完成 ${chunks.size} 段 CAM++ 声纹全局对齐")
                                    }
                                }
                            }
                        }
                    ) { step, done, total ->
                        transcribeProgress(id, token, step, done, total)
                    }
                }
                if (token.get()) throw InterruptedIOException("远程转写已停止")
                val saved = SyncDependencies.store(this).use { store ->
                    store.saveRemoteTranscript(r.id, result.transcript, result.transcriptJson, result.sourceTag)
                }
                check(saved != null) { "录音记录已不存在，未保存转写结果" }
                settings.info("lastTranscriptUpdate", System.currentTimeMillis().toString())
            } catch (e: Exception) {
                failure = e
            } finally {
                workDir?.deleteRecursively()
            }
            post {
                activeTranscribeAbort = null
                val cancelled = token.get() || transcribeStopped
                if (activeTranscribeId == id) {
                    activeTranscribeId = null
                    activeTranscribeCancel = null
                }
                if (cancelled) {
                    Operation.transcribeResults = Operation.transcribeResults +
                        (recordingId to ItemResult("远程转写已停止，原有记录未改动", false))
                    trace.append("[转写] 已停止：${recordingTitle.ifBlank { recordingId }.take(60)}")
                } else if (failure != null) {
                    val reason = message(failure!!)
                    Operation.transcribeResults = Operation.transcribeResults +
                        (recordingId to ItemResult("远程转写失败：$reason", true))
                    trace.append("[转写失败] ${recordingTitle.ifBlank { recordingId }.take(60)}；$reason")
                } else {
                    val davConfigured = runCatching { settings.load().configured }.getOrDefault(false)
                    val msg = if (davConfigured) "远程转写完成（$providerName）· 已自动反写同步" else "远程转写完成（$providerName）"
                    Operation.transcribeResults = Operation.transcribeResults + (recordingId to ItemResult(msg, false))
                    trace.append("[转写完成] ${recordingTitle.ifBlank { recordingId }.take(60)}（$providerName）")
                    if (davConfigured) enqueueAutoSyncAfterTranscribe(recordingId)
                }
                if (transcribeQueue.isEmpty()) {
                    finishTranscribes(lastError = if (!cancelled) failure else null, lastProvider = providerName)
                } else {
                    publishQueue(); changed(); pumpTranscribe(); stopIfIdle()
                }
            }
        }
    }

    private fun enqueueAutoSyncAfterTranscribe(id: String) {
        if (syncStopped || !Operation.sync.running) {
            outcomes.clear(); preparationError = ""; skipped = 0; syncStopped = false
            batchHitIds.clear()
            remoteIndex = RemoteSyncIndex(deferWrites = true)
            preparedDestination = ""; indexFlushStarted = false; indexFlushAttempted = false; indexWarning = ""
            batchIndexing = false; batchIndexCancelled = AtomicBoolean(false); pendingBatchIndexIds = null
        }
        Operation.results = Operation.results - id
        queue.single(id)
        trace.append("[转写→同步] 已自动加入单条反写同步")
        syncState(Operation.sync.copy(running = true, starting = false))
        pump()
    }

    private fun transcribeProgress(id: String, token: AtomicBoolean, step: String, done: Long, total: Long) = post {
        if (activeTranscribeId != id || token.get()) return@post
        transcribeState(TaskState(running = true, currentId = id, bytes = done, byteTotal = total,
            message = "远程转写 · $step"))
    }

    private fun finishTranscribes(lastError: Exception? = null, lastProvider: String = "") {
        if (activeTranscribeId != null || transcribeQueue.isNotEmpty() || !Operation.transcribe.busy) return
        settings.info("transcribeInProgress", "false")
        val state = when {
            transcribeStopped -> TaskState(message = "远程转写已停止，原有记录未改动")
            lastError != null -> TaskState(failed = true, message = "远程转写失败：${message(lastError)}")
            else -> TaskState(message = if (lastProvider.isNotEmpty()) "远程转写完成（$lastProvider）" else "远程转写完成")
        }
        transcribeStopped = false
        transcribeState(state)
        complete("transcribe", state)
        publishQueue(); changed(); stopIfIdle()
    }

    private fun stopTranscribes() {
        transcribeStopped = true
        transcribeQueue.clear()
        activeTranscribeCancel?.set(true)
        activeTranscribeAbort?.invoke()
        activeTranscribeAbort = null
        Operation.transcribeQueuedIds = emptySet()
        if (activeTranscribeId == null) {
            finishTranscribes()
        } else {
            transcribeState(Operation.transcribe.copy(message = "正在停止远程转写…"))
        }
    }

    private fun stopUploads() {
        batchWaiting = false; batchIds = null; syncStopped = true
        batchIndexCancelled.set(true); batchIndexAbort?.invoke(); batchIndexAbort = null
        pendingBatchIndexIds = null
        requestedDuringScan.clear(); refreshedVersions.clear()
        queue.stopAll(); Operation.queuedIds = emptySet(); Operation.manualIds = emptySet()
        syncState(Operation.sync.copy(message = "正在停止同步…")); pump()
    }
    private fun scanState(state: TaskState) { Operation.scan = state; update() }
    private fun syncState(state: TaskState) {
        if (!state.running || state.currentId != Operation.currentId) Operation.currentWasSynced = false
        Operation.sync = state
        update()
    }
    private fun transcribeState(state: TaskState) { Operation.transcribe = state; update() }
    private fun publishQueue() {
        Operation.queuedIds = queue.pendingIds
        Operation.manualIds = queue.manualIds
        Operation.transcribeQueuedIds = transcribeQueue.toSet()
    }
    private fun complete(action: String, state: TaskState) {
        Operation.last = state
        settings.info("lastOperation", state.message); settings.info("lastOperationFailed", state.failed.toString())
        settings.info("lastOperationAction", action); settings.info("lastCompletion", System.currentTimeMillis().toString())
    }
    private fun update() {
        val now = System.currentTimeMillis()
        if (now - lastNotify > 300) { lastNotify = now; getSystemService(NotificationManager::class.java).notify(1, notification()); changed() }
    }
    private fun changed() = sendBroadcast(Intent("com.yuhuo.shengqiao.CHANGED").setPackage(packageName))
    private fun post(block: () -> Unit) { main.post { if (!destroyed) block() } }
    private fun stopIfIdle() {
        if (Operation.scan.busy || Operation.sync.busy || Operation.transcribe.busy ||
            queue.busy || activeTranscribeId != null || transcribeQueue.isNotEmpty() ||
            batchWaiting || batchIndexing || pendingBatchIndexIds != null) return
        settings.info("operationInProgress", "false")
        if (stopSelfResult(latestStartId)) {
            stopForeground(STOP_FOREGROUND_REMOVE); wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        }
    }
    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, "sync").setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("声桥 · 录音任务").setContentText(Operation.message.lineSequence().firstOrNull() ?: "正在准备…")
            .setStyle(Notification.BigTextStyle().bigText(Operation.message)).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
        listOf("scan" to "停止刷新", "sync" to "停止同步", "transcribe" to "停止转写").forEachIndexed { index, (action, label) ->
            val busy = when (action) {
                "scan" -> Operation.scan.busy
                "sync" -> Operation.sync.busy
                else -> Operation.transcribe.busy
            }
            if (busy) builder.addAction(Notification.Action.Builder(null, label,
                PendingIntent.getService(this, index + 1, Intent(this, SyncService::class.java).setAction("stop-$action"), PendingIntent.FLAG_IMMUTABLE)).build())
        }
        return builder.build()
    }
    private fun message(e: Exception): String = when (e) {
        is javax.net.ssl.SSLException -> "HTTPS 证书验证失败，请检查服务器证书与地址"
        is java.net.UnknownHostException -> "无法解析服务器域名，请检查地址与网络"
        is java.net.SocketTimeoutException -> "服务器连接超时，可重试继续"
        else -> e.message?.take(200) ?: "操作失败，请重试"
    }
    override fun onTimeout(startId: Int, fgsType: Int) {
        scanCancelled.set(true); stopUploads()
        // Leave transcribeInProgress intact on OS timeout so next launch informs the user.
        transcribeQueue.clear(); activeTranscribeCancel?.set(true); activeTranscribeAbort?.invoke()
        stopSelf()
    }
    override fun onDestroy() {
        destroyed = true; scanCancelled.set(true); batchIndexCancelled.set(true); batchIndexAbort?.invoke()
        indexFlushCancel.set(true); indexFlushAbort?.invoke(); indexFlushAbort = null
        pendingBatchIndexIds = null
        activeTranscribeCancel?.set(true); activeTranscribeAbort?.invoke(); activeTranscribeAbort = null
        transcribeQueue.clear(); activeTranscribeId = null
        queue.stopAll(); scanner.shutdownNow(); uploader.shutdownNow(); transcriber.shutdownNow()
        Operation.scan = Operation.scan.copy(running = false, starting = false)
        Operation.sync = Operation.sync.copy(running = false, starting = false, currentId = "")
        Operation.transcribe = Operation.transcribe.copy(running = false, starting = false, currentId = "")
        Operation.queuedIds = emptySet(); Operation.manualIds = emptySet(); Operation.transcribeQueuedIds = emptySet()
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        super.onDestroy()
    }

    internal companion object {
        fun formatBatchSummary(
            ok: Int,
            syncedNow: Int,
            indexHits: Int,
            skipped: Int,
            failures: Int
        ): String {
            val headline = when {
                ok == 0 && syncedNow == 0 && indexHits == 0 -> "共 0 条已同步"
                syncedNow == 0 && failures == 0 && indexHits > 0 -> "共 $ok 条已同步（全部命中远程索引，无需上传）"
                indexHits > 0 -> "共 $ok 条已同步（本次同步 $syncedNow 条，索引命中 $indexHits 条）"
                else -> "共 $ok 条已同步（本次同步 $syncedNow 条）"
            }
            val parts = mutableListOf("同步结束", headline)
            if (failures > 0) parts += "$failures 条失败"
            if (skipped > 0) parts += "$skipped 条暂缓"
            return parts.joinToString(" · ")
        }
    }
}
