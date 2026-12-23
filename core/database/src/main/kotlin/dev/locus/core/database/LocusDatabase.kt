package dev.locus.core.database

import androidx.room3.AutoMigration
import androidx.room3.Database
import androidx.room3.RoomDatabase
import androidx.room3.migration.AutoMigrationSpec
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

@Database(
    entities = [ConversationEntity::class, MessageEntity::class, MessageFtsEntity::class, AuditEntity::class, AuditFtsEntity::class, ScheduledTaskEntity::class, UsageEventEntity::class, FileChangeEntity::class, TaskRunEntity::class, ProjectEntity::class, TriggerEventEntity::class, ProposalEntity::class, ExternalAgentChatEntity::class, ReachMeOutboxEntity::class],
    version = 28,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5), AutoMigration(from = 5, to = 6), AutoMigration(from = 6, to = 7, spec = BranchesMigration::class), AutoMigration(from = 7, to = 8, spec = SearchMigration::class), AutoMigration(from = 8, to = 9), AutoMigration(from = 9, to = 10), AutoMigration(from = 10, to = 11), AutoMigration(from = 11, to = 12), AutoMigration(from = 12, to = 13), AutoMigration(from = 13, to = 14), AutoMigration(from = 14, to = 15), AutoMigration(from = 15, to = 16), AutoMigration(from = 16, to = 17), AutoMigration(from = 17, to = 18), AutoMigration(from = 18, to = 19), AutoMigration(from = 19, to = 20, spec = NeedsYouMigration::class), AutoMigration(from = 21, to = 22), AutoMigration(from = 22, to = 23), AutoMigration(from = 23, to = 24)],
)
// Room wants one abstract getter per DAO: the count follows the tables, not the class's responsibilities.
@Suppress("TooManyFunctions")
abstract class LocusDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun messageDao(): MessageDao
    abstract fun auditDao(): AuditDao
    abstract fun scheduledTaskDao(): ScheduledTaskDao
    abstract fun usageEventDao(): UsageEventDao
    abstract fun fileChangeDao(): FileChangeDao
    abstract fun taskRunDao(): TaskRunDao
    abstract fun receiptDao(): ReceiptDao
    abstract fun projectDao(): ProjectDao
    abstract fun triggerEventDao(): TriggerEventDao
    abstract fun proposalDao(): ProposalDao
    abstract fun externalAgentChatDao(): ExternalAgentChatDao
    abstract fun reachMeOutboxDao(): ReachMeOutboxDao
}

/**
 * v21 indexes the Activity log for search (#316, docs/design/search.md, "Activity's queries"). `audit_log` gets an
 * INTEGER PRIMARY KEY, `seq`, for the index's rowids to point at, so the table is rebuilt: a new table, every row
 * copied in time order (so `seq` follows `startedAt`), the old one dropped and the new one renamed, then its indexes,
 * with `id` (the old primary key) unique. Then the trigram FTS5 table `audit_fts` over the arguments and result
 * previews, built once from the copied rows. Room creates the index's sync triggers after migrations, as for
 * `message_fts`. A manual migration: Room's AutoMigration refuses a new NOT NULL column without a default, and a
 * default would give every copied row the same `seq`. Registered in [DatabaseModule].
 */
object ActivitySearchMigration : Migration(20, 21) {
    override suspend fun migrate(connection: SQLiteConnection) {
        STATEMENTS.forEach(connection::execSQL)
    }

    /** The audit columns both versions have, in the order they're copied. */
    private const val COLUMNS = "`id`, `conversationId`, `callId`, `toolName`, `argumentsJson`, `decision`, `resultPreview`, `isError`, `startedAt`, `finishedAt`"

