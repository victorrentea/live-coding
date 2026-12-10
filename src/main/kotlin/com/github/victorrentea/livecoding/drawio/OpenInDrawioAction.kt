package com.github.victorrentea.livecoding.drawio

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.vfs.VirtualFile

/**
 * Right-click › Open In › draw.io Desktop Application, on a local `*.drawio.png`.
 * Double-click already does this (see [DrawioPngFileType]); the menu entry says it out loud,
 * next to Finder / Associated Application / Terminal, where one looks for "open it elsewhere".
 */
class OpenInDrawioAction : DumbAwareAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = drawioPng(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val file = drawioPng(e) ?: return
        val project = e.project
        ApplicationManager.getApplication().executeOnPooledThread {
            DrawioPngFileType.openInDrawio(project, file)
        }
    }

    private fun drawioPng(e: AnActionEvent): VirtualFile? =
        e.getData(CommonDataKeys.VIRTUAL_FILE)
            ?.takeIf { !it.isDirectory && it.isInLocalFileSystem && DrawioPngFileType.isDrawioPng(it) }
}
