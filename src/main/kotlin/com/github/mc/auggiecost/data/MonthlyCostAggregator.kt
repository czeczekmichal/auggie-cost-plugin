package com.github.mc.auggiecost.data

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * Aggregates [AuggieTurnRecord] streams into monthly and daily summaries with global deduplication,
 * optional project filtering, exact [BigDecimal] math, and budget status calculation.
 */
class MonthlyCostAggregator {
    /**
     * Aggregates [turns] for the calendar month of [targetDate] in [zoneId].
     */
    fun aggregate(
        turns: Iterable<AuggieTurnRecord>,
        targetDate: LocalDate,
        zoneId: ZoneId,
        monthlyBudgetUsd: BigDecimal? = null,
        warningThresholdPercent: Int = DEFAULT_WARNING_THRESHOLD_PERCENT,
        projectFilter: String? = null,
        systemAndCeOverheadPercent: BigDecimal? = null,
        criticalThresholdPercent: Int = DEFAULT_CRITICAL_THRESHOLD_PERCENT,
    ): MonthlyCostSummary = aggregate(
        turns = turns.asSequence(),
        targetDate = targetDate,
        zoneId = zoneId,
        monthlyBudgetUsd = monthlyBudgetUsd,
        warningThresholdPercent = warningThresholdPercent,
        projectFilter = projectFilter,
        systemAndCeOverheadPercent = systemAndCeOverheadPercent,
        criticalThresholdPercent = criticalThresholdPercent,
    )

