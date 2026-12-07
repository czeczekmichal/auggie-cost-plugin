package com.github.mc.auggiecost.settings

import com.intellij.util.xmlb.XmlSerializer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.ZoneId
import java.time.ZoneOffset

class AuggieCostSettingsTest {

    @AfterEach
    fun cleanupRegistry() {
        AuggieScanProbeRegistry.unregister()
    }

    @Test
    fun `default state values match specification`() {
        val settings = AuggieCostSettings()
        val state = settings.state

        assertEquals("", state.customSessionsPath)
        assertEquals("", state.monthlyBudgetUsd)
        assertEquals(80, state.warningThresholdPercent)
        assertEquals(90, state.criticalThresholdPercent)
        assertTrue(state.notifyOnBudgetThreshold)
        assertEquals(15, state.refreshIntervalSeconds)
        assertEquals(2, state.decimalPlaces)
        assertFalse(state.useUtcTimezone)
        assertFalse(state.currentProjectOnly)
        assertTrue(state.includeSystemAndContextEngineCost)
        assertEquals("10", state.systemAndContextEnginePercent)
        assertEquals("", state.lastNotifiedMonth)
        assertEquals("", state.lastNotifiedLevel)

        assertNull(settings.parsedMonthlyBudget())
        assertNull(settings.effectiveCustomSessionsPath())
        assertEquals(80, settings.effectiveWarningThresholdPercent())
        assertEquals(90, settings.effectiveCriticalThresholdPercent())
        assertEquals(15, settings.effectiveRefreshIntervalSeconds())
        assertEquals(2, settings.effectiveDecimalPlaces())
        assertEquals(ZoneId.systemDefault(), settings.effectiveZoneId())
        assertEquals(0, BigDecimal("10").compareTo(settings.effectiveSystemAndContextEnginePercent()))
    }

    @Test
    fun `parsedMonthlyBudget handles disabled invalid and positive inputs`() {
        val settings = AuggieCostSettings()

        listOf("", "   ", "0", "0.0", "0.00", "-5", "-0.01", "abc", "+50", "1e3", "NaN").forEach { input ->
            settings.state.monthlyBudgetUsd = input
            assertNull(settings.parsedMonthlyBudget(), "Expected null for budget input '$input'")
        }

        settings.state.monthlyBudgetUsd = "50"
        assertEquals(0, BigDecimal("50").compareTo(settings.parsedMonthlyBudget()))

        settings.state.monthlyBudgetUsd = "125.50"
        val parsed = settings.parsedMonthlyBudget()
        assertNotNull(parsed)
        assertEquals(BigDecimal("125.50"), parsed)

        settings.state.monthlyBudgetUsd = "  125.50  "
        assertEquals(BigDecimal("125.50"), settings.parsedMonthlyBudget())
    }

    @Test
    fun `validateMonthlyBudgetInput accepts blank zero and positive decimals and rejects invalid`() {
        assertNull(AuggieCostSettings.validateMonthlyBudgetInput(""))
        assertNull(AuggieCostSettings.validateMonthlyBudgetInput("   "))
        assertNull(AuggieCostSettings.validateMonthlyBudgetInput("0"))
        assertNull(AuggieCostSettings.validateMonthlyBudgetInput("0.00"))
        assertNull(AuggieCostSettings.validateMonthlyBudgetInput("50"))
        assertNull(AuggieCostSettings.validateMonthlyBudgetInput("125.50"))

        assertNotNull(AuggieCostSettings.validateMonthlyBudgetInput("-5"))
        assertNotNull(AuggieCostSettings.validateMonthlyBudgetInput("-0"))
        assertNotNull(AuggieCostSettings.validateMonthlyBudgetInput("abc"))
        assertNotNull(AuggieCostSettings.validateMonthlyBudgetInput("+50"))
        assertNotNull(AuggieCostSettings.validateMonthlyBudgetInput("1e3"))
    }

    @Test
    fun `effectiveSystemAndContextEnginePercent and validation support fractional and disabled states`() {
        val settings = AuggieCostSettings()
        assertEquals(0, BigDecimal("10").compareTo(settings.effectiveSystemAndContextEnginePercent()))

        settings.state.systemAndContextEnginePercent = " 12.6 "
        assertEquals(BigDecimal("12.6"), settings.effectiveSystemAndContextEnginePercent())

        settings.state.systemAndContextEnginePercent = "0"
        assertEquals(0, BigDecimal.ZERO.compareTo(settings.effectiveSystemAndContextEnginePercent()))

        listOf("", "   ", "-5", "abc", "+10", "1e2", "1001").forEach { invalid ->
            settings.state.systemAndContextEnginePercent = invalid
            assertEquals(
                BigDecimal("10"),
                settings.effectiveSystemAndContextEnginePercent(),
                "Expected fallback to 10 for invalid stored percent '$invalid'",
            )
            assertNotNull(
                AuggieCostSettings.validateSystemAndCePercentInput(invalid),
                "Expected validation error for '$invalid'",
            )
        }

        listOf("0", "10", "12.6", "0.25", "100", "1000").forEach { valid ->
            assertNull(
                AuggieCostSettings.validateSystemAndCePercentInput(valid),
                "Expected '$valid' to be valid",
            )
        }

        settings.state.includeSystemAndContextEngineCost = false
        settings.state.systemAndContextEnginePercent = "12.6"
        assertNull(settings.effectiveSystemAndContextEnginePercent())
    }

