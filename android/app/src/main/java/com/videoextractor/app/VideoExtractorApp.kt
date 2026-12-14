package com.videoextractor.app

import android.app.Application
import android.content.Context
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.download.MediaDownloader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Process-level Application subclass that runs a non-blocking background sweep on startup
 * (and after foreground service timeouts) to remove orphaned `ve_dl_*.tmp` cache files
 * and `IS_PENDING = 1` MediaStore entries left behind by crashes or OS kills.
 */
class VideoExtractorApp : Application() {
    override fun onCreate() {
        super.onCreate()
        HttpClients.initializeNetworkSelection(this)
        recoveryScope.launch { HttpClients.warmUpCookieManager() }
        scheduleRecoveryAfter(applicationContext, priorJob = null)
    }

    companion object {
        private val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun scheduleRecoveryAfter(context: Context, priorJob: Job? = null): Job {
            val appContext = context.applicationContext
            return recoveryScope.launch {
                runCatching { priorJob?.join() }
                MediaDownloader.recoverOrphanedArtifacts(appContext)
            }
        }
    }
}
