package dev.locus.core.testing

import android.content.Context
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import dev.locus.core.database.AuditDao
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.DatabaseBackup
import dev.locus.core.database.ExternalAgentChatDao
import dev.locus.core.database.FileChangeDao
import dev.locus.core.database.MessageDao
import dev.locus.core.database.ProjectDao
import dev.locus.core.database.ProposalDao
import dev.locus.core.database.ReachMeOutboxDao
import dev.locus.core.database.ReceiptDao
import dev.locus.core.database.ScheduledTaskDao
import dev.locus.core.database.TaskRunDao
import dev.locus.core.database.TriggerEventDao
import dev.locus.core.database.UsageEventDao
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlin.properties.PropertyDelegateProvider
import kotlin.properties.ReadOnlyProperty

/**
 * Locus's own Room database over [file], built as `DatabaseModule` builds it (Room's builder, the bundled SQLite), except
 * that its queries run in [queries], a test's dispatcher, where the app uses Dispatchers.IO. A new file gets the current
 * schema, so no migration runs. Room itself isn't on this module's compile classpath, hence the reflection. The bundled
 * SQLite needs its desktop library, which only `:core:data`'s unit tests have on their classpath.
 *
 * With [steps] it reads every statement: one that writes while no counted DAO call runs would be a write no test can
 * stop at ([Steps]), and a DAO call that writes in two transactions could be stopped between them, where no step is. Both
 * are kept in [problems], for the test to fail on.
 */
class RoomFile(context: Context, file: File, queries: CoroutineContext, private val steps: Steps? = null) : AutoCloseable {
    private val connections = CopyOnWriteArrayList<SQLiteConnection>()

    /** Writes that didn't come through [Steps], and DAO writes in more than one transaction. */
    val problems: MutableList<String> = CopyOnWriteArrayList()

    /** Typed as Any: Room's own classes, its supertype among them, can't be named here. */
    private val database: Any

    init {
        file.parentFile?.mkdirs()
        val builder = Class.forName("androidx.room3.Room").getMethod("databaseBuilder", Context::class.java, Class::class.java, String::class.java)
            .invoke(null, context, Class.forName("dev.locus.core.database.LocusDatabase"), file.absolutePath)
        val bundled = Class.forName("androidx.sqlite.driver.bundled.BundledSQLiteDriver").getConstructor().newInstance() as SQLiteDriver
        builder.javaClass.getMethod("setDriver", SQLiteDriver::class.java).invoke(builder, Watched(bundled))
        builder.javaClass.getMethod("setQueryCoroutineContext", CoroutineContext::class.java).invoke(builder, queries)
        // What Room picks by itself, except on phones with very little memory; asking Android isn't possible here.
        val journal = Class.forName("androidx.room3.RoomDatabase\$JournalMode")
        builder.javaClass.getMethod("setJournalMode", journal).invoke(builder, journal.enumConstants.first { it.toString() == "WRITE_AHEAD_LOGGING" })
        database = builder.javaClass.getMethod("build").invoke(builder)
    }

    val daos: LocusDaos = object : LocusDaos {
        override val projectDao: ProjectDao by dao()
        override val conversationDao: ConversationDao by dao()
        override val externalAgentChatDao: ExternalAgentChatDao by dao()
        override val messageDao: MessageDao by dao()
        override val auditDao: AuditDao by dao()
        override val scheduledTaskDao: ScheduledTaskDao by dao()
        override val proposalDao: ProposalDao by dao()
        override val reachMeOutboxDao: ReachMeOutboxDao by dao()
        override val triggerEventDao: TriggerEventDao by dao()
        override val usageEventDao: UsageEventDao by dao()
        override val fileChangeDao: FileChangeDao by dao()
        override val taskRunDao: TaskRunDao by dao()
        override val receiptDao: ReceiptDao by dao()
    }

    /** What a backup snapshots this database with, and a restore opens it with, as Hilt makes it. */
    val backup: DatabaseBackup = DatabaseBackup::class.java.constructors.single { it.parameterCount == 1 }.newInstance(database) as DatabaseBackup

    /** The DAO the database hands out under the property's own name. */
    private inline fun <reified T : Any> dao() = PropertyDelegateProvider<Any?, ReadOnlyProperty<Any?, T>> { _, property ->
        val dao = T::class.java.cast(database.javaClass.getMethod(property.name).invoke(database))!!
        ReadOnlyProperty { _, _ -> dao }
    }

    /** Lets go of the file as a dying process does: the connections go, and Room isn't told (its own close waits for work a dead process never ends). */
    override fun close() = connections.forEach { runCatching { it.close() } }

    private inner class Watched(private val real: SQLiteDriver) : SQLiteDriver by real {
        override fun open(fileName: String): SQLiteConnection = WatchedConnection(real.open(fileName)).also { connections += it }
    }

    private inner class WatchedConnection(private val real: SQLiteConnection) : SQLiteConnection by real {
        /** The transaction this connection wrote something in so far, and the DAO writes that ended one. */
        private var wrote = false
        private var lastEnded: String? = null

        /** Prepared and not closed: Room keeps some for reuse, and SQLite holds the file open until the last one goes. */
        private val statements: MutableSet<SQLiteStatement> = ConcurrentHashMap.newKeySet()

        override fun prepare(sql: String): SQLiteStatement {
            val statement = real.prepare(sql)
            statements += statement
            return object : SQLiteStatement by statement {
                /** Run since it was prepared or reset. Looked at then, not when prepared: Room runs a kept statement again. */
                private var begun = false

                override fun step(): Boolean {
                    if (!begun && steps?.counting == true) check(steps, sql)
                    begun = true
                    return statement.step()
                }

                override fun reset() {
                    begun = false
                    statement.reset()
                }

                override fun close() {
                    statements -= statement
                    statement.close()
                }
            }
        }

        override fun close() {
            statements.forEach { runCatching { it.close() } }
            real.close()
        }

        private fun check(steps: Steps, sql: String) {
            if (WRITES.containsMatchIn(sql) && !ROOMS_OWN.containsMatchIn(sql)) {
                wrote = true
                if (!steps.insideWrite) problems += "Not counted as a step: $sql"
            }
            if (ENDS.containsMatchIn(sql) && wrote) {
                wrote = false
                val write = steps.currentWrite
                if (write != null && write == lastEnded) problems += "$write writes in more than one transaction"
                lastEnded = write
            }
        }
    }

    private companion object {
        val WRITES = Regex("^\\s*(INSERT|UPDATE|DELETE|REPLACE)\\b", RegexOption.IGNORE_CASE)

        val ENDS = Regex("^\\s*(END|COMMIT)\\b", RegexOption.IGNORE_CASE)

        /** Room's bookkeeping: its invalidation log and its schema hash. */
        val ROOMS_OWN = Regex("room_table_modification_log|room_master_table")
    }
}
