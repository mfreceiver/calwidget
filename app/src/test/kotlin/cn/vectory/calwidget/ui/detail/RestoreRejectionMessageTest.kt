package cn.vectory.calwidget.ui.detail

import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.draftOf
import cn.vectory.calwidget.fixtures.OccurrenceStore
import cn.vectory.calwidget.fixtures.vevent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneOffset

/** 详情页「还原远端版本」：按用户实际看到的那份快照执行；快照已被后台同步换掉时被拒绝，并把原因直接显示给用户。 */
class RestoreRejectionMessageTest {
    private val uid = "restore-reject"

    private fun remote(title: String) =
        "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n" +
            vevent(uid, ":20260302T090000Z", "DTEND:20260302T100000Z", "SUMMARY:$title") + "\r\nEND:VCALENDAR\r\n"

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun staleSnapshotIsRejectedWithItsReasonAndTheNextConfirmationRestoresWhatWasShown() {
        OccurrenceStore().use { store ->
            val utc = ZoneOffset.UTC
            val editor = DefaultIcsEditor()
            val row = store.insert(uid, vevent(uid, ":20260302T090000Z", "DTEND:20260302T100000Z", "SUMMARY:本地"))
            val path = "/cal/$uid.ics"
            store.events.update(row.id, draftOf(row, editor, utc).copy(summary = "本地改动"))
            store.events.markError(row.id, "远端同路径资源 UID 不一致", remote("远端一"), "r1", remoteHref = path)
            assertEquals("r1", store.events.get(row.id)!!.conflictRemoteEtag)

            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                val vm = EventDetailViewModel(store.events, store.calendars, editor, store.series, DetailTarget.Resource(row.id))
                runBlocking {
                    val shown = withTimeout(5_000) { vm.state.first { !it.loading } }
                    assertTrue(shown.isError)
                    assertTrue(shown.canRestoreRemote)
                    assertEquals("远端一", shown.remoteParsed?.summary)

                    // 用户看到「远端一」之后，后台同步把行内快照换成了「远端二」
                    store.events.markError(row.id, "远端同路径资源 UID 不一致", remote("远端二"), "r2", remoteHref = path)
                    vm.restoreRemote()
                    val rejected = withTimeout(5_000) { vm.state.first { !it.mutating && it.mutationMessage != null } }
                    assertEquals("远端快照已变化，请确认后再次还原", rejected.mutationMessage)
                    assertFalse(vm.changed.value)
                    // 没有改动任何数据：行仍是 ERROR，本地改动原样保留，面板刷新为新的快照
                    val untouched = store.events.get(row.id)!!
                    assertEquals(SyncStatus.ERROR, untouched.syncStatus)
                    assertEquals("本地改动", untouched.summary)
                    assertEquals("远端二", rejected.remoteParsed?.summary)

                    // 用户看过新快照后再点一次：还原的正是这次显示的版本
                    vm.restoreRemote()
                    withTimeout(5_000) { vm.changed.first { it } }
                    val restored = store.events.get(row.id)!!
                    assertEquals(SyncStatus.CLEAN, restored.syncStatus)
                    assertEquals("远端二", restored.summary)
                    assertNull(restored.conflictRemoteIcs)
                }
            } finally {
                Dispatchers.resetMain()
            }
        }
    }
}
