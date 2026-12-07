package com.github.mc.auggiecost.service

import com.github.mc.auggiecost.data.AuggieLogParser
import com.github.mc.auggiecost.data.AuggiePathResolver
import com.github.mc.auggiecost.data.AuggieTurnRecord
import com.github.mc.auggiecost.data.BudgetStatus
import com.github.mc.auggiecost.data.MonthlyCostAggregator
import com.github.mc.auggiecost.data.MonthlyCostSummary
import com.github.mc.auggiecost.settings.AuggieCostSettings
import com.github.mc.auggiecost.settings.AuggieCostSettingsListener
import com.github.mc.auggiecost.settings.AuggieScanProbe
import com.github.mc.auggiecost.settings.AuggieScanProbeRegistry
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.wm.IdeFrame
import com.intellij.serviceContainer.NonInjectable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Application-level background service that incrementally scans local Auggie `sessions-v2` logs,
 * maintains an in-memory current-month cache, watches filesystem changes, and publishes
 * [AuggieCostSnapshot] updates via [snapshot].
 */
@Service(Service.Level.APP)
class AuggieCostService private constructor(
    private val coroutineScope: CoroutineScope,
    private val pathResolver: AuggiePathResolver,
    private val logParser: AuggieLogParser,
    private val aggregator: MonthlyCostAggregator,
    private val clock: Clock,
    private val settingsProvider: () -> AuggieCostSettings,
    private val startBackgroundWork: Boolean,
    enablePlatformIntegrations: Boolean,
) {
    constructor(coroutineScope: CoroutineScope) : this(
        coroutineScope = coroutineScope,
        pathResolver = AuggiePathResolver(),
        logParser = AuggieLogParser(),
        aggregator = MonthlyCostAggregator(),
        clock = Clock.systemDefaultZone(),
        settingsProvider = { AuggieCostSettings.getInstance() },
        startBackgroundWork = true,
        enablePlatformIntegrations = true,
    )

    @NonInjectable
    internal constructor(
        coroutineScope: CoroutineScope,
        pathResolver: AuggiePathResolver = AuggiePathResolver(),
        logParser: AuggieLogParser = AuggieLogParser(),
        aggregator: MonthlyCostAggregator = MonthlyCostAggregator(),
        clock: Clock = Clock.systemDefaultZone(),
        settingsProvider: () -> AuggieCostSettings = { AuggieCostSettings() },
        startBackgroundWork: Boolean = false,
    ) : this(
        coroutineScope = coroutineScope,
        pathResolver = pathResolver,
        logParser = logParser,
        aggregator = aggregator,
        clock = clock,
        settingsProvider = settingsProvider,
        startBackgroundWork = startBackgroundWork,
        enablePlatformIntegrations = false,
    )

    internal data class CachedFileSnapshot(
        val parsedByteOffset: Long,
        val fileSize: Long,
        val isNonJson: Boolean,
        val turnCount: Int,
    )

    internal data class ScanMetrics(
        val fullParseCount: Int = 0,
        val incrementalParseCount: Int = 0,
        val cacheHitCount: Int = 0,
        val skippedOldFileCount: Int = 0,
        val lastIncrementalStartOffsets: Map<Path, Long> = emptyMap(),
    )

    private data class CachedFileEntry(
        val mtimeMillis: Long,
        val fileSize: Long,
        val parsedByteOffset: Long,
        val isNonJson: Boolean,
        val sessionCwd: String?,
        val sessionId: String?,
        val monthKey: YearMonth,
        val zoneId: ZoneId,
        val turns: List<AuggieTurnRecord>,
    )

    private val refreshMutex = Mutex()
    private val fileCache = ConcurrentHashMap<Path, CachedFileEntry>()
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)
    private val settingsGeneration = MutableStateFlow(0L)

    private val _snapshot: MutableStateFlow<AuggieCostSnapshot>
    val snapshot: StateFlow<AuggieCostSnapshot>

    @Volatile
    internal var lastScanMetrics: ScanMetrics = ScanMetrics()
        private set

    init {
        val initialSettings = runCatching { settingsProvider() }.getOrNull()
        val initialZone = initialSettings?.effectiveZoneId() ?: clock.zone
        val initialDate = Instant.now(clock).atZone(initialZone).toLocalDate()
        _snapshot = MutableStateFlow(
            AuggieCostSnapshot.initial(
                targetDate = initialDate,
                zoneId = initialZone,
                budgetUsd = initialSettings?.parsedMonthlyBudget(),
                warningThresholdPercent = initialSettings?.effectiveWarningThresholdPercent()
                    ?: MonthlyCostAggregator.DEFAULT_WARNING_THRESHOLD_PERCENT,
                systemAndCePercent = initialSettings?.effectiveSystemAndContextEnginePercent(),
                criticalThresholdPercent = initialSettings?.effectiveCriticalThresholdPercent()
                    ?: MonthlyCostAggregator.DEFAULT_CRITICAL_THRESHOLD_PERCENT,
            ),
        )
        snapshot = _snapshot.asStateFlow()

        val probe = AuggieScanProbe { customPath -> probe(customPath) }
        AuggieScanProbeRegistry.register(probe)
        coroutineScope.coroutineContext[Job]?.invokeOnCompletion {
            AuggieScanProbeRegistry.unregister(probe)
        }

        if (enablePlatformIntegrations) {
            subscribeToApplicationBus()
        }

        if (startBackgroundWork) {
            startRefreshLoop()
            startPeriodicLoop()
            startWatchServiceLoop()
            requestRefresh()
        }
    }

    /**
     * Schedules an asynchronous background refresh, coalescing rapid bursts into a single scan.
     */
    fun requestRefresh() {
        refreshRequests.trySend(Unit)
    }

    /**
     * Executes a single-flight incremental scan on [Dispatchers.IO] and updates [snapshot].
     */
    suspend fun refreshNow(): AuggieCostSnapshot = refreshMutex.withLock {
        withContext(Dispatchers.IO) {
            scanAndPublish()
        }
    }

    /**
     * Runs a diagnostic scan for [customPath] (or auto-detected roots when null/blank) using
     * current settings and returns a human-readable summary string.
     */
    fun probe(customPath: String?): String {
        val settings = settingsProvider()
        val zoneId = settings.effectiveZoneId()
        val now = Instant.now(clock)
        val targetDate = now.atZone(zoneId).toLocalDate()
        val targetMonth = YearMonth.from(targetDate)
        val mtimeCutoffMillis = monthStartCutoffMillis(targetMonth, zoneId)

        val trimmedCustom = customPath?.trim()?.takeIf { it.isNotEmpty() }
        val roots = pathResolver.resolveRoots(trimmedCustom)
        if (roots.isEmpty()) {
            return if (trimmedCustom != null) {
                "No sessions-v2 directory found at '$trimmedCustom'"
            } else {
                "No sessions-v2 directory found"
            }
        }

        val files = pathResolver.discoverSessionFiles(roots)
        val turns = mutableListOf<AuggieTurnRecord>()
        for (file in files) {
            val attrs = readFileAttributesOrNull(file) ?: continue
            if (!attrs.isRegularFile) continue
            if (attrs.lastModifiedTime().toMillis() < mtimeCutoffMillis) continue

            try {
                val parsed = logParser.parseFile(file, startOffset = 0L)
                if (!parsed.isNonJson) {
                    for (turn in parsed.turns) {
                        if (isTurnInMonth(turn, targetMonth, zoneId)) {
                            turns.add(turn)
                        }
                    }
                }
            } catch (ex: IOException) {
                LOG.debug("Skipping unreadable file during probe: $file (${ex.message})", ex)
            }
        }

        val summary = aggregator.aggregate(
            turns = turns,
            targetDate = targetDate,
            zoneId = zoneId,
            monthlyBudgetUsd = settings.parsedMonthlyBudget(),
            warningThresholdPercent = settings.effectiveWarningThresholdPercent(),
            projectFilter = null,
            systemAndCeOverheadPercent = settings.effectiveSystemAndContextEnginePercent(),
            criticalThresholdPercent = settings.effectiveCriticalThresholdPercent(),
        )

        val monthLabel = MONTH_ABBR_FORMATTER.format(summary.yearMonth)
        val costFormatted = MonthlyCostAggregator.formatUsd(
            summary.monthlyCostUsd,
            settings.effectiveDecimalPlaces(),
        )
        val fileWord = if (files.size == 1) "file" else "files"
        val rootWord = if (roots.size == 1) "root" else "roots"
        val reqWord = if (summary.monthlyRequests == 1) "request" else "requests"
        val rootsDisplay = roots.joinToString(", ") { formatRootForDisplay(it) }
        val overheadSuffix = summary.systemAndCePercent?.let { percent ->
            " (incl. ${MonthlyCostAggregator.formatPercent(percent)}% System & CE)"
        }.orEmpty()

        return "Found ${files.size} $fileWord in ${roots.size} $rootWord ($rootsDisplay) \u2014 $monthLabel: $costFormatted$overheadSuffix (${summary.monthlyRequests} $reqWord)"
    }

    internal fun cachedEntrySnapshot(path: Path): CachedFileSnapshot? {
        val canonical = canonicalPathOrSelf(path)
        val entry = fileCache[canonical] ?: return null
        return CachedFileSnapshot(
            parsedByteOffset = entry.parsedByteOffset,
            fileSize = entry.fileSize,
            isNonJson = entry.isNonJson,
            turnCount = entry.turns.size,
        )
    }

    internal fun onSettingsChanged() {
        settingsGeneration.value = settingsGeneration.value + 1L
        requestRefresh()
    }

    private fun subscribeToApplicationBus() {
        val app = ApplicationManager.getApplication() ?: return
        if (app.isDisposed) return
        val connection = app.messageBus.connect(coroutineScope)
        connection.subscribe(
            AuggieCostSettingsListener.TOPIC,
            object : AuggieCostSettingsListener {
                override fun onSettingsChanged() {
                    this@AuggieCostService.onSettingsChanged()
                }
            },
        )
        connection.subscribe(
            ApplicationActivationListener.TOPIC,
            object : ApplicationActivationListener {
                override fun applicationActivated(ideFrame: IdeFrame) {
                    requestRefresh()
                }
            },
        )
    }

    private fun startRefreshLoop() {
        coroutineScope.launch(Dispatchers.IO) {
            for (@Suppress("UNUSED_VARIABLE") trigger in refreshRequests) {
                if (!isActive) break
                try {
                    refreshNow()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Unexpected error during Auggie cost refresh", e)
                }
            }
        }
    }

    private fun startPeriodicLoop() {
        coroutineScope.launch(Dispatchers.IO) {
            var lastObservedDate: LocalDate? = null
            while (isActive) {
                val settings = settingsProvider()
                val zoneId = settings.effectiveZoneId()
                val now = Instant.now(clock)
                val today = now.atZone(zoneId).toLocalDate()
                if (lastObservedDate != null && today != lastObservedDate) {
                    requestRefresh()
                }
                lastObservedDate = today

                val intervalMs = settings.effectiveRefreshIntervalSeconds() * 1000L
                val millisUntilMidnight = today.plusDays(1)
                    .atStartOfDay(zoneId)
                    .toInstant()
                    .toEpochMilli() - now.toEpochMilli()
                val waitMs = if (millisUntilMidnight > 0L) {
                    minOf(intervalMs, millisUntilMidnight + MIDNIGHT_ROLLOVER_BUFFER_MS)
                } else {
                    intervalMs
                }.coerceAtLeast(MIN_WAIT_MS)

                val observedGen = settingsGeneration.value
                val wokenBySettings = withTimeoutOrNull(waitMs) {
                    settingsGeneration.first { it != observedGen }
                } != null

                if (isActive && !wokenBySettings) {
                    requestRefresh()
                }
            }
        }
    }

    private fun startWatchServiceLoop() {
        coroutineScope.launch(Dispatchers.IO) {
            while (isActive) {
                val observedGeneration = settingsGeneration.value
                val customPath = settingsProvider().effectiveCustomSessionsPath()
                val roots = pathResolver.resolveRoots(customPath)
                if (roots.isEmpty()) {
                    withTimeoutOrNull(MISSING_ROOT_POLL_MS) {
                        settingsGeneration.first { it != observedGeneration }
                    }
                    continue
                }

                try {
                    watchRootsUntilChanged(roots, observedGeneration, customPath)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ClosedWatchServiceException) {
                    if (!isActive) break
                } catch (e: Exception) {
                    LOG.warn("WatchService disabled or failed; falling back to periodic refresh: ${e.message}", e)
                    withTimeoutOrNull(WATCHER_FALLBACK_RETRY_MS) {
                        settingsGeneration.first { it != observedGeneration }
                    }
                }
            }
        }
    }

    private suspend fun watchRootsUntilChanged(
        roots: List<Path>,
        initialGeneration: Long,
        initialCustomPath: String?,
    ) {
        val watchService = FileSystems.getDefault().newWatchService()
        val job = currentCoroutineContext()[Job]
        val closeHandle = job?.invokeOnCompletion {
            runCatching { watchService.close() }
        }
        try {
            watchService.use { ws ->
                val watchKeys = HashMap<WatchKey, Path>()
                for (root in roots) {
                    registerDirectoryTree(ws, root, watchKeys)
                }
                if (watchKeys.isEmpty()) {
                    withTimeoutOrNull(MISSING_ROOT_POLL_MS) {
                        settingsGeneration.first { it != initialGeneration }
                    }
                    return
                }

                while (currentCoroutineContext().isActive) {
                    val key = ws.poll(WATCH_POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    if (!currentCoroutineContext().isActive) break

                    if (settingsGeneration.value != initialGeneration) {
                        val updatedCustomPath = settingsProvider().effectiveCustomSessionsPath()
                        val updatedRoots = pathResolver.resolveRoots(updatedCustomPath)
                        if (updatedCustomPath != initialCustomPath || updatedRoots != roots) {
                            break
                        }
                    }

                    if (key == null) {
                        // Also check if roots vanished or new root appeared when auto-detecting
                        if (initialCustomPath == null && pathResolver.resolveRoots(null) != roots) {
                            break
                        }
                        continue
                    }

                    var relevantEvent = processWatchKeyEvents(ws, key, watchKeys)
                    if (!key.reset()) {
                        watchKeys.remove(key)
                    }

                    if (relevantEvent) {
                        // Debounce rapid burst writes for ~750ms while draining further queued watch events
                        val debounceDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WATCH_DEBOUNCE_MS)
                        while (currentCoroutineContext().isActive) {
                            val remainingMs = TimeUnit.NANOSECONDS.toMillis(debounceDeadline - System.nanoTime())
                            if (remainingMs <= 0L) break
                            val nextKey = ws.poll(minOf(remainingMs, 150L), TimeUnit.MILLISECONDS)
                            if (nextKey != null) {
                                if (processWatchKeyEvents(ws, nextKey, watchKeys)) {
                                    relevantEvent = true
                                }
                                if (!nextKey.reset()) {
                                    watchKeys.remove(nextKey)
                                }
                            } else {
                                delay(minOf(remainingMs, 50L))
                            }
                        }
                        if (currentCoroutineContext().isActive) {
                            requestRefresh()
                        }
                    }

                    if (watchKeys.isEmpty()) {
                        break
                    }
                }
            }
        } finally {
            closeHandle?.dispose()
        }
    }

    private fun processWatchKeyEvents(
        watchService: WatchService,
        key: WatchKey,
        watchKeys: MutableMap<WatchKey, Path>,
    ): Boolean {
        val dir = watchKeys[key]
        var relevant = false
        for (event in key.pollEvents()) {
            val kind = event.kind()
            if (kind == StandardWatchEventKinds.OVERFLOW) {
                relevant = true
                continue
            }
            val relative = event.context() as? Path ?: continue
            if (AuggiePathResolver.isOsMetadataFile(relative)) {
                continue
            }
            relevant = true
            if (kind == StandardWatchEventKinds.ENTRY_CREATE && dir != null) {
                val created = dir.resolve(relative)
                if (Files.isDirectory(created)) {
                    registerDirectoryTree(watchService, created, watchKeys)
                }
            }
        }
        return relevant
    }

    private fun registerDirectoryTree(
        watchService: WatchService,
        root: Path,
        watchKeys: MutableMap<WatchKey, Path>,
    ) {
        if (!Files.isDirectory(root)) return
        try {
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        try {
                            val key = dir.register(
                                watchService,
                                StandardWatchEventKinds.ENTRY_CREATE,
                                StandardWatchEventKinds.ENTRY_MODIFY,
                                StandardWatchEventKinds.ENTRY_DELETE,
                            )
                            watchKeys[key] = dir
                        } catch (ex: IOException) {
                            LOG.debug("Unable to watch directory $dir: ${ex.message}", ex)
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                        LOG.debug("Skipping inaccessible directory during watch registration: $file", exc)
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        } catch (ex: IOException) {
            LOG.debug("Failed registering directory tree $root for watch: ${ex.message}", ex)
        }
    }

    private fun scanAndPublish(): AuggieCostSnapshot {
        val settings = settingsProvider()
        val zoneId = settings.effectiveZoneId()
        val now = Instant.now(clock)
        val targetDate = now.atZone(zoneId).toLocalDate()
        val currentMonth = YearMonth.from(targetDate)
        val mtimeCutoffMillis = monthStartCutoffMillis(currentMonth, zoneId)
        val budgetUsd = settings.parsedMonthlyBudget()
        val warningThreshold = settings.effectiveWarningThresholdPercent()
        val criticalThreshold = settings.effectiveCriticalThresholdPercent()
        val systemAndCePercent = settings.effectiveSystemAndContextEnginePercent()

        return try {
            val roots = pathResolver.resolveRoots(settings.effectiveCustomSessionsPath())
            val discoveredFiles = pathResolver.discoverSessionFiles(roots)
            val discoveredSet = discoveredFiles.toHashSet()

            // Prune deleted files or files from roots no longer active
            fileCache.keys.retainAll(discoveredSet)

            var fullParseCount = 0
            var incrementalParseCount = 0
            var cacheHitCount = 0
            var skippedOldFileCount = 0
            val incrementalOffsets = LinkedHashMap<Path, Long>()

            val currentMonthTurns = mutableListOf<AuggieTurnRecord>()
            var parsedJsonFileCount = 0

            for (file in discoveredFiles) {
                val attrs = readFileAttributesOrNull(file) ?: continue
                if (!attrs.isRegularFile) continue
                val mtimeMillis = attrs.lastModifiedTime().toMillis()
                val fileSize = attrs.size()
                val cached = fileCache[file]

                if (cached != null &&
                    cached.monthKey == currentMonth &&
                    cached.zoneId == zoneId
                ) {
                    if (cached.mtimeMillis == mtimeMillis && cached.fileSize == fileSize) {
                        cacheHitCount++
                        if (!cached.isNonJson) {
                            parsedJsonFileCount++
                            currentMonthTurns.addAll(cached.turns)
                        }
                        continue
                    }

                    if (!cached.isNonJson &&
                        fileSize > cached.fileSize &&
                        fileSize > cached.parsedByteOffset
                    ) {
                        val appended = try {
                            logParser.parseFile(
                                path = file,
                                startOffset = cached.parsedByteOffset,
                                initialSessionCwd = cached.sessionCwd,
                                initialSessionId = cached.sessionId,
                            )
                        } catch (ex: IOException) {
                            LOG.debug("Failed incremental parse of $file: ${ex.message}", ex)
                            fileCache.remove(file)
                            continue
                        }

                        incrementalParseCount++
                        incrementalOffsets[file] = cached.parsedByteOffset

                        val addedMonthTurns = appended.turns.filter { isTurnInMonth(it, currentMonth, zoneId) }
                        val mergedTurns = if (addedMonthTurns.isEmpty()) {
                            cached.turns
                        } else {
                            cached.turns + addedMonthTurns
                        }
                        val updatedEntry = CachedFileEntry(
                            mtimeMillis = mtimeMillis,
                            fileSize = fileSize,
                            parsedByteOffset = appended.nextByteOffset,
                            isNonJson = false,
                            sessionCwd = appended.sessionCwd,
                            sessionId = appended.sessionId,
                            monthKey = currentMonth,
                            zoneId = zoneId,
                            turns = mergedTurns,
                        )
                        fileCache[file] = updatedEntry
                        parsedJsonFileCount++
                        currentMonthTurns.addAll(mergedTurns)
                        continue
                    }
                } else if (mtimeMillis < mtimeCutoffMillis) {
                    // File not in current-month cache and untouched since before the month-start buffer
                    fileCache.remove(file)
                    skippedOldFileCount++
                    continue
                }

                // Full parse from offset 0 (new file, truncated/rewritten, or month/timezone changed)
                val parsed = try {
                    logParser.parseFile(file, startOffset = 0L)
                } catch (ex: IOException) {
                    LOG.debug("Failed parsing $file: ${ex.message}", ex)
                    fileCache.remove(file)
                    continue
                }

                fullParseCount++
                val monthTurns = if (parsed.isNonJson) {
                    emptyList()
                } else {
                    parsed.turns.filter { isTurnInMonth(it, currentMonth, zoneId) }
                }

                val newEntry = CachedFileEntry(
                    mtimeMillis = mtimeMillis,
                    fileSize = fileSize,
                    parsedByteOffset = parsed.nextByteOffset,
                    isNonJson = parsed.isNonJson,
                    sessionCwd = parsed.sessionCwd,
                    sessionId = parsed.sessionId,
                    monthKey = currentMonth,
                    zoneId = zoneId,
                    turns = monthTurns,
                )
                fileCache[file] = newEntry
                if (!parsed.isNonJson) {
                    parsedJsonFileCount++
                    currentMonthTurns.addAll(monthTurns)
                }
            }

            lastScanMetrics = ScanMetrics(
                fullParseCount = fullParseCount,
                incrementalParseCount = incrementalParseCount,
                cacheHitCount = cacheHitCount,
                skippedOldFileCount = skippedOldFileCount,
                lastIncrementalStartOffsets = incrementalOffsets,
            )

            val summary = aggregator.aggregate(
                turns = currentMonthTurns,
                targetDate = targetDate,
                zoneId = zoneId,
                monthlyBudgetUsd = budgetUsd,
                warningThresholdPercent = warningThreshold,
                projectFilter = null,
                systemAndCeOverheadPercent = systemAndCePercent,
                criticalThresholdPercent = criticalThreshold,
            )

            val newSnapshot = AuggieCostSnapshot(
                globalSummary = summary,
                currentMonthTurns = currentMonthTurns.toList(),
                roots = roots,
                scannedFileCount = discoveredFiles.size,
                parsedJsonFileCount = parsedJsonFileCount,
                lastUpdated = now,
                isInitialScanComplete = true,
                errorMessage = null,
                targetDate = targetDate,
                warningThresholdPercent = warningThreshold,
                criticalThresholdPercent = criticalThreshold,
            )
            _snapshot.value = newSnapshot
            maybeNotifyBudgetThreshold(summary, settings)
            newSnapshot
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("Error scanning Auggie session logs", e)
            val prev = _snapshot.value
            val fallbackSummary = aggregator.aggregate(
                turns = prev.currentMonthTurns,
                targetDate = targetDate,
                zoneId = zoneId,
                monthlyBudgetUsd = budgetUsd,
                warningThresholdPercent = warningThreshold,
                projectFilter = null,
                systemAndCeOverheadPercent = systemAndCePercent,
                criticalThresholdPercent = criticalThreshold,
            )
            val errorSnapshot = prev.copy(
                globalSummary = fallbackSummary,
                isInitialScanComplete = true,
                errorMessage = e.message ?: e::class.simpleName ?: "Scan error",
                targetDate = targetDate,
                warningThresholdPercent = warningThreshold,
                criticalThresholdPercent = criticalThreshold,
            )
            _snapshot.value = errorSnapshot
            errorSnapshot
        }
    }

    private fun maybeNotifyBudgetThreshold(summary: MonthlyCostSummary, settings: AuggieCostSettings) {
        if (!settings.state.notifyOnBudgetThreshold) return
        val budgetUsd = summary.budgetUsd ?: return
        val status = summary.budgetStatus
        val newRank = budgetAlertRank(status)
        if (newRank == 0) return

        val monthKey = summary.yearMonth.toString()
        val lastMonth = settings.state.lastNotifiedMonth
        val lastLevel = settings.state.lastNotifiedLevel
        if (lastMonth == monthKey) {
            val lastRank = budgetAlertRank(lastLevel)
            if (lastRank >= newRank) {
                return
            }
        }

        val app = ApplicationManager.getApplication() ?: return
        if (app.isDisposed) return
        val group = runCatching {
            NotificationGroupManager.getInstance()?.getNotificationGroup(NOTIFICATION_GROUP_ID)
        }.getOrNull() ?: return

        val decimals = settings.effectiveDecimalPlaces()
        val spentStr = MonthlyCostAggregator.formatUsd(summary.monthlyCostUsd, decimals)
        val budgetStr = MonthlyCostAggregator.formatUsd(budgetUsd, decimals)
        val percentStr = summary.budgetUsagePercent?.toPlainString() ?: "0"
        val monthLabel = MONTH_ABBR_FORMATTER.format(summary.yearMonth)

        val (title, type) = when (status) {
            BudgetStatus.EXCEEDED -> "Auggie Monthly Budget Exceeded" to NotificationType.ERROR
            BudgetStatus.CRITICAL -> "Auggie Monthly Budget Critical" to NotificationType.ERROR
            BudgetStatus.WARNING -> "Auggie Monthly Budget Warning" to NotificationType.WARNING
            else -> return
        }
        val overheadNote = summary.systemAndCePercent?.let { percent ->
            " (incl. ${MonthlyCostAggregator.formatPercent(percent)}% System & Context Engine)"
        }.orEmpty()
        val content = "Local Auggie spend for $monthLabel reached $spentStr of $budgetStr ($percentStr%)$overheadNote."

        group.createNotification(title, content, type).notify(null)
        settings.state.lastNotifiedMonth = monthKey
        settings.state.lastNotifiedLevel = status.name
    }

    private fun budgetAlertRank(status: BudgetStatus): Int = when (status) {
        BudgetStatus.WARNING -> 1
        BudgetStatus.CRITICAL -> 2
        BudgetStatus.EXCEEDED -> 3
        else -> 0
    }

    private fun budgetAlertRank(levelName: String?): Int = when (levelName) {
        BudgetStatus.WARNING.name -> 1
        BudgetStatus.CRITICAL.name -> 2
        BudgetStatus.EXCEEDED.name -> 3
        else -> 0
    }

    private fun readFileAttributesOrNull(path: Path): BasicFileAttributes? =
        try {
            Files.readAttributes(path, BasicFileAttributes::class.java)
        } catch (ex: IOException) {
            LOG.debug("Skipping inaccessible file $path: ${ex.message}", ex)
            fileCache.remove(path)
            null
        }

    private fun canonicalPathOrSelf(path: Path): Path =
        try {
            path.toRealPath()
        } catch (_: IOException) {
            path.toAbsolutePath().normalize()
        }

    private fun formatRootForDisplay(root: Path): String {
        if (root.fileSystem != FileSystems.getDefault()) return root.toString()
        val home = System.getProperty("user.home")?.trim()?.takeIf { it.isNotEmpty() } ?: return root.toString()
        return try {
            val homePath = Path.of(home).toRealPath()
            if (root.startsWith(homePath)) {
                val rel = homePath.relativize(root).toString()
                if (rel.isEmpty()) "~" else "~/$rel"
            } else {
                root.toString()
            }
        } catch (_: Exception) {
            root.toString()
        }
    }

    companion object {
        const val NOTIFICATION_GROUP_ID = "Auggie Monthly Cost"

        private val LOG = Logger.getInstance(AuggieCostService::class.java)
        private val MONTH_ABBR_FORMATTER = DateTimeFormatter.ofPattern("MMM yyyy", Locale.US)

        private const val CLOCK_SKEW_BUFFER_SECONDS = 86_400L
        private const val MIDNIGHT_ROLLOVER_BUFFER_MS = 250L
        private const val MIN_WAIT_MS = 1_000L
        private const val WATCH_POLL_TIMEOUT_MS = 500L
        private const val WATCH_DEBOUNCE_MS = 750L
        private const val MISSING_ROOT_POLL_MS = 15_000L
        private const val WATCHER_FALLBACK_RETRY_MS = 30_000L

        /** Returns the application-level [AuggieCostService] instance. */
        fun getInstance(): AuggieCostService =
            ApplicationManager.getApplication().getService(AuggieCostService::class.java)

        internal fun monthStartCutoffMillis(month: YearMonth, zoneId: ZoneId): Long =
            month.atDay(1)
                .atStartOfDay(zoneId)
                .toInstant()
                .minusSeconds(CLOCK_SKEW_BUFFER_SECONDS)
                .toEpochMilli()

        private fun isTurnInMonth(turn: AuggieTurnRecord, month: YearMonth, zoneId: ZoneId): Boolean =
            YearMonth.from(turn.timestamp.atZone(zoneId)) == month
    }
}
