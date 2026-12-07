package com.github.mc.auggiecost.service

import com.github.mc.auggiecost.data.AuggieLogParser
import com.github.mc.auggiecost.data.AuggiePathResolver
import com.github.mc.auggiecost.data.BudgetStatus
import com.github.mc.auggiecost.data.MonthlyCostAggregator
import com.github.mc.auggiecost.data.PathEnvironment
import com.github.mc.auggiecost.settings.AuggieCostSettings
import com.github.mc.auggiecost.settings.AuggieScanProbeRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Clock
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset

class AuggieCostServiceTest {

    private var activeScope: CoroutineScope? = null

    @AfterEach
    fun tearDown() {
        activeScope?.cancel()
        activeScope = null
        AuggieScanProbeRegistry.unregister()
    }

    @Test
    fun `incremental scanning tails appended bytes skips unchanged and non-json files and handles truncation`(@TempDir tempDir: Path) = runBlocking {
        val sessionsRoot = tempDir.resolve("sessions-v2")
        val projADir = Files.createDirectories(sessionsRoot.resolve("proj-a"))
        val projBDir = Files.createDirectories(sessionsRoot.resolve("proj-b"))

        val sessionAFile = projADir.resolve("session-a.jsonl")
        val sessionBFile = projBDir.resolve("session-b.jsonl")
        val nonJsonFile = projADir.resolve("notes.txt")
        val oldMonthFile = projADir.resolve("old-session.jsonl")

        val line1Header = """{"type":"session","id":"sess-a","timestamp":"2026-12-01T10:00:00Z","cwd":"/work/alpha"}""" + "\n"
        val line2Turn1 = assistantLine(
            entryId = "turn-1",
            txId = "tx-1",
            timestamp = "2026-12-01T10:01:00Z",
            costUsd = "1.25",
            model = "claude-sonnet-4",
            tokens = 1_000,
        )
        Files.writeString(sessionAFile, line1Header + line2Turn1)

        val sessionBContent = """{"type":"session","id":"sess-b","timestamp":"2026-12-01T11:00:00Z","cwd":"/work/beta"}""" + "\n" +
            assistantLine(
                entryId = "turn-b1",
                txId = "tx-b1",
                timestamp = "2026-12-01T11:05:00Z",
                costUsd = "2.50",
                model = "gpt-5",
                tokens = 2_000,
            )
        Files.writeString(sessionBFile, sessionBContent)

        Files.writeString(nonJsonFile, "not a json log file\njust plain text\n")

        Files.writeString(
            oldMonthFile,
            """{"type":"session","id":"sess-old","timestamp":"2026-10-15T10:00:00Z","cwd":"/work/old"}""" + "\n" +
                assistantLine(
                    entryId = "turn-old",
                    txId = "tx-old",
                    timestamp = "2026-10-15T10:01:00Z",
                    costUsd = "99.00",
                    model = "legacy",
                    tokens = 500,
                ),
        )
        // Set mtime well before 2026-12-01 - 1 day
        Files.setLastModifiedTime(oldMonthFile, FileTime.from(Instant.parse("2026-11-15T00:00:00Z")))

        val settings = AuggieCostSettings().apply {
            state.customSessionsPath = sessionsRoot.toString()
            state.useUtcTimezone = true
            state.monthlyBudgetUsd = "10.00"
            state.warningThresholdPercent = 80
            state.includeSystemAndContextEngineCost = false
        }

        val clock = MutableClock(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC)
        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { activeScope = it }
        val service = AuggieCostService(
            coroutineScope = serviceScope,
            pathResolver = AuggiePathResolver(PathEnvironment(userHome = tempDir.toString())),
            logParser = AuggieLogParser(),
            aggregator = MonthlyCostAggregator(),
            clock = clock,
            settingsProvider = { settings },
            startBackgroundWork = false,
        )

        // 1. Initial scan
        val snap1 = service.refreshNow()
        assertTrue(snap1.isInitialScanComplete)
        assertNull(snap1.errorMessage)
        assertEquals(listOf(sessionsRoot.toRealPath()), snap1.roots)
        assertEquals(4, snap1.scannedFileCount)
        assertEquals(2, snap1.parsedJsonFileCount)
        assertEquals(0, BigDecimal("3.75").compareTo(snap1.globalSummary.monthlyCostUsd))
        assertEquals(2, snap1.globalSummary.monthlyRequests)
        assertEquals(3, service.lastScanMetrics.fullParseCount) // sessionA, sessionB, nonJson
        assertEquals(1, service.lastScanMetrics.skippedOldFileCount)
        assertEquals(0, service.lastScanMetrics.incrementalParseCount)
        assertTrue(service.cachedEntrySnapshot(nonJsonFile)?.isNonJson == true)

        val initialSizeA = Files.size(sessionAFile)
        val realSessionAPath = sessionAFile.toRealPath()
        val initialParsedOffsetA = service.cachedEntrySnapshot(sessionAFile)?.parsedByteOffset
        assertEquals(initialSizeA - 1L, initialParsedOffsetA)

        // 2. Second scan with no file changes -> pure cache hits (0 parses)
        val snap2 = service.refreshNow()
        assertEquals(0, service.lastScanMetrics.fullParseCount)
        assertEquals(0, service.lastScanMetrics.incrementalParseCount)
        assertEquals(3, service.lastScanMetrics.cacheHitCount)
        assertEquals(0, BigDecimal("3.75").compareTo(snap2.globalSummary.monthlyCostUsd))

        // 3. Append a new turn to sessionAFile -> incremental tail from initialParsedOffsetA
        val line3Turn2 = assistantLine(
            entryId = "turn-2",
            txId = "tx-2",
            timestamp = "2026-12-01T11:55:00Z",
            costUsd = "0.75",
            model = "claude-sonnet-4",
            tokens = 500,
        )
        Files.writeString(sessionAFile, line1Header + line2Turn1 + line3Turn2)
        // Ensure mtime is bumped even on coarse filesystems
        Files.setLastModifiedTime(sessionAFile, FileTime.from(Instant.now().plusMillis(2_000)))

        val snap3 = service.refreshNow()
        assertEquals(1, service.lastScanMetrics.incrementalParseCount)
        assertEquals(0, service.lastScanMetrics.fullParseCount)
        assertEquals(2, service.lastScanMetrics.cacheHitCount)
        assertEquals(initialParsedOffsetA, service.lastScanMetrics.lastIncrementalStartOffsets[realSessionAPath])
        assertEquals(Files.size(sessionAFile) - 1L, service.cachedEntrySnapshot(sessionAFile)?.parsedByteOffset)
        assertEquals(0, BigDecimal("4.50").compareTo(snap3.globalSummary.monthlyCostUsd))
        assertEquals(3, snap3.globalSummary.monthlyRequests)

        // Verify appended turn inherited sessionCwd="/work/alpha" via initialSessionCwd carry-over
        val alphaOnly = snap3.summaryForScope(projectBasePath = "/work/alpha", currentProjectOnly = true)
        assertEquals(0, BigDecimal("2.00").compareTo(alphaOnly.monthlyCostUsd))
        assertEquals(2, alphaOnly.monthlyRequests)

        // 4. Truncate/rewrite sessionAFile -> full re-parse from offset 0
        val rewritten = line1Header + assistantLine(
            entryId = "turn-rewritten",
            txId = "tx-rewritten",
            timestamp = "2026-12-01T11:59:00Z",
            costUsd = "6.00",
            model = "claude-sonnet-4",
            tokens = 4_000,
        )
        Files.writeString(sessionAFile, rewritten)
        Files.setLastModifiedTime(sessionAFile, FileTime.from(Instant.now().plusMillis(4_000)))

        val snap4 = service.refreshNow()
        assertEquals(1, service.lastScanMetrics.fullParseCount)
        assertEquals(0, service.lastScanMetrics.incrementalParseCount)
        assertEquals(Files.size(sessionAFile) - 1L, service.cachedEntrySnapshot(sessionAFile)?.parsedByteOffset)
        // 6.00 (alpha rewritten) + 2.50 (beta) = 8.50 (85% of $10 budget -> WARNING)
        assertEquals(0, BigDecimal("8.50").compareTo(snap4.globalSummary.monthlyCostUsd))
        assertEquals(BudgetStatus.WARNING, snap4.globalSummary.budgetStatus)

        // 5. Delete sessionBFile -> pruned from cache & summary
        Files.delete(sessionBFile)
        val snap5 = service.refreshNow()
        assertNull(service.cachedEntrySnapshot(sessionBFile))
        assertEquals(0, BigDecimal("6.00").compareTo(snap5.globalSummary.monthlyCostUsd))
        assertEquals(1, snap5.parsedJsonFileCount)
    }

