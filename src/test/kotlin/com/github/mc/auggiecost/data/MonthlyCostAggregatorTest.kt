package com.github.mc.auggiecost.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale

class MonthlyCostAggregatorTest {
    private val aggregator = MonthlyCostAggregator()

    @Test
    fun `respects timezone boundaries across month rollover and today window`() {
        val warsaw = ZoneId.of("Europe/Warsaw")
        val utc = ZoneId.of("UTC")

        // 2026-11-30 23:30:00Z == 2026-12-01 00:30:00+01:00 (Europe/Warsaw)
        val nov30UtcDec1Warsaw = turn(
            dedupKey = "t-rollover-in",
            timestamp = Instant.parse("2026-11-30T23:30:00Z"),
            costUsd = "0.12",
        )
        // 2026-12-31 23:30:00Z == 2027-01-01 00:30:00+01:00 (Europe/Warsaw)
        val dec31UtcJan1Warsaw = turn(
            dedupKey = "t-rollover-out",
            timestamp = Instant.parse("2026-12-31T23:30:00Z"),
            costUsd = "0.34",
        )
        val midDec = turn(
            dedupKey = "t-mid",
            timestamp = Instant.parse("2026-12-10T12:00:00Z"),
            costUsd = "0.50",
        )

        val turns = listOf(nov30UtcDec1Warsaw, dec31UtcJan1Warsaw, midDec)

        val warsawDec1 = aggregator.aggregate(turns, LocalDate.of(2026, 12, 1), warsaw)
        assertEquals(YearMonth.of(2026, 12), warsawDec1.yearMonth)
        assertEquals(0, BigDecimal("0.62").compareTo(warsawDec1.monthlyCostUsd))
        assertEquals(0, BigDecimal("0.12").compareTo(warsawDec1.todayCostUsd))
        assertEquals(2, warsawDec1.monthlyRequests)
        assertEquals(1, warsawDec1.todayRequests)

        val utcDec1 = aggregator.aggregate(turns, LocalDate.of(2026, 12, 1), utc)
        assertEquals(0, BigDecimal("0.84").compareTo(utcDec1.monthlyCostUsd))
        assertEquals(0, BigDecimal.ZERO.compareTo(utcDec1.todayCostUsd))
        assertEquals(2, utcDec1.monthlyRequests)
        assertEquals(0, utcDec1.todayRequests)
    }

    @Test
    fun `deduplicates globally across files filters by normalized project and aggregates breakdowns`() {
        val targetDate = LocalDate.of(2026, 12, 15)
        val utc = ZoneId.of("UTC")

        val turns = sequenceOf(
            turn(
                dedupKey = "dup-1",
                timestamp = Instant.parse("2026-12-15T09:00:00Z"),
                costUsd = "1.25",
                credits = "2.5",
                tokens = 1000L,
                model = "claude-sonnet",
                projectKey = "C:\\Users\\Dev\\App\\",
            ),
            turn(
                dedupKey = "dup-1",
                timestamp = Instant.parse("2026-12-15T09:00:00Z"),
                costUsd = "1.25",
                credits = "2.5",
                tokens = 1000L,
                model = "claude-sonnet",
                projectKey = "c:/Users/Dev/App",
            ),
            turn(
                dedupKey = "u-2",
                timestamp = Instant.parse("2026-12-03T10:00:00Z"),
                costUsd = "2.75",
                credits = "5.0",
                tokens = 2500L,
                model = "gpt-6-2-sol",
                projectKey = "c:/users/dev/app",
            ),
            turn(
                dedupKey = "u-3",
                timestamp = Instant.parse("2026-12-15T11:00:00Z"),
                costUsd = "10.00",
                credits = "0",
                tokens = 4000L,
                model = "gpt-6-2-sol",
                projectKey = "/Users/dev/other-proj/",
            ),
        )

        val allSummary = aggregator.aggregate(turns, targetDate, utc)
        assertEquals(0, BigDecimal("14.00").compareTo(allSummary.monthlyCostUsd))
        assertEquals(0, BigDecimal("11.25").compareTo(allSummary.todayCostUsd))
        assertEquals(0, BigDecimal("7.5").compareTo(allSummary.monthlyCredits))
        assertEquals(0, BigDecimal("2.5").compareTo(allSummary.todayCredits))
        assertEquals(3, allSummary.monthlyRequests)
        assertEquals(2, allSummary.todayRequests)
        assertEquals(7500L, allSummary.monthlyTokens)

        assertEquals(2, allSummary.byProject.size)
        assertEquals("/Users/dev/other-proj", allSummary.byProject[0].projectKey)
        assertEquals("other-proj", allSummary.byProject[0].displayName)
        assertEquals("App", allSummary.byProject[1].displayName)
        assertEquals(2, allSummary.byProject[1].requestCount)

        assertEquals(2, allSummary.byModel.size)
        assertEquals("gpt-6-2-sol", allSummary.byModel[0].model)
        assertEquals(0, BigDecimal("12.75").compareTo(allSummary.byModel[0].costUsd))
        assertEquals("claude-sonnet", allSummary.byModel[1].model)

        val filteredSummary = aggregator.aggregate(
            turns = turns,
            targetDate = targetDate,
            zoneId = utc,
            projectFilter = "C:\\Users\\Dev\\App\\",
        )
        assertEquals(0, BigDecimal("4.00").compareTo(filteredSummary.monthlyCostUsd))
        assertEquals(0, BigDecimal("1.25").compareTo(filteredSummary.todayCostUsd))
        assertEquals(2, filteredSummary.monthlyRequests)
        assertEquals(1, filteredSummary.todayRequests)
        assertEquals(1, filteredSummary.byProject.size)
    }

