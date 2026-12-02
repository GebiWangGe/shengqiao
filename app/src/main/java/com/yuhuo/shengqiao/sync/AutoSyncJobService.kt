package com.yuhuo.shengqiao.sync

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import com.yuhuo.shengqiao.bridge.BridgeClient
import com.yuhuo.shengqiao.data.*
import org.json.JSONObject
import java.io.InterruptedIOException
import kotlin.concurrent.thread

/** Runs only when JobScheduler grants a window; no resident service, alarm or UI. */
class AutoSyncJobService : JobService() {
    private var run: AutoSync.Run? = null
    private var stopped = false
    override fun onStartJob(params: JobParameters): Boolean {
        if (!AutoSync.enabled(this)) return false
        val task = AutoSync.begin() ?: return false
        run = task; stopped = false
        thread(name = "shengqiao-auto", isDaemon = true) {
            val settings = Settings(this)
            val log = WebDavTrace(this, "auto-sync.log")
            var result = "本轮未执行"
            try {
                log.reset()
                if (Operation.scan.busy || Operation.sync.busy) throw InterruptedIOException("手动任务正在运行，本轮跳过")
                val config = settings.load()
                if (!config.configured) throw InterruptedIOException("尚未配置 WebDAV，本轮跳过")
                val network = getSystemService(ConnectivityManager::class.java)
                val capabilities = network.getNetworkCapabilities(network.activeNetwork)
                if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true ||
                    !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                    throw InterruptedIOException("等待非按流量计费的 Wi-Fi，本轮跳过")
                if (SyncDependencies.bridge == null && !BridgeClient.awaitExisting(5000))
                    throw InterruptedIOException("读取服务未运行，本轮跳过；请打开声桥启动一次")
                val bridge = SyncDependencies.bridge()
                if (JSONObject(bridge.status()).optBoolean("recorderBusy")) throw InterruptedIOException("录音机正在录制 / 播放，本轮跳过")
                log.append("导出转写快照，检查增量")
                SyncDependencies.store(this).use { store ->
                    val directory = SyncDependencies.directory(this)
                    val previousHeaders = store.scannerPriors()
                    val exported = RecorderSnapshot.exportToFile(bridge, directory)
                    try {
                        val file = exported.file
                        if (file != null) {
                            MetadataParser.stage(file, directory, task.cancelled).use { staged ->
                                val verified = if (config.textOnly) staged.headers else RecordingScanner.verify(staged.headers, previousHeaders, bridge, task.cancelled, exported.cached) { _, _ -> }
                                if (task.cancelled.get()) throw InterruptedIOException("任务已让位手动操作")
                                store.replaceSnapshotStreaming(staged, verified)
                            }
                            exported.commit(directory)
                        } else {
                            val activeHeaders = store.recordingHeaders()
                            val verified = if (config.textOnly) activeHeaders else RecordingScanner.verify(activeHeaders, activeHeaders, bridge, task.cancelled, true) { _, _ -> }
                            if (task.cancelled.get()) throw InterruptedIOException("任务已让位手动操作")
                            store.updateVerifiedHeaders(verified)
                        }
                    } catch (e: Throwable) {
                        exported.cleanup()
                        throw e
                    }
                    settings.info("lastScan", System.currentTimeMillis().toString())
                    val pendingIds = store.pendingSyncIds(config.destination, config.obsidianDestination, config.textOnly, config.rules)
                    if (pendingIds.isEmpty()) result = "没有增量，无需上传（未访问 WebDAV）"
                    else {
                        var success = 0; var failures = 0
                        val remoteIndex = RemoteSyncIndex(deferWrites = true)
                        var preparedDestination = ""
                        for (id in pendingIds) {
                            if (task.cancelled.get()) throw InterruptedIOException("任务已让位手动操作")
                            val r = store.recording(id) ?: continue
                            try {
                                TransferGate.background(task.cancelled) {
                                    var mark = store.mark(config.destination, r.id)
                                    try {
                                        NetworkRetry.run(task.cancelled, onRetry = { attempt, e ->
                                            log.append("连接中断（${e.javaClass.simpleName}），正在第 ${attempt + 1} 次尝试")
                                        }) {
                                            val client = WebDav(config, task.cancelled)
                                            val notes = WebDav(config.obsidianConfig, task.cancelled)
                                            task.abort = { client.abort(); notes.abort() }
                                            val destinationKey = "${config.destination}\n${config.obsidianDestination}"
                                            val ensurePrepared = {
                                                if (preparedDestination != destinationKey) {
                                                    client.prepare(); notes.prepare()
                                                    preparedDestination = destinationKey
                                                }
                                            }
                                            mark = store.mark(config.destination, r.id)
                                            SyncEngine(bridge, client, task.cancelled, ObsidianSync(notes, config.obsidianDestination)) { _, _, _ -> }
                                                .upload(r, mark, remoteIndex, ensurePrepared) { receipt ->
                                                    mark = receipt; store.saveMark(config.destination, r.id, receipt)
                                                }
                                        }
                                    } catch (e: Exception) {
                                        if (!task.cancelled.get()) store.saveMark(config.destination, r.id, mark.copy(error = e.message?.take(200).orEmpty()))
                                        throw e
                                    }
                                }
                                success++
                            } catch (e: Exception) {
                                if (task.cancelled.get() || e is InterruptedIOException && e !is java.net.SocketTimeoutException) throw e
                                failures++
                            }
                        }
                        var indexWarning = ""
                        if (!task.cancelled.get() && remoteIndex.hasPendingChanges()) {
                            runCatching { TransferGate.background(task.cancelled) { remoteIndex.flush() } }.onFailure {
                                indexWarning = " · 远程索引缓存更新失败"
                                log.append("索引更新失败：${it.message?.take(160) ?: it.javaClass.simpleName}")
                            }
                        }
                        result = "自动同步结束 · $success 条已同步 · $failures 条失败$indexWarning"
                    }
                }
            } catch (e: Exception) {
                result = if (task.manual) "已让位手动操作，下次周期再检查" else if (task.cancelled.get()) "自动检查已停止，下次周期重试"
                    else (e.message ?: "自动检查失败，请查看网络与读取授权").take(200)
            } finally {
                task.abort = null; AutoSync.end(task)
                settings.info("autoLastRun", System.currentTimeMillis().toString()); settings.info("autoLastResult", result)
                log.append(result)
                sendBroadcast(Intent("com.yuhuo.shengqiao.CHANGED").setPackage(packageName))
                Handler(Looper.getMainLooper()).post { if (!stopped) jobFinished(params, false) }
            }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { stopped = true; run?.cancel(); return false }
    override fun onDestroy() { run?.cancel(); super.onDestroy() }
}