    @Test
    fun `scan probe summarizes resolved root and unregisters on scope cancellation`(@TempDir tempDir: Path) = runBlocking {
        val sessionsRoot = tempDir.resolve("sessions-v2")
        val projDir = Files.createDirectories(sessionsRoot.resolve("proj"))
        Files.writeString(
            projDir.resolve("s.jsonl"),
            """{"type":"session","id":"s1","timestamp":"2026-12-01T09:00:00Z","cwd":"/work/p"}""" + "\n" +
                assistantLine("t1", "tx1", "2026-12-01T09:01:00Z", "4.52", "gpt-5", 100),
        )

        val settings = AuggieCostSettings().apply {
            state.useUtcTimezone = true
            state.decimalPlaces = 2
        }
        val clock = MutableClock(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC)
        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { activeScope = it }
        AuggieCostService(
            coroutineScope = serviceScope,
            pathResolver = AuggiePathResolver(PathEnvironment(userHome = tempDir.toString())),
            logParser = AuggieLogParser(),
            aggregator = MonthlyCostAggregator(),
            clock = clock,
            settingsProvider = { settings },
            startBackgroundWork = false,
        )

        val registeredProbe = AuggieScanProbeRegistry.current()
        assertNotNull(registeredProbe)

        val summaryText = registeredProbe!!.probe(sessionsRoot.toString())
        assertTrue(summaryText.contains("Found 1 file in 1 root"), "Unexpected probe text: $summaryText")
        assertTrue(
            summaryText.contains("Dec 2026: \$4.97 (incl. 10% System & CE) (1 request)"),
            "Unexpected probe text: $summaryText",
        )

        settings.state.includeSystemAndContextEngineCost = false
        val rawSummaryText = registeredProbe.probe(sessionsRoot.toString())
        assertTrue(
            rawSummaryText.contains("Dec 2026: \$4.52 (1 request)"),
            "Unexpected raw probe text: $rawSummaryText",
        )

        val missingText = registeredProbe.probe(tempDir.resolve("does-not-exist").toString())
        assertTrue(missingText.startsWith("No sessions-v2 directory found"), "Unexpected missing text: $missingText")

        serviceScope.cancel()
        activeScope = null
        assertNull(AuggieScanProbeRegistry.current())
    }

