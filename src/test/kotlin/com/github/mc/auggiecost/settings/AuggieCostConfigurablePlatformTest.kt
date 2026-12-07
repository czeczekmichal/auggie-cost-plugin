package com.github.mc.auggiecost.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.JBIntSpinner
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.UIUtil
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JButton
import javax.swing.JLabel

class AuggieCostConfigurablePlatformTest : BasePlatformTestCase() {

    private var savedStateSnapshot: AuggieCostSettings.State? = null
    private var configurable: AuggieCostConfigurable? = null

    override fun setUp() {
        super.setUp()
        savedStateSnapshot = AuggieCostSettings.State().apply {
            copyFrom(AuggieCostSettings.getInstance().state)
        }
    }

    override fun tearDown() {
        try {
            AuggieScanProbeRegistry.unregister()
            configurable?.disposeUIResources()
            configurable = null
            savedStateSnapshot?.let { snapshot ->
                val restored = AuggieCostSettings.State().apply { copyFrom(snapshot) }
                AuggieCostSettings.getInstance().loadState(restored)
            }
        } finally {
            super.tearDown()
        }
    }

    fun testServiceResolvesAndConfigurableApplyPublishesMessageBus() {
        val settings = AuggieCostSettings.getInstance()
        settings.loadState(AuggieCostSettings.State())

        val changeEvents = AtomicInteger(0)
        ApplicationManager.getApplication().messageBus
            .connect(testRootDisposable)
            .subscribe(
                AuggieCostSettingsListener.TOPIC,
                object : AuggieCostSettingsListener {
                    override fun onSettingsChanged() {
                        changeEvents.incrementAndGet()
                    }
                },
            )

        val ui = AuggieCostConfigurable().also { configurable = it }
        assertEquals("Auggie Monthly Cost (Local)", ui.displayName)

        val panel = ui.createComponent() as DialogPanel
        assertFalse(ui.isModified)

        val sessionsField = UIUtil.findComponentOfType(panel, TextFieldWithBrowseButton::class.java)!!
        val textFields = UIUtil.findComponentsOfType(panel, JBTextField::class.java)
            .filter { it != sessionsField.textField }
        val overheadField = textFields[0]
        val budgetField = textFields[1]
        val spinners = UIUtil.findComponentsOfType(panel, JBIntSpinner::class.java)
        val warningSpinner = spinners[0]
        val criticalSpinner = spinners[1]
        val refreshSpinner = spinners[2]
        @Suppress("UNCHECKED_CAST")
        val decimalCombo = UIUtil.findComponentOfType(panel, ComboBox::class.java) as ComboBox<Int>
        val checkBoxes = UIUtil.findComponentsOfType(panel, JBCheckBox::class.java)
        val systemCeCheckBox = checkBoxes[0]
        val notifyCheckBox = checkBoxes[1]
        val utcCheckBox = checkBoxes[2]
        val projectOnlyCheckBox = checkBoxes[3]

        assertTrue(systemCeCheckBox.isSelected)
        assertEquals("10", overheadField.text)
        assertTrue(overheadField.isEnabled)

        sessionsField.text = "/tmp/custom-sessions"
        overheadField.text = "12.6"
        budgetField.text = "75.25"
        warningSpinner.number = 85
        criticalSpinner.number = 95
        notifyCheckBox.isSelected = false
        refreshSpinner.number = 45
        decimalCombo.selectedItem = 4
        utcCheckBox.isSelected = true
        projectOnlyCheckBox.isSelected = true

        assertTrue(ui.isModified)
        assertTrue(panel.validateAll().isEmpty())

        ui.apply()

        assertFalse(ui.isModified)
        assertEquals(1, changeEvents.get())
        assertEquals("/tmp/custom-sessions", settings.state.customSessionsPath)
        assertTrue(settings.state.includeSystemAndContextEngineCost)
        assertEquals("12.6", settings.state.systemAndContextEnginePercent)
        assertEquals("75.25", settings.state.monthlyBudgetUsd)
        assertEquals(85, settings.state.warningThresholdPercent)
        assertEquals(95, settings.state.criticalThresholdPercent)
        assertFalse(settings.state.notifyOnBudgetThreshold)
        assertEquals(45, settings.state.refreshIntervalSeconds)
        assertEquals(4, settings.state.decimalPlaces)
        assertTrue(settings.state.useUtcTimezone)
        assertTrue(settings.state.currentProjectOnly)

        systemCeCheckBox.isSelected = false
        assertFalse(overheadField.isEnabled)
        assertTrue(ui.isModified)
        assertTrue(panel.validateAll().isEmpty())
        ui.apply()
        assertFalse(ui.isModified)
        assertFalse(settings.state.includeSystemAndContextEngineCost)
        assertEquals("12.6", settings.state.systemAndContextEnginePercent)

        sessionsField.text = "/tmp/unsaved"
        assertTrue(ui.isModified)
        ui.reset()
        assertFalse(ui.isModified)
        assertEquals("/tmp/custom-sessions", sessionsField.text)
    }

