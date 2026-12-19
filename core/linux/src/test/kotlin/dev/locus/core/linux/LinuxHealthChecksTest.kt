package dev.locus.core.linux

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Each check's verdict, texts and fix, branch by branch, as [LinuxHealth.checks] produces them (written
 * before the function was split into helpers, #359). [LinuxHealthTest] has the rules in prose.
 */
class LinuxHealthChecksTest {
    private val mb = 1024L * 1024
    private val gb = 1024L * mb

    private fun res(id: Int, vararg args: Any) = EngineText.Res(id, *args)

    private fun report(
        runtime: LinuxReport.Runtime = LinuxReport.Runtime(),
        roundTrip: LinuxReport.RoundTrip? = null,
        integrity: LinuxReport.Integrity = LinuxReport.Integrity(),
        storage: LinuxReport.Storage? = null,
        memory: LinuxReport.Memory? = null,
        processes: List<LinuxReport.GuestProcess> = emptyList(),
        services: List<LinuxEnvironment.ServiceStatus> = emptyList(),
        phantom: LinuxReport.Phantom = LinuxReport.Phantom(),
        network: LinuxReport.Network? = null,
        upgrades: List<LinuxInventory.Upgrade>? = null,
        alpineVersion: String? = null,
        lastKill: AndroidKillNotice? = null,
    ) = LinuxReport(
        takenAt = 0, alpineVersion = alpineVersion, runtime = runtime, roundTrip = roundTrip, integrity = integrity, storage = storage,
        memory = memory, processes = processes, services = services, phantom = phantom, network = network, upgrades = upgrades, lastKill = lastKill,
    )

    private fun one(r: LinuxReport, id: String) = LinuxHealth.checks(r).single { it.id == id }

    private fun ids(r: LinuxReport) = LinuxHealth.checks(r).map { it.id }

    private val filesOk = HealthCheck("files", res(R.string.linux_health_files_ok_title), HealthLevel.Ok, res(R.string.linux_health_files_ok_detail))

    @Test
    fun `an empty report has only the files check`() {
        assertEquals(listOf(filesOk), LinuxHealth.checks(report()))
    }

    @Test
    fun `runtime - the missing proot, then the missing loader, then the one that isn't executable`() {
        fun runtime(r: LinuxReport.Runtime) = one(report(runtime = r), "runtime")
        val title = res(R.string.linux_health_runtime_title)
        assertEquals(
            HealthCheck("runtime", title, HealthLevel.Problem, res(R.string.linux_health_runtime_missing_proot)),
            runtime(LinuxReport.Runtime(prootPresent = false, prootExecutable = false, loaderPresent = false)),
        )
        assertEquals(
            HealthCheck("runtime", title, HealthLevel.Problem, res(R.string.linux_health_runtime_missing_loader)),
            runtime(LinuxReport.Runtime(loaderPresent = false, prootExecutable = false)),
        )
        assertEquals(
            HealthCheck("runtime", title, HealthLevel.Problem, res(R.string.linux_health_runtime_not_executable)),
            runtime(LinuxReport.Runtime(prootExecutable = false)),
        )
    }

    @Test
    fun `round trip - timed out, failed with or without output, slow and fine`() {
        fun trip(t: LinuxReport.RoundTrip) = one(report(roundTrip = t), "roundtrip")
        assertEquals(
            HealthCheck("roundtrip", res(R.string.linux_health_roundtrip_timeout_title), HealthLevel.Problem, res(R.string.linux_health_roundtrip_timeout_detail, 20L), LinuxFix.Repair),
            trip(LinuxReport.RoundTrip(ok = false, millis = 20_500, timedOut = true, detail = "ignored")),
        )
        assertEquals(
            HealthCheck(
                "roundtrip", res(R.string.linux_health_roundtrip_failed_title), HealthLevel.Problem,
                res(R.string.linux_health_roundtrip_failed_detail_output, "x".repeat(160)), LinuxFix.Repair,
            ),
            trip(LinuxReport.RoundTrip(ok = false, millis = 5, detail = "x".repeat(200))),
        )
        assertEquals(
            HealthCheck("roundtrip", res(R.string.linux_health_roundtrip_failed_title), HealthLevel.Problem, res(R.string.linux_health_roundtrip_failed_detail), LinuxFix.Repair),
            trip(LinuxReport.RoundTrip(ok = false, millis = 5)),
        )
        assertEquals(
            HealthCheck("roundtrip", res(R.string.linux_health_roundtrip_slow_title), HealthLevel.Warning, res(R.string.linux_health_roundtrip_slow_detail, 4.5)),
            trip(LinuxReport.RoundTrip(ok = true, millis = 4_500)),
        )
        assertEquals(
            HealthCheck("roundtrip", res(R.string.linux_health_roundtrip_ok_title), HealthLevel.Ok, res(R.string.linux_health_roundtrip_ok_detail, LinuxHealth.SLOW_ROUND_TRIP_MS)),
            trip(LinuxReport.RoundTrip(ok = true, millis = LinuxHealth.SLOW_ROUND_TRIP_MS)),
        )
    }