    @Test
    fun `month rollover resets current month summary and summaryForScope filters projects in memory`(@TempDir tempDir: Path) = runBlocking {
        val sessionsRoot = tempDir.resolve("sessions-v2")
        val projDir = Files.createDirectories(sessionsRoot.resolve("proj"))
        Files.writeString(
            projDir.resolve("rollover.jsonl"),
            """{"type":"session","id":"s1","timestamp":"2026-12-31T23:50:00Z","cwd":"/work/app-one"}""" + "\n" +
                assistantLine("t1", "tx1", "2026-12-31T23:55:00Z", "3.00", "gpt-5", 100) +
                """{"type":"session","id":"s2","timestamp":"2026-12-31T23:56:00Z","cwd":"/work/app-two"}""" + "\n" +
                assistantLine("t2", "tx2", "2026-12-31T23:57:00Z", "7.00", "claude-sonnet-4", 200),
        )

        val settings = AuggieCostSettings().apply {
            state.customSessionsPath = sessionsRoot.toString()
            state.useUtcTimezone = true
            state.monthlyBudgetUsd = "10.00"
            state.warningThresholdPercent = 80
            state.includeSystemAndContextEngineCost = false
        }
        val clock = MutableClock(Instant.parse("2026-12-31T23:59:00Z"), ZoneOffset.UTC)
        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { activeScope = it }
        val service = AuggieCostService(
            coroutineScope = serviceScope,
            pathResolver = AuggiePathResolver(PathEnvironment(userHome = tempDir.toString())),
            logParser = AuggieLogParser(),
            aggregator = MonthlyCostAggregator(),
            clock = clock,
            settingsProvider = { settings },
            startBackgroundWork = false,
        )

        val decSnap = service.refreshNow()
        assertEquals(YearMonth.of(2026, 12), decSnap.globalSummary.yearMonth)
        assertEquals(0, BigDecimal("10.00").compareTo(decSnap.globalSummary.monthlyCostUsd))
        assertEquals(BudgetStatus.EXCEEDED, decSnap.globalSummary.budgetStatus)

        val appOneSummary = decSnap.summaryForScope("/work/app-one", currentProjectOnly = true)
        assertEquals(0, BigDecimal("3.00").compareTo(appOneSummary.monthlyCostUsd))
        assertEquals(1, appOneSummary.monthlyRequests)
        assertEquals(BudgetStatus.NORMAL, appOneSummary.budgetStatus)
        assertEquals(1, appOneSummary.byProject.size)
        assertEquals("app-one", appOneSummary.byProject.single().displayName)

        // Advance past midnight into Jan 2027
        clock.setInstant(Instant.parse("2027-01-01T00:01:00Z"))
        val janSnap = service.refreshNow()
        assertEquals(YearMonth.of(2027, 1), janSnap.globalSummary.yearMonth)
        assertEquals(0, BigDecimal.ZERO.compareTo(janSnap.globalSummary.monthlyCostUsd))
        assertEquals(0, janSnap.globalSummary.monthlyRequests)
        assertFalse(janSnap.currentMonthTurns.any())
        assertEquals(BudgetStatus.NORMAL, janSnap.globalSummary.budgetStatus)
    }

