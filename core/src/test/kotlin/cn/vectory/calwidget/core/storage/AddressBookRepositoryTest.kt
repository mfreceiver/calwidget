package cn.vectory.calwidget.core.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.sql.SQLException

class AddressBookRepositoryTest {

    /** 已迁移的内存库 + 可控时钟 + 预置单账户行（`addressbooks.account_id` 外键依赖）。 */
    private class Fixture(val db: SqlDatabase) {
        var now: Long = 1_000L
            private set
        val accounts = AccountRepository(db) { now }
        val repo = AddressBookRepository(db) { now }

        init {
            accounts.upsert(account())
        }

        fun tick(ms: Long = 1_000L) { now += ms }

        fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> = db.query(sql, *args, map = map)

        fun strings(sql: String, vararg args: Any?): List<String> = query(sql, *args) { it.string(0) }

        fun ids(): List<String> = repo.list().map { it.id }
    }

    private fun withFixture(block: (Fixture) -> Unit) {
        JdbcSqlDatabase(":memory:").use { db ->
            SchemaMigrator.migrate(db)
            block(Fixture(db))
        }
    }

    private companion object {
        const val AB_WORK = "ab-work"
        const val AB_HOME = "ab-home"
        const val URL_WORK = "https://dav.example.com/ab/work/"
        const val URL_HOME = "https://dav.example.com/ab/home/"

        /** 未初始化、无游标的通讯录行（`updatedAtMs` 由仓储时钟决定，这里给 0 仅为占位）。 */
        fun fresh(id: String, url: String, name: String = id): AddressBookRecord = AddressBookRecord(
            id = id, accountId = account().id, remoteUrl = url, displayName = name,
            isLocalReadonly = false, remoteReadonly = false, supportsSyncToken = false,
            ctag = null, syncToken = null, initialized = false, sortOrder = 0, updatedAtMs = 0L,
        )

        /** 已完成首次拉取的通讯录行。 */
        fun synced(id: String, url: String, ctag: String = "ctag-1", syncToken: String = "token-1"): AddressBookRecord =
            fresh(id, url).copy(supportsSyncToken = true, ctag = ctag, syncToken = syncToken, initialized = true)
    }

    // ------------------------------------------------------------------------------ CRUD 往返

    @Test
    fun upsertGetListAndDeleteRoundTrip() {
        withFixture { f ->
            assertTrue(f.repo.list().isEmpty())
            assertNull(f.repo.get(AB_WORK))
            assertNull(f.repo.getByRemoteUrl(URL_WORK))

            // updatedAtMs 取仓储时钟而非入参
            val stored = f.repo.upsert(fresh(AB_WORK, URL_WORK, "Work").copy(updatedAtMs = -1L))
            assertEquals(fresh(AB_WORK, URL_WORK, "Work").copy(updatedAtMs = f.now), stored)
            assertEquals(stored, f.repo.get(AB_WORK))
            assertEquals(AB_WORK, f.repo.getByRemoteUrl(URL_WORK)!!.id)
            assertNull(f.repo.getByRemoteUrl(URL_WORK.trimEnd('/'))) // 规范化 URL 必须精确匹配
            assertFalse(stored.isReadonly)
            assertTrue(stored.isEditable)

            // sort_order 相同 → 按 display_name
            f.tick()
            f.repo.upsert(fresh(AB_HOME, URL_HOME, "Home"))
            assertEquals(listOf(AB_HOME, AB_WORK), f.ids())
            assertEquals(f.now, f.repo.get(AB_HOME)!!.updatedAtMs)

            // upsert 按 id 整行覆盖：只改 sort_order 也把 Home 排到后面
            f.tick()
            f.repo.upsert(fresh(AB_HOME, URL_HOME, "Home").copy(sortOrder = 1))
            assertEquals(listOf(AB_WORK, AB_HOME), f.ids())
            assertEquals(fresh(AB_HOME, URL_HOME, "Home").copy(sortOrder = 1, updatedAtMs = f.now), f.repo.get(AB_HOME))

            // 全字段覆盖：远端只读 ⇒ 不可编辑
            f.tick()
            val updated = f.repo.upsert(
                synced(AB_WORK, URL_WORK).copy(displayName = "公司通讯录", remoteReadonly = true, sortOrder = 5),
            )
            assertEquals(
                synced(AB_WORK, URL_WORK).copy(displayName = "公司通讯录", remoteReadonly = true, sortOrder = 5, updatedAtMs = f.now),
                updated,
            )
            assertEquals(updated, f.repo.get(AB_WORK))
            assertTrue(updated.isReadonly)
            assertFalse(updated.isEditable)
            assertEquals(listOf(AB_HOME, AB_WORK), f.ids())

            // 行数不变：同一 id 多次 upsert 只有一行
            assertEquals(listOf(AB_HOME, AB_WORK), f.strings("SELECT id FROM addressbooks ORDER BY sort_order, display_name"))

            // 删除
            f.repo.delete(AB_WORK)
            assertNull(f.repo.get(AB_WORK))
            assertNull(f.repo.getByRemoteUrl(URL_WORK))
            assertEquals(listOf(AB_HOME), f.ids())
            f.repo.delete(AB_WORK) // 不存在的 id：静默无操作
            f.repo.delete("nope")
            assertEquals(listOf(AB_HOME), f.ids())
        }
    }

