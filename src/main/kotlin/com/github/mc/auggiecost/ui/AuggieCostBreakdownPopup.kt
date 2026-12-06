package com.github.mc.auggiecost.ui

import com.github.mc.auggiecost.data.AuggiePathResolver
import com.github.mc.auggiecost.data.BudgetStatus
import com.github.mc.auggiecost.data.MonthlyCostAggregator
import com.github.mc.auggiecost.data.MonthlyCostSummary
import com.github.mc.auggiecost.service.AuggieCostService
import com.github.mc.auggiecost.service.AuggieCostSnapshot
import com.github.mc.auggiecost.settings.AuggieCostConfigurable
import com.github.mc.auggiecost.settings.AuggieCostSettings
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.ScreenUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Desktop
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Point
import java.awt.Rectangle
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JSeparator
import javax.swing.SwingConstants

/**
 * Builds and displays the click-to-open local Auggie cost breakdown [JBPopup].
 */
object AuggieCostBreakdownPopup {
    private val LOG = Logger.getInstance(AuggieCostBreakdownPopup::class.java)
    private const val MAX_BREAKDOWN_ROWS = 8
    private const val POPUP_WIDTH = 390

    /**
     * Shows the breakdown popup anchored directly above [anchor] (or centered in [project] if
     * [anchor] is not currently showing).
     */
    fun show(
        project: Project,
        anchor: JComponent,
        service: AuggieCostService = AuggieCostService.getInstance(),
        settings: AuggieCostSettings = AuggieCostSettings.getInstance(),
    ) {
        lateinit var popup: JBPopup
        val rootPanel = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(12, 14)
            isOpaque = true
            background = JBColor.PanelBackground
        }

        val initialSnapshot = service.snapshot.value
        val openFolderLink = ActionLink("Open Sessions Folder") {
            openSessionsFolder(service.snapshot.value, settings)
        }
        val refreshLink = ActionLink("Refresh Now") {
            service.requestRefresh()
        }
        val settingsLink = ActionLink("Settings...") {
            popup.cancel()
            ShowSettingsUtil.getInstance().showSettingsDialog(project, AuggieCostConfigurable::class.java)
        }

        fun rebuildBody(snapshot: AuggieCostSnapshot) {
            rootPanel.removeAll()
            val body = createContentPanel(
                project = project,
                snapshot = snapshot,
                settings = settings,
                refreshLink = refreshLink,
                settingsLink = settingsLink,
                openFolderLink = openFolderLink,
            )
            rootPanel.add(body, BorderLayout.CENTER)
            rootPanel.revalidate()
            rootPanel.repaint()
        }

        rebuildBody(initialSnapshot)

        popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(rootPanel, refreshLink)
            .setRequestFocus(true)
            .setCancelOnClickOutside(true)
            .setCancelOnOtherWindowOpen(true)
            .setCancelKeyEnabled(true)
            .setShowShadow(true)
            .setShowBorder(true)
            .setProject(project)
            .createPopup()

        val popupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        Disposer.register(popup) {
            popupScope.cancel()
        }

