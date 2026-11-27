package cn.vectory.calwidget.core.model

/**
 * 事件行的本地同步状态（docs/DESIGN.md §4.1 DDL：`events.sync_status`）。
 *
 * [storageKey] 即写入 SQLite 的字面值；与 outbox 的合并规则见 docs/DESIGN.md §4.2。
 */
enum class SyncStatus(val storageKey: String) {
    /** 与远端一致，无待上传修改。 */
    CLEAN("CLEAN"),

    /** 本地新建，尚无远端副本（outbox 中应有 CREATE）。 */
    NEW_LOCAL("NEW_LOCAL"),

    /** 本地修改了已存在远端副本的事件（outbox 中应有 UPDATE / MOVE）。 */
    MODIFIED_LOCAL("MODIFIED_LOCAL"),

    /** 本地删除了远端仍存在的事件（outbox 中应有 DELETE）。 */
    DELETED_LOCAL("DELETED_LOCAL"),

    /** 远端 ETag 已变化且语义冲突，等待用户在冲突处理页二选一（或另存为副本）。 */
    CONFLICT("CONFLICT"),

    /** 同步遇到永久性 4xx 等不可自动恢复的错误，保留本地修改并给出可读原因。 */
    ERROR("ERROR"),
    ;

    companion object {
        private val byKey = entries.associateBy { it.storageKey }

        /** 从数据库字面值还原；未知值视为数据损坏，直接抛出而不是静默回落到 CLEAN。 */
        fun fromStorageKey(key: String): SyncStatus =
            byKey[key] ?: throw IllegalArgumentException("Unknown sync_status: $key")
    }
}
