package com.github.mc.auggiecost.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.Disposer
import com.intellij.serviceContainer.NonInjectable
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.COLUMNS_SHORT
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.bindIntValue
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.SwingUtilities

/**
 * Settings UI panel for configuring local Auggie session scanning, monthly budget, and display options.
 */
class AuggieCostConfigurable : BoundConfigurable {
    private val settingsProvider: () -> AuggieCostSettings
    private val disposedFlag = AtomicBoolean(false)

    constructor() : super(DISPLAY_NAME) {
        this.settingsProvider = { AuggieCostSettings.getInstance() }
    }

    @NonInjectable
    internal constructor(settings: AuggieCostSettings) : super(DISPLAY_NAME) {
        this.settingsProvider = { settings }
    }

    override fun createPanel(): DialogPanel {
        val settings = settingsProvider()
        disposedFlag.set(false)
        disposable?.let { parentDisposable ->
            Disposer.register(parentDisposable) {
                disposedFlag.set(true)
            }
        }

        lateinit var sessionsPathField: TextFieldWithBrowseButton
        lateinit var testScanButton: JButton
        lateinit var scanStatusLabel: JLabel
        lateinit var includeSystemAndCeCheckBox: JBCheckBox

        return panel {
            group("Data Source (Local Only)") {
                row {
                    comment("Reads local Auggie session logs from this computer only (no API token required).")
                }
                row("Sessions directory:") {
                    sessionsPathField = textFieldWithBrowseButton(
                        FileChooserDescriptorFactory.singleDir()
                            .withTitle("Select Auggie Sessions Directory")
                            .withDescription("Select the local Auggie sessions-v2 directory."),
                    )
                        .columns(COLUMNS_LARGE)
                        .align(AlignX.FILL)
                        .bindText(
                            { settings.state.customSessionsPath.orEmpty() },
                            { settings.state.customSessionsPath = it },
                        )
                        .comment("Leave empty to auto-detect ~/.augment/sessions-v2 (fallback: ~/augment/sessions-v2).")
                        .component
                }
                row {
                    testScanButton = button("Test Scan") {
                        executeTestScan(sessionsPathField.text, testScanButton, scanStatusLabel)
                    }.component
                    scanStatusLabel = label("")
                        .align(AlignX.FILL)
                        .component
                }
            }

            group("System & Context Engine (Estimated)") {
                lateinit var includeSystemAndCeCell: Cell<JBCheckBox>
                row {
                    includeSystemAndCeCell =
                        checkBox("Include estimated System & Context Engine cost")
                            .bindSelected(
                                { settings.state.includeSystemAndContextEngineCost },
                                { settings.state.includeSystemAndContextEngineCost = it },
                            )
                }
                includeSystemAndCeCheckBox = includeSystemAndCeCell.component
                indent {
                    row("Overhead percentage (%):") {
                        textField()
                            .columns(COLUMNS_SHORT)
                            .bindText(
                                {
                                    settings.state.systemAndContextEnginePercent
                                        ?.takeIf { it.isNotBlank() }
                                        ?: AuggieCostSettings.DEFAULT_SYSTEM_AND_CE_PERCENT
                                },
                                { value ->
                                    settings.state.systemAndContextEnginePercent = value.trim()
                                },
                            )
                            .enabledIf(includeSystemAndCeCell.selected)
                            .validationOnInput { field ->
                                if (!includeSystemAndCeCheckBox.isSelected && field.text.isNullOrBlank()) {
                                    null
                                } else {
                                    AuggieCostSettings.validateSystemAndCePercentInput(field.text)?.let(::error)
                                }
                            }
                            .validationOnApply { field ->
                                if (!includeSystemAndCeCheckBox.isSelected && field.text.isNullOrBlank()) {
                                    null
                                } else {
                                    AuggieCostSettings.validateSystemAndCePercentInput(field.text)?.let(::error)
                                }
                            }
                            .comment(
                                "Local session logs omit System & Context Engine costs. " +
                                    "Adds this percentage on top of logged usage (e.g., 10 or 12.6).",
                            )
                    }
                }
            }

            group("Monthly Budget") {
                row("Monthly budget (USD):") {
                    textField()
                        .columns(COLUMNS_SHORT)
                        .bindText(
                            { settings.state.monthlyBudgetUsd.orEmpty() },
                            { settings.state.monthlyBudgetUsd = it },
                        )
                        .validationOnInput { field ->
                            AuggieCostSettings.validateMonthlyBudgetInput(field.text)?.let(::error)
                        }
                        .validationOnApply { field ->
                            AuggieCostSettings.validateMonthlyBudgetInput(field.text)?.let(::error)
                        }
                        .comment("Leave blank or enter 0 to disable budget tracking.")
                }
                row("Warning threshold (%):") {
                    spinner(
                        AuggieCostSettings.MIN_WARNING_THRESHOLD_PERCENT..AuggieCostSettings.MAX_WARNING_THRESHOLD_PERCENT,
                        5,
                    ).bindIntValue(
                        { settings.effectiveWarningThresholdPercent() },
                        { value ->
                            settings.state.warningThresholdPercent = value.coerceIn(
                                AuggieCostSettings.MIN_WARNING_THRESHOLD_PERCENT,
                                AuggieCostSettings.MAX_WARNING_THRESHOLD_PERCENT,
                            )
                        },
                    ).comment("Switches status text to yellow/amber (default 80%).")
                }
                row("Critical (red) threshold (%):") {
                    spinner(
                        AuggieCostSettings.MIN_WARNING_THRESHOLD_PERCENT..AuggieCostSettings.MAX_WARNING_THRESHOLD_PERCENT,
                        5,
                    ).bindIntValue(
                        { settings.effectiveCriticalThresholdPercent() },
                        { value ->
                            settings.state.criticalThresholdPercent = value.coerceIn(
                                AuggieCostSettings.MIN_WARNING_THRESHOLD_PERCENT,
                                AuggieCostSettings.MAX_WARNING_THRESHOLD_PERCENT,
                            )
                        },
                    ).comment("Switches status text to red before exceeding 100% (default 90%).")
                }
                row {
                    checkBox("Show notification once per month when budget threshold is reached")
                        .bindSelected(
                            { settings.state.notifyOnBudgetThreshold },
                            { settings.state.notifyOnBudgetThreshold = it },
                        )
                }
            }

            group("Display & Behavior") {
                row("Refresh interval (seconds):") {
                    spinner(
                        AuggieCostSettings.MIN_REFRESH_INTERVAL_SECONDS..AuggieCostSettings.MAX_REFRESH_INTERVAL_SECONDS,
                        5,
                    ).bindIntValue(
                        { settings.effectiveRefreshIntervalSeconds() },
                        { value ->
                            settings.state.refreshIntervalSeconds = value.coerceIn(
                                AuggieCostSettings.MIN_REFRESH_INTERVAL_SECONDS,
                                AuggieCostSettings.MAX_REFRESH_INTERVAL_SECONDS,
                            )
                        },
                    )
                }
                row("Decimal places:") {
                    comboBox(
                        AuggieCostSettings.SUPPORTED_DECIMAL_PLACES,
                        textListCellRenderer { it?.toString().orEmpty() },
                    ).bindItem(
                        { settings.effectiveDecimalPlaces() },
                        { value ->
                            settings.state.decimalPlaces =
                                if (value == 4) 4 else AuggieCostSettings.DEFAULT_DECIMAL_PLACES
                        },
                    )
                }
                row {
                    checkBox("Use UTC timezone instead of local system timezone")
                        .bindSelected(
                            { settings.state.useUtcTimezone },
                            { settings.state.useUtcTimezone = it },
                        )
                }
                row {
                    checkBox("Show cost for current project only (instead of all local projects)")
                        .bindSelected(
                            { settings.state.currentProjectOnly },
                            { settings.state.currentProjectOnly = it },
                        )
                }
            }
        }
    }

