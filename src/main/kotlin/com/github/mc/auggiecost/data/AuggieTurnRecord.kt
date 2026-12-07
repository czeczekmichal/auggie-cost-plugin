package com.github.mc.auggiecost.data

import java.math.BigDecimal
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

/**
 * Normalized billing and token usage record for a single assistant turn parsed from an Auggie session log.
 */
data class AuggieTurnRecord(
    val dedupKey: String,
    val timestamp: Instant,
    val costUsd: BigDecimal,
    val creditsConsumed: BigDecimal,
    val totalTokens: Long,
    val model: String,
    val projectKey: String,
    val sessionId: String?,
)

/**
 * Incremental parse outcome for a single Auggie session file or appended byte range.
 */
data class ParsedFileResult(
    val turns: List<AuggieTurnRecord>,
    val sessionCwd: String?,
    val sessionId: String?,
    val nextByteOffset: Long,
    val isNonJson: Boolean,
    val skippedMalformedObjects: Int,
)

/**
 * Budget consumption state relative to the user's configured monthly budget and thresholds.
 */
enum class BudgetStatus {
    NONE,
    NORMAL,
    WARNING,
    CRITICAL,
    EXCEEDED,
    ;

    fun isAlert(): Boolean = this == WARNING || this == CRITICAL || this == EXCEEDED
}

/**
 * Aggregated monthly usage and cost breakdown for a single project directory.
 */
data class ProjectCostSummary(
    val projectKey: String,
    val displayName: String,
    val costUsd: BigDecimal,
    val creditsConsumed: BigDecimal,
    val requestCount: Int,
)

/**
 * Aggregated monthly usage and cost breakdown for a single model identifier.
 */
data class ModelCostSummary(
    val model: String,
    val costUsd: BigDecimal,
    val creditsConsumed: BigDecimal,
    val requestCount: Int,
)

/**
 * Immutable summary of Auggie costs, credits, tokens, and budget status for a target calendar month.
 */
data class MonthlyCostSummary(
    val yearMonth: YearMonth,
    val zoneId: ZoneId,
    val monthlyCostUsd: BigDecimal,
    val todayCostUsd: BigDecimal,
    val monthlyCredits: BigDecimal,
    val todayCredits: BigDecimal,
    val monthlyRequests: Int,
    val todayRequests: Int,
    val monthlyTokens: Long,
    val byProject: List<ProjectCostSummary>,
    val byModel: List<ModelCostSummary>,
    val budgetUsd: BigDecimal?,
    val budgetUsagePercent: BigDecimal?,
    val budgetStatus: BudgetStatus,
    val rawMonthlyCostUsd: BigDecimal = monthlyCostUsd,
    val rawTodayCostUsd: BigDecimal = todayCostUsd,
    val systemAndCePercent: BigDecimal? = null,
    val systemAndCeMonthlyCostUsd: BigDecimal = BigDecimal.ZERO,
    val systemAndCeTodayCostUsd: BigDecimal = BigDecimal.ZERO,
)