    @Test
    fun `files - what is missing, the package database, both, and how many files are named`() {
        fun files(i: LinuxReport.Integrity) = one(report(integrity = i), "files")
        val title = res(R.string.linux_health_files_damaged_title)
        assertEquals(
            HealthCheck("files", title, HealthLevel.Problem, res(R.string.linux_health_files_damaged_missing, EngineText.Plain("/a, /b")), LinuxFix.Reinstall),
            files(LinuxReport.Integrity(missing = listOf("/a", "/b"))),
        )
        assertEquals(
            HealthCheck("files", title, HealthLevel.Problem, res(R.string.linux_health_files_damaged_db), LinuxFix.Reinstall),
            files(LinuxReport.Integrity(apkDbReadable = false)),
        )
        assertEquals(
            HealthCheck("files", title, HealthLevel.Problem, res(R.string.linux_health_files_damaged_missing_and_db, EngineText.Plain("/a, /b, /c, /d")), LinuxFix.Reinstall),
            files(LinuxReport.Integrity(missing = listOf("/a", "/b", "/c", "/d"), apkDbReadable = false)),
        )
        assertEquals(
            res(R.string.linux_health_files_damaged_missing, EngineText.Plural(R.plurals.linux_health_files_more, 2, "/a, /b, /c, /d", 2)),
            files(LinuxReport.Integrity(missing = listOf("/a", "/b", "/c", "/d", "/e", "/f"))).detail,
        )
        assertEquals(filesOk, files(LinuxReport.Integrity()))
    }

    @Test
    fun `storage - full, low, caches and fine, each with its text and fix`() {
        val caches = listOf(LinuxReport.Usage("/var/cache/apk", 150 * mb))
        fun storage(free: Long, c: List<LinuxReport.Usage> = emptyList()) =
            one(report(storage = LinuxReport.Storage(400 * mb, free, 128 * gb, caches = c)), "storage")
        fun text(b: Long) = LinuxHealth.bytesText(b)

        assertEquals(
            HealthCheck("storage", res(R.string.linux_health_storage_full_title), HealthLevel.Problem, res(R.string.linux_health_storage_full_detail_caches, text(300 * mb), text(150 * mb)), LinuxFix.CleanCaches),
            storage(300 * mb, caches),
        )
        assertEquals(
            HealthCheck("storage", res(R.string.linux_health_storage_full_title), HealthLevel.Problem, res(R.string.linux_health_storage_full_detail, text(300 * mb))),
            storage(300 * mb),
        )
        assertEquals(
            HealthCheck("storage", res(R.string.linux_health_storage_low_title), HealthLevel.Warning, res(R.string.linux_health_storage_low_detail_caches, text(1 * gb), text(150 * mb)), LinuxFix.CleanCaches),
            storage(1 * gb, caches),
        )
        assertEquals(
            HealthCheck("storage", res(R.string.linux_health_storage_low_title), HealthLevel.Warning, res(R.string.linux_health_storage_low_detail, text(1 * gb))),
            storage(1 * gb),
        )
        assertEquals(
            HealthCheck("storage", res(R.string.linux_health_caches_title, text(150 * mb)), HealthLevel.Warning, res(R.string.linux_health_caches_detail), LinuxFix.CleanCaches),
            storage(40 * gb, caches),
        )
        assertEquals(
            HealthCheck("storage", res(R.string.linux_health_storage_ok_title), HealthLevel.Ok, res(R.string.linux_health_storage_ok_detail, text(400 * mb), text(40 * gb))),
            storage(40 * gb),
        )
        // The limits themselves belong to the better side.
        assertEquals(HealthLevel.Warning, storage(LinuxHealth.STORAGE_PROBLEM_BYTES).level)
        assertEquals(HealthLevel.Ok, storage(LinuxHealth.STORAGE_WARNING_BYTES).level)
        assertEquals(HealthLevel.Warning, storage(40 * gb, listOf(LinuxReport.Usage("c", LinuxHealth.CACHE_WARNING_BYTES))).level)
    }