    @Test
    fun upsertEnforcesUniqueRemoteUrlAndAccountForeignKey() {
        withFixture { f ->
            f.repo.upsert(fresh(AB_WORK, URL_WORK))
            try {
                f.repo.upsert(fresh("ab-dup", URL_WORK))
                fail("expected SQLException for duplicate remote_url")
            } catch (e: SQLException) {
                assertTrue(e.message!!.contains("UNIQUE"))
            }
            try {
                f.repo.upsert(fresh("ab-ghost", "https://dav.example.com/ab/ghost/").copy(accountId = "ghost"))
                fail("expected SQLException for missing account")
            } catch (e: SQLException) {
                assertTrue(e.message!!.contains("foreign key", ignoreCase = true))
            }
            // 失败的写入不留下任何行
            assertEquals(listOf(AB_WORK), f.strings("SELECT id FROM addressbooks"))
        }
    }

    // ------------------------------------------------------------------------ 本地只读 / 发现元数据

    @Test
    fun updateLocalReadonlyTogglesOnlyLocalFlag() {
        withFixture { f ->
            f.repo.upsert(synced(AB_WORK, URL_WORK))
            f.tick()
            val local = f.repo.updateLocalReadonly(AB_WORK, true)!!
            assertTrue(local.isLocalReadonly)
            assertFalse(local.remoteReadonly)
            assertTrue(local.isReadonly)
            assertFalse(local.isEditable)
            assertEquals(synced(AB_WORK, URL_WORK).copy(isLocalReadonly = true, updatedAtMs = f.now), local)
            assertEquals(local, f.repo.get(AB_WORK))

            // 远端只读时，解除本地只读仍不可编辑
            f.repo.upsert(f.repo.get(AB_WORK)!!.copy(remoteReadonly = true))
            f.tick()
            val reopened = f.repo.updateLocalReadonly(AB_WORK, false)!!
            assertFalse(reopened.isLocalReadonly)
            assertTrue(reopened.remoteReadonly)
            assertTrue(reopened.isReadonly)
            assertFalse(reopened.isEditable)
            assertEquals(f.now, reopened.updatedAtMs)

            // 两者都解除 → 可编辑
            f.repo.upsert(f.repo.get(AB_WORK)!!.copy(remoteReadonly = false))
            assertTrue(f.repo.get(AB_WORK)!!.isEditable)

            assertNull(f.repo.updateLocalReadonly("nope", true))
        }
    }

