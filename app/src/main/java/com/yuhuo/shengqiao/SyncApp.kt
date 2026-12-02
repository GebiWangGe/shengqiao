package com.yuhuo.shengqiao

import android.app.Application
import com.yuhuo.shengqiao.bridge.BridgeClient

class SyncApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Clean leftover temporary chunks if a prior process was killed mid-transcription.
        cacheDir.listFiles { f -> f.isDirectory && f.name.startsWith("transcribe-work-") }
            ?.forEach { it.deleteRecursively() }
        com.yuhuo.shengqiao.ui.Appearance.apply(this)
        com.yuhuo.shengqiao.sync.AutoSync.schedule(this)
        BridgeClient.initialize(this)
    }
}
