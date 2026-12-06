package com.github.mc.auggiecost.service

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity

/**
 * Triggers an asynchronous Auggie session scan when a project opens.
 */
internal class AuggieCostStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        AuggieCostService.getInstance().requestRefresh()
    }
}
