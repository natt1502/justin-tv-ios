package vn.justindo.tv

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import vn.justindo.tv.core.AppUpdater
import vn.justindo.tv.core.GpuProfile
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.RemoteCompanionServer

class JustinApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        val lowGpu = GpuProfile.isLowGpu(this)
        GpuProfile.configureCoil(this, lowGpu)
        I18n.init(this)
        JustinCore.ensureInit(filesDir.absolutePath, lowGpu)
        // Defer LAN servers & updater cleanup so cold start hits the first frame faster
        appScope.launch {
            delay(1_500L)
            AppUpdater.cleanupOldApks(this@JustinApp)
        }
        appScope.launch {
            delay(1_500L)
            runCatching { JustinCore.startRemoteHub(8787) }
        }
        appScope.launch {
            delay(1_500L)
            runCatching { RemoteCompanionServer.start(this@JustinApp, 8788) }
        }
    }
}
