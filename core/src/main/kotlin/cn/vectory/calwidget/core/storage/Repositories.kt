package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Account.Companion.SINGLE_ACCOUNT_ID
import cn.vectory.calwidget.core.model.Calendar

/** 单账户 `accounts` 表仓储（v1 仅一行，主键固定 [SINGLE_ACCOUNT_ID]）。 */
class AccountRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    fun get(): Account? = db.transaction { tx -> tx.query("$SELECT_ACCOUNT LIMIT 1") { it.toAccount() }.firstOrNull() }

    /** 插入或更新唯一账户行；`created_at_ms` 保持首次创建时间。返回落库后的行。 */
    fun upsert(account: Account): Account {
        require(account.id == SINGLE_ACCOUNT_ID) { "v1 仅支持单账户，id 必须为 $SINGLE_ACCOUNT_ID" }
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                """INSERT INTO accounts (id, server_url, username, display_name, principal_url, home_set_url, created_at_ms, updated_at_ms)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT(id) DO UPDATE SET
                       server_url = excluded.server_url,
                       username = excluded.username,
                       display_name = excluded.display_name,
                       principal_url = excluded.principal_url,
                       home_set_url = excluded.home_set_url,
                       updated_at_ms = excluded.updated_at_ms""",
                account.id, account.serverUrl, account.username, account.displayName, account.principalUrl, account.homeSetUrl, now, now,
            )
            tx.query("$SELECT_ACCOUNT WHERE id = ? LIMIT 1", account.id) { it.toAccount() }.first()
        }
    }

    fun delete() {
        db.transaction { tx -> tx.exec("DELETE FROM accounts WHERE id = ?", SINGLE_ACCOUNT_ID) }
    }
}

