package cn.vectory.calwidget.syncadapter

import android.Manifest
import android.accounts.Account
import android.app.Service
import android.content.AbstractThreadedSyncAdapter
import android.content.ContentProviderClient
import android.content.Context
import android.content.Intent
import android.content.SyncResult
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/**
 * 供 `app.root`（`CalWidgetApp`）注入的通讯录同步运行器接口（保持 `app.syncadapter` 严禁依赖 `app.di` / `app.root`）。
 */
interface ContactsSyncRunner {
    suspend fun performContactsSync(
        accountType: String,
        accountName: String,
        resolver: android.content.ContentResolver,
    ): MappedSyncStats
}

/** 进程内唯一通讯录同步运行器挂接点（与主应用共享同一进程与唯一 `SyncCoordinator`）。 */
object ContactsSyncAdapterRuntime {
    @Volatile
    var runner: ContactsSyncRunner? = null
}

/**
 * 仅用于通讯录（`com.android.contacts`）的原生 Android SyncAdapter 服务（docs/DESIGN.md §13.6）。
 *
 * - 不声明、不同步日历（`CalendarProvider`）；
 * - 后台 `onPerformSync` 发现无权限或运行器未就绪时立即安全退出，绝不弹窗；
 * - 协程取消严格重抛，不累加 `SyncStats` 错误计数；其它异常经 [SyncStatsMapper] 映射。
 */
class ContactsSyncAdapterService : Service() {

    private var adapter: ContactsSyncAdapter? = null

    override fun onCreate() {
        super.onCreate()
        synchronized(LOCK) {
            if (adapter == null) {
                adapter = ContactsSyncAdapter(applicationContext)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = adapter?.syncAdapterBinder

    private companion object {
        val LOCK = Any()
    }
}

private class ContactsSyncAdapter(
    context: Context,
) : AbstractThreadedSyncAdapter(context, true) {

    override fun onPerformSync(
        account: Account,
        extras: Bundle,
        authority: String,
        provider: ContentProviderClient,
        syncResult: SyncResult,
    ) {
        if (authority != AUTHORITY_CONTACTS) return
        val hasRead = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        val hasWrite = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED
        if (!hasRead || !hasWrite) return
        val runner = ContactsSyncAdapterRuntime.runner ?: return

        val stats = try {
            runBlocking {
                runner.performContactsSync(
                    accountType = account.type,
                    accountName = account.name,
                    resolver = context.contentResolver,
                )
            }
        } catch (e: CancellationException) {
            // 协程取消不累加 SyncStats 错误计数
            return
        } catch (e: Exception) {
            SyncStatsMapper.mapThrowable(e)
        }
        syncResult.stats.numIoExceptions += stats.numIoExceptions
        syncResult.stats.numAuthExceptions += stats.numAuthExceptions
        syncResult.stats.numParseExceptions += stats.numParseExceptions
        syncResult.stats.numConflictDetectedExceptions += stats.numConflictDetectedExceptions
    }

    private companion object {
        const val AUTHORITY_CONTACTS = "com.android.contacts"
    }
}
