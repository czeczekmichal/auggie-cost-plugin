package com.github.mc.auggiecost.ui

import com.github.mc.auggiecost.data.AuggieTurnRecord
import com.github.mc.auggiecost.data.BudgetStatus
import com.github.mc.auggiecost.data.MonthlyCostAggregator
import com.github.mc.auggiecost.service.AuggieCostService
import com.github.mc.auggiecost.service.AuggieCostSnapshot
import com.github.mc.auggiecost.settings.AuggieCostConfigurable
import com.github.mc.auggiecost.settings.AuggieCostSettings
import com.intellij.notification.NotificationGroupManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ex.ConfigurableExtensionPointUtil
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.UIUtil
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class AuggieCostStatusBarWidgetPlatformTest : BasePlatformTestCase() {

    private var savedStateSnapshot: AuggieCostSettings.State? = null

    override fun setUp() {
        super.setUp()
        savedStateSnapshot = AuggieCostSettings.State().apply {
            copyFrom(AuggieCostSettings.getInstance().state)
        }
    }

    override fun tearDown() {
        try {
            savedStateSnapshot?.let { snapshot ->
                val restored = AuggieCostSettings.State().apply { copyFrom(snapshot) }
                AuggieCostSettings.getInstance().loadState(restored)
            }
        } finally {
            super.tearDown()
        }
    }

    fun testExtensionsAndServiceRegistrationInPluginXml() {
        val widgetFactory = StatusBarWidgetFactory.EP_NAME.extensionList
            .firstOrNull { it.id == AuggieCostStatusBarWidgetFactory.WIDGET_ID }
        assertNotNull("StatusBarWidgetFactory should be registered in plugin.xml", widgetFactory)
        assertEquals(AuggieCostStatusBarWidgetFactory.DISPLAY_NAME, widgetFactory!!.displayName)
        assertTrue(widgetFactory.isAvailable(project))
        assertTrue(widgetFactory.isEnabledByDefault)
        assertTrue(widgetFactory.isConfigurable)

        val configurableEp = Configurable.APPLICATION_CONFIGURABLE.extensionList
            .firstOrNull { it.id == "com.github.mc.auggiecost.settings" }
        assertNotNull("AuggieCostConfigurable should be registered in plugin.xml", configurableEp)
        assertEquals(AuggieCostConfigurable::class.java.name, configurableEp!!.instanceClass)
        assertEquals("tools", configurableEp.parentId)

        val resolvedConfigurables = ConfigurableExtensionPointUtil.getConfigurables(null, true)
        assertTrue(resolvedConfigurables.any { it.displayName == AuggieCostConfigurable.DISPLAY_NAME })

        assertTrue(
            "Notification group should be registered in plugin.xml",
            NotificationGroupManager.getInstance().isGroupRegistered(AuggieCostService.NOTIFICATION_GROUP_ID),
        )

        val service = AuggieCostService.getInstance()
        assertNotNull(service)
        assertEquals(
            "No sessions-v2 directory found at '/tmp/auggie-missing-test-dir'",
            service.probe("/tmp/auggie-missing-test-dir"),
        )
    }

    fun testWidgetLifecycleCreationAndDisposal() {
        val factory = StatusBarWidgetFactory.EP_NAME.extensionList
            .single { it.id == AuggieCostStatusBarWidgetFactory.WIDGET_ID }

        val widget = factory.createWidget(project)
        try {
            assertEquals(AuggieCostStatusBarWidgetFactory.WIDGET_ID, widget.ID())
            assertTrue(widget is AuggieCostStatusBarWidget)
            val component = (widget as AuggieCostStatusBarWidget).getComponent()
            assertTrue(component is JBLabel)
            val labelText = (component as JBLabel).text
            assertTrue("Expected Auggie status label text, got: $labelText", labelText.startsWith("Auggie: "))
        } finally {
            factory.disposeWidget(widget)
            assertTrue((widget as AuggieCostStatusBarWidget).isWidgetDisposed())
        }
    }

    fun testPresentationFormattingAndBudgetColors() {
        val targetDate = LocalDate.of(2026, 12, 1)
        val zone = ZoneOffset.UTC
        val settings = AuggieCostSettings().apply {
            state.useUtcTimezone = true
            state.decimalPlaces = 2
            state.currentProjectOnly = false
        }

        // Before initial scan
        val initialSnap = AuggieCostSnapshot.initial(targetDate, zone, budgetUsd = null)
        val initialState = AuggieCostStatusBarWidget.computePresentationState(initialSnap, settings, project)
        assertEquals("Auggie: ...", initialState.text)
        assertEquals(AuggieCostUiFormatting.defaultStatusBarForeground(), initialState.foreground)
        assertTrue(initialState.tooltipHtml.contains("Click for breakdown (local machine only)"))

        // After initial scan with missing directory and 0 turns
        val missingDirSnap = initialSnap.copy(isInitialScanComplete = true, roots = emptyList(), lastUpdated = Instant.parse("2026-12-01T10:00:00Z"))
        val missingState = AuggieCostStatusBarWidget.computePresentationState(missingDirSnap, settings, project)
        assertEquals("Auggie: --", missingState.text)
        assertEquals(AuggieCostUiFormatting.defaultStatusBarForeground(), missingState.foreground)

        // Populated turns with NORMAL -> WARNING -> EXCEEDED budget states
        val turns = listOf(
            AuggieTurnRecord(
                dedupKey = "tx-1",
                timestamp = Instant.parse("2026-12-01T08:00:00Z"),
                costUsd = BigDecimal("8.50"),
                creditsConsumed = BigDecimal.ZERO,
                totalTokens = 1_500L,
                model = "claude-sonnet-4",
                projectKey = "/tmp/other-project",
                sessionId = "s1",
            ),
            AuggieTurnRecord(
                dedupKey = "tx-2",
                timestamp = Instant.parse("2026-12-01T09:00:00Z"),
                costUsd = BigDecimal("3.84"),
                creditsConsumed = BigDecimal("12"),
                totalTokens = 2_500L,
                model = "gpt-5",
                projectKey = "/tmp/second-project",
                sessionId = "s2",
            ),
        )

        val aggregator = MonthlyCostAggregator()
        val normalSummary = aggregator.aggregate(turns, targetDate, zone, monthlyBudgetUsd = BigDecimal("50.00"), warningThresholdPercent = 80)
        val normalSnap = AuggieCostSnapshot(
            globalSummary = normalSummary,
            currentMonthTurns = turns,
            roots = listOf(Path.of("/tmp/sessions-v2")),
            scannedFileCount = 2,
            parsedJsonFileCount = 2,
            lastUpdated = Instant.parse("2026-12-01T10:00:00Z"),
            isInitialScanComplete = true,
            errorMessage = null,
            targetDate = targetDate,
            warningThresholdPercent = 80,
        )
        val normalState = AuggieCostStatusBarWidget.computePresentationState(normalSnap, settings, project)
        assertEquals("Auggie: \$12.34", normalState.text)
        assertEquals(BudgetStatus.NORMAL, normalState.budgetStatus)
        assertEquals(AuggieCostUiFormatting.defaultStatusBarForeground(), normalState.foreground)
        assertTrue(normalState.tooltipHtml.contains("December 2026"))
        assertTrue(normalState.tooltipHtml.contains("\$12.34 / \$50.00"))

        settings.state.decimalPlaces = 4
        val warningSummary = aggregator.aggregate(turns, targetDate, zone, monthlyBudgetUsd = BigDecimal("15.00"), warningThresholdPercent = 80)
        val warningSnap = normalSnap.copy(globalSummary = warningSummary)
        val warningState = AuggieCostStatusBarWidget.computePresentationState(warningSnap, settings, project)
        assertEquals("Auggie: \$12.3400", warningState.text)
        assertEquals(BudgetStatus.WARNING, warningState.budgetStatus)
        assertEquals(AuggieCostUiFormatting.WARNING_COLOR, warningState.foreground)

        val exceededSummary = aggregator.aggregate(turns, targetDate, zone, monthlyBudgetUsd = BigDecimal("10.00"), warningThresholdPercent = 80)
        val exceededSnap = normalSnap.copy(globalSummary = exceededSummary)
        val exceededState = AuggieCostStatusBarWidget.computePresentationState(exceededSnap, settings, project)
        assertEquals(BudgetStatus.EXCEEDED, exceededState.budgetStatus)
        assertEquals(AuggieCostUiFormatting.EXCEEDED_COLOR, exceededState.foreground)

        // Verify popup content panel builds cleanly
        val panel = AuggieCostBreakdownPopup.createContentPanel(
            project = project,
            snapshot = exceededSnap,
            settings = settings,
            refreshLink = ActionLink("Refresh Now"),
            settingsLink = ActionLink("Settings..."),
            openFolderLink = ActionLink("Open Sessions Folder"),
        )
        val labels = UIUtil.findComponentsOfType(panel, JBLabel::class.java).mapNotNull { it.text }
        assertTrue(labels.any { it.contains("Auggie Monthly Cost (Local)") })
        assertTrue(labels.any { it.contains("\$12.3400") })
        assertTrue(labels.any { it.contains("claude-sonnet-4") })
        assertTrue(labels.any { it.contains("gpt-5") })
        assertFalse(labels.any { it.contains("System & Context Engine") })
    }

    fun testSystemAndContextEngineRenderingInStatusBarTooltipAndPopup() {
        val targetDate = LocalDate.of(2026, 12, 1)
        val zone = ZoneOffset.UTC
        val settings = AuggieCostSettings().apply {
            state.useUtcTimezone = true
            state.decimalPlaces = 2
            state.currentProjectOnly = false
        }

        val turns = listOf(
            AuggieTurnRecord(
                dedupKey = "tx-1",
                timestamp = Instant.parse("2026-12-01T08:00:00Z"),
                costUsd = BigDecimal("10.00"),
                creditsConsumed = BigDecimal.ZERO,
                totalTokens = 1_500L,
                model = "claude-sonnet-4",
                projectKey = "/tmp/project-a",
                sessionId = "s1",
            ),
        )

        val aggregator = MonthlyCostAggregator()
        val summaryWithOverhead = aggregator.aggregate(
            turns = turns,
            targetDate = targetDate,
            zoneId = zone,
            monthlyBudgetUsd = BigDecimal("50.00"),
            warningThresholdPercent = 80,
            systemAndCeOverheadPercent = BigDecimal("12.6"),
        )
        val snap = AuggieCostSnapshot(
            globalSummary = summaryWithOverhead,
            currentMonthTurns = turns,
            roots = listOf(Path.of("/tmp/sessions-v2")),
            scannedFileCount = 1,
            parsedJsonFileCount = 1,
            lastUpdated = Instant.parse("2026-12-01T10:00:00Z"),
            isInitialScanComplete = true,
            errorMessage = null,
            targetDate = targetDate,
            warningThresholdPercent = 80,
        )

        val state = AuggieCostStatusBarWidget.computePresentationState(snap, settings, project)
        assertEquals("Auggie: \$11.26", state.text)
        assertTrue(state.tooltipHtml.contains("Usage (logs): \$10.00"))
        assertTrue(state.tooltipHtml.contains("System &amp; Context Engine (12.6%): \$1.26"))

        val panel = AuggieCostBreakdownPopup.createContentPanel(
            project = project,
            snapshot = snap,
            settings = settings,
            refreshLink = ActionLink("Refresh Now"),
            settingsLink = ActionLink("Settings..."),
            openFolderLink = ActionLink("Open Sessions Folder"),
        )
        val labels = UIUtil.findComponentsOfType(panel, JBLabel::class.java).mapNotNull { it.text }
        assertTrue(labels.any { it == "Usage (logs)" })
        assertTrue(labels.any { it == "System & Context Engine (12.6%)" })
        assertTrue(labels.any { it == "\$10.00" })
        assertTrue(labels.any { it == "\$1.26" })
        assertTrue(labels.any { it == "\$11.26" })
        assertTrue(labels.any { it.contains("excl. System & CE") })
    }
}