    @Test
    fun `calculates budget usage percent and status thresholds accurately`() {
        val date = LocalDate.of(2026, 12, 10)
        val utc = ZoneId.of("UTC")

        fun runWithCost(
            cost: String,
            budget: BigDecimal?,
            warningPercent: Int = 80,
            criticalPercent: Int = 90,
        ): MonthlyCostSummary {
            val turns = listOf(turn("k1", Instant.parse("2026-12-10T10:00:00Z"), cost))
            return aggregator.aggregate(
                turns = turns,
                targetDate = date,
                zoneId = utc,
                monthlyBudgetUsd = budget,
                warningThresholdPercent = warningPercent,
                criticalThresholdPercent = criticalPercent,
            )
        }

        val noBudget = runWithCost("50.00", null)
        assertEquals(BudgetStatus.NONE, noBudget.budgetStatus)
        assertNull(noBudget.budgetUsd)
        assertNull(noBudget.budgetUsagePercent)

        val zeroBudget = runWithCost("50.00", BigDecimal.ZERO)
        assertEquals(BudgetStatus.NONE, zeroBudget.budgetStatus)
        assertNull(zeroBudget.budgetUsd)
        assertNull(zeroBudget.budgetUsagePercent)

        val negativeBudget = runWithCost("50.00", BigDecimal("-10"))
        assertEquals(BudgetStatus.NONE, negativeBudget.budgetStatus)
        assertNull(negativeBudget.budgetUsagePercent)

        val normal = runWithCost("79.999", BigDecimal("100.00"))
        assertEquals(BudgetStatus.NORMAL, normal.budgetStatus)

        val warningExact = runWithCost("80.00", BigDecimal("100.00"))
        assertEquals(BudgetStatus.WARNING, warningExact.budgetStatus)
        assertEquals(0, BigDecimal("80.00").compareTo(warningExact.budgetUsagePercent))

        val warningBeforeCritical = runWithCost("89.999", BigDecimal("100.00"))
        assertEquals(BudgetStatus.WARNING, warningBeforeCritical.budgetStatus)

        val criticalExact = runWithCost("90.00", BigDecimal("100.00"))
        assertEquals(BudgetStatus.CRITICAL, criticalExact.budgetStatus)
        assertEquals(0, BigDecimal("90.00").compareTo(criticalExact.budgetUsagePercent))

        val criticalBeforeExceeded = runWithCost("99.999", BigDecimal("100.00"))
        assertEquals(BudgetStatus.CRITICAL, criticalBeforeExceeded.budgetStatus)

        val exceededExact = runWithCost("100.00", BigDecimal("100.00"))
        assertEquals(BudgetStatus.EXCEEDED, exceededExact.budgetStatus)
        assertEquals(0, BigDecimal("100.00").compareTo(exceededExact.budgetUsagePercent))

        val exceededOver = runWithCost("125.50", BigDecimal("100.00"))
        assertEquals(BudgetStatus.EXCEEDED, exceededOver.budgetStatus)
        assertEquals(0, BigDecimal("125.50").compareTo(exceededOver.budgetUsagePercent))

        val customThreshold = runWithCost("50.00", BigDecimal("100.00"), warningPercent = 50)
        assertEquals(BudgetStatus.WARNING, customThreshold.budgetStatus)

        val customCritical = runWithCost("75.00", BigDecimal("100.00"), warningPercent = 50, criticalPercent = 75)
        assertEquals(BudgetStatus.CRITICAL, customCritical.budgetStatus)

        val emptyWithBudget = aggregator.aggregate(emptyList(), date, utc, monthlyBudgetUsd = BigDecimal("100.00"))
        assertEquals(BudgetStatus.NORMAL, emptyWithBudget.budgetStatus)
        assertEquals(0, BigDecimal("0.00").compareTo(emptyWithBudget.budgetUsagePercent))
        assertEquals(0, BigDecimal.ZERO.compareTo(emptyWithBudget.monthlyCostUsd))
        assertEquals(0, emptyWithBudget.monthlyRequests)
    }

