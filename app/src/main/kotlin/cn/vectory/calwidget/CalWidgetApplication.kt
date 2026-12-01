package cn.vectory.calwidget

import android.app.Application
import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.FiredReminderRepository
import cn.vectory.calwidget.core.storage.SeriesRepository
import cn.vectory.calwidget.core.storage.SnoozeRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.data.settings.SettingsRepository
import cn.vectory.calwidget.data.sync.SyncScheduler
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.reminder.ReminderScheduler
import cn.vectory.calwidget.widget.WidgetUpdater
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class CalWidgetApplication : Application() {
    @Inject lateinit var credentialStore: CredentialStore
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var syncCoordinator: SyncCoordinator
    @Inject lateinit var events: EventRepository
    @Inject lateinit var series: SeriesRepository
    @Inject lateinit var snoozes: SnoozeRepository
    @Inject lateinit var fired: FiredReminderRepository
    @Inject lateinit var calendars: CalendarRepository
    @Inject lateinit var outbox: OutboxRepository
    @Inject lateinit var calDavClient: CalDavClient

    override fun onCreate() {
        super.onCreate()
        AppGraph.install(this, credentialStore, settingsRepository, syncCoordinator, events, series, snoozes, fired, calendars, outbox, calDavClient)
        SyncScheduler.ensurePeriodic(this)
        // 本地数据变化后的统一回传入口：挂件重绘 + 提醒链重算 + 定时重绘
        AppGraph.widgetRerender = {
            WidgetUpdater.update(this)
            ReminderScheduler.rescheduleAll(this)
        }
        ReminderScheduler.rescheduleAll(this)
    }
}