        popupScope.launch {
            service.snapshot.collectLatest { latestSnapshot ->
                withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                    if (!popup.isDisposed && popup.isVisible) {
                        rebuildBody(latestSnapshot)
                        popup.pack(true, true)
                    }
                }
            }
        }

        if (anchor.isShowing) {
            val preferred = rootPanel.preferredSize
            val width = maxOf(preferred.width, JBUI.scale(POPUP_WIDTH))
            val height = preferred.height
            val anchorScreen: Point = anchor.locationOnScreen
            val targetRect = Rectangle(
                anchorScreen.x + anchor.width - width,
                anchorScreen.y - height - JBUI.scale(4),
                width,
                height,
            )
            ScreenUtil.moveRectangleToFitTheScreen(targetRect)
            popup.show(RelativePoint.fromScreen(targetRect.location))
        } else {
            popup.showCenteredInCurrentWindow(project)
        }
    }

    internal fun createContentPanel(
        project: Project,
        snapshot: AuggieCostSnapshot,
        settings: AuggieCostSettings,
        refreshLink: ActionLink,
        settingsLink: ActionLink,
        openFolderLink: ActionLink,
    ): JPanel {
        val decimals = settings.effectiveDecimalPlaces()
        val summary = snapshot.summaryForScope(
            projectBasePath = project.basePath,
            currentProjectOnly = settings.state.currentProjectOnly,
        )

        val existingRoot = resolveExistingSessionsDir(snapshot, settings)
        openFolderLink.isEnabled = existingRoot != null
        openFolderLink.toolTipText = existingRoot?.toString()
            ?: "No existing local sessions-v2 directory found"

        val container = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            minimumSize = Dimension(JBUI.scale(POPUP_WIDTH - 28), 0)
        }

        // Header
        val titleLabel = JBLabel("Auggie Monthly Cost (Local)").apply {
            font = JBFont.h4().asBold()
            alignmentX = JComponent.LEFT_ALIGNMENT
        }
        val subtitleLabel = JBLabel(
            "${AuggieCostUiFormatting.formatMonthYear(summary.yearMonth)}  \u2022  " +
                AuggieCostUiFormatting.formatScopeLabel(project, settings.state.currentProjectOnly),
        ).apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBFont.small()
            alignmentX = JComponent.LEFT_ALIGNMENT
        }
        container.add(titleLabel)
        container.add(Box.createVerticalStrut(JBUI.scale(2)))
        container.add(subtitleLabel)
        container.add(Box.createVerticalStrut(JBUI.scale(10)))

        // Monthly & Today Totals
        container.add(buildTotalsSection(summary, decimals))
        container.add(Box.createVerticalStrut(JBUI.scale(10)))

        // Monthly Budget Progress (if configured)
        summary.budgetUsd?.let {
            container.add(buildBudgetSection(summary, decimals))
            container.add(Box.createVerticalStrut(JBUI.scale(10)))
        }

        container.add(horizontalSeparator())
        container.add(Box.createVerticalStrut(JBUI.scale(8)))

        // Top Projects
        container.add(sectionHeader("Top Projects"))
        container.add(Box.createVerticalStrut(JBUI.scale(4)))
        if (summary.byProject.isEmpty()) {
            val emptyMessage = when {
                !snapshot.isInitialScanComplete -> "Scanning local sessions..."
                snapshot.roots.isEmpty() -> "No sessions-v2 directory found"
                else -> "No usage recorded this month"
            }
            container.add(mutedLabel(emptyMessage))
        } else {
            val rows = summary.byProject.take(MAX_BREAKDOWN_ROWS).map { proj ->
                BreakdownRow(
                    primaryText = proj.displayName,
                    tooltip = proj.projectKey,
                    secondaryText = AuggieCostUiFormatting.formatRequestCount(proj.requestCount),
                    amountText = MonthlyCostAggregator.formatUsd(proj.costUsd, decimals),
                )
            }
            container.add(buildBreakdownTable(rows))
            val remaining = summary.byProject.size - rows.size
            if (remaining > 0) {
                container.add(Box.createVerticalStrut(JBUI.scale(3)))
                container.add(mutedLabel("+ $remaining more ${if (remaining == 1) "project" else "projects"}"))
            }
        }

        container.add(Box.createVerticalStrut(JBUI.scale(10)))

        // Top Models
        container.add(sectionHeader("Top Models"))
        container.add(Box.createVerticalStrut(JBUI.scale(4)))
        if (summary.byModel.isEmpty()) {
            container.add(mutedLabel("No model usage recorded this month"))
        } else {
            val rows = summary.byModel.take(MAX_BREAKDOWN_ROWS).map { model ->
                BreakdownRow(
                    primaryText = model.model,
                    tooltip = model.model,
                    secondaryText = AuggieCostUiFormatting.formatRequestCount(model.requestCount),
                    amountText = MonthlyCostAggregator.formatUsd(model.costUsd, decimals),
                )
            }
            container.add(buildBreakdownTable(rows))
            val remaining = summary.byModel.size - rows.size
            if (remaining > 0) {
                container.add(Box.createVerticalStrut(JBUI.scale(3)))
                container.add(mutedLabel("+ $remaining more ${if (remaining == 1) "model" else "models"}"))
            }
        }

        if (summary.systemAndCePercent != null && (summary.byProject.isNotEmpty() || summary.byModel.isNotEmpty())) {
            container.add(Box.createVerticalStrut(JBUI.scale(6)))
            container.add(mutedLabel("Project and model rows show direct log usage (excl. System & CE)."))
        }

        container.add(Box.createVerticalStrut(JBUI.scale(10)))
        container.add(horizontalSeparator())
        container.add(Box.createVerticalStrut(JBUI.scale(8)))

        // Footer note + error if any
        val updatedText = AuggieCostUiFormatting.formatLastUpdated(snapshot.lastUpdated, summary.zoneId)
        val footerLabel = JBLabel("Local machine session logs only  \u2022  Updated $updatedText").apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBFont.small()
            alignmentX = JComponent.LEFT_ALIGNMENT
        }
        container.add(footerLabel)

        snapshot.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
            container.add(Box.createVerticalStrut(JBUI.scale(4)))
            container.add(
                JBLabel("Scan warning: $err").apply {
                    foreground = AuggieCostUiFormatting.WARNING_COLOR
                    font = JBFont.small()
                    alignmentX = JComponent.LEFT_ALIGNMENT
                },
            )
        }

        container.add(Box.createVerticalStrut(JBUI.scale(8)))

        // Action links
        val actionsPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            alignmentX = JComponent.LEFT_ALIGNMENT
            add(refreshLink)
            add(Box.createHorizontalStrut(JBUI.scale(12)))
            add(settingsLink)
            add(Box.createHorizontalStrut(JBUI.scale(12)))
            add(openFolderLink)
            add(Box.createHorizontalGlue())
        }
        container.add(actionsPanel)

        return container
    }

    private fun buildTotalsSection(summary: MonthlyCostSummary, decimals: Int): JPanel {
        val panel = JPanel(GridBagLayout()).apply {
            isOpaque = false
            alignmentX = JComponent.LEFT_ALIGNMENT
        }

        val monthlyValue = MonthlyCostAggregator.formatUsd(summary.monthlyCostUsd, decimals)
        val monthlyMeta = buildString {
            append(AuggieCostUiFormatting.formatRequestCount(summary.monthlyRequests))
            append("  \u2022  ")
            append(AuggieCostUiFormatting.formatTokensCompact(summary.monthlyTokens))
            append(" tokens")
            if (summary.monthlyCredits > BigDecimal.ZERO) {
                append("  \u2022  ")
                append(MonthlyCostAggregator.formatCredits(summary.monthlyCredits))
                append(" credits")
            }
        }

        val todayValue = MonthlyCostAggregator.formatUsd(summary.todayCostUsd, decimals)
        val todayMeta = buildString {
            append(AuggieCostUiFormatting.formatRequestCount(summary.todayRequests))
            if (summary.todayCredits > BigDecimal.ZERO) {
                append("  \u2022  ")
                append(MonthlyCostAggregator.formatCredits(summary.todayCredits))
                append(" credits")
            }
            if (summary.systemAndCePercent != null && summary.rawTodayCostUsd > BigDecimal.ZERO) {
                append("  \u2022  +")
                append(MonthlyCostAggregator.formatUsd(summary.systemAndCeTodayCostUsd, decimals))
                append(" est.")
            }
        }

        var rowIndex = 0
        addKeyValueRow(panel, rowIndex++, "This month", monthlyValue, monthlyMeta, summary.budgetStatus)
        summary.systemAndCePercent?.let { percent ->
            val rawMonthlyValue = MonthlyCostAggregator.formatUsd(summary.rawMonthlyCostUsd, decimals)
            val overheadMonthlyValue = MonthlyCostAggregator.formatUsd(summary.systemAndCeMonthlyCostUsd, decimals)
            val percentLabel = MonthlyCostAggregator.formatPercent(percent)
            addKeyValueRow(panel, rowIndex++, "Usage (logs)", rawMonthlyValue, "direct session logs", BudgetStatus.NONE)
            addKeyValueRow(
                panel,
                rowIndex++,
                "System & Context Engine ($percentLabel%)",
                overheadMonthlyValue,
                "estimated",
                BudgetStatus.NONE,
            )
        }
        addKeyValueRow(panel, rowIndex, "Today", todayValue, todayMeta, BudgetStatus.NONE)
        return panel
    }

    private fun addKeyValueRow(
        panel: JPanel,
        row: Int,
        labelText: String,
        valueText: String,
        metaText: String,
        status: BudgetStatus,
    ) {
        val labelGbc = GridBagConstraints().apply {
            gridx = 0
            gridy = row
            anchor = GridBagConstraints.WEST
            insets = JBUI.insets(2, 0, 2, 12)
        }
        panel.add(
            JBLabel(labelText).apply {
                foreground = UIUtil.getContextHelpForeground()
            },
            labelGbc,
        )

        val valueGbc = GridBagConstraints().apply {
            gridx = 1
            gridy = row
            anchor = GridBagConstraints.WEST
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            insets = JBUI.insets(2, 0)
        }
        val rightBox = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            add(
                JBLabel(valueText).apply {
                    font = JBFont.label().asBold()
                    if (status == BudgetStatus.WARNING || status == BudgetStatus.EXCEEDED) {
                        foreground = AuggieCostUiFormatting.foregroundForBudgetStatus(status)
                    }
                },
            )
            add(Box.createHorizontalStrut(JBUI.scale(8)))
            add(
                JBLabel(metaText).apply {
                    foreground = UIUtil.getContextHelpForeground()
                    font = JBFont.small()
                },
            )
            add(Box.createHorizontalGlue())
        }
        panel.add(rightBox, valueGbc)
    }

    private fun buildBudgetSection(summary: MonthlyCostSummary, decimals: Int): JPanel {
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            alignmentX = JComponent.LEFT_ALIGNMENT
        }

        val progressText = AuggieCostUiFormatting.formatBudgetProgressText(summary, decimals).orEmpty()
        val headerRow = JPanel(BorderLayout()).apply {
            isOpaque = false
            alignmentX = JComponent.LEFT_ALIGNMENT
            add(
                JBLabel("Monthly Budget").apply {
                    foreground = UIUtil.getContextHelpForeground()
                    font = JBFont.small()
                },
                BorderLayout.WEST,
            )
            add(
                JBLabel(progressText).apply {
                    font = JBFont.small().asBold()
                    if (summary.budgetStatus == BudgetStatus.WARNING || summary.budgetStatus == BudgetStatus.EXCEEDED) {
                        foreground = AuggieCostUiFormatting.foregroundForBudgetStatus(summary.budgetStatus)
                    }
                },
                BorderLayout.EAST,
            )
        }

        val percentInt = summary.budgetUsagePercent
            ?.setScale(0, RoundingMode.HALF_UP)
            ?.toInt()
            ?.coerceIn(0, 100)
            ?: 0

        val progressBar = JProgressBar(0, 100).apply {
            value = percentInt
            isStringPainted = false
            alignmentX = JComponent.LEFT_ALIGNMENT
            preferredSize = Dimension(JBUI.scale(POPUP_WIDTH - 28), JBUI.scale(6))
            maximumSize = Dimension(Int.MAX_VALUE, JBUI.scale(6))
            if (summary.budgetStatus == BudgetStatus.WARNING || summary.budgetStatus == BudgetStatus.EXCEEDED) {
                foreground = AuggieCostUiFormatting.foregroundForBudgetStatus(summary.budgetStatus)
            }
        }

        panel.add(headerRow)
        panel.add(Box.createVerticalStrut(JBUI.scale(4)))
        panel.add(progressBar)
        return panel
    }

    private data class BreakdownRow(
        val primaryText: String,
        val tooltip: String,
        val secondaryText: String,
        val amountText: String,
    )

    private fun buildBreakdownTable(rows: List<BreakdownRow>): JPanel {
        val panel = JPanel(GridBagLayout()).apply {
            isOpaque = false
            alignmentX = JComponent.LEFT_ALIGNMENT
        }

        rows.forEachIndexed { index, row ->
            val primaryLabel = JBLabel(row.primaryText).apply {
                toolTipText = row.tooltip
            }
            val metaLabel = JBLabel(row.secondaryText).apply {
                foreground = UIUtil.getContextHelpForeground()
                font = JBFont.small()
                horizontalAlignment = SwingConstants.RIGHT
            }
            val amountLabel = JBLabel(row.amountText).apply {
                font = JBFont.label().asBold()
                horizontalAlignment = SwingConstants.RIGHT
            }

            panel.add(
                primaryLabel,
                GridBagConstraints().apply {
                    gridx = 0
                    gridy = index
                    weightx = 1.0
                    fill = GridBagConstraints.HORIZONTAL
                    anchor = GridBagConstraints.WEST
                    insets = JBUI.insets(2, 0, 2, 10)
                },
            )
            panel.add(
                metaLabel,
                GridBagConstraints().apply {
                    gridx = 1
                    gridy = index
                    anchor = GridBagConstraints.EAST
                    insets = JBUI.insets(2, 0, 2, 10)
                },
            )
            panel.add(
                amountLabel,
                GridBagConstraints().apply {
                    gridx = 2
                    gridy = index
                    anchor = GridBagConstraints.EAST
                    insets = JBUI.insets(2, 0)
                },
            )
        }
        return panel
    }

    private fun sectionHeader(title: String): JBLabel = JBLabel(title).apply {
        font = JBFont.label().asBold()
        alignmentX = JComponent.LEFT_ALIGNMENT
    }

    private fun mutedLabel(text: String): JBLabel = JBLabel(text).apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBFont.small()
        alignmentX = JComponent.LEFT_ALIGNMENT
    }

    private fun horizontalSeparator(): JSeparator = JSeparator(SwingConstants.HORIZONTAL).apply {
        alignmentX = JComponent.LEFT_ALIGNMENT
        maximumSize = Dimension(Int.MAX_VALUE, JBUI.scale(1))
    }

    internal fun resolveExistingSessionsDir(
        snapshot: AuggieCostSnapshot,
        settings: AuggieCostSettings,
        pathResolver: AuggiePathResolver = AuggiePathResolver(),
    ): Path? {
        snapshot.roots.firstOrNull { Files.isDirectory(it) }?.let { return it }
        return pathResolver.resolveRoots(settings.effectiveCustomSessionsPath())
            .firstOrNull { Files.isDirectory(it) }
    }

    private fun openSessionsFolder(snapshot: AuggieCostSnapshot, settings: AuggieCostSettings) {
        val dir = resolveExistingSessionsDir(snapshot, settings) ?: return
        try {
            if (RevealFileAction.isDirectoryOpenSupported()) {
                RevealFileAction.openDirectory(dir)
            } else if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                Desktop.getDesktop().open(dir.toFile())
            }
        } catch (ex: Exception) {
            LOG.warn("Failed to open Auggie sessions directory $dir: ${ex.message}", ex)
        }
    }
}
