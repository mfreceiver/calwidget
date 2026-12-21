package cn.vectory.calwidget.di

import cn.vectory.calwidget.core.caldav.CalendarDiscovery
import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.caldav.DefaultCalendarDiscovery
import cn.vectory.calwidget.core.caldav.OkHttpCalDavClient
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.sync.CalDavCredentials
import cn.vectory.calwidget.core.sync.ListResult
import cn.vectory.calwidget.core.sync.ContactSyncEngine
import cn.vectory.calwidget.core.sync.DefaultSyncEngine
import cn.vectory.calwidget.core.sync.SyncEngine
import cn.vectory.calwidget.core.sync.TodoSyncEngine
import okhttp3.OkHttpClient
import java.time.ZoneId

/** 依赖图中对 M2 实现类的唯一引用点（便于替换/测试）。 */
object CalDavClientFactory {
    fun create(credentials: CalDavCredentials, okHttpClient: OkHttpClient): CalDavClient =
        OkHttpCalDavClient(credentials.serverUrl, credentials.username, credentials.password, okHttpClient)
}

object CalendarDiscoveryFactory {
    fun create(clientFactory: (CalDavCredentials) -> CalDavClient): CalendarDiscovery =
        DefaultCalendarDiscovery(clientFactory, zoneProvider = ZoneId::systemDefault)
}

object SyncEngineFactory {
    fun create(
        client: CalDavClient,
        calendars: CalendarRepository,
        events: EventRepository,
        outbox: OutboxRepository,
        icsEditor: IcsEditor,
        db: SqlDatabase? = null,
        /** 待决清单创建的只读恢复：由组合根延迟取清单管理器（避免协调器 ↔ 引擎的构造环），持锁调用。 */
        pendingCreateRecovery: (suspend () -> ListResult?)? = null,
        /** 当前待决创建的 href（持锁时读取）：恢复后仍未决的路径在普通发现 / 导入中暂停。 */
        pendingCreateHref: (suspend () -> String?)? = null,
    ): SyncEngine {
        val todoSync = db?.let { TodoSyncEngine(client, it, calendars = calendars) }
        val contactSync = db?.let { ContactSyncEngine(client, it) }
        return DefaultSyncEngine(
            client, calendars, events, outbox, icsEditor,
            todoSync = todoSync,
            contactSync = contactSync,
            pendingCreateRecovery = pendingCreateRecovery,
            pendingCreateHref = pendingCreateHref,
        )
    }
}
