package dev.locus.core.data.backup

import androidx.sqlite.execSQL
import dev.locus.core.database.DatabaseBackup
import dev.locus.core.model.Part
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertTrue

/**
 * What a backup without keys costs (#847), on a made-up database of [CHATS] chats of 20 messages each: prose, code, tool
 * calls and results of several KB, Anthropic raw payloads with thinking, Activity rows; one chat in [KEY_EVERY] with a
 * key typed into it, and a second run with no key at all. Prints file sizes, seconds per step and the heap's peak.
 * Out of the normal run: `LOCUS_BACKUP_BENCH=1` turns it on (`--rerun` so Gradle runs it again).
 */
class NoKeysBackupBenchTest {
    @get:Rule val tmp = TemporaryFolder()

    private val chats = System.getenv("LOCUS_BACKUP_BENCH_CHATS")?.toIntOrNull() ?: CHATS

    @Test
    fun `cost of a backup without keys, with keys planted and without any`() {
        assumeTrue("set LOCUS_BACKUP_BENCH=1 to run", System.getenv("LOCUS_BACKUP_BENCH") != null)
        val machine = "${Runtime.getRuntime().availableProcessors()} cores, Java ${System.getProperty("java.version")} (${System.getProperty("java.vm.name")}), " +
            "${System.getProperty("os.name")} ${System.getProperty("os.arch")}"
        val report = StringBuilder("Backup without keys, $chats chats x 20 messages, a vault of ${VAULT.size} values, heap max ${Runtime.getRuntime().maxMemory() / MB} MB\n$machine\n")
        // Realistic: a word a first look can't rule out about once in 60 words. Easy: once in 400.
        for ((oneIn, planted) in listOf(REALISTIC to true, EASY to true, REALISTIC to false)) report.append(run(oneIn, planted))
        println(report)
        File("build/bench-847.txt").writeText(report.toString())
    }

    private fun run(oneIn: Int, planted: Boolean): String {
        val live = File(tmp.newFolder(), "locus.db")
        val fixture = ChatsFixture(live)
        generate(fixture, planted, Text(oneIn))
        fixture.db.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
        fixture.close()
        val scratch = tmp.newFolder()
        val snapshot = File(scratch, DatabaseBackup.NAME)
        val heap = HeapPeak()
        val snapMs = timed { DatabaseBackup.snapshotFile(live, snapshot) }
        val snapshotBytes = snapshot.length()
        val copy = File(scratch, "copy.db").also { snapshot.copyTo(it) }
        val withKeysZipMs = timed { zip(copy, File(scratch, "with.locusbackup")) }
        heap.reset()
        val result = heap.during { SnapshotCleaner(VAULT).clean(snapshot) }
        val zipMs = timed { zip(result.file, File(scratch, "without.locusbackup")) }
        val after = snapMs + result.cleanMs + result.rebuildMs + result.vacuumMs + zipMs
        assertTrue(result.file.isFile)
        return buildString {
            val mix = if (oneIn == REALISTIC) "realistic mix (1 word in $oneIn)" else "easy mix (1 word in $oneIn)"
            appendLine(if (planted) "$mix, a key in 1 chat in $KEY_EVERY:" else "$mix, no key at all:")
            appendLine("  database ${live.length() / MB} MB, snapshot ${snapshotBytes / MB} MB, cleaned ${result.file.length() / MB} MB, rows changed ${result.rows}")
            appendLine("  snapshot ${s(snapMs)} s, clean ${s(result.cleanMs)} s, rebuild ${s(result.rebuildMs)} s, second vacuum ${s(result.vacuumMs)} s, zip+encrypt ${s(zipMs)} s")
            appendLine("  total before (snapshot, zip+encrypt) ${s(snapMs + withKeysZipMs)} s, after ${s(after)} s")
            appendLine("  heap peak during the clean ${heap.peak / MB} MB (at its start ${heap.start / MB} MB)")
        }
    }

    private fun zip(db: File, out: File) {
        val plan = BackupArchive.plan(BackupSources(db, null, tmp.newFolder(), null, vault = null))
        val manifest = BackupManifest(appVersion = "0", appVersionCode = 1, schemaVersion = ExportedSchema.version, createdAt = 0, sections = plan.sections)
        out.outputStream().buffered(256 * 1024).use { raw -> BackupCrypto.encrypt(raw, "correct horse battery".toCharArray(), iterations = 10_000).use { BackupArchive.write(it, plan, manifest) } }
    }

