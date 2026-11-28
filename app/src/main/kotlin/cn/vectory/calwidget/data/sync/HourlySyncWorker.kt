package cn.vectory.calwidget.data.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.core.sync.SyncSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * 周期同步（REQUIREMENTS §2：每小时一次，需网络）。无账户时直接成功退出；
 * 存在可重试失败（网络/5xx 退避中）时返回 [Result.retry]，由 WorkManager 退避重试。
 */
class HourlySyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val credentials = try {
            withContext(Dispatchers.IO) { AppGraph.credentialStore.get()?.toCalDav() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return Result.failure()
        } ?: return Result.success()
        // 结果记录与挂件/提醒刷新统一由 SyncCoordinator 的 onReport 回调（AppGraph.onSyncReport）完成
        val report = AppGraph.syncCoordinator.syncNow(credentials, source = SyncSource.HOURLY)
        return if (report.hasRetryableFailures) Result.retry() else Result.success()
    }

    companion object {
        const val UNIQUE_NAME = "calwidget-hourly-sync"
    }
}

/** 周期任务调度：唯一周期任务，KEEP 策略（重复调用不重置周期）。 */
object SyncScheduler {
    fun ensurePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<HourlySyncWorker>(1, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(HourlySyncWorker.UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(HourlySyncWorker.UNIQUE_NAME)
    }
}
