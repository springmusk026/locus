package dev.locus.core.testing

import androidx.sqlite.SQLiteException
import dev.locus.core.testing.Steps.Verdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/** [daos] behind proxies that report each writing call to [steps] ([Steps.watch]). */
internal class CountedDaos(daos: LocusDaos, private val steps: Steps) : LocusDaos {
    override val projectDao = watched(daos.projectDao)
    override val conversationDao = watched(daos.conversationDao)
    override val externalAgentChatDao = watched(daos.externalAgentChatDao)
    override val messageDao = watched(daos.messageDao)
    override val auditDao = watched(daos.auditDao)
    override val scheduledTaskDao = watched(daos.scheduledTaskDao)
    override val proposalDao = watched(daos.proposalDao)
    override val reachMeOutboxDao = watched(daos.reachMeOutboxDao)
    override val triggerEventDao = watched(daos.triggerEventDao)
    override val usageEventDao = watched(daos.usageEventDao)
    override val fileChangeDao = watched(daos.fileChangeDao)
    override val taskRunDao = watched(daos.taskRunDao)
    override val receiptDao = watched(daos.receiptDao)

    private inline fun <reified T : Any> watched(real: T): T = watched(T::class.java, real)

    private fun <T : Any> watched(type: Class<T>, real: T): T =
        type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args -> called(type, real, method, args.orEmpty()) })

    /** One call of a DAO's [method]. A suspending one gets its continuation as the last argument. */
    private fun called(type: Class<*>, real: Any, method: Method, args: Array<out Any?>): Any? {
        @Suppress("UNCHECKED_CAST")
        val caller = args.lastOrNull() as? Continuation<Any?>
        // Without one it's a Flow (or Object's own method): it writes nothing, and nobody collects it in a dead process.
        if (caller == null) return invoke(real, method, args)
        val verdict = if (method.name !in READS) steps.arrive("${type.simpleName}.${method.name}") else if (steps.alive) null else Verdict.DEAD
        return when (verdict) {
            null -> invoke(real, method, args)
            // Suspended for good: a dead process never hears back.
            Verdict.DEAD -> COROUTINE_SUSPENDED
            Verdict.FAIL -> throw SQLiteException(Steps.DISK_FULL)
            Verdict.GO, Verdict.CANCEL_THEN_GO, Verdict.GO_THEN_CANCEL -> written(real, method, args, Writing(caller, cancelAfter = verdict == Verdict.GO_THEN_CANCEL))
        }
    }

    private fun written(real: Any, method: Method, args: Array<out Any?>, writing: Writing): Any? {
        steps.writing.incrementAndGet()
        val returned = runCatching { invoke(real, method, arrayOf(*args.copyOfRange(0, args.lastIndex), writing)) }
        // Suspended: [Writing] ends it later. Otherwise it ended here, without the continuation.
        return if (returned.getOrNull() === COROUTINE_SUSPENDED) COROUTINE_SUSPENDED else writing.ended(returned).getOrThrow()
    }

    /** The [caller] of a write that went ahead, told how it ended. */
    private inner class Writing(private val caller: Continuation<Any?>, private val cancelAfter: Boolean) : Continuation<Any?> {
        override val context: CoroutineContext get() = caller.context

        override fun resumeWith(result: Result<Any?>) = caller.resumeWith(ended(result))

        /** After a [Stop.CANCELLED_AFTER], what a stored write's caller gets: cancelled, unless it can't be (`NonCancellable`). */
        fun ended(result: Result<Any?>): Result<Any?> {
            steps.writing.decrementAndGet()
            if (cancelAfter) steps.onCancel()
            steps.catchUp()
            if (!cancelAfter) return result
            val cancelled = context[Job]?.isActive == false
            return if (cancelled && result.isSuccess) Result.failure(CancellationException("Stopped as the write was stored")) else result
        }
    }

    private fun invoke(real: Any, method: Method, args: Array<out Any?>): Any? = try {
        method.invoke(real, *args)
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }

    private companion object {
        /**
         * The suspending DAO methods that only read. Room's annotations aren't kept at run time, so this is a list; a
         * method not on it counts as a write, which at worst stops at a read too. One that writes and is on it fails the
         * test ([RoomFile] sees every statement).
         */
        val READS = setOf(
            "activeLeaves", "all", "byParentCall", "bySeq", "chatExists", "children", "countChildren", "due", "existingIds", "exists",
            "findBySession", "forCalls", "forTask", "get", "head", "helpersWithStatus", "importedStamps", "lastFiredAt", "leaf",
            "linkedRuns", "links", "load", "modelOverrides", "nextDue", "open", "openRun", "orphanHelpers", "parentOf",
            "partsMentioning", "partsOf", "pendingCount", "pendingDuplicate", "quickCheck", "runChats", "search", "searchText", "stillPrunable",
            "taskForChat", "temporaryChats", "transcriptBytes", "transcriptPart", "tree", "turn", "turnSizesOldestFirst",
            "turnsNewestFirst", "usageRows", "viewRows",
        )
    }
}
