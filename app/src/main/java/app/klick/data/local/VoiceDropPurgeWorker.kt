package app.klick.data.local

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.klick.crypto.KeystoreManager
import java.util.concurrent.TimeUnit

class VoiceDropPurgeWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val store = VoiceDropStore(applicationContext, KeystoreManager(applicationContext))
        store.purgeExpired()
        return Result.success()
    }

    companion object {
        // Legacy name kept so the existing scheduled work item is reused instead of duplicated.
        private const val UNIQUE_WORK_NAME = "bumptalk_voicedrop_ttl_purge_v2"

        fun scheduleDaily(context: Context) {
            val request = PeriodicWorkRequestBuilder<VoiceDropPurgeWorker>(24, TimeUnit.HOURS).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}
