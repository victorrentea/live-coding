package com.github.victorrentea.livecoding.relay

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.terminal.TerminalTitle
import com.intellij.ui.content.Content
import java.awt.Component
import java.awt.Container
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * **A tab of the reworked terminal** (2026-12-10) — the engine IntelliJ 2026.3
 * runs every terminal tab on (`libghostty-vt`; the classic JediTerm engine was
 * migrated away by `ClassicTerminalEngineMigration.2026.3`).
 *
 * Its tabs are not `TerminalWidget`s: `TerminalToolWindowManager.terminalWidgets`
 * is empty and `findWidgetByContent` answers null for every one of them, so the
 * bridge answered `409 no terminal open` to every ⌘⌃B from 2026.3 on, with a
 * terminal open and selected in front of Victor.
 *
 * The API is `com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager`
 * → `TerminalToolWindowTab.view` → `com.intellij.terminal.frontend.view.TerminalView`,
 * which lives in the terminal plugin's `intellij.terminal.frontend` content module.
 * **All of it by reflection**: the plugin compiles against 2025.1, which has none
 * of it, and a content module has a class loader of its own that this plugin's
 * loader cannot see — so its classes are loaded through the loader of a
 * component the module itself put in the tab.
 */
internal class ReworkedTerminal private constructor(
    val project: Project,
    val tab: Any,
    val view: Any,
    private val loader: ClassLoader,
) {

    val name: String
        get() = (call(view, "getTitle") as? TerminalTitle)?.buildTitle() ?: "Terminal"

    val currentDirectory: String?
        get() = call(view, "getCurrentDirectory") as? String

    /** The shell's pid, once the session has started: `startupOptionsDeferred.getCompleted().pid`. */
    val shellPid: Long?
        get() = runCatching {
            val deferred = call(view, "getStartupOptionsDeferred") ?: return null
            if (call(deferred, "isCompleted") != true) return null
            val options = call(deferred, "getCompleted") ?: return null
            call(options, "getPid") as? Long
        }.getOrNull()

    /** Still one of the tool window's tabs? A closed tab leaves the manager's list. */
    val isAlive: Boolean
        get() = !project.isDisposed && runCatching {
            val manager = manager(project, loader) ?: return false
            (call(manager, "getTabs") as? List<*>)?.any { it === tab } == true
        }.getOrDefault(false)

    /** Raw text into the shell's input — no bracketed paste, no Return added. EDT. */
    fun sendText(text: String) {
        invoke(view, "sendText", text)
    }

    /** The active screen's text (regular or alternate buffer), the last few thousand characters. EDT. */
    fun screen(): String? = runCatching {
        val models = call(view, "getOutputModels") ?: return null
        val active = call(models, "getActive")?.let { call(it, "getValue") } ?: call(models, "getRegular") ?: return null
        val start = call(active, "getStartOffset") ?: return null
        val end = call(active, "getEndOffset") ?: return null
        val text = method(active, "getText", 2)?.invoke(active, start, end)?.toString() ?: return null
        text.takeLast(6000)
    }.onFailure { log.info("reworked terminal: screen not readable: ${it.message}") }.getOrNull()

    companion object {
        private val log = logger<ReworkedTerminal>()
        private const val TABS_KT = "com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManagerKt"
        private const val MANAGER = "com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager"

        /** The tab selected in the Terminal tool window, if it is a reworked one. */
        fun selected(project: Project): ReworkedTerminal? {
            val window = ToolWindowManager.getInstance(project).getToolWindow("Terminal") ?: return null
            val content = window.contentManager.selectedContent ?: return null
            return of(project, content)
        }

        /** The first reworked tab, when none is selected. */
        fun first(project: Project): ReworkedTerminal? {
            val window = ToolWindowManager.getInstance(project).getToolWindow("Terminal") ?: return null
            return window.contentManager.contents.asSequence().mapNotNull { of(project, it) }.firstOrNull()
        }

        private fun of(project: Project, content: Content): ReworkedTerminal? = runCatching {
            val (kt, loader) = load(TABS_KT, content) ?: return null
            val tab = kt.getMethod("getTerminalTab", Content::class.java).invoke(null, content) ?: return null
            val view = call(tab, "getView") ?: return null
            ReworkedTerminal(project, tab, view, loader)
        }.onFailure { log.info("reworked terminal: no tab behind ${content.displayName}: ${it.message}") }.getOrNull()

        private fun manager(project: Project, loader: ClassLoader): Any? =
            project.getService(Class.forName(MANAGER, true, loader))

        /**
         * The class, through the first loader that has it: the terminal plugin's own
         * (in case the module is ever merged into it), then the loader of every
         * component class in the tab — the module's loader among them.
         */
        private fun load(name: String, content: Content): Pair<Class<*>, ClassLoader>? {
            val loaders = LinkedHashSet<ClassLoader>()
            org.jetbrains.plugins.terminal.TerminalToolWindowManager::class.java.classLoader?.let(loaders::add)
            fun walk(c: Component, depth: Int) {
                c.javaClass.classLoader?.let(loaders::add)
                if (depth < 12 && c is Container) c.components.forEach { walk(it, depth + 1) }
            }
            content.component?.let { walk(it, 0) }
            for (loader in loaders) {
                val cls = runCatching { Class.forName(name, true, loader) }.getOrNull() ?: continue
                return cls to cls.classLoader
            }
            return null
        }

        /**
         * A method by name, from a **public** type that declares it. The objects
         * here are instances of internal implementation classes; invoking a method
         * looked up on such a class is refused even when the method is public, so
         * it is looked up on the public interface or superclass that declares it.
         */
        private fun method(target: Any, name: String, arity: Int): Method? {
            val types = generateSequence<Class<*>>(target.javaClass) { it.superclass }.toList()
            val all = LinkedHashSet<Class<*>>()
            fun add(c: Class<*>) { if (all.add(c)) c.interfaces.forEach(::add) }
            types.forEach(::add)
            val candidates = all.asSequence()
                .flatMap { c -> c.declaredMethods.asSequence().filter { it.name == name && it.parameterCount == arity } }
                .toList()
            return candidates.firstOrNull { Modifier.isPublic(it.declaringClass.modifiers) && Modifier.isPublic(it.modifiers) }
                ?: candidates.firstOrNull()?.also { runCatching { it.isAccessible = true } }
        }

        private fun call(target: Any, name: String): Any? = runCatching {
            method(target, name, 0)?.invoke(target)
        }.getOrNull()

        private fun invoke(target: Any, name: String, arg: Any) {
            val m = method(target, name, 1) ?: error("no $name(1) on ${target.javaClass.name}")
            m.invoke(target, arg)
        }
    }
}