    /** What the migration runs, in order; the tests run the same statements. */
    val STATEMENTS = listOf(
        "CREATE TABLE IF NOT EXISTS `_new_audit_log` (`id` TEXT NOT NULL, `conversationId` TEXT NOT NULL, `callId` TEXT NOT NULL, " +
            "`toolName` TEXT NOT NULL, `argumentsJson` TEXT NOT NULL, `decision` TEXT NOT NULL, `resultPreview` TEXT NOT NULL, " +
            "`isError` INTEGER NOT NULL, `startedAt` INTEGER NOT NULL, `finishedAt` INTEGER NOT NULL, `seq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)",
        "INSERT INTO `_new_audit_log` ($COLUMNS) SELECT $COLUMNS FROM `audit_log` ORDER BY `startedAt`, `rowid`",
        "DROP TABLE `audit_log`",
        "ALTER TABLE `_new_audit_log` RENAME TO `audit_log`",
        "CREATE INDEX IF NOT EXISTS `index_audit_log_conversationId` ON `audit_log` (`conversationId`)",
        "CREATE INDEX IF NOT EXISTS `index_audit_log_startedAt` ON `audit_log` (`startedAt`)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_audit_log_id` ON `audit_log` (`id`)",
        "CREATE INDEX IF NOT EXISTS `index_audit_log_toolName` ON `audit_log` (`toolName`)",
        "CREATE VIRTUAL TABLE IF NOT EXISTS `audit_fts` USING FTS5(`argumentsJson`, `resultPreview`, tokenize=`trigram`, " +
            "content=`audit_log`, content_rowid=`seq`)",
        // Re-reads every row of audit_log into the index (FTS5's 'rebuild' command).
        "INSERT INTO audit_fts(audit_fts) VALUES('rebuild')",
    )
}

/**
 * v25 adds run-chat retention (docs/design/scheduled-runs.md, "Run chats"): `scheduled_tasks.keepRuns` and
 * `conversations.runOfTaskId` with its index. A manual migration: Room's AutoMigration rebuilds `conversations` for a
 * new index (a copy of every chat with its frozen prompt, and a DROP of the table every other one points at), where
 * two ALTER TABLEs and a CREATE INDEX give the same schema. Registered in [DatabaseModule].
 *
 * Run chats from before become their task's again when they still have the title the run gave them
 * ("Scheduled: <task> · <date>" or "Event: <task> · <date>") and aren't pinned: one the user renamed or pinned stays
 * theirs. Where task titles collide, the longest matching title wins, then the oldest task.
 *
 * Released in 0.5.0, so its statements stay as they are. SQL can't tell a date from a user's words, so this also links a
 * chat the user renamed only after the task's title; `RunRetention` unlinks those once, before it deletes anything (#856).
 */
object RunRetentionMigration : Migration(RUN_RETENTION_FROM, RUN_RETENTION_TO) {
    override suspend fun migrate(connection: SQLiteConnection) {
        STATEMENTS.forEach(connection::execSQL)
    }

    /** `substr` rather than `LIKE`, so a `%` or `_` in a task's title is matched as itself. */
    const val BACKFILL_RUN_CHATS = "UPDATE conversations SET runOfTaskId = (SELECT t.id FROM scheduled_tasks t " +
        "WHERE substr(conversations.title, 1, length('Scheduled: ' || t.title || ' · ')) = 'Scheduled: ' || t.title || ' · ' " +
        "OR substr(conversations.title, 1, length('Event: ' || t.title || ' · ')) = 'Event: ' || t.title || ' · ' " +
        "ORDER BY length(t.title) DESC, t.createdAt, t.id LIMIT 1) " +
        "WHERE parentConversationId IS NULL AND hidden = 0 AND pinned = 0 AND (title LIKE 'Scheduled: %' OR title LIKE 'Event: %') " +
        // A fork of a run chat ("… (fork)", ConversationRepository.forkTitle) is the user's own chat.
        "AND title NOT LIKE '% (fork)'"

    /** What the migration runs, in order; the tests run the same statements. */
    val STATEMENTS = listOf(
        "ALTER TABLE `scheduled_tasks` ADD COLUMN `keepRuns` INTEGER NOT NULL DEFAULT 50",
        "ALTER TABLE `conversations` ADD COLUMN `runOfTaskId` TEXT DEFAULT NULL",
        "CREATE INDEX IF NOT EXISTS `index_conversations_runOfTaskId` ON `conversations` (`runOfTaskId`)",
        BACKFILL_RUN_CHATS,
    )
}