    @Test
    fun `system and context engine overhead defaults to 10 percent and updates in memory on settings change`(@TempDir tempDir: Path) = runBlocking {
        val sessionsRoot = tempDir.resolve("sessions-v2")
        val projDir = Files.createDirectories(sessionsRoot.resolve("proj"))
        Files.writeString(
            projDir.resolve("s.jsonl"),
            """{"type":"session","id":"s1","timestamp":"2026-12-01T09:00:00Z","cwd":"/work/app-one"}""" + "\n" +
                assistantLine("t1", "tx1", "2026-12-01T09:01:00Z", "10.00", "gpt-5", 100) +
                """{"type":"session","id":"s2","timestamp":"2026-12-01T10:00:00Z","cwd":"/work/app-two"}""" + "\n" +
                assistantLine("t2", "tx2", "2026-12-01T10:01:00Z", "5.00", "claude-sonnet-4", 200),
        )

        val settings = AuggieCostSettings().apply {
            state.customSessionsPath = sessionsRoot.toString()
            state.useUtcTimezone = true
            state.monthlyBudgetUsd = "16.00"
            state.warningThresholdPercent = 90
        }
        val clock = MutableClock(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC)
        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { activeScope = it }
        val service = AuggieCostService(
            coroutineScope = serviceScope,
            pathResolver = AuggiePathResolver(PathEnvironment(userHome = tempDir.toString())),
            logParser = AuggieLogParser(),
            aggregator = MonthlyCostAggregator(),
            clock = clock,
            settingsProvider = { settings },
            startBackgroundWork = false,
        )

        // Default 10%: 15.00 + 1.50 = 16.50 -> EXCEEDED vs $16.00 budget
        val defaultSnap = service.refreshNow()
        assertEquals(0, BigDecimal("10").compareTo(defaultSnap.globalSummary.systemAndCePercent))
        assertEquals(0, BigDecimal("15.00").compareTo(defaultSnap.globalSummary.rawMonthlyCostUsd))
        assertEquals(0, BigDecimal("1.50").compareTo(defaultSnap.globalSummary.systemAndCeMonthlyCostUsd))
        assertEquals(0, BigDecimal("16.50").compareTo(defaultSnap.globalSummary.monthlyCostUsd))
        assertEquals(BudgetStatus.EXCEEDED, defaultSnap.globalSummary.budgetStatus)
        assertEquals(1, service.lastScanMetrics.fullParseCount)

        // Current project scope carries the same 10% overhead
        val appOneSnap = defaultSnap.summaryForScope("/work/app-one", currentProjectOnly = true)
        assertEquals(0, BigDecimal("10").compareTo(appOneSnap.systemAndCePercent))
        assertEquals(0, BigDecimal("10.00").compareTo(appOneSnap.rawMonthlyCostUsd))
        assertEquals(0, BigDecimal("1.00").compareTo(appOneSnap.systemAndCeMonthlyCostUsd))
        assertEquals(0, BigDecimal("11.00").compareTo(appOneSnap.monthlyCostUsd))

        // Adjust to fractional 12.6% without modifying disk files -> cache hits only
        settings.state.systemAndContextEnginePercent = "12.6"
        val fractionalSnap = service.refreshNow()
        assertEquals(0, service.lastScanMetrics.fullParseCount)
        assertEquals(1, service.lastScanMetrics.cacheHitCount)
        assertEquals(0, BigDecimal("12.6").compareTo(fractionalSnap.globalSummary.systemAndCePercent))
        assertEquals(0, BigDecimal("1.89").compareTo(fractionalSnap.globalSummary.systemAndCeMonthlyCostUsd))
        assertEquals(0, BigDecimal("16.89").compareTo(fractionalSnap.globalSummary.monthlyCostUsd))

        // Disable overhead -> drops back to raw $15.00 (93.75% of $16.00 -> CRITICAL at 90% red threshold)
        settings.state.includeSystemAndContextEngineCost = false
        val disabledSnap = service.refreshNow()
        assertNull(disabledSnap.globalSummary.systemAndCePercent)
        assertEquals(0, BigDecimal("15.00").compareTo(disabledSnap.globalSummary.monthlyCostUsd))
        assertEquals(BudgetStatus.CRITICAL, disabledSnap.globalSummary.budgetStatus)
    }

    private fun assistantLine(
        entryId: String,
        txId: String,
        timestamp: String,
        costUsd: String,
        model: String,
        tokens: Long,
    ): String = """{"type":"message","id":"$entryId","timestamp":"$timestamp","message":{"role":"assistant","model":"$model","requestId":"$txId","usage":{"totalTokens":$tokens},"billingMetadata":{"cost_usd":"$costUsd","transaction_id":"$txId"}}}""" + "\n"

    private class MutableClock(
        private var currentInstant: Instant,
        private val zoneId: ZoneId,
    ) : Clock() {
        fun setInstant(instant: Instant) {
            currentInstant = instant
        }

        override fun getZone(): ZoneId = zoneId

        override fun withZone(zone: ZoneId): Clock = MutableClock(currentInstant, zone)

        override fun instant(): Instant = currentInstant
    }
}
