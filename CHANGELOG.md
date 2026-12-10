<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# live-coding Changelog

## Unreleased

## 1.0.48 - 2026-12-10

### Fixed

- **Walkie Talkie binds the terminal again on IntelliJ 2026.3.** 2026.3 runs every terminal tab on the reworked
  engine, whose tabs are not classic terminal widgets, so the bridge answered *no terminal open* with a terminal
  selected. It now finds the selected tab through the reworked terminal's own API (by reflection: the plugin still
  builds against 2025.1) and delivers into it, Return and screen read-back included; classic tabs work as before.

## 1.0.47 - 2026-12-10

### Added

- **Open In › draw.io Desktop Application.** Right-click a `*.drawio.png` › *Open In* now lists draw.io next to
  Finder and the associated application, so the way to edit the diagram is visible in the menu, not only on
  double-click.

## 1.0.46 - 2026-11-23

### Added

- **Auto-reload from disk.** Files changed outside the editor (an AI agent in a terminal, a build, git)
  show up within about a second, with no click, even while the IDE keeps the focus or sits in the
  background. The IDE's file watcher only marks changed files; the scan that reloads them normally
  waits for the window to be activated. The plugin now starts that scan every second - it visits only
  the marked files, so an idle tick costs next to nothing. On by default; switch it off in
  *Settings › Tools › Live-Coding*.

## 1.0.45 - 2026-11-19

### Changed

- **Token highlighting stripes only the selected text.** With nothing selected the editor stays clean
  (the status bar still counts the whole file); select all to see the whole file's tokens.
- The stripes use the same palette as the VS Code twin in every theme - pastel blue / amber with
  near-black text - and are painted above the selection, which used to hide them.

## 1.0.44 - 2026-11-10

### Fixed

- `Cmd+click` in the Quick Definition popup did nothing (the link underlined, but no jump): the editor stops reporting the click once its press is consumed, so the jump now happens on the press.

## 1.0.43 - 2026-11-10

### Added

- **Navigable Quick Definition popup** (`⌥Space` / `Ctrl+Shift+I`). Inside the popup:
  - `Cmd+click` (`Ctrl+click`) a token jumps to its declaration and closes the popup; holding `Cmd` underlines the link.
  - The Quick Definition shortcut again, on the token under the caret, shows *its* definition in the same popup.
  - The Back shortcut (`⌘[` / `Ctrl+Alt+←`) returns to the previous definition.

## 1.0.42 - 2026-11-03

### Added

- Walkie Talkie bridge: a bind made while the caret is in an AI chat's prompt box (a multi-line text field in any tool window but the terminal) binds that chat. Later dictations are typed into it and submitted with the field's own Enter binding, without the IDE in front.

## 1.0.41 - 2026-10-28

### Changed

- The **Reload All from Disk** button moved to the far left of the main toolbar, before the project name.

## 1.0.40 - 2026-10-28

### Added

- **Reload All from Disk button** at the right of the main toolbar - one click instead of
  `File | Reload All from Disk`, for when an AI agent changes files faster than the IDE notices.

## 1.0.39 - 2026-10-26

### Changed

- **Token counter in the status bar** now looks like its VS Code twin: Clawd (the Claude Code
  mascot) followed by the bare count - `🦀 1,935` instead of `1,935 tok (GPT)`. **Clicking it toggles
  the token-boundary highlighting** directly; the model-family popup is gone. The family (GPT-5/4o,
  GPT-4/3.5, Claude, Gemini) and the `~` estimate marker moved to the tooltip, and the family is
  picked in *Settings › Tools › Live-Coding*.

### Added

- Walkie Talkie bridge: `GET /caret` answers where the caret is on screen (editor, classic terminal, text fields), so the relay can point at it while dictating into an IntelliJ terminal.

## 1.0.38 - 2026-09-16

### Fixed

- **Compatible again with IntelliJ IDEA 2026.3.** The settings panel of the *Cognitive Complexity
  Hint* inlay provider was still built with UI DSL v1 (`com.intellij.ui.layout.panel`), which was
  removed in build 263 — opening it there would have thrown `NoSuchClassError`. The panel has no
  settings to show, so it is now a plain empty `JPanel` and the removed API is gone from the plugin
  entirely. This is what the Marketplace's verifier flagged when it capped 1.0.37 at `262.*`; the
  other finding in that report (`com.intellij.dvcs.repo` "not found" through Git4Idea) no longer
  reproduces on the current 2026.3 EAP and was a verifier resolution gap, not a real breakage.