    private fun generate(f: ChatsFixture, planted: Boolean, text: Text) {
        val r = Random(847)
        f.db.execSQL("BEGIN")
        repeat(chats) { n ->
            val chat = "c$n"
            f.chat(chat, title = text.prose(r, 6))
            val key = if (planted && n % KEY_EVERY == 0) " my key is sk-" + "Bench" + n + "a8F3k2M9x1Lq7Wz4" else ""
            f.message(chat, "USER", f.parts(Part.Text(text.prose(r, 40) + key)), search = text.prose(r, 40) + key)
            repeat(TOOL_TURNS) { i ->
                val call = "toolu_${n}_$i"
                val args = """{"command":"${text.word(r)} --verbose ${text.word(r)}.txt"}"""
                val raw = """[{"type":"thinking","thinking":"${text.prose(r, 50)}","signature":"${text.base64(r, 200)}"},{"type":"text","text":"${text.prose(r, 20)}"},""" +
                    """{"type":"tool_use","id":"$call","name":"run_command","input":$args}]"""
                f.message(chat, "ASSISTANT", f.parts(Part.Text(text.prose(r, 20)), Part.ToolCall(call, "run_command", args)), "ANTHROPIC_MESSAGES", raw, text.prose(r, 20))
                val output = text.output(r, 3_000 + r.nextInt(5_000))
                f.message(chat, "TOOL", f.parts(Part.ToolResult(call, "run_command", output)))
                f.audit(chat, call, "run_command", args, output.take(500))
            }
            f.message(chat, "ASSISTANT", f.parts(Part.Text(text.code(r))), "ANTHROPIC_MESSAGES", null, text.prose(r, 60))
            f.message(chat, "USER", f.parts(Part.Text(text.prose(r, 15))), search = text.prose(r, 15))
            f.message(chat, "ASSISTANT", f.parts(Part.Text(text.prose(r, 80))), "ANTHROPIC_MESSAGES", null, text.prose(r, 80))
            if (n % COMMIT_EVERY == 0) f.db.execSQL("COMMIT").also { f.db.execSQL("BEGIN") }
        }
        f.db.execSQL("COMMIT")
    }

    /** Samples the heap's use every few milliseconds while [during] runs. */
    private class HeapPeak {
        private val memory = ManagementFactory.getMemoryMXBean()
        var start = 0L

        @Volatile var peak = 0L

        // A measurement: the heap at the start must hold only what is live.
        @Suppress("ExplicitGarbageCollectionCall")
        fun reset() {
            System.gc()
            start = memory.heapMemoryUsage.used
            peak = start
        }

        fun <T> during(block: () -> T): T {
            val done = CountDownLatch(1)
            val sampler = Thread {
                // Until the block ends, a reading each time the wait for that times out.
                do peak = maxOf(peak, memory.heapMemoryUsage.used) while (!done.await(SAMPLE_MS, TimeUnit.MILLISECONDS))
            }.apply { start() }
            return try { block() } finally { done.countDown(); sampler.join() }
        }
    }

    /** Made-up text in which a word a first look can't rule out comes once in [oneIn] words. */
    private class Text(private val oneIn: Int) {
        private val common = ("the of and to in is for that on with as it be by this are from at or an we can not have but which use when one " +
            "file build test config server request result value change update error function return string list map item user data line").split(' ')

        /** Words a first look can't rule out. */
        private val anchors = listOf("token", "key", "password", "secret", "https://example.com/a", "Bearer")

        fun word(r: Random) = if (r.nextInt(oneIn) == 0) anchors[r.nextInt(anchors.size)] else common[r.nextInt(common.size)]

        fun prose(r: Random, words: Int) = (0 until words).joinToString(" ") { word(r) }.replaceFirstChar { it.uppercase() } + "."

        fun base64(r: Random, n: Int) = String(CharArray(n) { base64Chars[r.nextInt(base64Chars.length)] })

        fun output(r: Random, chars: Int) = buildString { while (length < chars) append(word(r)).append(if (r.nextInt(12) == 0) "\n" else " ") }

        fun code(r: Random) = "Here is the change:\n```kotlin\nfun ${word(r)}(x: Int): Int {\n    val ${word(r)} = x * 2\n    return ${word(r)}\n}\n```\n" + prose(r, 30)

        private val base64Chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    }

    private fun timed(block: () -> Unit): Long = System.nanoTime().let { start -> block(); (System.nanoTime() - start) / 1_000_000 }

    private fun s(ms: Long) = "%.1f".format(ms / 1000.0)

    private companion object {
        const val REALISTIC = 60
        const val EASY = 400

        /** A made-up vault: API keys, a password with symbols, a JSON credential and the like. */
        val VAULT = listOf(
            "sk-" + "proj-Bench0a8F3k2M9x1Lq7Wz4Rt6Yb5Hn2", "sk-" + "ant-api03-Bench1a8F3k2M9x1Lq7Wz4", "AI" + "zaSyBench2a8F3k2M9x1Lq7Wz4Rt6Yb5Hn",
            "gh" + "p_Bench3a8F3k2M9x1Lq7Wz4Rt6Yb5Hn2Jk", "x7#Kp!2q@Lm9", "correct-horse-battery-staple", "hunter2-Bench-pw",
            "xo" + "xb-1234567890-Bench4a8F3k2M9", "gs" + "k_Bench5a8F3k2M9x1Lq7Wz4Rt6Yb5", "h" + "f_Bench6a8F3k2M9x1Lq7Wz4Rt6Yb5",
            "123456789:" + "AAHBench7a8F3k2M9x1Lq7Wz4Rt6Yb5Hn2", "Bench8-smtp-password!", "482913",
            """{"type":"service_account","private_key_id":"bench9a8f3k2m9x1","client_email":"b@p.iam.gserviceaccount.com","private_key":"-----BEGIN PRIVATE KEY-----\nMIIBench\n-----END PRIVATE KEY-----\n"}""",
            "ssh-password-Bench10",
        )

        const val CHATS = 5_000
        const val KEY_EVERY = 50
        const val TOOL_TURNS = 8
        const val COMMIT_EVERY = 200
        const val MB = 1024L * 1024
        const val SAMPLE_MS = 5L
    }
}