    @Test
    fun updateDiscoveredMetaRefreshesNameAndRemoteReadonlyWithoutTouchingCursor() {
        withFixture { f ->
            f.repo.upsert(synced(AB_WORK, URL_WORK).copy(displayName = "旧名", isLocalReadonly = true, sortOrder = 3))
            val before = f.repo.get(AB_WORK)!!
            assertEquals("旧名", before.displayName)
            assertFalse(before.remoteReadonly)

            f.tick()
            val discovered = f.repo.updateDiscoveredMeta(AB_WORK, "新名", remoteReadonly = true)!!
            assertEquals("新名", discovered.displayName)
            assertTrue(discovered.remoteReadonly)
            assertTrue(discovered.isReadonly)
            // ctag / sync_token / initialized / supports_sync_token / 本地只读 / 排序全部原样保留
            assertEquals(before.copy(displayName = "新名", remoteReadonly = true, updatedAtMs = f.now), discovered)
            assertEquals(discovered, f.repo.get(AB_WORK))
            // 绕过行映射，直接核对原始列
            assertEquals(
                listOf("ctag-1|token-1|1|1|3"),
                f.strings("SELECT ctag || '|' || sync_token || '|' || initialized || '|' || is_local_readonly || '|' || sort_order FROM addressbooks WHERE id = ?", AB_WORK),
            )

            assertNull(f.repo.updateDiscoveredMeta("nope", "新名", remoteReadonly = false))
            assertEquals(discovered, f.repo.get(AB_WORK))
        }
    }

    // ------------------------------------------------------------------------- 拉取游标 CAS 提交

    @Test
    fun commitPullCursorCasCommitsOnMatchingSnapshotAndRejectsStaleSnapshot() {
        withFixture { f ->
            f.repo.upsert(fresh(AB_WORK, URL_WORK))

            // 首次完整拉取：从（无游标、未初始化）出发提交新游标
            assertTrue(
                f.repo.commitPullCursorCas(
                    AB_WORK, expectedSyncToken = null, expectedCtag = null, expectedInitialized = false,
                    newSupportsSyncToken = true, newCtag = "c1", newSyncToken = "t1", newInitialized = true,
                ),
            )
            assertEquals(synced(AB_WORK, URL_WORK, "c1", "t1").copy(updatedAtMs = f.now), f.repo.get(AB_WORK))

            // 另一拉取流程在此期间提交了更新的游标
            val snapshot = f.repo.get(AB_WORK)!!
            f.tick()
            assertTrue(f.repo.commitPullCursorCas(AB_WORK, "t1", "c1", true, newSupportsSyncToken = true, newCtag = "c2", newSyncToken = "t2", newInitialized = true))
            val committedAt = f.now
            val committed = synced(AB_WORK, URL_WORK, "c2", "t2").copy(updatedAtMs = committedAt)

            // 过期快照（仍以为是 c1/t1）提交被拒：并发写入的游标与 updated_at_ms 原样保留
            f.tick()
            assertFalse(
                f.repo.commitPullCursorCas(
                    AB_WORK, snapshot.syncToken, snapshot.ctag, snapshot.initialized,
                    newSupportsSyncToken = false, newCtag = "stale", newSyncToken = "stale", newInitialized = false,
                ),
            )
            assertEquals(committed, f.repo.get(AB_WORK))

            // 三个快照维度任一不符即拒绝
            assertFalse(f.repo.commitPullCursorCas(AB_WORK, expectedSyncToken = "stale", expectedCtag = "c2", expectedInitialized = true, newSupportsSyncToken = true, newCtag = "x", newSyncToken = "x", newInitialized = true))
            assertFalse(f.repo.commitPullCursorCas(AB_WORK, expectedSyncToken = "t2", expectedCtag = "stale", expectedInitialized = true, newSupportsSyncToken = true, newCtag = "x", newSyncToken = "x", newInitialized = true))
            assertFalse(f.repo.commitPullCursorCas(AB_WORK, expectedSyncToken = "t2", expectedCtag = "c2", expectedInitialized = false, newSupportsSyncToken = true, newCtag = "x", newSyncToken = "x", newInitialized = true))
            // 空串 ≠ NULL：快照比较不做归一化
            assertFalse(f.repo.commitPullCursorCas(AB_WORK, expectedSyncToken = "", expectedCtag = "", expectedInitialized = true, newSupportsSyncToken = true, newCtag = "x", newSyncToken = "x", newInitialized = true))
            assertEquals(committed, f.repo.get(AB_WORK))

            // 服务器撤回 sync-token 支持：允许把游标提交为 NULL
            f.tick()
            assertTrue(f.repo.commitPullCursorCas(AB_WORK, "t2", "c2", true, newSupportsSyncToken = false, newCtag = null, newSyncToken = null, newInitialized = true))
            assertEquals(synced(AB_WORK, URL_WORK).copy(supportsSyncToken = false, ctag = null, syncToken = null, updatedAtMs = f.now), f.repo.get(AB_WORK))

            // 通讯录不存在
            assertFalse(f.repo.commitPullCursorCas("nope", null, null, false, newSupportsSyncToken = true, newCtag = "c", newSyncToken = "t", newInitialized = true))
        }
    }