    @Test
    fun `effective accessors clamp out of range values and normalize whitespace`() {
        val settings = AuggieCostSettings()
        settings.state.customSessionsPath = "  /tmp/sessions-v2  "
        settings.state.warningThresholdPercent = 0
        settings.state.criticalThresholdPercent = 0
        settings.state.refreshIntervalSeconds = 1
        settings.state.decimalPlaces = 3
        settings.state.useUtcTimezone = true

        assertEquals("/tmp/sessions-v2", settings.effectiveCustomSessionsPath())
        assertEquals(1, settings.effectiveWarningThresholdPercent())
        assertEquals(1, settings.effectiveCriticalThresholdPercent())
        assertEquals(5, settings.effectiveRefreshIntervalSeconds())
        assertEquals(2, settings.effectiveDecimalPlaces())
        assertEquals(ZoneOffset.UTC, settings.effectiveZoneId())

        settings.state.customSessionsPath = "   "
        settings.state.warningThresholdPercent = 150
        settings.state.criticalThresholdPercent = 150
        settings.state.refreshIntervalSeconds = 9999
        settings.state.decimalPlaces = 4

        assertNull(settings.effectiveCustomSessionsPath())
        assertEquals(100, settings.effectiveWarningThresholdPercent())
        assertEquals(100, settings.effectiveCriticalThresholdPercent())
        assertEquals(3600, settings.effectiveRefreshIntervalSeconds())
        assertEquals(4, settings.effectiveDecimalPlaces())
    }

    @Test
    fun `loadState and getState round trip preserves all state fields`() {
        val source = AuggieCostSettings()
        source.state.apply {
            customSessionsPath = "/Users/test/.augment/sessions-v2"
            monthlyBudgetUsd = "125.50"
            warningThresholdPercent = 85
            criticalThresholdPercent = 95
            notifyOnBudgetThreshold = false
            refreshIntervalSeconds = 30
            decimalPlaces = 4
            useUtcTimezone = true
            currentProjectOnly = true
            includeSystemAndContextEngineCost = false
            systemAndContextEnginePercent = "12.6"
            lastNotifiedMonth = "2026-12"
            lastNotifiedLevel = "WARNING"
        }

        val serialized = XmlSerializer.serialize(source.state, source.state)
        val deserializedState = XmlSerializer.deserialize(serialized, AuggieCostSettings.State::class.java)

        val target = AuggieCostSettings()
        target.loadState(deserializedState)

        assertEquals(source.state, target.state)
        assertEquals("/Users/test/.augment/sessions-v2", target.state.customSessionsPath)
        assertEquals("125.50", target.state.monthlyBudgetUsd)
        assertEquals(85, target.state.warningThresholdPercent)
        assertEquals(95, target.state.criticalThresholdPercent)
        assertFalse(target.state.notifyOnBudgetThreshold)
        assertEquals(30, target.state.refreshIntervalSeconds)
        assertEquals(4, target.state.decimalPlaces)
        assertTrue(target.state.useUtcTimezone)
        assertTrue(target.state.currentProjectOnly)
        assertFalse(target.state.includeSystemAndContextEngineCost)
        assertEquals("12.6", target.state.systemAndContextEnginePercent)
        assertEquals("2026-12", target.state.lastNotifiedMonth)
        assertEquals("WARNING", target.state.lastNotifiedLevel)
        assertEquals(BigDecimal("125.50"), target.parsedMonthlyBudget())
        assertNull(target.effectiveSystemAndContextEnginePercent())
    }

    @Test
    fun `scan probe registry manages registration and safe unregister`() {
        assertNull(AuggieScanProbeRegistry.current())

        val firstProbe = AuggieScanProbe { path -> "first:$path" }
        val secondProbe = AuggieScanProbe { path -> "second:$path" }

        AuggieScanProbeRegistry.register(firstProbe)
        assertEquals("first:/tmp", AuggieScanProbeRegistry.current()?.probe("/tmp"))

        AuggieScanProbeRegistry.register(secondProbe)
        AuggieScanProbeRegistry.unregister(firstProbe)
        assertEquals("second:/tmp", AuggieScanProbeRegistry.current()?.probe("/tmp"))

        AuggieScanProbeRegistry.unregister(secondProbe)
        assertNull(AuggieScanProbeRegistry.current())
    }
}