    @Test
    fun `memory - low and fine, with what Linux holds`() {
        fun memory(m: LinuxReport.Memory, processes: List<LinuxReport.GuestProcess> = emptyList()) = one(report(memory = m, processes = processes), "memory")
        assertEquals(
            HealthCheck("memory", res(R.string.linux_health_memory_low_title), HealthLevel.Warning, res(R.string.linux_health_memory_low_detail, LinuxHealth.bytesText(500 * mb))),
            memory(LinuxReport.Memory(8 * gb, 500 * mb)),
        )
        val procs = listOf(LinuxReport.GuestProcess(1, "a", 4 * mb), LinuxReport.GuestProcess(2, "b", 6 * mb))
        assertEquals(
            HealthCheck(
                "memory", res(R.string.linux_health_memory_ok_title), HealthLevel.Ok,
                res(R.string.linux_health_memory_ok_detail, LinuxHealth.bytesText(3 * gb), LinuxHealth.bytesText(8 * gb), LinuxHealth.bytesText(10 * mb)),
            ),
            memory(LinuxReport.Memory(8 * gb, 3 * gb), procs),
        )
        assertEquals(HealthLevel.Ok, memory(LinuxReport.Memory(0, 0)).level)
        assertEquals(HealthLevel.Ok, memory(LinuxReport.Memory(100, 10)).level, "exactly a tenth is not low")
    }

    private fun killedService() = LinuxEnvironment.ServiceStatus("web", "npx serve", running = false, lostOnRestart = false, startedAt = 1, killedByAndroid = true)

    @Test
    fun `phantom - off, warning with and without a kill notice, on, and not applicable`() {
        val applies = LinuxReport.Phantom(applies = true, monitorOff = null)
        fun phantom(
            p: LinuxReport.Phantom = applies,
            services: List<LinuxEnvironment.ServiceStatus> = emptyList(),
            processes: Int = 0,
            lastKill: AndroidKillNotice? = null,
        ) = LinuxHealth.checks(report(phantom = p, services = services, processes = (1..processes).map { LinuxReport.GuestProcess(it, "sh", mb) }, lastKill = lastKill))
            .singleOrNull { it.id == "phantom" }

        val off = HealthCheck("phantom", res(R.string.linux_health_phantom_off_title), HealthLevel.Ok, res(R.string.linux_health_phantom_off_detail))
        assertEquals(off, phantom(LinuxReport.Phantom(applies = true, monitorOff = true)))
        assertEquals(off, phantom(LinuxReport.Phantom(applies = true, monitorOff = true), listOf(killedService()), processes = 25), "off wins over a kill")

        val limit = EngineText.Plural(R.plurals.linux_health_phantom_warning_detail, 3, 3)
        val warning = HealthCheck("phantom", res(R.string.linux_health_phantom_warning_title), HealthLevel.Warning, limit, LinuxFix.PhantomHelp)
        assertEquals(warning, phantom(services = listOf(killedService()), processes = 3))
        assertEquals(
            warning.copy(detail = EngineText.Plural(R.plurals.linux_health_phantom_warning_detail, LinuxHealth.PROCESS_WARNING, LinuxHealth.PROCESS_WARNING)),
            phantom(processes = LinuxHealth.PROCESS_WARNING),
        )
        assertEquals(
            warning.copy(detail = res(R.string.linux_health_two_sentences, res(R.string.linux_health_phantom_killed_terminal), limit)),
            phantom(lastKill = AndroidKillNotice("x", 1, AndroidKillNotice.Kind.Terminal), processes = 3),
        )
        assertEquals(
            res(R.string.linux_health_two_sentences, res(R.string.linux_health_phantom_killed_service, ""), EngineText.Plural(R.plurals.linux_health_phantom_warning_detail, 0, 0)),
            phantom(lastKill = AndroidKillNotice("x", 1, AndroidKillNotice.Kind.Service))?.detail,
        )

        val on = HealthCheck("phantom", res(R.string.linux_health_phantom_on_title), HealthLevel.Ok, res(R.string.linux_health_phantom_on_detail_unknown), LinuxFix.PhantomHelp)
        assertEquals(on, phantom(processes = LinuxHealth.PROCESS_WARNING - 1))
        assertEquals(on.copy(detail = res(R.string.linux_health_phantom_on_detail)), phantom(LinuxReport.Phantom(applies = true, monitorOff = false)))

        assertEquals(null, phantom(LinuxReport.Phantom(applies = false), listOf(killedService()), processes = 25))
    }

