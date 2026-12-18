package vn.justindo.tv

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import vn.justindo.tv.core.AppUpdater
import vn.justindo.tv.core.GpuProfile
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.RemoteCompanionServer
import vn.justindo.tv.player.TorrentEngine

class JustinApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        val lowGpu = GpuProfile.isLowGpu(this)
        GpuProfile.configureCoil(this, lowGpu)
        val lang = I18n.init(this)
        JustinCore.ensureInit(filesDir.absolutePath, lowGpu)
        JustinCore.setLanguageSync(lang.code)
        TorrentEngine.warmup(this)
        appScope.launch { AppUpdater.cleanupOldApks(this@JustinApp) }
        appScope.launch { runCatching { JustinCore.startRemoteHub(8787) } }
        appScope.launch { runCatching { RemoteCompanionServer.start(this@JustinApp, 8788) } }
    }
}
