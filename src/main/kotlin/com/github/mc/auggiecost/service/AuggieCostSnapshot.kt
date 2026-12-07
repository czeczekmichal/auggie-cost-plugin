package com.github.mc.auggiecost.service

import com.github.mc.auggiecost.data.AuggieTurnRecord
import com.github.mc.auggiecost.data.BudgetStatus
import com.github.mc.auggiecost.data.MonthlyCostAggregator
import com.github.mc.auggiecost.data.MonthlyCostSummary
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * Immutable point-in-time snapshot of local Auggie costs, scanned roots, and current-month turns.
 */
data class AuggieCostSnapshot(
    val globalSummary: MonthlyCostSummary,
    val currentMonthTurns: List<AuggieTurnRecord>,
    val roots: List<Path>,
    val scannedFileCount: Int,
    val parsedJsonFileCount: Int,
    val lastUpdated: Instant?,
    val isInitialScanComplete: Boolean,
    val errorMessage: String?,
    val targetDate: LocalDate,
    val warningThresholdPercent: Int = MonthlyCostAggregator.DEFAULT_WARNING_THRESHOLD_PERCENT,
    val criticalThresholdPercent: Int = MonthlyCostAggregator.DEFAULT_CRITICAL_THRESHOLD_PERCENT,
) {
    /**
     * Returns either [globalSummary] or an in-memory filtered [MonthlyCostSummary] for
     * [projectBasePath] when [currentProjectOnly] is true, without performing any extra disk I/O.
     */
    fun summaryForScope(
        projectBasePath: String?,
        currentProjectOnly: Boolean,
        aggregator: MonthlyCostAggregator = MonthlyCostAggregator(),
    ): MonthlyCostSummary {
        if (!currentProjectOnly || projectBasePath.isNullOrBlank()) {
            return globalSummary
        }
        return aggregator.aggregate(
            turns = currentMonthTurns,
            targetDate = targetDate,
            zoneId = globalSummary.zoneId,
            monthlyBudgetUsd = globalSummary.budgetUsd,
            warningThresholdPercent = warningThresholdPercent,
            projectFilter = projectBasePath,
            systemAndCeOverheadPercent = globalSummary.systemAndCePercent,
            criticalThresholdPercent = criticalThresholdPercent,
        )
    }

    companion object {
        /**
         * Creates an empty initial snapshot prior to the completion of the first scan.
         */
        fun initial(
            targetDate: LocalDate,
            zoneId: ZoneId,
            budgetUsd: BigDecimal? = null,
            warningThresholdPercent: Int = MonthlyCostAggregator.DEFAULT_WARNING_THRESHOLD_PERCENT,
            systemAndCePercent: BigDecimal? = null,
            criticalThresholdPercent: Int = MonthlyCostAggregator.DEFAULT_CRITICAL_THRESHOLD_PERCENT,
        ): AuggieCostSnapshot {
            val effectiveBudget = budgetUsd?.takeIf { it.compareTo(BigDecimal.ZERO) > 0 }
            val effectivePercent = systemAndCePercent?.takeIf { it >= BigDecimal.ZERO }
            val summary = MonthlyCostSummary(
                yearMonth = YearMonth.from(targetDate),
                zoneId = zoneId,
                monthlyCostUsd = BigDecimal.ZERO,
                todayCostUsd = BigDecimal.ZERO,
                monthlyCredits = BigDecimal.ZERO,
                todayCredits = BigDecimal.ZERO,
                monthlyRequests = 0,
                todayRequests = 0,
                monthlyTokens = 0L,
                byProject = emptyList(),
                byModel = emptyList(),
                budgetUsd = effectiveBudget,
                budgetUsagePercent = effectiveBudget?.let { BigDecimal.ZERO.setScale(2) },
                budgetStatus = if (effectiveBudget != null) BudgetStatus.NORMAL else BudgetStatus.NONE,
                rawMonthlyCostUsd = BigDecimal.ZERO,
                rawTodayCostUsd = BigDecimal.ZERO,
                systemAndCePercent = effectivePercent,
                systemAndCeMonthlyCostUsd = BigDecimal.ZERO,
                systemAndCeTodayCostUsd = BigDecimal.ZERO,
            )
            return AuggieCostSnapshot(
                globalSummary = summary,
                currentMonthTurns = emptyList(),
                roots = emptyList(),
                scannedFileCount = 0,
                parsedJsonFileCount = 0,
                lastUpdated = null,
                isInitialScanComplete = false,
                errorMessage = null,
                targetDate = targetDate,
                warningThresholdPercent = warningThresholdPercent,
                criticalThresholdPercent = criticalThresholdPercent,
            )
        }
    }
}
