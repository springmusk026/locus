package dev.locus.core.testing

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import org.robolectric.Shadows
import java.util.UUID

/**
 * Builds a [W] the way WorkManager would, with [create] standing in for Hilt's assisted factory. [attempt] is its
 * `runAttemptCount`: 0 the first time, one more for each retry.
 */
inline fun <reified W : ListenableWorker> testWorker(
    context: Context,
    input: Data = Data.EMPTY,
    tags: List<String> = emptyList(),
    id: UUID = UUID.randomUUID(),
    attempt: Int = 0,
    crossinline create: (Context, WorkerParameters) -> W,
): W = TestListenableWorkerBuilder.from(context, W::class.java)
    .setInputData(input)
    .setTags(tags)
    .setId(id)
    .setRunAttemptCount(attempt)
    .setWorkerFactory(
        object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                create(appContext, workerParameters)
        },
    )
    .build()

/** What the posted notifications say, title and big text. */
fun Context.postedTexts(): List<String> =
    Shadows.shadowOf(getSystemService(NotificationManager::class.java)).allNotifications.flatMap { n ->
        listOfNotNull(
            n.extras.getCharSequence(Notification.EXTRA_TITLE),
            n.extras.getCharSequence(Notification.EXTRA_TEXT),
            n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT),
        ).map { it.toString() }
    }