### Changed

- The local/CI plugin verification set now also includes the newest EAP of the current major, so a
  break against the next IDE shows up in `./gradlew verifyPlugin` instead of in a Marketplace
  rejection mail.

## 1.0.37 - 2026-09-11

### Added

- **`*.drawio.png` files open in the draw.io Desktop app.** A diagram exported from draw.io as PNG
  keeps its source embedded in the image, so the IDE image viewer could only ever show a read-only
  picture of it — editing meant leaving the IDE and finding the file by hand. Those files are now
  typed as a native file type, which makes the platform hand them to draw.io (on macOS by bundle id,
  so it does not depend on what `.png` is associated with) rather than open a preview tab. Plain
  `.png` files, and the XML-only `.drawio` sources, keep the behaviour they had.

### Fixed

- **A dictation delivered into an IntelliJ terminal now ends with a real Return.**
  `sendCommandToExecute` appends `\n`, and in a TUI in raw mode `\n` is not Enter —
  it is *insert a newline*, which is exactly the convention Claude Code uses for a
  multi-line prompt. So every dictated sentence landed in the prompt and sat there
  until it was submitted by hand. The Return is now written to the tty as `\r`, as
  a second write a beat later so the TUI reads it as a keypress rather than as part
  of a paste.

## 1.0.35 - 2026-08-17

### Added

- **Walkie Talkie can deliver a dictation into one specific terminal tab.** The relay
  used to address the IDE by process id and paste with Cmd+V, which goes wherever
  the caret is: measured, a delivery with the caret in the editor pasted into the
  source file and pressed Enter, and one with the caret in a second terminal tab
  landed in the wrong terminal — both reported as delivered. A loopback listener
  now hands the line to the tab the relay was pointed at, via `sendCommandToExecute`.
  No window is activated and no focus moves. Loopback-only and gated on a per-run
  secret, since what it does is type a line into a shell and press Enter.

## 1.0.34 - 2026-08-15

- Token counter widget: shorter label — `1,678 tok (GPT)` instead of `1,678 tokens (GPT)`, so it
  takes less room in the status bar.

## 1.0.33 - 2026-08-13

- **New live LLM token counter in the status bar.** Shows how many tokens the file in the editor
  costs an LLM (`2,500 tokens (GPT)`), recomputed while you type; with a selection it shows
  `selection / file`. Click the widget to switch model family — GPT-5/GPT-4o (`o200k_base`) and
  GPT-4/3.5 (`cl100k_base`) are counted with OpenAI's exact vocabularies, bundled offline (nothing
  is ever sent anywhere); Claude and Gemini are shown as calibrated estimates (`~`) because those
  vocabularies are not public. The same popup toggles **token highlighting**: alternating
  background stripes over each token, so an audience can *see* where the tokenizer splits code —
  also available as the bindable action *Highlight LLM Token Boundaries*.
- **New "Copy Nice GitHub url" action**, in the Git menu right under the GitHub submenu. It copies
  the GitHub link to the selected file on the *current branch*
  (`https://github.com/acme/demo/blob/main/README.md`), instead of the commit-SHA-pinned link that
  *GitHub > Open in Browser* produces — so the link stays valid and readable after further commits.
  Works with https/ssh/scp-style remotes and GitHub Enterprise hosts; falls back to the commit SHA
  on a detached HEAD, and to `/tree/<branch>` for directories and the repository root.
- **Fixed "Restart advised — some plugins didn't unload fully" on update.** The chapter feature
  attached a focus listener to the IDE's own window and never detached it, so the previous
  plugin's classloader stayed alive across an update (and the stale listener then failed with a
  `ClassCastException` against the newly loaded `ChapterService`). The listener now lives in a
  project-level service that removes it on dispose. `ChapterStartup` also moved from the
  deprecated `StartupActivity` to `ProjectActivity`.