    override fun apply() {
        super.apply()
        ApplicationManager.getApplication()
            ?.messageBus
            ?.syncPublisher(AuggieCostSettingsListener.TOPIC)
            ?.onSettingsChanged()
    }

    override fun disposeUIResources() {
        disposedFlag.set(true)
        super.disposeUIResources()
    }

    private fun executeTestScan(
        rawPath: String,
        testScanButton: JButton,
        scanStatusLabel: JLabel,
    ) {
        val probe = AuggieScanProbeRegistry.current()
        if (probe == null) {
            applyScanStatus(testScanButton, scanStatusLabel, SCAN_UNAVAILABLE_MESSAGE)
            return
        }

        val normalizedPath = rawPath.trim().ifEmpty { null }
        val app = ApplicationManager.getApplication()
        if (app == null) {
            val result = invokeProbeSafely(probe, normalizedPath)
            applyScanStatus(testScanButton, scanStatusLabel, result)
            return
        }

        val modalityState = ModalityState.stateForComponent(scanStatusLabel)
        testScanButton.isEnabled = false
        scanStatusLabel.text = "Scanning..."
        scanStatusLabel.toolTipText = null

        app.executeOnPooledThread {
            var result = "Scan cancelled."
            try {
                result = invokeProbeSafely(probe, normalizedPath)
            } finally {
                val update = Runnable {
                    if (!disposedFlag.get()) {
                        applyScanStatus(testScanButton, scanStatusLabel, result)
                    }
                }
                app.invokeLater(update, modalityState) { disposedFlag.get() }
            }
        }
    }

    private fun invokeProbeSafely(probe: AuggieScanProbe, path: String?): String =
        try {
            probe.probe(path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "Scan failed: ${e.message ?: e::class.simpleName ?: "Unknown error"}"
        }

    private fun applyScanStatus(
        testScanButton: JButton,
        scanStatusLabel: JLabel,
        message: String,
    ) {
        val update = Runnable {
            testScanButton.isEnabled = true
            scanStatusLabel.text = message
            scanStatusLabel.toolTipText = message
        }
        if (SwingUtilities.isEventDispatchThread() || ApplicationManager.getApplication() == null) {
            update.run()
        } else {
            SwingUtilities.invokeLater(update)
        }
    }

    companion object {
        const val DISPLAY_NAME = "Auggie Monthly Cost (Local)"
        const val SCAN_UNAVAILABLE_MESSAGE = "Scan service unavailable in headless/test mode"
    }
}