    /**
     * Aggregates a [Sequence] of [turns] for the calendar month of [targetDate] in [zoneId].
     */
    fun aggregate(
        turns: Sequence<AuggieTurnRecord>,
        targetDate: LocalDate,
        zoneId: ZoneId,
        monthlyBudgetUsd: BigDecimal? = null,
        warningThresholdPercent: Int = DEFAULT_WARNING_THRESHOLD_PERCENT,
        projectFilter: String? = null,
        systemAndCeOverheadPercent: BigDecimal? = null,
        criticalThresholdPercent: Int = DEFAULT_CRITICAL_THRESHOLD_PERCENT,
    ): MonthlyCostSummary {
        val targetMonth = YearMonth.from(targetDate)
        val normalizedFilter = projectFilter
            ?.let { AuggieLogParser.normalizeProjectPath(it) }
            ?.takeIf { it.isNotEmpty() }

        val seenDedupKeys = HashSet<String>()
        var monthlyCostUsd = BigDecimal.ZERO
        var todayCostUsd = BigDecimal.ZERO
        var monthlyCredits = BigDecimal.ZERO
        var todayCredits = BigDecimal.ZERO
        var monthlyRequests = 0
        var todayRequests = 0
        var monthlyTokens = 0L

        val projectTotals = LinkedHashMap<String, ProjectAccumulator>()
        val modelTotals = LinkedHashMap<String, ModelAccumulator>()

        for (turn in turns) {
            val localDate = turn.timestamp.atZone(zoneId).toLocalDate()
            if (YearMonth.from(localDate) != targetMonth) {
                continue
            }
            if (!seenDedupKeys.add(turn.dedupKey)) {
                continue
            }

            val normalizedProjectKey = normalizeTurnProjectKey(turn.projectKey)
            if (normalizedFilter != null && !matchesProject(normalizedProjectKey, normalizedFilter)) {
                continue
            }

            monthlyCostUsd = monthlyCostUsd.add(turn.costUsd)
            monthlyCredits = monthlyCredits.add(turn.creditsConsumed)
            monthlyRequests++
            monthlyTokens += turn.totalTokens

            if (localDate == targetDate) {
                todayCostUsd = todayCostUsd.add(turn.costUsd)
                todayCredits = todayCredits.add(turn.creditsConsumed)
                todayRequests++
            }

            val projectLookupKey = canonicalProjectLookupKey(normalizedProjectKey)
            val projectAcc = projectTotals.getOrPut(projectLookupKey) {
                ProjectAccumulator(projectKey = normalizedProjectKey)
            }
            projectAcc.costUsd = projectAcc.costUsd.add(turn.costUsd)
            projectAcc.creditsConsumed = projectAcc.creditsConsumed.add(turn.creditsConsumed)
            projectAcc.requestCount++

            val modelName = turn.model.trim().ifEmpty { "unknown" }
            val modelAcc = modelTotals.getOrPut(modelName) { ModelAccumulator(model = modelName) }
            modelAcc.costUsd = modelAcc.costUsd.add(turn.costUsd)
            modelAcc.creditsConsumed = modelAcc.creditsConsumed.add(turn.creditsConsumed)
            modelAcc.requestCount++
        }

        val byProject = projectTotals.values
            .map { acc ->
                ProjectCostSummary(
                    projectKey = acc.projectKey,
                    displayName = AuggieLogParser.extractDisplayName(acc.projectKey),
                    costUsd = acc.costUsd,
                    creditsConsumed = acc.creditsConsumed,
                    requestCount = acc.requestCount,
                )
            }
            .sortedWith(
                compareByDescending<ProjectCostSummary> { it.costUsd }
                    .thenByDescending { it.creditsConsumed }
                    .thenByDescending { it.requestCount }
                    .thenBy { it.projectKey },
            )

        val byModel = modelTotals.values
            .map { acc ->
                ModelCostSummary(
                    model = acc.model,
                    costUsd = acc.costUsd,
                    creditsConsumed = acc.creditsConsumed,
                    requestCount = acc.requestCount,
                )
            }
            .sortedWith(
                compareByDescending<ModelCostSummary> { it.costUsd }
                    .thenByDescending { it.creditsConsumed }
                    .thenByDescending { it.requestCount }
                    .thenBy { it.model },
            )

        val effectiveSystemAndCePercent = systemAndCeOverheadPercent?.takeIf { it >= BigDecimal.ZERO }
        val rawMonthlyCostUsd = monthlyCostUsd
        val rawTodayCostUsd = todayCostUsd
        val systemAndCeMonthlyCostUsd: BigDecimal
        val systemAndCeTodayCostUsd: BigDecimal
        val totalMonthlyCostUsd: BigDecimal
        val totalTodayCostUsd: BigDecimal

        if (effectiveSystemAndCePercent == null) {
            systemAndCeMonthlyCostUsd = BigDecimal.ZERO
            systemAndCeTodayCostUsd = BigDecimal.ZERO
            totalMonthlyCostUsd = rawMonthlyCostUsd
            totalTodayCostUsd = rawTodayCostUsd
        } else {
            val multiplier = effectiveSystemAndCePercent.movePointLeft(2)
            systemAndCeMonthlyCostUsd = rawMonthlyCostUsd.multiply(multiplier)
            systemAndCeTodayCostUsd = rawTodayCostUsd.multiply(multiplier)
            totalMonthlyCostUsd = rawMonthlyCostUsd.add(systemAndCeMonthlyCostUsd)
            totalTodayCostUsd = rawTodayCostUsd.add(systemAndCeTodayCostUsd)
        }

        val effectiveBudget = monthlyBudgetUsd?.takeIf { it.compareTo(BigDecimal.ZERO) > 0 }
        val budgetUsagePercent: BigDecimal?
        val budgetStatus: BudgetStatus

        if (effectiveBudget == null) {
            budgetUsagePercent = null
            budgetStatus = BudgetStatus.NONE
        } else {
            val scaledCostPercent = totalMonthlyCostUsd.multiply(ONE_HUNDRED)
            budgetUsagePercent = scaledCostPercent.divide(effectiveBudget, PERCENT_SCALE, RoundingMode.HALF_UP)
            budgetStatus = when {
                totalMonthlyCostUsd.compareTo(effectiveBudget) >= 0 -> BudgetStatus.EXCEEDED
                criticalThresholdPercent > 0 &&
                    scaledCostPercent.compareTo(
                        effectiveBudget.multiply(BigDecimal.valueOf(criticalThresholdPercent.toLong())),
                    ) >= 0 -> BudgetStatus.CRITICAL
                warningThresholdPercent > 0 &&
                    scaledCostPercent.compareTo(
                        effectiveBudget.multiply(BigDecimal.valueOf(warningThresholdPercent.toLong())),
                    ) >= 0 -> BudgetStatus.WARNING
                else -> BudgetStatus.NORMAL
            }
        }

        return MonthlyCostSummary(
            yearMonth = targetMonth,
            zoneId = zoneId,
            monthlyCostUsd = totalMonthlyCostUsd,
            todayCostUsd = totalTodayCostUsd,
            monthlyCredits = monthlyCredits,
            todayCredits = todayCredits,
            monthlyRequests = monthlyRequests,
            todayRequests = todayRequests,
            monthlyTokens = monthlyTokens,
            byProject = byProject,
            byModel = byModel,
            budgetUsd = effectiveBudget,
            budgetUsagePercent = budgetUsagePercent,
            budgetStatus = budgetStatus,
            rawMonthlyCostUsd = rawMonthlyCostUsd,
            rawTodayCostUsd = rawTodayCostUsd,
            systemAndCePercent = effectiveSystemAndCePercent,
            systemAndCeMonthlyCostUsd = systemAndCeMonthlyCostUsd,
            systemAndCeTodayCostUsd = systemAndCeTodayCostUsd,
        )
    }