- **Copy Git Coordinates: shorter, paste-friendly format.** Now copies just the remote URL
  (`https://github.com/acme/demo.git`), appending ` - branch: <name>` only when you are on a
  branch other than `main`/`master`.
- **Install / update without an IDE restart.** The plugin is now fully dynamic on all supported
  builds (2024.3+). The test-result sound/splash moved off the non-dynamic `testStatusListener`
  extension point to the `SMTRunnerEventsListener` message-bus topic; with no components anywhere,
  the IDE can load, unload, and update the plugin without a restart.

## 1.0.28 - 2026-07-10

- New **Annotate field footprint** intention (Alt+Enter). On a parameter whose type is a "fat
  object" (a class with many instance fields), it statically walks the method's call graph and
  records which fields are read and written into the Javadoc as
  `@param name reads {a, b.c} writes {d}` — to guide extracting thin DTOs. It is honest about
  blind spots: parameters reaching whole-object sinks (serialization, script engines, whole-object
  marshalling like `toXML`, bound method references like `::toXML`) are annotated `reads {ALL}`,
  and opaque boundaries `reads {?}`, rather than a misleadingly short list. Transitive analysis
  runs on demand behind a cancelable progress bar; getters, chained paths (`a.getB().getC()` →
  `b.c`), casts, setters, and method references are all handled.
- New **Fat parameter used as a thin DTO** inspection (weak warning). Flags a fat-object parameter
  that only reads a few fields and never propagates out of the method — a thin-DTO candidate —
  using a cheap intra-procedural analysis (no cross-file resolution), so it is safe to run
  on-the-fly. Run the intention on the same parameter for the full transitive footprint.

## 1.0.26 - 2026-07-09

- Zoom the rendered Markdown preview with **Ctrl/Cmd + mouse wheel** (Cmd/Ctrl + 0 resets to 100%).
  IntelliJ has no built-in wheel-zoom for the Markdown preview (JetBrains YouTrack IJPL-93544); this
  hooks the Markdown plugin's browser-preview extension point and scales the rendered page via CSS
  zoom, persisted across previews. Requires the bundled Markdown plugin.

## 1.0.25 - 2026-06-02

- New opt-in "Report open file to add-on" setting (Settings → Tools → Live-Coding). When enabled,
  after you dwell ~5s on a file in a focused IDE window, the plugin POSTs the file's git remote URL
  and its path relative to the git repo root to a configurable local add-on URL (defaults to
  `http://127.0.0.1:55123/intellij/file-opened`). Disabled by default — existing users are
  unaffected unless they turn it on.

## 1.0.24

- Install/update without an IDE restart on IntelliJ 2025.2+: gave the "Chapter Controls" action group an `id`
  so the plugin can be loaded dynamically. (On 2024.3–2025.1 a restart is still required, because the
  `testStatusListener` extension is not dynamically loadable in those builds.)

## 1.0.23

- Rebuilt and modernized for IntelliJ Platform 2024.3+ (sinceBuild 243).
- Migrated to IntelliJ Platform Gradle Plugin 2.x, Kotlin 2.1, Gradle 9, JDK 21.
- Adapted to platform API changes: non-null parameters in inspection visitors and quick fixes,
  removal of `castSafelyTo`, migration of `InvertIfConditionAction` to ModCommand API.
- Removed all Internal API usages flagged by Marketplace verification:
  `TestStateInfo.Magnitude` replaced with public `AbstractTestProxy.isPassed()/isIgnored()`,
  and the internal `BaseInspection.shouldInspect(PsiFile)` overrides replaced by
  per-visitor AssertJ/Lombok applicability checks.

## 1.0.0

a first stable version

- extract suggestion renderer to leave a bit of vertical space between sections 
- remove 'color test files UX' - proved not really helpful.
- Added background mood to ask more people to open their webcam (Ctrl-alt-6)
- Inspection to replace usages of JUnit5 Assertions or JUnit4 Assert with AssertJ Assertions, aka. assertThat(actual).isEqualTo(expected); - correct, but not exhaustive

## 0.0.2

- Place @RAC to inner-most class in both suggestion to fix and to replace existing constructor
- Place @Slf4j to inner-most class
- Stop offering @RAC for fields with initializers
- Extend suggestion range for fix uninitialized final fields