    @Test
    fun `formats USD and credits independently of JVM default locale`() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("pl-PL"))
            assertEquals("$0.08", MonthlyCostAggregator.formatUsd(BigDecimal("0.077397376"), 2))
            assertEquals("$0.0774", MonthlyCostAggregator.formatUsd(BigDecimal("0.077397376"), 4))
            assertEquals("$0.00", MonthlyCostAggregator.formatUsd(BigDecimal.ZERO, 2))
            assertEquals("-$1.23", MonthlyCostAggregator.formatUsd(BigDecimal("-1.234"), 2))

            assertEquals("0", MonthlyCostAggregator.formatCredits(BigDecimal("0.00")))
            assertEquals("12.5", MonthlyCostAggregator.formatCredits(BigDecimal("12.500")))
            assertEquals("10", MonthlyCostAggregator.formatPercent(BigDecimal("10.00")))
            assertEquals("12.6", MonthlyCostAggregator.formatPercent(BigDecimal("12.60")))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `applies system and context engine overhead including fractional percentages and budget thresholds`() {
        val targetDate = LocalDate.of(2026, 12, 15)
        val utc = ZoneId.of("UTC")
        val turns = listOf(
            turn(
                dedupKey = "t1",
                timestamp = Instant.parse("2026-12-10T10:00:00Z"),
                costUsd = "7.20",
                model = "claude-sonnet",
                projectKey = "/work/app",
            ),
            turn(
                dedupKey = "t2",
                timestamp = Instant.parse("2026-12-15T11:00:00Z"),
                costUsd = "2.00",
                model = "gpt-6-2-sol",
                projectKey = "/work/app",
            ),
        )

        val disabled = aggregator.aggregate(
            turns = turns,
            targetDate = targetDate,
            zoneId = utc,
            monthlyBudgetUsd = BigDecimal("10.00"),
            warningThresholdPercent = 95,
            systemAndCeOverheadPercent = null,
            criticalThresholdPercent = 98,
        )
        assertNull(disabled.systemAndCePercent)
        assertEquals(0, BigDecimal("9.20").compareTo(disabled.rawMonthlyCostUsd))
        assertEquals(0, BigDecimal("9.20").compareTo(disabled.monthlyCostUsd))
        assertEquals(0, BigDecimal("2.00").compareTo(disabled.todayCostUsd))
        assertEquals(0, BigDecimal.ZERO.compareTo(disabled.systemAndCeMonthlyCostUsd))
        assertEquals(BudgetStatus.NORMAL, disabled.budgetStatus)

        val defaultTenPercent = aggregator.aggregate(
            turns = turns,
            targetDate = targetDate,
            zoneId = utc,
            monthlyBudgetUsd = BigDecimal("10.00"),
            warningThresholdPercent = 95,
            systemAndCeOverheadPercent = BigDecimal("10"),
        )
        assertEquals(0, BigDecimal("10").compareTo(defaultTenPercent.systemAndCePercent))
        assertEquals(0, BigDecimal("9.20").compareTo(defaultTenPercent.rawMonthlyCostUsd))
        assertEquals(0, BigDecimal("0.92").compareTo(defaultTenPercent.systemAndCeMonthlyCostUsd))
        assertEquals(0, BigDecimal("10.12").compareTo(defaultTenPercent.monthlyCostUsd))
        assertEquals(0, BigDecimal("2.00").compareTo(defaultTenPercent.rawTodayCostUsd))
        assertEquals(0, BigDecimal("0.20").compareTo(defaultTenPercent.systemAndCeTodayCostUsd))
        assertEquals(0, BigDecimal("2.20").compareTo(defaultTenPercent.todayCostUsd))
        assertEquals(BudgetStatus.EXCEEDED, defaultTenPercent.budgetStatus)
        assertEquals(0, BigDecimal("101.20").compareTo(defaultTenPercent.budgetUsagePercent))
        // Project and model breakdowns stay at raw logged amounts
        assertEquals(0, BigDecimal("9.20").compareTo(defaultTenPercent.byProject.single().costUsd))
        assertEquals(0, BigDecimal("7.20").compareTo(defaultTenPercent.byModel.first { it.model == "claude-sonnet" }.costUsd))

        val fractional = aggregator.aggregate(
            turns = turns,
            targetDate = targetDate,
            zoneId = utc,
            monthlyBudgetUsd = BigDecimal("15.00"),
            systemAndCeOverheadPercent = BigDecimal("12.6"),
        )
        assertEquals(0, BigDecimal("12.6").compareTo(fractional.systemAndCePercent))
        assertEquals(0, BigDecimal("1.1592").compareTo(fractional.systemAndCeMonthlyCostUsd))
        assertEquals(0, BigDecimal("10.3592").compareTo(fractional.monthlyCostUsd))
        assertEquals(0, BigDecimal("0.252").compareTo(fractional.systemAndCeTodayCostUsd))
        assertEquals(0, BigDecimal("2.252").compareTo(fractional.todayCostUsd))
    }

    private fun turn(
        dedupKey: String,
        timestamp: Instant,
        costUsd: String,
        credits: String = "0",
        tokens: Long = 0L,
        model: String = "gpt-6-2-sol",
        projectKey: String = "/repo",
    ) = AuggieTurnRecord(
        dedupKey = dedupKey,
        timestamp = timestamp,
        costUsd = BigDecimal(costUsd),
        creditsConsumed = BigDecimal(credits),
        totalTokens = tokens,
        model = model,
        projectKey = projectKey,
        sessionId = "sess",
    )
}