    // ---------------------------------------------------------------------------- 失效清理 / 重对账

    @Test
    fun clearSyncTokenIfMatchesClearsTokenOnlyWhenCursorStillMatches() {
        withFixture { f ->
            f.repo.upsert(synced(AB_WORK, URL_WORK))
            val seededAt = f.now

            // 任一不符：拒绝且不改动
            assertFalse(f.repo.clearSyncTokenIfMatches(AB_WORK, expectedSyncToken = "stale", expectedCtag = "ctag-1"))
            assertFalse(f.repo.clearSyncTokenIfMatches(AB_WORK, expectedSyncToken = "token-1", expectedCtag = "stale"))
            assertFalse(f.repo.clearSyncTokenIfMatches(AB_WORK, expectedSyncToken = null, expectedCtag = "ctag-1"))
            assertEquals(synced(AB_WORK, URL_WORK).copy(updatedAtMs = seededAt), f.repo.get(AB_WORK))

            // 匹配：仅清空 sync_token，ctag / initialized / supports_sync_token 保留
            f.tick()
            assertTrue(f.repo.clearSyncTokenIfMatches(AB_WORK, "token-1", "ctag-1"))
            val cleared = synced(AB_WORK, URL_WORK).copy(syncToken = null, updatedAtMs = f.now)
            assertEquals(cleared, f.repo.get(AB_WORK))

            // 已清空后再拿旧快照来清：拒绝
            assertFalse(f.repo.clearSyncTokenIfMatches(AB_WORK, "token-1", "ctag-1"))
            assertEquals(cleared, f.repo.get(AB_WORK))

            // 通讯录不存在
            assertFalse(f.repo.clearSyncTokenIfMatches("nope", null, null))
        }
    }

    @Test
    fun markNeedsFullReconcileResetsCursorAndBlocksStaleSnapshotWrites() {
        withFixture { f ->
            f.repo.upsert(
                synced(AB_WORK, URL_WORK).copy(displayName = "公司", isLocalReadonly = true, remoteReadonly = true, sortOrder = 7),
            )
            val snapshot = f.repo.get(AB_WORK)!!

            f.tick()
            f.repo.markNeedsFullReconcile(AB_WORK)
            val reset = f.repo.get(AB_WORK)!!
            assertNull(reset.ctag)
            assertNull(reset.syncToken)
            assertFalse(reset.initialized)
            // 其余字段（显示名 / 只读标记 / 能力 / 排序）不动
            assertEquals(snapshot.copy(ctag = null, syncToken = null, initialized = false, updatedAtMs = f.now), reset)

            // 拉取期间的旧快照不得覆盖刚清空的游标
            assertFalse(f.repo.commitPullCursorCas(AB_WORK, snapshot.syncToken, snapshot.ctag, snapshot.initialized, newSupportsSyncToken = true, newCtag = "stale", newSyncToken = "stale", newInitialized = true))
            assertFalse(f.repo.clearSyncTokenIfMatches(AB_WORK, snapshot.syncToken, snapshot.ctag))
            assertEquals(reset, f.repo.get(AB_WORK))

            // 重对账后可从空游标重新提交
            assertTrue(f.repo.commitPullCursorCas(AB_WORK, null, null, false, newSupportsSyncToken = true, newCtag = "ctag-2", newSyncToken = "token-2", newInitialized = true))
            assertEquals("token-2", f.repo.get(AB_WORK)!!.syncToken)
            assertTrue(f.repo.get(AB_WORK)!!.initialized)

            // 不存在的 id：无操作、不抛异常
            f.repo.markNeedsFullReconcile("nope")
            assertEquals(listOf(AB_WORK), f.strings("SELECT id FROM addressbooks"))
        }
    }