private const val RUN_RETENTION_FROM = 24
private const val RUN_RETENTION_TO = 25

/**
 * v26 adds quiet runs (docs/design/scheduled-runs.md, "Notify"): `scheduled_tasks.notifyMode` and `lastNoNews`. Two
 * ALTER TABLEs, so a manual migration like [RunRetentionMigration]. Tasks from before keep notifying after every run.
 * Registered in [DatabaseModule].
 */
object QuietRunsMigration : Migration(QUIET_RUNS_FROM, QUIET_RUNS_TO) {
    override suspend fun migrate(connection: SQLiteConnection) {
        STATEMENTS.forEach(connection::execSQL)
    }

    /** What the migration runs, in order; the tests run the same statements. */
    val STATEMENTS = listOf(
        "ALTER TABLE `scheduled_tasks` ADD COLUMN `notifyMode` TEXT NOT NULL DEFAULT 'ALWAYS'",
        "ALTER TABLE `scheduled_tasks` ADD COLUMN `lastNoNews` INTEGER NOT NULL DEFAULT 0",
    )
}

private const val QUIET_RUNS_FROM = 25
private const val QUIET_RUNS_TO = 26

/**
 * v27 adds the reach-me outbox (docs/design/reach-me-channels.md, "Outbox"): the `reach_me_outbox` table and its two
 * indices. A new table only, so AutoMigration would do; a manual one like [QuietRunsMigration] keeps the statements in
 * one place, where the migration test runs them too. Nothing existing changes. Registered in [DatabaseModule].
 */
object ReachMeOutboxMigration : Migration(OUTBOX_FROM, OUTBOX_TO) {
    override suspend fun migrate(connection: SQLiteConnection) {
        STATEMENTS.forEach(connection::execSQL)
    }

    /** What the migration runs, in order; the tests run the same statements. */
    val STATEMENTS = listOf(
        "CREATE TABLE IF NOT EXISTS `reach_me_outbox` (`id` TEXT NOT NULL, `taskId` TEXT NOT NULL, `conversationId` TEXT NOT NULL, " +
            "`channel` TEXT NOT NULL, `title` TEXT, `body` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `expiresAt` INTEGER NOT NULL, " +
            "`attempts` INTEGER NOT NULL, `nextAttemptAt` INTEGER NOT NULL, `state` TEXT NOT NULL, `lastError` TEXT, " +
            "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `index_reach_me_outbox_taskId` ON `reach_me_outbox` (`taskId`)",
        "CREATE INDEX IF NOT EXISTS `index_reach_me_outbox_state_nextAttemptAt` ON `reach_me_outbox` (`state`, `nextAttemptAt`)",
    )
}

private const val OUTBOX_FROM = 26
private const val OUTBOX_TO = 27

/**
 * v28 indexes `task_runs` on `endedAt` and `startedAt` (#719): [TaskRunDao.open], run at every start to close runs
 * the app was killed in, and [TaskRunDao.observeAgentSpend], over a period, scanned every run before. Two indices
 * only, so AutoMigration would do; a manual one like [ReachMeOutboxMigration] keeps the statements where the migration
 * test runs them too. Nothing existing changes. Registered in [DatabaseModule].
 */
object TaskRunIndexMigration : Migration(TASK_RUN_INDEX_FROM, TASK_RUN_INDEX_TO) {
    override suspend fun migrate(connection: SQLiteConnection) {
        STATEMENTS.forEach(connection::execSQL)
    }

    /** What the migration runs, in order; the tests run the same statements. */
    val STATEMENTS = listOf(
        "CREATE INDEX IF NOT EXISTS `index_task_runs_endedAt` ON `task_runs` (`endedAt`)",
        "CREATE INDEX IF NOT EXISTS `index_task_runs_startedAt` ON `task_runs` (`startedAt`)",
    )
}

