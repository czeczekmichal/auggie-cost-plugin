package com.github.mc.auggiecost.ui

import com.github.mc.auggiecost.data.BudgetStatus
import com.github.mc.auggiecost.data.MonthlyCostAggregator
import com.github.mc.auggiecost.data.MonthlyCostSummary
import com.github.mc.auggiecost.service.AuggieCostSnapshot
import com.github.mc.auggiecost.settings.AuggieCostSettings
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.Color
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Shared formatting and budget-color helpers used by the status bar widget and breakdown popup.
 */
internal object AuggieCostUiFormatting {
    private val MONTH_FULL_FORMATTER = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.US)
    private val TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    val WARNING_COLOR: Color = JBColor(Color(0xB2, 0x6A, 0x00), Color(0xF0, 0xA7, 0x32))
    val EXCEEDED_COLOR: Color = JBColor(Color(0xC7, 0x22, 0x22), Color(0xF7, 0x54, 0x64))

    fun defaultStatusBarForeground(): Color = JBUI.CurrentTheme.StatusBar.Widget.FOREGROUND

    fun foregroundForBudgetStatus(status: BudgetStatus): Color = when (status) {
        BudgetStatus.WARNING -> WARNING_COLOR
        BudgetStatus.CRITICAL, BudgetStatus.EXCEEDED -> EXCEEDED_COLOR
        BudgetStatus.NONE, BudgetStatus.NORMAL -> defaultStatusBarForeground()
    }

    fun formatStatusBarText(
        snapshot: AuggieCostSnapshot,
        summary: MonthlyCostSummary,
        decimalPlaces: Int,
    ): String {
        if (!snapshot.isInitialScanComplete) {
            return "Auggie: ..."
        }
        if (snapshot.roots.isEmpty() && summary.monthlyRequests == 0 && snapshot.currentMonthTurns.isEmpty()) {
            return "Auggie: --"
        }
        return "Auggie: ${MonthlyCostAggregator.formatUsd(summary.monthlyCostUsd, decimalPlaces)}"
    }

    fun formatMonthYear(yearMonth: YearMonth): String = MONTH_FULL_FORMATTER.format(yearMonth)

    fun formatLastUpdated(lastUpdated: Instant?, zoneId: ZoneId): String {
        if (lastUpdated == null) return "Pending..."
        return TIME_FORMATTER.format(lastUpdated.atZone(zoneId))
    }

    fun formatScopeLabel(project: Project, currentProjectOnly: Boolean): String {
        if (!currentProjectOnly) return "All local projects"
        val name = project.name.trim().ifEmpty {
            project.basePath?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
        }
        return if (name.isEmpty()) "Current project" else "Current project ($name)"
    }

    fun formatTokensCompact(tokens: Long): String {
        if (tokens < 1_000L) return tokens.toString()
        if (tokens < 1_000_000L) {
            val k = BigDecimal(tokens).divide(BigDecimal(1_000L), 1, RoundingMode.HALF_UP)
            return "${k.stripTrailingZeros().toPlainString()}K"
        }
        val m = BigDecimal(tokens).divide(BigDecimal(1_000_000L), 1, RoundingMode.HALF_UP)
        return "${m.stripTrailingZeros().toPlainString()}M"
    }

    fun formatBudgetProgressText(summary: MonthlyCostSummary, decimalPlaces: Int): String? {
        val budget = summary.budgetUsd ?: return null
        val spentStr = MonthlyCostAggregator.formatUsd(summary.monthlyCostUsd, decimalPlaces)
        val budgetStr = MonthlyCostAggregator.formatUsd(budget, decimalPlaces)
        val pct = summary.budgetUsagePercent?.setScale(1, RoundingMode.HALF_UP)?.toPlainString() ?: "0.0"
        return "$spentStr / $budgetStr ($pct%)"
    }

    fun formatRequestCount(count: Int): String =
        if (count == 1) "1 request" else "$count requests"

    fun escapeHtml(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    fun buildWidgetTooltipHtml(
        snapshot: AuggieCostSnapshot,
        summary: MonthlyCostSummary,
        settings: AuggieCostSettings,
        project: Project,
    ): String {
        val decimals = settings.effectiveDecimalPlaces()
        val monthLabel = escapeHtml(formatMonthYear(summary.yearMonth))
        val scopeLabel = escapeHtml(formatScopeLabel(project, settings.state.currentProjectOnly))
        val monthlyCost = escapeHtml(MonthlyCostAggregator.formatUsd(summary.monthlyCostUsd, decimals))
        val todayCost = escapeHtml(MonthlyCostAggregator.formatUsd(summary.todayCostUsd, decimals))
        val lastUpdated = escapeHtml(formatLastUpdated(snapshot.lastUpdated, summary.zoneId))

        return buildString {
            append("<html><body style='margin:0;padding:2px;'>")
            append("<b>Auggie Monthly Cost (Local)</b><br/>")
            append("Month: <b>").append(monthLabel).append("</b><br/>")
            append("Monthly spend: <b>").append(monthlyCost).append("</b>")
            append(" (").append(escapeHtml(formatRequestCount(summary.monthlyRequests))).append(")<br/>")

            summary.systemAndCePercent?.let { percent ->
                appendOverheadBreakdownLines(
                    rawCost = summary.rawMonthlyCostUsd,
                    overheadCost = summary.systemAndCeMonthlyCostUsd,
                    percent = percent,
                    decimals = decimals,
                )
            }

            val budgetText = formatBudgetProgressText(summary, decimals)
            if (budgetText != null) {
                val statusSuffix = when (summary.budgetStatus) {
                    BudgetStatus.WARNING -> " — Warning"
                    BudgetStatus.CRITICAL -> " — Critical"
                    BudgetStatus.EXCEEDED -> " — Exceeded"
                    else -> ""
                }
                append("Budget: ").append(escapeHtml(budgetText)).append(escapeHtml(statusSuffix)).append("<br/>")
            }

            append("Today: ").append(todayCost)
            append(" (").append(escapeHtml(formatRequestCount(summary.todayRequests))).append(")<br/>")
            summary.systemAndCePercent?.let { percent ->
                appendOverheadBreakdownLines(
                    rawCost = summary.rawTodayCostUsd,
                    overheadCost = summary.systemAndCeTodayCostUsd,
                    percent = percent,
                    decimals = decimals,
                )
            }
            append("Scope: ").append(scopeLabel).append("<br/>")
            append("Updated: ").append(lastUpdated).append("<br/>")

            if (!snapshot.isInitialScanComplete) {
                append("<i>Initial scan in progress...</i><br/>")
            } else if (snapshot.roots.isEmpty()) {
                append("<i>No sessions-v2 directory found.</i><br/>")
            }
            snapshot.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                append("<i>Note: ").append(escapeHtml(err)).append("</i><br/>")
            }

            append("<i>Click for breakdown (local machine only)</i>")
            append("</body></html>")
        }
    }

    private fun StringBuilder.appendOverheadBreakdownLines(
        rawCost: BigDecimal,
        overheadCost: BigDecimal,
        percent: BigDecimal,
        decimals: Int,
    ) {
        val rawStr = escapeHtml(MonthlyCostAggregator.formatUsd(rawCost, decimals))
        val overheadStr = escapeHtml(MonthlyCostAggregator.formatUsd(overheadCost, decimals))
        val percentStr = escapeHtml(MonthlyCostAggregator.formatPercent(percent))
        append("&nbsp;&nbsp;Usage (logs): ").append(rawStr).append("<br/>")
        append("&nbsp;&nbsp;System &amp; Context Engine (").append(percentStr).append("%): ")
            .append(overheadStr).append("<br/>")
    }
}
