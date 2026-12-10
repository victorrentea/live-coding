package com.github.victorrentea.livecoding.relay

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.intellij.terminal.JBTerminalWidget
import com.intellij.terminal.ui.TerminalWidget
import com.jediterm.terminal.TtyConnector
import org.jetbrains.plugins.terminal.TerminalToolWindowManager
import java.awt.KeyboardFocusManager
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import com.intellij.util.concurrency.AppExecutorUtil
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lets Walkie Talkie deliver a dictation into **one specific** terminal tool
 * window tab.
 *
 * The relay can be pointed at a terminal and will type every later dictation
 * into it. For Terminal.app it addresses the tty and for tmux the pane, and
 * neither touches the focus. A terminal inside this IDE has neither address, so
 * the relay fell back to the only handle available from outside — the
 * application's pid — and delivered by putting the line on the clipboard,
 * activating the IDE and pressing Cmd+V.
 *
 * **Cmd+V goes wherever the caret is.** Measured here, four deliveries, one
 * variable:
 *
 *  - caret in the bound terminal      -> landed correctly
 *  - focus in another application     -> landed correctly (the app is activated)
 *  - caret in the **editor**          -> pasted into the source file, then Enter
 *  - caret in a second terminal tab   -> landed in the wrong terminal
 *
 * and the relay reported success for all four, because "Cmd+V was sent" is the
 * only fact observable from outside a window. On 2026-08-15 that put a dictation
 * into OwnerRestController.java; the backend hot-compiled it and the endpoint
 * answered 500 until somebody read the file.
 *
 * From outside a window you cannot address a pane; from in here `sendCommandToExecute`
 * is right there. So the relay stops guessing and asks us.
 *
 * The listener is loopback-only and gated on a per-run secret. The relay's Chrome
 * extension has no such gate, and that is defensible there: it hands over a CSS
 * selector. This one **types a line into a shell and presses Enter**.
 */
@Service(Service.Level.APP)
class RelayTerminalService : Disposable {

    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    private val log = thisLogger()
    private var server: HttpServer? = null
    private var registryFile: Path? = null

    /** Terminals handed to the relay, by the id it was given.
     *
     * Identity is minted here because a terminal widget is not serialisable and
     * its name is not unique — two tabs are both "Local". */
    private val bound = ConcurrentHashMap<Int, TerminalRef>()
    private val nextId = AtomicInteger(1)

    /** The widget itself, not its name.
     *
     * Name was the first shape and it is wrong for the very case this feature
     * exists to fix: two tabs are both "Local", so a lookup by name would hand
     * the line to whichever came first — the exact "landed in the wrong
     * terminal" failure being repaired. Nothing crosses a process boundary here,
     * so there is no reason to reduce a live object to a string. */
    private data class TerminalRef(val project: Project, val widget: TerminalWidget, val name: String)

    /**
     * **A chat input, as a target** (2026-11-03). An AI assistant's chat tool
     * window takes prompts in a multi-line text field, and Victor wants to dictate
     * into it from across the room the way he dictates into a bound terminal —
     * delivered without the IDE in front, and **submitted**: a paste at the caret
     * leaves the words in the box until somebody presses Enter.
     *
     * The tool window's id is kept beside the field because a chat rebuilds its
     * input when a new conversation starts; the field is re-found inside the same
     * tool window when the one bound has left the screen.
     */
    private data class ChatRef(val project: Project, val toolWindowId: String, var input: javax.swing.text.JTextComponent, val name: String)
    private val chats = ConcurrentHashMap<Int, ChatRef>()

    /** Tabs of the reworked terminal (IntelliJ 2026.3+), which are not `TerminalWidget`s — see [ReworkedTerminal]. */
    private val reworked = ConcurrentHashMap<Int, ReworkedTerminal>()

    fun start() {
        // One listener per IDE process, however many projects are open.
        if (!started.compareAndSet(false, true)) return
        try {
            // Port 0: the OS picks a free one and we publish it. A fixed port
            // would have to be negotiated with every other IDE on the machine.
            val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            val token = ByteArray(16).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it) }

            http.createContext("/") { exchange -> handle(exchange, token) }
            http.executor = null
            http.start()
            server = http

