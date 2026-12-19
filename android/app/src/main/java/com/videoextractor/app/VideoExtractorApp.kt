package com.videoextractor.app

import android.app.Application
import android.content.Context
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.videoextractor.app.core.HttpClients
import com.videoextractor.app.download.MediaDownloader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Call

/**
 * Process-level Application subclass that runs a non-blocking background sweep on startup
 * (and after foreground service timeouts) to remove orphaned `ve_dl_*.tmp` cache files
 * and `IS_PENDING = 1` MediaStore entries left behind by crashes or OS kills.
 */
class VideoExtractorApp : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        HttpClients.initializeNetworkSelection(this)
        recoveryScope.launch { HttpClients.warmUpCookieManager() }
        scheduleRecoveryAfter(applicationContext, priorJob = null)
    }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .callFactory(Call.Factory { request -> HttpClients.default.newCall(request) })
        .build()

    companion object {
        private val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun scheduleRecoveryAfter(context: Context, priorJob: Job? = null): Job =
            scheduleRecoveryAfter(context, listOfNotNull(priorJob))

        fun scheduleRecoveryAfter(context: Context, priorJobs: List<Job>): Job {
            val appContext = context.applicationContext
            return recoveryScope.launch {
                for (job in priorJobs) {
                    runCatching { job.join() }
                }
                MediaDownloader.recoverOrphanedArtifacts(appContext)
            }
        }
    }
}