    private class ProjectAccumulator(
        val projectKey: String,
        var costUsd: BigDecimal = BigDecimal.ZERO,
        var creditsConsumed: BigDecimal = BigDecimal.ZERO,
        var requestCount: Int = 0,
    )

    private class ModelAccumulator(
        val model: String,
        var costUsd: BigDecimal = BigDecimal.ZERO,
        var creditsConsumed: BigDecimal = BigDecimal.ZERO,
        var requestCount: Int = 0,
    )

    companion object {
        const val DEFAULT_WARNING_THRESHOLD_PERCENT = 80
        const val DEFAULT_CRITICAL_THRESHOLD_PERCENT = 90
        private const val PERCENT_SCALE = 2
        private val ONE_HUNDRED = BigDecimal(100)

        /**
         * Formats a USD [BigDecimal] amount deterministically with `$` and `.` decimal separator,
         * independent of the JVM default locale.
         */
        fun formatUsd(amount: BigDecimal, decimalPlaces: Int = 2): String {
            require(decimalPlaces >= 0) { "decimalPlaces must be non-negative, got $decimalPlaces" }
            val isNegative = amount.signum() < 0
            val rounded = amount.abs().setScale(decimalPlaces, RoundingMode.HALF_UP).toPlainString()
            return if (isNegative) "-$$rounded" else "$$rounded"
        }

        /**
         * Formats a credit amount without unnecessary trailing fractional zeroes.
         */
        fun formatCredits(credits: BigDecimal): String = formatCompactDecimal(credits)

        /**
         * Formats an overhead percentage without unnecessary trailing fractional zeroes.
         */
        fun formatPercent(percent: BigDecimal): String = formatCompactDecimal(percent)

        private fun formatCompactDecimal(value: BigDecimal): String {
            if (value.compareTo(BigDecimal.ZERO) == 0) return "0"
            return value.stripTrailingZeros().toPlainString()
        }

        private fun normalizeTurnProjectKey(rawProjectKey: String): String {
            val normalized = AuggieLogParser.normalizeProjectPath(rawProjectKey)
            return normalized.ifEmpty { "unknown" }
        }

        private fun canonicalProjectLookupKey(normalizedProjectKey: String): String {
            return if (isWindowsDrivePath(normalizedProjectKey)) {
                normalizedProjectKey.lowercase()
            } else {
                normalizedProjectKey
            }
        }

        private fun matchesProject(normalizedProjectKey: String, normalizedFilter: String): Boolean {
            if (normalizedProjectKey == normalizedFilter) return true
            return isWindowsDrivePath(normalizedProjectKey) &&
                isWindowsDrivePath(normalizedFilter) &&
                normalizedProjectKey.equals(normalizedFilter, ignoreCase = true)
        }

        private fun isWindowsDrivePath(path: String): Boolean =
            path.length >= 2 && path[0].isLetter() && path[1] == ':'
    }
}
