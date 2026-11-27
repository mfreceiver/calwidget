package cn.vectory.calwidget.di

import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.data.credential.CredentialStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** 非 Hilt-ViewModel 场景（如日历页内叠加的事件详情 sheet）按需取依赖。 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface DetailEntryPoint {
    fun events(): EventRepository
    fun calendars(): CalendarRepository
    fun icsEditor(): IcsEditor
    fun syncCoordinator(): SyncCoordinator
    fun credentialStore(): CredentialStore
}