            publish(http.address.port, token)
            log.info("walkie-talkie bridge listening on ${http.address.port}")
        } catch (e: Exception) {
            log.warn("could not start the walkie-talkie bridge", e)
        }
    }

    /**
     * Announce the listener where the relay looks for it.
     *
     * The IDE runs the plugin in its own process, so the pid published here *is*
     * the pid the relay sees in front — unlike VS Code, where the extension host
     * is a child process and the relay has to disambiguate by which window is
     * focused. The relay uses the same `/ping` answer either way.
     */
    private fun publish(port: Int, token: String) {
        val dir = Path.of(System.getProperty("user.home"), ".walkie-talkie", "ide")
        Files.createDirectories(dir)
        val pid = ProcessHandle.current().pid()
        val file = dir.resolve("intellij-$pid.json")
        Files.writeString(file, """{"app":"intellij","port":$port,"token":"$token","pid":$pid}""")
        runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
        registryFile = file
    }

    override fun dispose() {
        server?.stop(0)
        server = null
        registryFile?.let { runCatching { Files.deleteIfExists(it) } }
        registryFile = null
    }

    private fun handle(exchange: HttpExchange, token: String) {
        try {
            if (exchange.requestHeaders.getFirst("x-relay-token") != token) {
                return respond(exchange, 403, """{"ok":false,"error":"bad token"}""")
            }
            when (exchange.requestURI.path) {
                // **On the EDT, all of it.** The listener has a thread of its
                // own, and every question below — which window is active, which
                // tab is selected, write into a widget — is one the platform
                // answers only from the Event Dispatch Thread. Answering it
                // anywhere else throws `Access is allowed from Event Dispatch
                // Thread (EDT) only`, which is exactly how the first bind
                // failed: silently, with the relay falling back to the paste
                // path this whole class exists to retire.
                "/ping" -> onEdt { ping(exchange) }
                "/state" -> onEdt { state(exchange) }
                "/bind" -> onEdt { bind(exchange) }
                "/send" -> onEdt { send(exchange) }
                "/caret" -> onEdt { caret(exchange) }
                "/unbind" -> {
                    idParam(exchange)?.let { bound.remove(it); chats.remove(it); reworked.remove(it) }
                    respond(exchange, 200, """{"ok":true}""")
                }
                else -> respond(exchange, 404, """{"ok":false}""")
            }
        } catch (e: Exception) {
            log.warn("bridge request failed", e)
            runCatching { respond(exchange, 500, """{"ok":false}""") }
        }
    }

    /** Run on the EDT and wait, so the HTTP response is written only once the
     *  answer exists. `invokeAndWait` and not `invokeLater`: the caller is
     *  holding an open socket that has to be answered. */
    private fun onEdt(block: () -> Unit) =
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait(block)

    /**
     * Is this the window Victor is looking at?
     *
     * With two IDEs open there are two listeners, and the only one that can be
     * the window he pressed the key in front of is the focused one. AWT's active
     * window is the honest answer: it is null for every process that is not the
     * one holding the keyboard.
     */
    private fun ping(exchange: HttpExchange) {
        val focused = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow != null
        respond(exchange, 200, """{"ok":true,"app":"intellij","focused":$focused}""")
    }

    /**
     * **Where the caret is, on screen** (2026-10-19) — the relay pins it while
     * Victor dictates at the caret, as it does in VS Code and Terminal.app.
     *
     * From outside, Accessibility answers for IntelliJ's editor but not for its
     * terminal: JediTerm's panel is a focused component with **no role and no
     * caret bounds** (the relay's log, every IntelliJ terminal sentence that
     * morning). In here the panel knows its cursor cell — it is what places the
     * input-method pop-up. Answers the caret's rectangle in AWT screen
     * coordinates (points, y down from the top of the main display — the space
     * Accessibility uses), `h` the line height; 404 when this process does not
     * hold the keyboard or its caret is scrolled out of sight.
     */
    private fun caret(exchange: HttpExchange) {
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
            ?: return respond(exchange, 404, """{"ok":false,"error":"no focus owner"}""")
        if (!owner.isShowing) return respond(exchange, 404, """{"ok":false,"error":"focus owner not showing"}""")
        val found = caretRect(owner)
            ?: return respond(exchange, 404,
                """{"ok":false,"error":${quote("no caret in ${owner.javaClass.simpleName}")}}""")
        val (r, kind) = found
        // A caret scrolled out of its viewport is not on screen, whatever its coordinates say.
        val shown = ((owner as? javax.swing.JComponent)?.visibleRect ?: java.awt.Rectangle(owner.size))
            .also { val o = owner.locationOnScreen; it.translate(o.x, o.y) }
        if (!shown.intersects(java.awt.Rectangle(r.x, r.y, maxOf(r.width, 1), maxOf(r.height, 1)))) {
            return respond(exchange, 404, """{"ok":false,"error":"caret out of view ($kind)"}""")
        }
        respond(exchange, 200,
            """{"ok":true,"x":${r.x},"y":${r.y},"w":${r.width},"h":${r.height},"kind":"$kind"}""")
    }

    private fun caretRect(owner: java.awt.Component): Pair<java.awt.Rectangle, String>? {
        // The editor — and the reworked terminal, which is an editor too.
        com.intellij.openapi.editor.EditorFactory.getInstance().allEditors
            .firstOrNull { it.contentComponent === owner }?.let { editor ->
                val p = editor.visualPositionToXY(editor.caretModel.visualPosition)
                val o = editor.contentComponent.locationOnScreen
                return java.awt.Rectangle(o.x + p.x, o.y + p.y, 2, editor.lineHeight) to "editor"
            }
        // The classic terminal: JediTerm's IME location is the cursor cell's
        // bottom-left (`(coordY + 1) × charHeight`), zero-sized, so the cell's
        // own size comes from the panel's `myCharSize`.
        if (owner is com.jediterm.terminal.ui.TerminalPanel) {
            val at = owner.inputMethodRequests?.getTextLocation(null) ?: return null
            val cell = runCatching {
                generateSequence<Class<*>>(owner.javaClass) { it.superclass }
                    .mapNotNull { c -> c.declaredFields.firstOrNull { it.name == "myCharSize" } }
                    .first().also { it.isAccessible = true }.get(owner) as java.awt.Dimension
            }.getOrNull()
            val h = cell?.height?.takeIf { it > 0 } ?: owner.getFontMetrics(owner.font).height
            return java.awt.Rectangle(at.x, at.y - h, cell?.width ?: 2, h) to "terminal"
        }
        if (owner is javax.swing.text.JTextComponent) {
            val r = runCatching { owner.modelToView2D(owner.caretPosition)?.bounds }.getOrNull() ?: return null
            val o = owner.locationOnScreen
            return java.awt.Rectangle(o.x + r.x, o.y + r.y, maxOf(r.width, 2), r.height) to "text"
        }
        return null
    }

    /** Point me at the terminal that is selected right now. */
    private fun bind(exchange: HttpExchange) {
        val project = focusedProject()
            ?: return respond(exchange, 409, """{"ok":false,"error":"no open project"}""")
        // **The chat, when that is where the keyboard is.** The relay's ⌘⌃B is
        // pressed while looking at what should receive the words; a caret in a
        // chat's input means the chat, not the terminal tab behind it.
        // `kind: "chat"` tells the relay there is no shell to guard.
        // `?target=chat`: the first chat input showing in any tool window, whatever
        // holds the keyboard — how a script exercises this without anybody's mouse.
        val forced = exchange.requestURI.query?.split('&')?.contains("target=chat") == true
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        (chatAt(project, owner) ?: if (forced) anyChat(project) else null)?.let { (toolWindowId, input, name) ->
            val id = nextId.getAndIncrement()
            chats[id] = ChatRef(project, toolWindowId, input, name)
            log.info("bind #$id chat in tool window $toolWindowId (${input.javaClass.name})")
            return respond(exchange, 200,
                """{"ok":true,"id":$id,"kind":"chat","name":${quote(name)},"shellPID":null,""" +
                """"cwd":${project.basePath?.let { quote(it) } ?: "null"}}""")
        }
        // **The selected tab, not the first one.** `terminalWidgets` is a set in
        // no useful order, and Victor presses the key while looking at one
        // particular tab. The content manager is the only thing that knows which.
        //
        // **Either engine** (2026-12-10): the selected tab is asked of the classic
        // engine, then of the reworked one IntelliJ 2026.3 runs every tab on;
        // only with neither recognising it does any open tab do.
        val manager = TerminalToolWindowManager.getInstance(project)
        val selected = manager.toolWindow?.contentManager?.selectedContent
        val selectedWidget = selected?.let { TerminalToolWindowManager.findWidgetByContent(it) }
        if (selectedWidget == null) {
            ReworkedTerminal.selected(project)?.let { return bindReworked(exchange, it) }
        }
        val widget = selectedWidget ?: manager.terminalWidgets.firstOrNull()
            ?: ReworkedTerminal.first(project)?.let { return bindReworked(exchange, it) }
            ?: return respond(exchange, 409, """{"ok":false,"error":"no terminal open"}""")

        val id = nextId.getAndIncrement()
        val name = widget.terminalTitle.buildTitle()
        bound[id] = TerminalRef(project, widget, name)

        // The **shell's** pid, and the reason IDE targets can finally be guarded.
        // From it the relay resolves a tty and asks the question it already asks
        // of a Terminal.app tab: is a shell sitting at a prompt? A dictation
        // typed at a prompt is not a prompt, it is a command.
        val connector = connectorOf(widget)
        val pid = runCatching { connector?.let { shellPid(it) } }.getOrNull()
        // **The directory, asked of the IDE rather than of the process.** A pid
        // is not always there to ask — a widget still starting up has no
        // connector at all — and the folder is the one thing the pid was wanted
        // for on screen: the chip beside the cursor. The widget knows it
        // without any of the reflection above.
        //
        // It said the pid was *unobtainable here* until 2026-09-10, because the
        // connector on this IDE is a `BackendTtyConnector`. It is: that class is
        // a proxy, `shellPid` unwraps it now, and IntelliJ targets are guarded
        // like every other one.
        //
        // Both are read reflectively: they are default methods added to
        // `TerminalWidget` after the platform version this plugin compiles
        // against, and calling them directly would trade a null on old IDEs for
        // a plugin that does not build at all.
        val cwd = call(widget, "getCurrentDirectory") as? String
        log.info("bind #$id ${widget.javaClass.name} connector=${connector?.javaClass?.name} " +
                 "shellPID=$pid cwd=$cwd")
        respond(exchange, 200,
            """{"ok":true,"id":$id,"name":${quote(name)},"shellPID":${pid ?: "null"},""" +
            """"cwd":${cwd?.let { quote(it) } ?: "null"}}""")
    }

    /** The same answer as a classic bind, for a reworked-terminal tab: name, shell pid, folder. */
    private fun bindReworked(exchange: HttpExchange, term: ReworkedTerminal) {
        val id = nextId.getAndIncrement()
        reworked[id] = term
        val name = term.name
        val pid = term.shellPid
        val cwd = term.currentDirectory
        log.info("bind #$id reworked terminal “$name” shellPID=$pid cwd=$cwd")
        respond(exchange, 200,
            """{"ok":true,"id":$id,"name":${quote(name)},"shellPID":${pid ?: "null"},""" +
            """"cwd":${cwd?.let { quote(it) } ?: "null"}}""")
    }

    /**
     * Where a bound terminal is **now**, and whether anything is running in it.
     *
     * The relay re-reads the folder every few seconds because Victor `cd`s
     * between repos inside one session, and a chip still naming the folder he
     * bound in an hour ago says the words are going somewhere they are not.
     * `bind` answers this once; this answers it again without rebinding.
     */
    private fun state(exchange: HttpExchange) {
        val id = idParam(exchange)
            ?: return respond(exchange, 400, """{"ok":false,"error":"expected ?id=N"}""")
        chats[id]?.let { chat ->
            if (liveInput(chat) == null) {
                chats.remove(id)
                return respond(exchange, 404, """{"ok":false,"error":"that chat is gone"}""")
            }
            return respond(exchange, 200,
                """{"ok":true,"kind":"chat","cwd":${chat.project.basePath?.let { quote(it) } ?: "null"}}""")
        }
        reworked[id]?.let { term ->
            if (!term.isAlive) {
                reworked.remove(id)
                return respond(exchange, 404, """{"ok":false,"error":"that terminal is gone"}""")
            }
            return respond(exchange, 200,
                """{"ok":true,"cwd":${term.currentDirectory?.let { quote(it) } ?: "null"}}""")
        }
        val ref = bound[id]
            ?: return respond(exchange, 404, """{"ok":false,"error":"that terminal is gone"}""")
        if (ref.widget !in TerminalToolWindowManager.getInstance(ref.project).terminalWidgets) {
            bound.remove(id)
            return respond(exchange, 404, """{"ok":false,"error":"that terminal is gone"}""")
        }
        // **`getCurrentDirectory` only.** `isCommandRunning` was read here too,
        // as a candidate shell guard for targets with no pid, and it asks the
        // platform a question that needs a read action: every call logged a
        // `softAssertNoReadAccess` stack trace into idea.log. A guard is not
        // worth a Throwable per bind, and the folder is what the relay came for.
        val cwd = call(ref.widget, "getCurrentDirectory") as? String
        respond(exchange, 200,
            """{"ok":true,"cwd":${cwd?.let { quote(it) } ?: "null"}}""")
    }

    private fun send(exchange: HttpExchange) {
        val body = exchange.requestBody.readAllBytes().decodeToString()
        val id = Regex(""""id"\s*:\s*(\d+)""").find(body)?.groupValues?.get(1)?.toIntOrNull()
        val line = Regex(""""line"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(body)?.groupValues?.get(1)
            ?.let { unescapeJson(it) }
        if (id == null || line.isNullOrEmpty()) {
            return respond(exchange, 400, """{"ok":false,"error":"expected {id, line}"}""")
        }
        chats[id]?.let { chat ->
            val input = liveInput(chat) ?: run {
                chats.remove(id)
                return respond(exchange, 404, """{"ok":false,"error":"that chat is gone"}""")
            }
            // **Appended, never replacing**: a draft he left in the box stays, the
            // words follow it — as typing into a terminal's prompt would.
            val doc = input.document
            val draft = doc.getText(0, doc.length)
            doc.insertString(doc.length, if (draft.isBlank() || draft.endsWith(" ") || draft.endsWith("\n")) line else " $line", null)
            input.caretPosition = doc.length
            if (Regex(""""submit"\s*:\s*false""").find(body) == null) submitChat(input, input.text)
            return respond(exchange, 200, """{"ok":true,"name":${quote(chat.name)}}""")
        }
        reworked[id]?.let { term ->
            if (!term.isAlive) {
                reworked.remove(id)
                return respond(exchange, 404, """{"ok":false,"error":"that terminal is gone"}""")
            }
            // Raw text, then the Return as its own write a beat later — the same
            // two-write shape as the classic path below, for the same reasons.
            term.sendText(line)
            if (Regex(""""submit"\s*:\s*false""").find(body) == null) {
                val edt = com.intellij.openapi.application.ApplicationManager.getApplication()
                submitAfterPaste(
                    write = { s -> edt.invokeLater { runCatching { term.sendText(s) } } },
                    screen = {
                        var text: String? = null
                        edt.invokeAndWait { text = term.screen() }
                        text
                    },
                    line = line,
                )
            }
            return respond(exchange, 200, """{"ok":true,"name":${quote(term.name)}}""")
        }
        val ref = bound[id]
            ?: return respond(exchange, 404, """{"ok":false,"error":"that terminal is gone"}""")

        // Still open? A tab the relay points at can be closed while it points at
        // it, and an honest 404 beats a line written into a disposed widget.
        if (ref.widget !in TerminalToolWindowManager.getInstance(ref.project).terminalWidgets) {
            bound.remove(id)
            return respond(exchange, 404, """{"ok":false,"error":"that terminal is gone"}""")
        }
        val widget = ref.widget

        // Straight into that terminal's pty: no window is activated, no focus
        // moves, the caret stays where Victor left it, and his clipboard stays
        // his own. The relay flattens the message to one line before it ever
        // gets here, so this writes exactly one.
        //
        // **The Return is written by hand, as `\r`, instead of letting
        // `sendCommandToExecute` append one.** That appends `\n` — and in a TUI
        // in raw mode `\n` is not Enter, it is *insert a newline*, the very
        // convention Claude Code uses for a multi-line prompt. The dictation then
        // sits in the prompt until Victor presses Return himself, which is
        // exactly what he reported. The tty paths never had it: tmux's
        // `send-keys Enter` and Terminal.app's `do script` press a real Return.
        //
        // **And as a second write, a beat later**, for the other half: a TUI that
        // reads `text\r` in one chunk treats the whole thing as a paste and keeps
        // the Return as text. A separate write is a keypress — which is why the
        // tmux path has always been two calls.
        //
        // **`"submit": false` leaves the Return to Victor** (2026-09-28): the
        // relay's bound delivery types the words and stops; he sends them when
        // he is done. Absent (an older relay), the Return is pressed as before.
        val submit = Regex(""""submit"\s*:\s*false""").find(body) == null
        val tty = connectorOf(widget)
        if (tty == null) {
            // No connector to write to (a widget still starting up). The old
            // route is worse at submitting but better than dropping the line.
            widget.sendCommandToExecute(line)
        } else {
            tty.write(line)
            if (submit) submitAfterPaste(
                write = { s -> tty.write(s) },
                screen = { jediScreen(widget) },
                line = line,
            )
        }
        respond(exchange, 200, """{"ok":true,"name":${quote(ref.name)}}""")
    }

    /**
     * The chat input holding the keyboard, if that is what holds it: an editable,
     * **multi-line** text component inside a tool window other than the terminal.
     * Multi-line, because a tool window's single-line fields are searches and
     * filters, and a prompt box is never one line by design. No assistant is named:
     * the shape is the test, so any chat built on a Swing text area qualifies.
     */
    private fun chatAt(project: Project, owner: java.awt.Component?): Triple<String, javax.swing.text.JTextComponent, String>? {
        val input = owner as? javax.swing.text.JTextComponent ?: return null
        if (!input.isEditable || input is javax.swing.JTextField) return null
        val manager = com.intellij.openapi.wm.ToolWindowManager.getInstance(project)
        val window = manager.toolWindowIds.asSequence().mapNotNull { manager.getToolWindow(it) }
            .firstOrNull { javax.swing.SwingUtilities.isDescendingFrom(input, it.component) } ?: return null
        if (window.id == "Terminal") return null
        return Triple(window.id, input, window.stripeTitle.ifBlank { window.id })
    }

    private fun anyChat(project: Project): Triple<String, javax.swing.text.JTextComponent, String>? {
        val manager = com.intellij.openapi.wm.ToolWindowManager.getInstance(project)
        return manager.toolWindowIds.asSequence().mapNotNull { manager.getToolWindow(it) }
            .filter { it.id != "Terminal" && it.isVisible }
            .mapNotNull { w ->
                com.intellij.util.ui.UIUtil.uiTraverser(w.component).filter(javax.swing.text.JTextComponent::class.java)
                    .firstOrNull { it.isShowing && it.isEditable && it !is javax.swing.JTextField }
                    ?.let { Triple(w.id, it, w.stripeTitle.ifBlank { w.id }) }
            }.firstOrNull()
    }

    /** The bound input if it is still on screen, else the chat's current one: the
     *  first editable multi-line text component showing in the same tool window. */
    private fun liveInput(chat: ChatRef): javax.swing.text.JTextComponent? {
        if (chat.project.isDisposed) return null
        if (chat.input.isShowing) return chat.input
        val window = com.intellij.openapi.wm.ToolWindowManager.getInstance(chat.project).getToolWindow(chat.toolWindowId)
            ?: return null
        val found = com.intellij.util.ui.UIUtil.uiTraverser(window.component).filter(javax.swing.text.JTextComponent::class.java)
            .firstOrNull { it.isShowing && it.isEditable && it !is javax.swing.JTextField }
        // A chat whose tool window is hidden still has its input, off screen: keep the old one.
        return found?.also { chat.input = it } ?: chat.input.takeIf { it.isDisplayable }
    }

    /**
     * **Enter, pressed on that field and nowhere else** — the field's own key
     * binding for Enter, run directly. A synthetic key event would go through the
     * IDE's dispatcher, which routes by *focus*, and the point is that the IDE need
     * not be in front. The binding is what the chat put there for Enter (its
     * submit), found through the field's input map as Swing itself would.
     *
     * 0.3 s after the text, because a chat may gate submit on state it derives
     * from the text (non-empty, not busy) a beat after the document changes.
     */
    private fun submitChat(input: javax.swing.text.JTextComponent, line: String) {
        val exec = AppExecutorUtil.getAppScheduledExecutorService()
        fun press() {
            val enter = javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0)
            val key = input.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).get(enter)
                ?: input.getInputMap(javax.swing.JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(enter)
            val action = key?.let { input.actionMap.get(it) }
            if (action == null) {
                log.warn("chat input ${input.javaClass.name} has no Enter binding — the words wait in the box")
                return
            }
            action.actionPerformed(java.awt.event.ActionEvent(input, java.awt.event.ActionEvent.ACTION_PERFORMED, key.toString()))
        }
        val edt = com.intellij.openapi.application.ApplicationManager.getApplication()
        exec.schedule({ edt.invokeLater { press() } }, 300, TimeUnit.MILLISECONDS)
        // Not pressed again: a chat that keeps its text after submitting would send it twice.
        exec.schedule({ edt.invokeLater {
            if (input.text.trim() == line.trim()) log.warn("chat input still holds the words 1 s after Enter — not submitted?")
        } }, 1000, TimeUnit.MILLISECONDS)
    }

    /** The project whose window holds the keyboard, not simply the first open.
     *
     * Two projects are two frames, and with the wrong one chosen the relay binds
     * a terminal in a repo Victor is not looking at — the same class of mistake
     * as picking the wrong tab, one level up. */
    private fun focusedProject(): Project? {
        val open = ProjectManager.getInstance().openProjects.filter { !it.isDisposed }
        return open.firstOrNull {
            com.intellij.openapi.wm.WindowManager.getInstance().suggestParentWindow(it)?.isActive == true
        } ?: open.firstOrNull()
    }

    private fun idParam(exchange: HttpExchange): Int? =
        exchange.requestURI.query?.split('&')
            ?.firstOrNull { it.startsWith("id=") }?.removePrefix("id=")?.toIntOrNull()

    private fun respond(exchange: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    /**
     * The shell behind a terminal widget, by reflection.
     *
     * The connector is a `PtyProcessTtyConnector` wrapping a `PtyProcess`, whose
     * `pid()` is what the relay needs — but that class has moved package between
     * platform versions and its process field is not public in any of them. A
     * hard import would pin the plugin to one IDE build for a value that is a
     * *nice-to-have*: without it the relay simply reports the target as
     * unguarded, which is what it did for every IDE target until now. Failing
     * soft is therefore the correct shape, and reflection is what failing soft
     * costs.
     */
    /** A no-arg call by name, for platform API newer than we compile against. */
    private fun call(target: Any, method: String): Any? = runCatching {
        target.javaClass.methods.firstOrNull { it.name == method && it.parameterCount == 0 }
            ?.also { it.isAccessible = true }
            ?.invoke(target)
    }.getOrNull()

    /**
     * The connector behind a terminal tab, **whichever route created the tab**.
     *
     * `TerminalWidget.getTtyConnector()` reads a `TtyConnectorAccessor` that is
     * only populated when the tab was connected through the new-widget API.
     * Measured on this Mac (IntelliJ 2026.2, `terminalEngine=CLASSIC`): a normal
     * terminal tab answers **null** there, and null cost two things at once —
     * `bind` reported `shellPID: null`, so the chip beside the cursor fell back
     * to the app's name and the shell guard was off, and `send` fell into the
     * `sendCommandToExecute` branch, which appends `\n`. In a TUI in raw mode
     * `\n` is not Enter, so every dictation sat unsent in the prompt — the
     * exact symptom the `\r` write was added to fix, in a build that already
     * had the fix.
     *
     * The classic widget underneath is still a JediTerm one and still holds a
     * real `ProcessTtyConnector`, which is both the thing to write `\r` to and
     * the only object here that knows the shell's `Process`.
     */
    /**
     * **The Return, 0.5 s after the text, and again while the sentence is still
     * in the prompt box** (2026-09-28). Claude Code 2.1.283 folds a key that
     * lands within ~150 ms of a large chunk into the paste, and a Return inside
     * a paste is a newline: the `\r` at 120 ms became a blank line under the
     * sentence, which sat unsent — Victor's screenshot from Terminal.app, where
     * even 0.5 s was folded once. So after the first `\r` the screen is read
     * back and, while the sentence's opening is still after the last `❯` — or
     * Claude Code's *review and press Enter to send* hint is up — another `\r`
     * goes, up to two, 0.5 s apart. A submitted sentence is echoed with `>` and
     * the box is empty, so no Return lands on an empty prompt.
     *
     * A widget whose screen cannot be read (no JediTerm underneath) gets one
     * blind second Return at 1.5 s instead: the cost is an Enter on an empty
     * prompt when the first one worked, which in Claude Code is nothing.
     */
    private fun submitAfterPaste(write: (String) -> Unit, screen: () -> String?, line: String) {
        val exec = AppExecutorUtil.getAppScheduledExecutorService()
        val opening = line.lineSequence().first().filterNot { it.isWhitespace() }.take(20)
        fun stillInPrompt(text: String): Boolean {
            val squashed = text.filterNot { it.isWhitespace() }
            val prompt = squashed.lastIndexOf('❯')
            if (prompt < 0 || opening.isEmpty()) return false
            val after = squashed.substring(prompt + 1)
            return after.contains(opening) || after.contains("invisiblecharacter", ignoreCase = true)
                || after.contains("pressEntertosend", ignoreCase = true)
        }
        fun press(n: Int) {
            runCatching { write("\r") }
            if (n >= 3) return
            exec.schedule({
                val text = screen()
                if (text == null) { if (n == 1) press(2) }        // blind second Return, once
                else if (stillInPrompt(text)) press(n + 1)
            }, if (screen() == null) 1000 else 500, TimeUnit.MILLISECONDS)
        }
        exec.schedule({ press(1) }, 500, TimeUnit.MILLISECONDS)
    }

    /** A classic (JediTerm) tab's screen, or null when there is no JediTerm underneath. */
    private fun jediScreen(widget: TerminalWidget): String? = runCatching {
        val buf = JBTerminalWidget.asJediTermWidget(widget)?.terminalTextBuffer ?: return@runCatching null
        buf.lock()
        try {
            (0 until buf.height).joinToString("\n") { buf.getLine(it).text }
        } finally {
            buf.unlock()
        }
    }.getOrNull()

    private fun connectorOf(widget: TerminalWidget): TtyConnector? =
        widget.ttyConnector
            ?: runCatching { JBTerminalWidget.asJediTermWidget(widget)?.processTtyConnector }.getOrNull()

    private fun shellPid(connector: Any): Long? = runCatching {
        // **The proxy first, or there is no process to find.** Since 2026.2 a
        // local terminal tab is created by `BackendTerminalRunner`, which builds
        // the ordinary `PtyProcessTtyConnector` and then wraps it in
        // `com.jetbrains.rdserver.terminal.BackendTtyConnector` — a
        // `ProxyTtyConnector`, whose whole content is a `getConnector()`
        // returning the real one. Nothing in *its* class hierarchy is called
        // `getProcess`, so the two searches below found nothing and every
        // IntelliJ target came back `shellPID=null`, i.e. unguarded, with the
        // relay flashing `⚠️ no shell guard` as the only answer to ⌘⌃B.
        //
        // Unwrapped by name rather than against `ProxyTtyConnector`: that
        // interface lives in the terminal plugin and the wrapper in a
        // remote-dev module, and this plugin compiles against neither. Same
        // bargain as everything else here — a rename costs a null, not a build.
        val target = unwrapProxy(connector)
        // A getter first — JediTerm's ProcessTtyConnector exposes one and a
        // public method is the part of a class least likely to move.
        generateSequence(target.javaClass) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name == "getProcess" && it.parameterCount == 0 }
            ?.also { it.isAccessible = true }
            ?.invoke(target)
            ?.let { return (it as? Process)?.pid() }

        generateSequence(target.javaClass) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.name == "myProcess" || it.name == "process" }
            ?.also { it.isAccessible = true }
            ?.get(target)
            ?.let { (it as? Process)?.pid() }
    }.onFailure { log.info("no shell pid from ${connector.javaClass.name}: ${it.message}") }.getOrNull()

    /** The connector a chain of proxies is standing in front of.
     *
     * Bounded rather than `while (true)`: this walks objects the platform owns,
     * and a connector that answered `getConnector()` with itself — or with a
     * ring of two — would otherwise hang the EDT, which every bind here runs on.
     * Three links is already two more than anything observed. */
    private fun unwrapProxy(connector: Any): Any {
        var target = connector
        repeat(3) {
            val inner = call(target, "getConnector") ?: return target
            if (inner === target || inner !is TtyConnector) return target
            target = inner
        }
        return target
    }

    /**
     * JSON's string escapes, all of them — and the two that were missing cost a
     * feature.
     *
     * This used to be `replace("\\\"", "\"")` then `replace("\\\\", "\\")`, which
     * handles a quote and a backslash and silently passes **`\n` through as two
     * characters**. That was invisible for as long as a dictation was one line:
     * since 2026-09-07 the relay sends the words, a blank line, then one
     * bracketed clause per line — so every delivery into an IntelliJ terminal
     * has arrived since as a single run-on line with a literal `\n\n` sitting in
     * the middle of it, where VS Code's extension, which calls `JSON.parse`, has
     * been getting the real thing. Measured end to end on 2026-09-10, reading
     * back the exact bytes the pty received.
     *
     * The old pair was also wrong in the order it ran: `\\"` unescapes to `\"`
     * under the first pass and then to a bare quote under the second. One
     * left-to-right scan cannot make that mistake, which is the other reason
     * this is a loop rather than a longer chain of `replace`s.
     */
    private fun unescapeJson(s: String): String {
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\' || i + 1 >= s.length) { out.append(c); i++; continue }
            when (val e = s[i + 1]) {
                'n' -> { out.append('\n'); i += 2 }
                'r' -> { out.append('\r'); i += 2 }
                't' -> { out.append('\t'); i += 2 }
                'b' -> { out.append('\b'); i += 2 }
                'f' -> { out.append('\u000C'); i += 2 }
                '"', '\\', '/' -> { out.append(e); i += 2 }
                'u' -> {
                    val hex = s.drop(i + 2).take(4)
                    val code = hex.toIntOrNull(16)
                    if (hex.length == 4 && code != null) { out.append(code.toChar()); i += 6 }
                    // Not an escape we understand: keep both characters rather
                    // than swallow them. A line that arrives slightly odd beats a
                    // line that arrives short.
                    else { out.append(c); i++ }
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    private fun quote(s: String) =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\""
}


/**
 * Start the bridge as soon as any project opens.
 *
 * A project activity rather than an application listener because the terminal
 * tool window is a per-project thing and there is nothing worth listening on
 * before one exists. The service guards itself against running twice.
 */
class RelayTerminalStarter : ProjectActivity {
    override suspend fun execute(project: Project) {
        service<RelayTerminalService>().start()
    }
}