## 0.0.5

- Added Auto Import Statics action that replaces a list of commonly used static methods with import static
- Added @VisibleForTesting abuse detector
- Bugfixes

## 0.0.6

- Suggest replace with @RAC only as WARNING from >= 2 args, only fix if 1 arg
- Fixed a bug: add @RAC crashed if line was not completed with ;
- Removed VisibleForTesting check as I found a standard inspection already doing that, 'Java | General | Test-only class or method call in production code'
- Added quickfix inside "" in log.debug("")  -> for easier ALT ENTER
- Added more functions to import statically (groupingBy,toMap, Predicate.not)

## 0.0.7

- Support auto-adding static imports to fields , not only methods
- Add more static imports :  "java.lang.System#currentTimeMillis",  "org.mockito.ArgumentMatchers#anyInt",   "java.util.concurrent.TimeUnit#MILLISECONDS",  "java.time.Duration#ofSeconds",
  "java.time.Duration#ofMillis"
- Quickfix to define a Slf4J logger on the class (besides Lombok @Slf4j) on unresolved "log" token
- Reduced the size of the warning about @RAC
- make sure static import doesn't collide with existing static imports.
- Added action "Copy Git Coordinates to Clipboard" + menu entry in Git>
- Added settings page to configure what static tokens to auto-import

## 0.0.8

- Added detection for dangerous code generated by Lombok on an @Entity + quick fixes
- lower the @RAC replace hint to only fix unless you are in a spring @Component/@Service...
- added "Declare new variable" inspection to promote NOT overwriting variables

## 0.0.9

- tech re-release

## 0.0.10

- Added inspection to remove final from parameters and local variables (no highlight, only fix)
- Added nice balloon after static import completes
- Added coloring the test editors gutter in green (beta)
- Added "Hardcore Mode" action (default mapped to ctrl-alt-w)

## 0.0.11

- Added override @before inspection for junit 4+5
- Removed inspection about final variables and params - found an exising standard one
- Added 3 different mood options for background image : hard core, children and relax + clear option, all via actions
- Added Cognitive Complexity measuring of methods + extraction visual hints : returning a single value (or none), complex enough and syntactically correct

## 0.0.12

- Added draft UI effects : to shake current screen (F7) or broken glass (F8)
- cleaned up Import statics

## 0.0.14

- Fixed Bug about add @RAC + cleaned that inspection
- made the method complexity renderer more silent
- temporary disable introduce guard inspection

## 0.0.15

- Improved Replace with @RequiredArgsConstructor to use syntax references not just parameter and field names; Also made available the inspection if INFORMATION level on all constructor text
- Stopped Add @RequiredArgsConstructor if there is a constructor in the class
- Added a few more static imports
- Made quick import add imports for Set,List and Map
- Added ReplaceWithSlf4j inspection
- @ToString.Exclude is left qualified when added on fields when removing @Data from @Entity
- added comment on @Setter on @Entity when removing @Data
- Implemented detection of extract suggestions for blocks ending in return on all branches (first draft)
- Changed the look and feel of presenting the extract suggestions

## 0.0.16

- Added Introduce Guard inspection for heavy-else / anemic-then branches of an IF
- Fixed 3 Lombok inspections to take into account user configuration of severity

## 0.0.17

- Added Siren Screen Effect (Shift-F8)

## 1.0.1

- Add Optimize AssertJ assertions inspection 
- Improve Junit->Assertions migration inspection (more api included): added description and isNotEqualTo
- Added better inspection descriptions for AssertJ ones
- Bugfix for Replace with @RAC (lombok)
- Separated rendering of method complexity from suggesting extract sections. > 2 inspections under "Java>Method metrics"

## 1.0.2

- Add title action to menu to display current section title

## 1.0.3

- Title action hovers on top on alt-tab
- TItle hover runs from mouse on 1 sec pause on it.

## 1.0.4

- CognitiveComplexity: Switched to using event bus for communication between inspection and renderer, to fix a bug of updating complexity when method changes.

## 1.0.6

- Chapter: + history + clear button. Persisted in settings.

## 1.0.13

- Render cognitive complexity as inlay hints

## 1.0.17

- added test results splash + sounds
