package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.*
import cn.vectory.calwidget.core.model.*
import cn.vectory.calwidget.core.storage.TestDb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ExternalListReviewTest {
    private object Engine : SyncEngine {
        override suspend fun sync(credentials: CalDavCredentials, forceFullPull: Boolean) = SyncReport()
    }
    private class Settings : TodoListSettings {
        override suspend fun current() = AppSettings(todosServerSyncEnabled = true)
        override suspend fun compareAndSetPending(expected: PendingTodoListCreate?, next: PendingTodoListCreate?) = false
    }
    private class Probe : CollectionProbe by DefaultCollectionProbe(OkHttpCalDavClient("https://example.test/", "u", "p")) {
        var children = emptySet<String>()
        var readResult: CollectionRead = CollectionRead.Http(DavResponse(404, emptyMap(), ""))
        var summary = MemberSummary(0, 0)
        override suspend fun verifyHome(expectedHomeUrl: String?) = CalendarHome("https://example.test/calendars/", true, children)
        override suspend fun read(url: String) = readResult
        override suspend fun members(url: String) = summary
    }
    private class Fixture {
        val h = TestDb()
        val probe = Probe()
        val base = "https://example.test/"
        val href = "/calendars/tasks/"
        val effects = mutableListOf<Pair<String, Boolean>>()
        val coordinator = SyncCoordinator(Engine, CoroutineScope(Dispatchers.Unconfined)).also {
            it.listEffects = TodoListEffects { id, initial -> effects += id to initial }
        }
        val review: ExternalListReview
        val target = ListTarget(Account.SINGLE_ACCOUNT_ID, 1, "tasks", base + "calendars/tasks/", "任务", false)
        init {
            h.accounts.upsert(Account(Account.SINGLE_ACCOUNT_ID, base, "u", null, null, base + "calendars/", 1, 1, 1))
            h.calendars.upsert(Calendar("tasks", Account.SINGLE_ACCOUNT_ID, target.href, "任务", null, null, true, false, false, false, null, null, 0, 1,
                declaredComponents = Calendar.DeclaredComponents.VTODO_ONLY, todosEnabled = true, todosInitialized = true))
            review = ExternalListReview(coordinator, Settings(), h.accounts, h.calendars, { CalDavCredentials(base, "u", "p") }, probe, { true })
        }
        suspend fun freeze() = coordinator.runExclusive { review.detectLocked() }
        suspend fun checkStatus(): FrozenReview {
            var result = FrozenReview.UNAVAILABLE
            coordinator.runExclusive { result = review.reviewLocked(target) }
            return result
        }
        fun evidence() = CollectionEvidence(href, "任务", true, CollectionScope.ONLY, false, "tag", false, RemoteCalendarComponents.VTODO_ONLY)
    }

    @Test fun absenceFreezesAndRequiresConfirmationBeforeLocalRemoval() = runBlocking {
        val f = Fixture()
        f.freeze()
        assertTrue(f.h.calendars.isExternallyMissing("tasks"))
        assertEquals(FrozenReview.EXTERNAL_ABSENT, f.checkStatus())
        assertNotNull(f.h.calendars.get("tasks"))
        assertEquals(FrozenReview.REMOVED, f.review.remove(f.target, 0))
        assertNull(f.h.calendars.get("tasks"))
        assertEquals(listOf("tasks" to false, "tasks" to false), f.effects)
    }

    @Test fun reappearanceRequiresMatchingEvidenceAndCompleteInventory() = runBlocking {
        val f = Fixture()
        f.freeze()
        f.probe.children = setOf(f.href)
        f.probe.readResult = CollectionRead.Found(f.evidence())
        f.probe.summary = MemberSummary(0, 0, f.evidence(), null)
        assertEquals(FrozenReview.UNAVAILABLE, f.checkStatus())
        assertTrue(f.h.calendars.isExternallyMissing("tasks"))
        assertEquals(FrozenReview.CHANGED, f.review.remove(f.target, 0))
        f.probe.summary = MemberSummary(0, 0, f.evidence(), emptyMap())
        assertEquals(FrozenReview.RESTORED, f.checkStatus())
        assertFalse(f.h.calendars.isExternallyMissing("tasks"))
        assertEquals("tasks" to true, f.effects.last())
    }

    @Test fun failedDirectProbeCannotFreezeOrRemove() = runBlocking {
        val f = Fixture()
        f.probe.readResult = CollectionRead.Http(DavResponse(403, emptyMap(), ""))
        f.freeze()
        assertFalse(f.h.calendars.isExternallyMissing("tasks"))
        f.probe.readResult = CollectionRead.Http(DavResponse(404, emptyMap(), ""))
        f.freeze()
        f.probe.readResult = CollectionRead.Http(DavResponse(503, emptyMap(), ""))
        assertEquals(FrozenReview.UNAVAILABLE, f.review.remove(f.target, 0))
        assertNotNull(f.h.calendars.get("tasks"))
    }
}
