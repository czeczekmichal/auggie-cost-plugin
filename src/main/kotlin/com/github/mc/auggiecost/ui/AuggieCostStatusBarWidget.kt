package com.github.mc.auggiecost.ui

import com.github.mc.auggiecost.data.BudgetStatus
import com.github.mc.auggiecost.service.AuggieCostService
import com.github.mc.auggiecost.service.AuggieCostSnapshot
import com.github.mc.auggiecost.settings.AuggieCostSettings
import com.github.mc.auggiecost.settings.AuggieCostSettingsListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.CustomStatusBarWidget
import com.intellij.openapi.wm.StatusBar
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Color
import java.awt.Cursor
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JComponent
import javax.swing.SwingUtilities
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Status bar widget rendering current-month local Auggie spend with budget color indicators,
 * rich hover tooltip, and click-to-open breakdown popup.
 */
class AuggieCostStatusBarWidget(
    private val project: Project,
    parentScope: CoroutineScope? = null,
) : CustomStatusBarWidget {

    internal data class PresentationState(
        val text: String,
        val budgetStatus: BudgetStatus,
        val foreground: Color,
        val tooltipHtml: String,
    )

    private val disposed = AtomicBoolean(false)
    private val settingsVersion = MutableStateFlow(0L)

    private val widgetJob = SupervisorJob(parentScope?.coroutineContext?.get(Job))
    private val widgetScope = CoroutineScope(
        (parentScope?.coroutineContext?.minusKey(Job) ?: EmptyCoroutineContext) +
            widgetJob +
            Dispatchers.Default,
    )

    private var currentBudgetStatus: BudgetStatus = BudgetStatus.NONE
    private var renderedText: String? = null
    private var renderedForegroundRgb: Int? = null
    private var renderedTooltip: String? = null

    private val label: JBLabel = object : JBLabel() {
        override fun updateUI() {
            super.updateUI()
            isOpaque = false
            font = JBUI.CurrentTheme.StatusBar.font()
            border = JBUI.CurrentTheme.StatusBar.Widget.border()
            val updatedColor = AuggieCostUiFormatting.foregroundForBudgetStatus(currentBudgetStatus)
            foreground = updatedColor
            renderedForegroundRgb = updatedColor.rgb
        }
    }.apply {
        isOpaque = false
        font = JBUI.CurrentTheme.StatusBar.font()
        border = JBUI.CurrentTheme.StatusBar.Widget.border()
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (!disposed.get() && SwingUtilities.isLeftMouseButton(e)) {
                        AuggieCostBreakdownPopup.show(
                            project = project,
                            anchor = this@apply,
                            service = AuggieCostService.getInstance(),
                            settings = AuggieCostSettings.getInstance(),
                        )
                    }
                }
            },
        )
    }

    init {
        val service = AuggieCostService.getInstance()
        val settings = AuggieCostSettings.getInstance()
        val initialState = computePresentationState(service.snapshot.value, settings, project)
        if (SwingUtilities.isEventDispatchThread()) {
            applyPresentationState(initialState)
        } else {
            SwingUtilities.invokeLater {
                if (!disposed.get()) {
                    applyPresentationState(initialState)
                }
            }
        }

        val app = ApplicationManager.getApplication()
        if (app != null && !app.isDisposed) {
            app.messageBus.connect(this).subscribe(
                AuggieCostSettingsListener.TOPIC,
                object : AuggieCostSettingsListener {
                    override fun onSettingsChanged() {
                        settingsVersion.value = settingsVersion.value + 1L
                    }
                },
            )
        }

        widgetScope.launch {
            combine(service.snapshot, settingsVersion) { snapshot, _ ->
                computePresentationState(snapshot, AuggieCostSettings.getInstance(), project)
            }.collect { state ->
                withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                    if (!disposed.get()) {
                        applyPresentationState(state)
                    }
                }
            }
        }
    }

    override fun ID(): String = AuggieCostStatusBarWidgetFactory.WIDGET_ID

    override fun getComponent(): JComponent = label

    override fun install(statusBar: StatusBar) {
        // State subscription starts in init and updates the custom component directly.
    }

    override fun dispose() {
        if (disposed.compareAndSet(false, true)) {
            widgetScope.cancel()
        }
    }

    internal fun isWidgetDisposed(): Boolean = disposed.get()

    internal fun applyPresentationState(state: PresentationState) {
        currentBudgetStatus = state.budgetStatus
        val textChanged = renderedText != state.text
        val colorChanged = renderedForegroundRgb != state.foreground.rgb
        val tooltipChanged = renderedTooltip != state.tooltipHtml

        if (!textChanged && !colorChanged && !tooltipChanged) {
            return
        }

        if (textChanged) {
            label.text = state.text
            renderedText = state.text
        }
        if (colorChanged) {
            label.foreground = state.foreground
            renderedForegroundRgb = state.foreground.rgb
        }
        if (tooltipChanged) {
            label.toolTipText = state.tooltipHtml
            renderedTooltip = state.tooltipHtml
        }

        if (textChanged) {
            label.revalidate()
        }
        if (textChanged || colorChanged) {
            label.repaint()
        }
    }

    companion object {
        internal fun computePresentationState(
            snapshot: AuggieCostSnapshot,
            settings: AuggieCostSettings,
            project: Project,
        ): PresentationState {
            val summary = snapshot.summaryForScope(
                projectBasePath = project.basePath,
                currentProjectOnly = settings.state.currentProjectOnly,
            )
            val text = AuggieCostUiFormatting.formatStatusBarText(
                snapshot = snapshot,
                summary = summary,
                decimalPlaces = settings.effectiveDecimalPlaces(),
            )
            val budgetStatus = if (snapshot.isInitialScanComplete) summary.budgetStatus else BudgetStatus.NONE
            val foreground = AuggieCostUiFormatting.foregroundForBudgetStatus(budgetStatus)
            val tooltipHtml = AuggieCostUiFormatting.buildWidgetTooltipHtml(
                snapshot = snapshot,
                summary = summary,
                settings = settings,
                project = project,
            )
            return PresentationState(
                text = text,
                budgetStatus = budgetStatus,
                foreground = foreground,
                tooltipHtml = tooltipHtml,
            )
        }
    }
}
