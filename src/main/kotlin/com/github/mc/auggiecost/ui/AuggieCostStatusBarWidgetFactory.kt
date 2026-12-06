package com.github.mc.auggiecost.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import kotlinx.coroutines.CoroutineScope

/**
 * Registers the always-available local Auggie monthly cost status bar widget.
 */
class AuggieCostStatusBarWidgetFactory : StatusBarWidgetFactory {

    override fun getId(): String = WIDGET_ID

    override fun getDisplayName(): String = DISPLAY_NAME

    override fun isAvailable(project: Project): Boolean = true

    override fun canBeEnabledOn(statusBar: StatusBar): Boolean = true

    override fun createWidget(project: Project): StatusBarWidget = AuggieCostStatusBarWidget(project)

    override fun createWidget(project: Project, scope: CoroutineScope): StatusBarWidget =
        AuggieCostStatusBarWidget(project, scope)

    override fun disposeWidget(widget: StatusBarWidget) {
        Disposer.dispose(widget)
    }

    companion object {
        const val WIDGET_ID = "AuggieCostStatusBarWidget"
        const val DISPLAY_NAME = "Auggie Monthly Cost (Local)"
    }
}