    @Test
    fun `network and the dns file`() {
        fun network(n: LinuxReport.Network) = one(report(network = n), "network")
        assertEquals(
            HealthCheck("network", res(R.string.linux_health_network_dns_title), HealthLevel.Problem, res(R.string.linux_health_network_dns_detail), LinuxFix.ResetDns),
            network(LinuxReport.Network(dnsOk = false, httpsOk = true, millis = 1)),
        )
        assertEquals(
            HealthCheck("network", res(R.string.linux_health_network_https_title), HealthLevel.Warning, res(R.string.linux_health_network_https_detail)),
            network(LinuxReport.Network(dnsOk = true, httpsOk = false, millis = 1)),
        )
        assertEquals(
            HealthCheck("network", res(R.string.linux_health_network_ok_title), HealthLevel.Ok, res(R.string.linux_health_network_ok_detail, 600L)),
            network(LinuxReport.Network(dnsOk = true, httpsOk = true, millis = 600)),
        )
        assertEquals(
            HealthCheck("dns-config", res(R.string.linux_health_dns_config_title), HealthLevel.Problem, res(R.string.linux_health_dns_config_detail), LinuxFix.ResetDns),
            one(report(integrity = LinuxReport.Integrity(resolvConfOk = false)), "dns-config"),
        )
    }

    @Test
    fun `upgrades - none, with or without a version, and some`() {
        assertEquals(
            HealthCheck("upgrades", res(R.string.linux_health_upgrades_none_title), HealthLevel.Ok, res(R.string.linux_health_upgrades_none_detail, "3.24.3")),
            one(report(upgrades = emptyList(), alpineVersion = "3.24.3"), "upgrades"),
        )
        assertEquals(res(R.string.linux_health_upgrades_none_detail, ""), one(report(upgrades = emptyList()), "upgrades").detail)
        val two = listOf(LinuxInventory.Upgrade("a", "1", "2"), LinuxInventory.Upgrade("b", "1", "2"))
        assertEquals(
            HealthCheck("upgrades", EngineText.Plural(R.plurals.linux_health_upgrades_title, 2), HealthLevel.Ok, res(R.string.linux_health_upgrades_detail), LinuxFix.OpenTerminal),
            one(report(upgrades = two), "upgrades"),
        )
    }

    @Test
    fun `the checks come worst first, each level in the order they are made`() {
        val r = report(
            runtime = LinuxReport.Runtime(prootExecutable = false),
            roundTrip = LinuxReport.RoundTrip(ok = true, millis = 4_000),
            storage = LinuxReport.Storage(400 * mb, 300 * mb, 128 * gb),
            memory = LinuxReport.Memory(8 * gb, 500 * mb),
            services = listOf(LinuxEnvironment.ServiceStatus("api", "x", running = false, lostOnRestart = false, startedAt = 1, exitCode = 1)),
            phantom = LinuxReport.Phantom(applies = true),
            processes = (1..LinuxHealth.PROCESS_WARNING).map { LinuxReport.GuestProcess(it, "sh", mb) },
            integrity = LinuxReport.Integrity(resolvConfOk = false),
            network = LinuxReport.Network(dnsOk = true, httpsOk = true, millis = 5),
            upgrades = emptyList(),
        )
        assertEquals(
            listOf("runtime", "storage", "service:api", "dns-config", "roundtrip", "memory", "phantom", "files", "network", "upgrades"),
            ids(r),
        )
        assertTrue(LinuxHealth.checks(r).zipWithNext().all { (a, b) -> a.level >= b.level })
    }
}
