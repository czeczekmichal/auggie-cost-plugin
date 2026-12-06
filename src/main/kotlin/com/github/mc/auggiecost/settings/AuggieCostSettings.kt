package com.github.mc.auggiecost.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.messages.Topic
import java.math.BigDecimal
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference

/**
 * Listener notified on the application message bus whenever Auggie cost settings are applied.
 */
interface AuggieCostSettingsListener {
    fun onSettingsChanged()

    companion object {
        val TOPIC: Topic<AuggieCostSettingsListener> =
            Topic.create("AuggieCostSettingsChanged", AuggieCostSettingsListener::class.java)
    }
}

/**
 * Decoupled callback contract used by the settings UI "Test Scan" action to query the active
 * cost-scanning service without creating circular package dependencies.
 */
fun interface AuggieScanProbe {
    /**
     * Runs a diagnostic scan against [customPath] (or the auto-detected path when null/blank)
     * and returns a human-readable summary or error message.
     */
    fun probe(customPath: String?): String
}

/**
 * Thread-safe registry holding the active [AuggieScanProbe] provided by the service layer.
 */
object AuggieScanProbeRegistry {
    private val probeRef = AtomicReference<AuggieScanProbe?>(null)

    /** Registers [probe] as the active scan probe. */
    fun register(probe: AuggieScanProbe) {
        probeRef.set(probe)
    }

    /**
     * Unregisters [probe] if it is still the active registration, or clears any registered probe
     * when [probe] is null.
     */
    fun unregister(probe: AuggieScanProbe? = null) {
        if (probe == null) {
            probeRef.set(null)
        } else {
            probeRef.compareAndSet(probe, null)
        }
    }

    /** Returns the currently registered [AuggieScanProbe], or null if unavailable. */
    fun current(): AuggieScanProbe? = probeRef.get()
}

/**
 * Persistent application-level settings for the Auggie Monthly Cost (Local) plugin.
 */
@Service(Service.Level.APP)
@State(name = "AuggieCostSettings", storages = [Storage("auggieCost.xml")])
class AuggieCostSettings : SimplePersistentStateComponent<AuggieCostSettings.State>(State()) {

    /**
     * Serializable state persisted to `auggieCost.xml`.
     */
    class State : BaseState() {
        var customSessionsPath by string("")
        var monthlyBudgetUsd by string("")
        var warningThresholdPercent by property(DEFAULT_WARNING_THRESHOLD_PERCENT)
        var notifyOnBudgetThreshold by property(true)
        var refreshIntervalSeconds by property(DEFAULT_REFRESH_INTERVAL_SECONDS)
        var decimalPlaces by property(DEFAULT_DECIMAL_PLACES)
        var useUtcTimezone by property(false)
        var currentProjectOnly by property(false)
        var lastNotifiedMonth by string("")
        var lastNotifiedLevel by string("")
    }

    /**
     * Returns the configured monthly budget as a positive [BigDecimal], or `null` when blank,
     * zero, negative, or invalid (meaning budget tracking is disabled).
     */
    fun parsedMonthlyBudget(): BigDecimal? = parsePositiveBudget(state.monthlyBudgetUsd)

    /**
     * Returns the trimmed custom sessions directory path, or `null` when auto-detection should
     * be used.
     */
    fun effectiveCustomSessionsPath(): String? =
        state.customSessionsPath?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Returns the warning threshold percentage clamped to `1..100`.
     */
    fun effectiveWarningThresholdPercent(): Int =
        state.warningThresholdPercent.coerceIn(MIN_WARNING_THRESHOLD_PERCENT, MAX_WARNING_THRESHOLD_PERCENT)

    /**
     * Returns the refresh interval in seconds clamped to `5..3600`.
     */
    fun effectiveRefreshIntervalSeconds(): Int =
        state.refreshIntervalSeconds.coerceIn(MIN_REFRESH_INTERVAL_SECONDS, MAX_REFRESH_INTERVAL_SECONDS)

    /**
     * Returns the number of decimal places for formatted costs (`2` or `4`).
     */
    fun effectiveDecimalPlaces(): Int =
        if (state.decimalPlaces == 4) 4 else DEFAULT_DECIMAL_PLACES

    /**
     * Returns the [ZoneId] used for calendar month and day boundaries.
     */
    fun effectiveZoneId(): ZoneId =
        if (state.useUtcTimezone) ZoneOffset.UTC else ZoneId.systemDefault()

    companion object {
        const val MIN_WARNING_THRESHOLD_PERCENT = 1
        const val MAX_WARNING_THRESHOLD_PERCENT = 100
        const val DEFAULT_WARNING_THRESHOLD_PERCENT = 80

        const val MIN_REFRESH_INTERVAL_SECONDS = 5
        const val MAX_REFRESH_INTERVAL_SECONDS = 3600
        const val DEFAULT_REFRESH_INTERVAL_SECONDS = 15

        const val DEFAULT_DECIMAL_PLACES = 2
        val SUPPORTED_DECIMAL_PLACES: List<Int> = listOf(2, 4)

        /** Returns the application-level [AuggieCostSettings] service instance. */
        fun getInstance(): AuggieCostSettings =
            ApplicationManager.getApplication().getService(AuggieCostSettings::class.java)

        /**
         * Parses [raw] into a positive [BigDecimal], returning `null` if blank, `<= 0`, or invalid.
         */
        fun parsePositiveBudget(raw: String?): BigDecimal? =
            parseNonNegativeBudget(raw)?.takeIf { it > BigDecimal.ZERO }

        /**
         * Validates user-entered monthly budget text. Returns `null` when valid (blank or
         * non-negative decimal number), or an error message otherwise.
         */
        fun validateMonthlyBudgetInput(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            return if (parseNonNegativeBudget(raw) == null) {
                "Enter a blank value (disabled) or a non-negative number (e.g., 50 or 125.50)."
            } else {
                null
            }
        }

        private fun parseNonNegativeBudget(raw: String?): BigDecimal? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith('+') || trimmed.startsWith('-') || trimmed.contains('e', ignoreCase = true)) {
                return null
            }
            val parsed = trimmed.toBigDecimalOrNull() ?: return null
            return parsed.takeIf { it >= BigDecimal.ZERO }
        }
    }
}
