package com.yuhuo.shengqiao

import com.yuhuo.shengqiao.bridge.IRecorderBridge
import com.yuhuo.shengqiao.data.*
import com.yuhuo.shengqiao.sync.*
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

class TextSyncTest {
    private val start = LocalDate.of(2026, 11, 1)
    private val first = start.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val r = Recording("a".repeat(40), "项目组", "/x.mp3", 4, 5, first, "", "", "发报价", "{}")
    @Test fun dateKeywordsPreviewAndManual() {
        val rules = SyncRules(start.toString(), KeywordRules("家人", "项目组", "报价，合同"))
        assertNull(rules.rejection(r))
        assertNull(rules.rejection(r.copy(created = first / 1000)))
        assertNotNull(rules.rejection(r.copy(created = first - 1)))
        assertNull(rules.rejection(r.copy(created = first - 1), true))
        assertNotNull(rules.rejection(r.copy(title = "家人项目组"), true))
        assertNull(rules.rejection(r.copy(summary = "")))
        assertNull(rules.rejection(r.copy(title = "客户")))
        assertEquals("等待总结以判断关键词", rules.rejection(r.copy(title = "客户", summary = "")))
        assertEquals("未命中包含关键词", rules.rejection(r.copy(title = "客户", summary = "天气")))
        val updated = rules.edited(start.toString(), KeywordRules(), first + 300)
        val prior = r.copy(title = "家人")
        assertNotNull(updated.rejection(prior))
        assertNull(updated.rejection(prior.copy(created = first + 500)))
        assertEquals(updated, SyncRules.read(updated.json()))
    }

    @Test fun textOnlyDeleteUsesOnlyTheTextDirectory() {
        MockWebServer().use { server ->
            val disk = RemoteRenameTest.DavDisk()
            server.dispatcher = disk
            val config = DavConfig(url = server.url("/").toString(), allowHttp = true,
                folder = "/audio", obsidianFolder = "/notes", textOnly = true)
            val notes = ObsidianSync(WebDav(config.obsidianConfig), config.obsidianDestination)
            notes.prepare()
            val receipt = notes.uploadWithReceipt(r, allowSummaryOnly = true)
            disk.put("/audio/" + r.id + "/audio.mp3", "existing audio backup")
            disk.requests.clear()

            RemoteDelete.deleteRecording(r, SyncMark(obsidian = receipt.fingerprint),
                WebDav(config), WebDav(config.obsidianConfig), config.obsidianDestination)

            assertTrue(disk.has("/audio/" + r.id + "/audio.mp3"))
            assertFalse(disk.has("/notes/" + receipt.path))
            assertFalse(disk.has("/notes/.shengqiao/" + r.id + ".json"))
            assertTrue(disk.requests.all { it.second.startsWith("/notes/") })
        }
    }

    @Test fun summaryThenTranscriptUseSameNoteAndNeverTouchAudio() {
        MockWebServer().use { server ->
            val disk = RemoteRenameTest.DavDisk()
            server.dispatcher = disk
            val config = DavConfig(url = server.url("/").toString(), allowHttp = true,
                obsidianFolder = "/notes", textOnly = true)
            val bridge = Proxy.newProxyInstance(IRecorderBridge::class.java.classLoader,
                arrayOf(IRecorderBridge::class.java)) { _, method, _ -> error("意外读取音频：$method") } as IRecorderBridge
            val notes = ObsidianSync(WebDav(config.obsidianConfig), config.obsidianDestination)
            val engine = SyncEngine(bridge, WebDav(config), AtomicBoolean(false), notes) { _, _, _ -> }
            val empty = r.copy(summary = "")
            assertTrue(runCatching { engine.upload(empty, SyncMark()) {} }.isFailure)
            assertTrue(disk.requests.isEmpty())
            var mark = engine.upload(r, SyncMark()) {}
            assertEquals("已同步", SyncStatus.state(r, mark, config.obsidianDestination, true))
            val full = r.copy(transcript = "转写稍后到达")
            assertEquals("待更新", SyncStatus.state(full, mark, config.obsidianDestination, true))
            mark = engine.upload(full, mark) {}
            engine.upload(full, mark) {}
            val md = disk.files.filterKeys { it.endsWith(".md") }.values.single().decodeToString()
            assertTrue(md.contains(r.summary) && md.contains(full.transcript))
            assertTrue(disk.files.keys.all { it.startsWith("/notes/") && (it.endsWith(".md") || it.endsWith(".json")) })
            assertNotEquals(config.destination, config.copy(textOnly = false).destination)
        }
    }
}
