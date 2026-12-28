package cn.vectory.calwidget.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.core.model.PendingTodoListCreate
import cn.vectory.calwidget.core.model.ThemeMode
import cn.vectory.calwidget.core.model.TodoSortMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 用真实 DataStore（临时文件）验证待决清单意图登记的并发语义（sol 审阅 P3-1）：
 * 登记必须是一次原子更新——两个「无意图」的登记只有一个成功，与无关偏好的并发修改互不覆盖。
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SettingsRepositoryConcurrencyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun repository(scope: CoroutineScope): SettingsRepository = SettingsRepository(
        PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "settings.preferences_pb") },
    )

    private val pendingA = PendingTodoListCreate(href = "/calendars/todo-a/", name = "工作", createdAtMs = 1_000L)
    private val pendingB = PendingTodoListCreate(href = "/calendars/todo-b/", name = "生活", createdAtMs = 2_000L)

    @Test
    fun `两个无意图的登记并发时只有一个成功`() = runTest {
        val storeScope = TestScope(UnconfinedTestDispatcher() + Job())
        val repository = repository(storeScope)
        try {
            // 多个线程同时以 expected = null 登记：真实竞争，但 DataStore 把每次 edit 串行化后只有第一个看到「无意图」
            val results = withContext(Dispatchers.Default) {
                listOf(pendingA, pendingB, pendingA.copy(name = "学习")).map { pending ->
                    async { repository.compareAndSetPending(expected = null, next = pending) }
                }.awaitAll()
            }
            assertEquals(1, results.count { it })
            val winner = listOf(pendingA, pendingB, pendingA.copy(name = "学习"))[results.indexOf(true)]
            assertEquals(winner, repository.current().pendingTodoListCreate)

            // 待决已存在：再次以 expected = null 登记必然失败，且不改动现有意图
            assertFalse(repository.compareAndSetPending(expected = null, next = pendingB))
            assertEquals(winner, repository.current().pendingTodoListCreate)

            // 以当前意图为 expected 才能清空；清空后可以再次登记
            assertTrue(repository.compareAndSetPending(expected = winner, next = null))
            assertNull(repository.current().pendingTodoListCreate)
            assertTrue(repository.compareAndSetPending(expected = null, next = pendingB))
            assertEquals(pendingB, repository.current().pendingTodoListCreate)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun `登记与无关偏好并发修改时两项结果均保留`() = runTest {
        val storeScope = TestScope(UnconfinedTestDispatcher() + Job())
        val repository = repository(storeScope)
        try {
            // 登记待决意图的同时，别的入口在修改主题与待办排序：两个 update 都是对完整快照的原子编辑，彼此不覆盖
            val results = withContext(Dispatchers.Default) {
                val registration = async { repository.compareAndSetPending(expected = null, next = pendingA) }
                awaitAll(
                    registration,
                    async { repository.update { settings: AppSettings -> settings.copy(themeMode = ThemeMode.DARK) } },
                    async { repository.update { settings: AppSettings -> settings.copy(todoSort = TodoSortMode.PRIORITY) } },
                )
                registration.await()
            }
            assertTrue(results)
            val settings = repository.current()
            assertEquals(pendingA, settings.pendingTodoListCreate)
            assertEquals(ThemeMode.DARK, settings.themeMode)
            assertEquals(TodoSortMode.PRIORITY, settings.todoSort)

            // 清空意图不影响已写入的无关偏好
            assertTrue(repository.compareAndSetPending(expected = pendingA, next = null))
            val cleared = repository.current()
            assertNull(cleared.pendingTodoListCreate)
            assertEquals(ThemeMode.DARK, cleared.themeMode)
            assertEquals(TodoSortMode.PRIORITY, cleared.todoSort)
        } finally {
            storeScope.cancel()
        }
    }
}