    // ----------------------------------------------------------------------------------- 级联删除

    @Test
    fun deleteCascadesContactsAndAccountDeletionCascadesAddressBooks() {
        withFixture { f ->
            f.repo.upsert(fresh(AB_WORK, URL_WORK))
            f.repo.upsert(fresh(AB_HOME, URL_HOME))
            f.db.transaction { tx ->
                for (id in listOf("c1", "c2")) {
                    tx.exec(
                        """INSERT INTO contacts (id, addressbook_id, uid, vcard_data, created_at_ms, updated_at_ms)
                           VALUES (?, ?, ?, ?, 1, 1)""",
                        id, AB_WORK, "$id@calwidget", "BEGIN:VCARD\r\nVERSION:3.0\r\nUID:$id@calwidget\r\nEND:VCARD\r\n",
                    )
                }
            }
            assertEquals(listOf(2L), f.query("SELECT count(*) FROM contacts") { it.long(0) })

            // 删除通讯录：ON DELETE CASCADE 连带删除其联系人
            f.repo.delete(AB_WORK)
            assertNull(f.repo.get(AB_WORK))
            assertEquals(listOf(0L), f.query("SELECT count(*) FROM contacts") { it.long(0) })
            assertEquals(listOf(AB_HOME), f.ids())

            // 删除账户：级联删除全部通讯录
            f.accounts.delete()
            assertTrue(f.repo.list().isEmpty())
        }
    }

    // ------------------------------------------------------------------- 本地展示覆盖（显隐 / 配色）

    @Test
    fun visibilityAndLocalColorRoundTripAndSurviveRediscovery() {
        withFixture { f ->
            // 新插入行：默认可见、无本地配色
            val inserted = f.repo.upsert(fresh(AB_WORK, URL_WORK).copy(isVisible = false, localColor = "#112233"))
            assertFalse(inserted.isVisible)
            assertEquals("#112233", inserted.localColor)
            assertFalse(f.repo.get(AB_WORK)!!.isVisible)
            assertEquals("#112233", f.repo.getByRemoteUrl(URL_WORK)!!.localColor)
            assertEquals(listOf(0, "#112233"), f.query("SELECT is_visible, local_color FROM addressbooks") { listOf(it.long(0).toInt(), it.string(1)) }.single())

            // 重新发现走整行 upsert（入参是发现得到的默认值）：显隐与配色保留现值
            f.tick()
            val rediscovered = f.repo.upsert(fresh(AB_WORK, URL_WORK, "Work").copy(remoteReadonly = true))
            assertFalse(rediscovered.isVisible)
            assertEquals("#112233", rediscovered.localColor)
            assertTrue(rediscovered.remoteReadonly)
            assertEquals("Work", rediscovered.displayName)

            // updateVisibility / updateLocalColor 只改各自的列
            f.tick()
            val shown = f.repo.updateVisibility(AB_WORK, true)
            assertTrue(shown!!.isVisible)
            assertEquals("#112233", shown.localColor)
            assertEquals(f.now, shown.updatedAtMs)
            val recolored = f.repo.updateLocalColor(AB_WORK, "#AABBCC")
            assertEquals("#AABBCC", recolored!!.localColor)
            assertTrue(recolored.isVisible)
            assertTrue(recolored.remoteReadonly)

            // 颜色 null 恢复默认
            val reset = f.repo.updateLocalColor(AB_WORK, null)
            assertNull(reset!!.localColor)
            assertEquals(listOf(1, null), f.query("SELECT is_visible, local_color FROM addressbooks") { listOf(it.long(0).toInt(), it.stringOrNull(1)) }.single())

            // 不存在的 id：返回 null、不抛异常、不改动其他行
            f.repo.upsert(fresh(AB_HOME, URL_HOME))
            assertNull(f.repo.updateVisibility("nope", false))
            assertNull(f.repo.updateLocalColor("nope", "#000000"))
            assertEquals(listOf(true, true), f.repo.list().map { it.isVisible })
            assertEquals(listOf(null, null), f.repo.list().map { it.localColor })
        }
    }
}