private const val TASK_RUN_INDEX_FROM = 27
private const val TASK_RUN_INDEX_TO = 28

/**
 * v20 adds Needs you (docs/design/needs-you.md): the `proposals` table and `scheduled_tasks.lastSeenRunAt`. Every
 * task's last result counts as seen, so the update doesn't greet the user with all of them as new.
 */
class NeedsYouMigration : AutoMigrationSpec {
    override suspend fun onPostMigrate(connection: SQLiteConnection) {
        connection.execSQL(MARK_SEEN)
    }

    companion object {
        const val MARK_SEEN = "UPDATE scheduled_tasks SET lastSeenRunAt = lastRunAt"
    }
}

/**
 * v7 adds message branches. Existing chats become a single branch: each message's parent is the
 * previous message of the same chat, and the active leaf stays null (the newest message).
 */
class BranchesMigration : AutoMigrationSpec {
    override suspend fun onPostMigrate(connection: SQLiteConnection) {
        connection.execSQL(BACKFILL_PARENTS)
    }

    companion object {
        const val BACKFILL_PARENTS = "UPDATE messages SET parentId = (SELECT p.id FROM messages AS p " +
            "WHERE p.conversationId = messages.conversationId AND p.seq < messages.seq ORDER BY p.seq DESC LIMIT 1)"
    }
}

/**
 * v8 adds full-text search over messages: a plain-text `searchText` column and the FTS5 index
 * `message_fts` over it. Room adds both, and creates the index's sync triggers once migrations are
 * done. This fills `searchText` for existing messages from their JSON parts, the same way
 * `dev.locus.core.data.search.SearchText` derives it for new ones, then builds the index from it.
 * See docs/design/search.md.
 */
class SearchMigration : AutoMigrationSpec {
    override suspend fun onPostMigrate(connection: SQLiteConnection) {
        connection.execSQL(BACKFILL_SEARCH_TEXT)
        connection.execSQL(REBUILD_INDEX)
    }

    companion object {
        /**
         * User messages: the names of attached files, then the typed text; assistant replies: their text.
         * Notes Locus adds for the model (`<locus_mode>`, `<locus_result>`) are left out, as are tool
         * calls, tool results, reasoning and checkpoints. The highlight markers (U+E000, U+E001) are
         * removed so that only snippet() can produce them.
         */
        const val BACKFILL_SEARCH_TEXT = "UPDATE messages SET searchText = NULLIF(trim(replace(replace(" +
            "COALESCE((SELECT group_concat(json_extract(p.value, '$.name'), ' ' ORDER BY p.key) FROM json_each(messages.partsJson) AS p " +
            "WHERE messages.role = 'USER' AND json_extract(p.value, '$.kind') = 'attachment'), '') || ' ' || " +
            "COALESCE((SELECT group_concat(json_extract(p.value, '$.text'), '' ORDER BY p.key) FROM json_each(messages.partsJson) AS p " +
            "WHERE json_extract(p.value, '$.kind') = 'text' " +
            "AND ltrim(json_extract(p.value, '$.text'), char(32, 9, 10, 13)) NOT LIKE '<locus_mode>%' " +
            "AND ltrim(json_extract(p.value, '$.text'), char(32, 9, 10, 13)) NOT LIKE '<locus_result>%'), ''), " +
            "char(57344), ''), char(57345), ''), char(32, 9, 10, 13)), '') " +
            "WHERE role IN ('USER', 'ASSISTANT') AND json_valid(partsJson)"

        /** Re-reads every row of `messages` into the index (FTS5's 'rebuild' command). */
        const val REBUILD_INDEX = "INSERT INTO message_fts(message_fts) VALUES('rebuild')"
    }
}

/** Every migration written by hand; Room generates the rest. [DatabaseModule] registers these, and ChainedMigrationTest runs them. */
internal val MANUAL_MIGRATIONS: Array<Migration> =
    arrayOf(ActivitySearchMigration, RunRetentionMigration, QuietRunsMigration, ReachMeOutboxMigration, TaskRunIndexMigration)