    fun testMonthlyBudgetAndOverheadValidationRejectInvalidValues() {
        val ui = AuggieCostConfigurable().also { configurable = it }
        val panel = ui.createComponent() as DialogPanel
        val sessionsField = UIUtil.findComponentOfType(panel, TextFieldWithBrowseButton::class.java)!!
        val textFields = UIUtil.findComponentsOfType(panel, JBTextField::class.java)
            .filter { it != sessionsField.textField }
        val overheadField = textFields[0]
        val budgetField = textFields[1]
        val systemCeCheckBox = UIUtil.findComponentsOfType(panel, JBCheckBox::class.java).first()

        budgetField.text = "-10"
        assertFalse(panel.validateAll().isEmpty())

        budgetField.text = "not-a-number"
        assertFalse(panel.validateAll().isEmpty())

        budgetField.text = "0"
        assertTrue(panel.validateAll().isEmpty())

        budgetField.text = "125.50"
        assertTrue(panel.validateAll().isEmpty())

        overheadField.text = "-5"
        assertFalse(panel.validateAll().isEmpty())

        overheadField.text = "1001"
        assertFalse(panel.validateAll().isEmpty())

        overheadField.text = "abc"
        assertFalse(panel.validateAll().isEmpty())

        overheadField.text = ""
        assertFalse(panel.validateAll().isEmpty())

        // Disabling the checkbox allows an empty overhead field without blocking Apply
        systemCeCheckBox.isSelected = false
        assertTrue(panel.validateAll().isEmpty())

        systemCeCheckBox.isSelected = true
        overheadField.text = "12.6"
        assertTrue(panel.validateAll().isEmpty())
    }

    fun testScanButtonHandlesMissingProbeAndLiveTypedPath() {
        val ui = AuggieCostConfigurable().also { configurable = it }
        val panel = ui.createComponent() as DialogPanel

        val sessionsField = UIUtil.findComponentOfType(panel, TextFieldWithBrowseButton::class.java)!!
        val testScanButton = UIUtil.findComponentsOfType(panel, JButton::class.java)
            .single { it.text == "Test Scan" }
        val statusLabel = UIUtil.findComponentsOfType(panel, JLabel::class.java)
            .last { it.text.isEmpty() }

        AuggieScanProbeRegistry.unregister()
        testScanButton.doClick()
        assertEquals(AuggieCostConfigurable.SCAN_UNAVAILABLE_MESSAGE, statusLabel.text)
        assertTrue(testScanButton.isEnabled)

        val receivedPath = AtomicReference<String?>("__unset__")
        val latch = CountDownLatch(1)
        AuggieScanProbeRegistry.register { customPath ->
            receivedPath.set(customPath)
            latch.countDown()
            "Found 3 files, current month: $1.23"
        }

        sessionsField.text = "  /tmp/typed-before-apply  "
        testScanButton.doClick()

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        waitForCondition {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            statusLabel.text == "Found 3 files, current month: $1.23" && testScanButton.isEnabled
        }
        assertEquals("/tmp/typed-before-apply", receivedPath.get())

        val blankLatch = CountDownLatch(1)
        AuggieScanProbeRegistry.register { customPath ->
            receivedPath.set(customPath)
            blankLatch.countDown()
            "Auto-detect OK"
        }
        sessionsField.text = "   "
        testScanButton.doClick()

        assertTrue(blankLatch.await(5, TimeUnit.SECONDS))
        waitForCondition {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            statusLabel.text == "Auto-detect OK" && testScanButton.isEnabled
        }
        assertNull(receivedPath.get())
    }

    fun testScanButtonDisplaysProbeErrorAndReEnablesButton() {
        val ui = AuggieCostConfigurable().also { configurable = it }
        val panel = ui.createComponent() as DialogPanel

        val testScanButton = UIUtil.findComponentsOfType(panel, JButton::class.java)
            .single { it.text == "Test Scan" }
        val statusLabel = UIUtil.findComponentsOfType(panel, JLabel::class.java)
            .last { it.text.isEmpty() }

        val latch = CountDownLatch(1)
        AuggieScanProbeRegistry.register {
            latch.countDown()
            throw IllegalStateException("Directory not readable")
        }

        testScanButton.doClick()
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        waitForCondition {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            statusLabel.text == "Scan failed: Directory not readable" && testScanButton.isEnabled
        }
    }

    private fun waitForCondition(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("Condition was not met within ${timeoutMs}ms", condition())
    }
}