/** `calendars` 表仓储。 */
class CalendarRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    fun list(): List<Calendar> = db.transaction { tx ->
        tx.query("$SELECT_CALENDAR ORDER BY sort_order, display_name") { it.toCalendar() }
    }

    fun get(id: String): Calendar? = db.transaction { tx -> tx.selectCalendarById(id) }

    fun getByRemoteUrl(url: String): Calendar? = db.transaction { tx ->
        tx.query("$SELECT_CALENDAR WHERE remote_url = ? LIMIT 1", url) { it.toCalendar() }.firstOrNull()
    }

    /** 插入或更新远端镜像 + 本地覆盖项（整行覆盖，`id` 冲突时全部字段以入参为准）。 */
    fun upsert(calendar: Calendar): Calendar {
        val now = clock()
        val stored = calendar.copy(updatedAtMs = now)
        db.transaction { tx ->
            tx.exec(
                """INSERT INTO calendars (id, account_id, remote_url, display_name, remote_color, local_color, is_visible, is_local_readonly,
                        remote_readonly, supports_sync_token, ctag, sync_token, sort_order, updated_at_ms)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT(id) DO UPDATE SET
                       account_id = excluded.account_id,
                       remote_url = excluded.remote_url,
                       display_name = excluded.display_name,
                       remote_color = excluded.remote_color,
                       local_color = excluded.local_color,
                       is_visible = excluded.is_visible,
                       is_local_readonly = excluded.is_local_readonly,
                       remote_readonly = excluded.remote_readonly,
                       supports_sync_token = excluded.supports_sync_token,
                       ctag = excluded.ctag,
                       sync_token = excluded.sync_token,
                       sort_order = excluded.sort_order,
                       updated_at_ms = excluded.updated_at_ms""",
                stored.id, stored.accountId, stored.remoteUrl, stored.displayName, stored.remoteColor, stored.localColor, stored.isVisible,
                stored.isLocalReadonly, stored.remoteReadonly, stored.supportsSyncToken, stored.ctag, stored.syncToken, stored.sortOrder, stored.updatedAtMs,
            )
        }
        return stored
    }

    /** 仅更新本地覆盖项；`localColor = null` 表示恢复远端颜色。返回更新后的行（日历不存在返回 null）。 */
    fun updateLocalFlags(id: String, isVisible: Boolean, isLocalReadonly: Boolean, localColor: String?): Calendar? {
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                "UPDATE calendars SET is_visible = ?, is_local_readonly = ?, local_color = ?, updated_at_ms = ? WHERE id = ?",
                isVisible, isLocalReadonly, localColor, now, id,
            )
            tx.selectCalendarById(id)
        }
    }

    /** 发现阶段仅刷新集合名称、远端颜色与远端只读标记；绝不触碰 `ctag` 与 `sync_token`，避免覆盖并发还原刚清空的拉取游标。 */
    fun updateDiscoveredMeta(
        id: String,
        displayName: String,
        remoteColor: String?,
        remoteReadonly: Boolean,
    ): Calendar? {
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                """UPDATE calendars SET display_name = ?, remote_color = ?, remote_readonly = ?, updated_at_ms = ?
                   WHERE id = ?""",
                displayName, remoteColor, remoteReadonly, now, id,
            )
            tx.selectCalendarById(id)
        }
    }

    /** 同步引擎写入远端元数据；本地覆盖项（可见/本地只读/本地颜色）保持不变。传入 [keepCursorResetIf] 时在同一事务内原子判定游标是否已被并发重置。 */
    fun updateRemoteMeta(
        id: String,
        displayName: String,
        remoteColor: String?,
        remoteReadonly: Boolean,
        supportsSyncToken: Boolean,
        ctag: String?,
        syncToken: String?,
        keepCursorResetIf: ((SqlTx) -> Boolean)? = null,
    ): Calendar? {
        val now = clock()
        return db.transaction { tx ->
            val reset = keepCursorResetIf?.invoke(tx) == true
            tx.exec(
                """UPDATE calendars SET display_name = ?, remote_color = ?, remote_readonly = ?, supports_sync_token = ?, ctag = ?,
                        sync_token = ?, updated_at_ms = ? WHERE id = ?""",
                displayName, remoteColor, remoteReadonly, supportsSyncToken,
                if (reset) null else ctag, if (reset) null else syncToken, now, id,
            )
            tx.selectCalendarById(id)
        }
    }

    fun clearCalendarCursor(id: String) {
        db.transaction { tx ->
            tx.exec("UPDATE calendars SET ctag = NULL, sync_token = NULL, updated_at_ms = ? WHERE id = ?", clock(), id)
        }
    }

    fun clearSyncCursors(accountId: String) {
        db.transaction { tx ->
            tx.exec("UPDATE calendars SET ctag = NULL, sync_token = NULL WHERE account_id = ?", accountId)
        }
    }

    fun clearSyncToken(id: String) {
        db.transaction { tx -> tx.exec("UPDATE calendars SET sync_token = NULL, updated_at_ms = ? WHERE id = ?", clock(), id) }
    }

    /** 删除日历；`ON DELETE CASCADE` 连带删除其事件与 outbox。 */
    fun delete(id: String) {
        db.transaction { tx -> tx.exec("DELETE FROM calendars WHERE id = ?", id) }
    }
}

/** `fired_reminders` 表仓储：记录已触发的提醒，防止重启后重复提醒。 */
class FiredReminderRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    fun markFired(reminderKey: String, firedAtMs: Long = clock()) {
        db.transaction { tx ->
            tx.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES (?, ?) ON CONFLICT(reminder_key) DO UPDATE SET fired_at_ms = excluded.fired_at_ms", reminderKey, firedAtMs)
        }
    }

    fun isFired(reminderKey: String): Boolean = db.transaction { tx ->
        tx.query("SELECT 1 FROM fired_reminders WHERE reminder_key = ? LIMIT 1", reminderKey) { it.long(0) }.isNotEmpty()
    }

    fun purgeBefore(thresholdMs: Long) {
        db.transaction { tx -> tx.exec("DELETE FROM fired_reminders WHERE fired_at_ms < ?", thresholdMs) }
    }
}
