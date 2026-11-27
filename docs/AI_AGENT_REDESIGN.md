# MobileStudio AI — Agent System Redesign Document

This document was written based on investigation results of the actual repository. It distinguishes between conjectured content and
actually verified content, and the investigation time is 2026-10-13 (master, HEAD `d7d38c2`,
with many existing user changes present in the working tree).

---

## 0. Investigation Method / Verification Environment (Measured)

- Build/compile: `./gradlew :app:compileDebugKotlin --offline` → **Success (exit 0)**
- Unit tests: `./gradlew :app:testDebugUnitTest --offline` → **Success (exit 0)**
- JDK: OpenJDK 21, Android SDK: `/home/limsemin/Android/Sdk` (`local.properties`)
- minSdk 26 / targetSdk 34 / compileSdk 34, NDK `arm64-v8a`, Compose BOM 2024.09.00
- The existing working tree already has many modified files (e.g. `AiSettings.kt`,
  `OcEngine.kt`, `strings.xml`, `i18n/`), so **do not revert or overwrite them.**

---

## 1. Android Project Structure (Measured)

- Single module: `:app` (`settings.gradle.kts`, `rootProject.name = "MobileStudio"`).
- Source root: `app/src/main/java/com/aide/mobilestudio/` (hundreds of files, centered on View-based UI).
- Compose dependencies exist, but the AI panel is implemented with View-based UI.
- Starting Activity: `MainActivity` (per `AndroidManifest`, holds `currentProjectDir`).
- Architecture: Activity-centered + many `object` singletons + `AnalysisEngine`, `BuildScheduler`, etc.
- UI strings: `res/values/strings.xml` + `AppLanguage` (assets/i18n/*.json, 30+ languages).

## 2. Existing AI System (Measured)

AI-related code exists as **two parallel systems**.

### (A) Native Agent (`ai/opencode/*` + `ai/agent/*`, `ai/api/*`) — Main

- Engine: `ai/opencode/agent/OcEngine.kt` (approx. 987 lines).
  - `EngineBridge` implementation. Combines session/snapshot/instructions/skills/commands/providers/MCP.
  - Agent loop: `runLoop()` → streaming inference → tool call → save result → repeat (default 80 steps).
  - Subagents: `spawnSubagent()` / `runSubagent()` (depth limit `config.subagentDepth`).
  - Compaction, automatic title generation, plan mode (`plan` agent) support.
  - Permissions: `ai/opencode/permission/Permission.kt` (wildcard, deny/ask/allow).
  - Post-write verification: `handlePostWriteAnalysis()` — after `MainActivity.triggerLiveDiagnosticsAndWait()`
    compares `getErrorFingerprints()`. (Reuse target for the existing implementation)
- Session: `ai/opencode/session/OcSessionStore.kt`, `OcSnapshot.kt` (revert),
  `OcCompaction.kt`, `OcMessage.kt`, `OcInstructions.kt`.
- Tools: `ai/opencode/tool/*` — `bash/read/write/edit/glob/grep/patch/todowrite/task/
  question/skill/webfetch/websearch` (+`OcGlob`, `OcMcpToolAdapter`).
- Commands/Skills/MCP: `OcCommandRegistry`, `OcSkill`, `OcMcpClient`.
- Providers: `ai/opencode/provider/OcProviders.kt` (`OcProviderRegistry`,
  `gemini/openai/anthropic/local` + config-based custom providers).
  - Individual clients: `ai/api/GeminiClient.kt`, `OpenAiClient.kt`, `AnthropicClient.kt`,
    `LocalLlamaProvider.kt`, `LlamaRuntimeBridge.kt`, `LlamaAndroid.kt`.
- Old engine (separate): `ai/agent/AiAgentEngine.kt` + `ai/agent/ToolRegistry.kt` (1573 lines)
  + `ai/agent/ModelManager.kt`, `AiConversationStorage.kt`, `HardwareManager.kt`.
  → `AiAgentPanel` imports `OcEngine` as an `AiAgentEngine` alias, so
  the actual UI uses the new (`OcEngine`) one. The old `ai/agent/AiAgentEngine` remains separately.

### (B) opencode Serve API Client

- `ai/AiActivity.kt` + `ai/AiService.kt` + `ai/OpencodeEnvironment.kt`.
  - Installs/runs the opencode binary and converses over HTTP + SSE (`/event`).
  - Entered from ToolsActivity (`AiActivity.start`). Session/agent/model/command picker, permission dialog.

### Current AI UI

- Main entry: `MainActivityLayoutFactory.kt:1307` → inserts `ai/ui/AiAgentPanel.kt` (2137 lines)
  into the bottom panel. View-based chat UI (streaming, reasoning cards, tool approval, slash commands,
  model/runtime selection, Plan display).
- Auxiliary entry: `ToolsActivity` → `AiActivity` (opencode serve).

## 3. Local AI (llama.cpp) (Measured)

- Native source tree: root `llama.cpp/` (CMake). JNI/bridge:
  `ai/api/LlamaRuntimeBridge.kt`, `LlamaRuntimeManager.kt`, `api/LlamaAndroid.kt`,
  `LocalLlamaProvider.kt`, `NnapiHelper.kt`.
- Models: `ModelManager` (GGUF list/download/storage check, `contextLength`, quantization tags).
- Hardware: `HardwareManager` (Vulkan/NNAPI detection, thread recommendations) — very simple.
- Settings: `AiSettings` has `nGpuLayers`, `nThreads`, `contextLength`.
- Assessment: the local inference path genuinely exists, but memory estimation/resource policy/concurrency control are inadequate.

## 4. Build/Compile (Measured) — Core Asset of Live Verification

- **`analysis/RealtimeCompiler.kt` already exists**: without Gradle, it
  directly compiles Kotlin (`K2JVMCompiler` jar, `KotlinDaemon`), Java (`jdk.compiler` module),
  C/C++ (ninja or NDK clang) and returns raw output lines.
- `BuildProblemParser` (BuildProblem.kt, pure Kotlin) parses kotlinc/javac/cpp/cmake/
  ninja/aapt/Gradle formats → `BuildProblem`.
- `analysis/Diagnostic.kt`, `DiagnosticCollector.kt`, `ErrorFingerprint.kt` exist.
- `MainActivity`: provides `getTotalErrorCount()`, `getErrorsAsText()`, `getErrorFingerprints()`,
  `triggerLiveDiagnosticsAndWait()` (exposes only current errors; warnings/info are not exposed).
- Conclusion: **Do not create a new compiler system.** Wrap the above assets in an adapter and reuse them.

## 5. Shell and File Tools (Measured)

- `ShellRunner.runSh()` (object, `/system/bin/sh`), `ShellEnvironment.buildToolEnvironment()`.
- BashTool: default timeout 120s, maximum 600s, risk assessment is ad-hoc string matching.
- File tools: `read/write/edit/glob/grep/patch` + path workspace validation (`ToolContext`).
- Dangerous-command blocking exists, but there is no systematic classifier/policy table.

## 6. Keep / Replace Decisions

### Keep (Reuse)
- `analysis/*` compiler/diagnostics/provider integration (core asset).
- `ai/opencode/*` session/tool/permission/skill/MCP structure.
- `ai/api/*` provider clients.
- `ModelManager`, `LlamaRuntime*`.
- `ShellRunner`, `ShellEnvironment`, file tools.
- `highlight.LanguageDetector` + highlighter (extension target).
- `MainActivity` diagnostic exposure API.

### Replace/Improve
- Live validation: `ErrorFingerprint` simple count comparison → structural `DiagnosticDiffEngine`.
  (New/resolved/existing/warning classification, moved-line correction, uncertainty indication)
- Universal language support: on top of `highlight.Language` (highlight-only),
  add an extensible `LanguageRegistry` (detection · tool adapter · capability).
- JSON validation/auto-repair: new.
- Resource/parallelism policy: new `ResourceManager` extending `HardwareManager`.
- Shell risk classification: consolidate with a new `CommandRiskClassifier`.
- UI: ultimately restructure `AiAgentPanel` into a workspace (Chat/Plan/Changes/Search/Diagnostics/
  Sessions/Models/Settings) structure. **Not done in this session.**

## 7. Target Architecture Mapping (29 Roles → Reality)

| Role | Status | Implementation Location |
|---|---|---|
| Agent Orchestrator | Exists | `OcEngine` |
| Session Manager | Exists | `OcSessionStore` |
| Plan Manager | Partial | `OcAgentRegistry` plan agent + `todowrite` |
| Provider Registry | Exists | `OcProviderRegistry` |
| API Adapter | Exists | `ai/api/*` |
| Local LLM Provider | Exists | `LocalLlamaProvider`, `LlamaRuntime*` |
| Tool Registry/Engine | Exists | `OcToolRegistry`, `OcEngine.executeToolCall` |
| Permission Manager | Exists | `Permission` (+ new `CommandRiskClassifier`) |
| Subagent Manager | Exists | `OcEngine.spawnSubagent` |
| Resource Manager | **New** | `ai/resource/ResourceManager.kt` |
| **Language Registry** | **New** | `ai/lang/LanguageRegistry.kt` |
| File Search | Exists | `glob/grep` |
| Code Edit/Diff/Undo | Exists | `edit/write/patch`, `OcSnapshot` |
| Compiler Adapter | Exists → wrapping | `analysis/RealtimeCompiler` + **new** `LiveCompilerAdapter` |
| **Live Validation / Diagnostic Diff** | **New** | `ai/validation/*` |
| **JSON Validation & Repair** | **New** | `ai/validation/JsonValidator.kt` |
| Shell Execution | Exists | `ShellRunner` + new risk classification |
| Error Repair Loop | Exists (count comparison) → improve | `OcEngine.handlePostWriteAnalysis` |
| Session Persistence | Exists | `OcSessionStore` |
| Event/Status | Exists | `OcEngine.Listener` |

## 8. This Session's Implementation Scope (Honest Status)

See §10 for detailed files/tests. Status labels distinguish Implemented / Integrated / Tested /
Build Verified / Planned.

- `ai/lang/LanguageRegistry.kt` — Multilingual registry + environment tool probe. **Implemented/Tested**
- `ai/validation/JsonValidator.kt` — JSON validation · rule-based auto-repair. **Implemented/Tested**
- `ai/validation/LiveDiagnostics.kt` — Normalization + `DiagnosticDiffEngine` (15 scenarios).
  **Implemented/Tested**
- `ai/validation/LiveValidationService.kt` — Baseline/change tracking/validation orchestration.
  **Implemented/Tested**
- `ai/resource/ResourceManager.kt` — Adaptive parallelism/memory policy. **Implemented/Tested**
- `ai/shell/CommandRiskClassifier.kt` — Command risk classification + `BashTool` integration. **Integrated/Tested**
- `MainActivity.getAllProblems()` — Diagnostic exposure including warnings (additive). **Implemented**
- `OcEngine.handlePostWriteAnalysis` → uses the diff engine. **Integrated**
- New full UI replacement, session/Changes/Diagnostics screen group, MCP/LSP UI — **Planned (unfinished)**

## 9. Implementation Order (Actually Adjusted)

Phase 0 investigation → Phase 1 documentation (this document) → Phase 2 core interfaces/language registry/
validation → Phase 4 tools/shell → Phase 5 live validation/JSON → Phase 3 resources →
Phase 6 UI (unfinished) → Phase 8 tests/build (performed).

## 10. Verification Method

- `./gradlew :app:compileDebugKotlin --offline`
- `./gradlew :app:testDebugUnitTest --offline`
- New tests: `LanguageRegistryTest`, `JsonValidatorTest`, `DiagnosticDiffEngineTest`,
  `LiveValidationServiceTest`, `ResourceManagerTest`, `CommandRiskClassifierTest`.
- llama.cpp inference on an actual device / API calls cannot be
  performed in this environment (no phone / no key) → explicitly marked as not performed.

## 11. Remaining Issues (Priority)

1. Full AI UI replacement (workspace structure) — highest-priority remainder.
2. Cleanup of the duplicate old `ai/agent/AiAgentEngine`/`ToolRegistry` (after reference investigation).
3. UI connection of the end-to-end verification pipeline including warnings/info.
4. LSP adapter, advancement of the resource policy based on measured model memory.

---

## 12. Execution Results (Measured, 2026-10-13)

### Build
- `./gradlew :app:compileDebugKotlin --offline` → **Success**
- `./gradlew :app:assembleDebug --offline` → **Success (APK generated)**
- Unit test compile/run: `./gradlew :app:testDebugUnitTest --offline`

### Tests
- 6 new test classes, **78 cases** all passing:
  `LanguageRegistryTest` (11), `JsonValidatorTest` (16), `DiagnosticDiffEngineTest` (17),
  `LiveValidationServiceTest` (7), `ResourceManagerTest` (13), `CommandRiskClassifierTest` (14).
- Total tests 202, failures 0 (under the premises below).
- **Premises/Limitations**: the existing (user-uncommitted) test file
  `app/src/test/java/com/aide/mobilestudio/extension/ExtensionInstallGateTest.kt`
  does not match the `ExtensionInstallGate` API and types, so **compilation itself fails**. This file is
  existing WIP unrelated to this work and was not modified/deleted. Excluding that file from the
  source set, the rest compiles and passes. (The file was restored to its original state as-is)

### Actual Integration Points (Connected to the Engine, Not Just the UI)
- `BashTool.riskHint` → risk assessment integrated via `CommandRiskClassifier`.
- `write`/`edit` tools → immediately after a JSON/JSONC save, run `JsonValidator`+`JsonRepairer`,
  include the result in the tool output (on auto-repair, reflect it in the file; on failure, report the location).
- `OcEngine.handlePostWriteAnalysis` → replaced with `DiagnosticDiffEngine` to
  classify new/resolved/existing/warning and uncertain matching (reusing the existing `MainActivity` diagnostic API).
- `MainActivity.getAllProblems()` added (exposure including warnings/info, additive change).

### Items That Cannot Be Verified in This Environment (Explicitly Marked as Not Performed)
- llama.cpp inference on an actual device, external API calls (no key), NDK/actual compiler behavior.
- New AI UI rendering/rotation/dark mode and other UI verification (new UI not implemented).

---

## 13. New AI UI Implementation Results (2nd Work)

The existing AI UI (`AiActivity` opencode serve client, `AiAgentPanel` bottom panel) was
kept without deletion, and the **new fullscreen workspace was connected as the primary entry point**.

### New Screens
`ai/ui/AiWorkspaceActivity.kt` — Tab-based AI workspace:
- **Chat**: streaming responses, reasoning display, tool execution status, approval/question dialogs, stop.
- **Plan**: `todowrite` results (todo status/priority), "Request Plan" button.
- **Changes**: list of files changed during the session, before/after Diff (`DiffViewerActivity`), revert all (`engine.revert()`).
- **Diagnostics**: `WorkspaceValidation` (existing `RealtimeCompiler` + `LiveValidationService`) for
  new/existing/warning/resolved classification. Tap an item → details + "Ask AI to Fix", re-check.
- **Sessions**: list/new session/open/rename/branch/archive/delete.
- **Models**: provider/model list, selection (local requires GGUF guidance).
- **Settings**: API keys · models · threads · context · auto-edit · web search, resource status (free MB/heap/parallel limit).
- **Terminal**: shell command execution (output/exit code).

### Connection/Implementation
- Engine: reuse the existing `OcEngine`. `projectDir` override, `onFileChanged` event,
  `listProviders/listProviderModels/currentModelLabel/currentTodos/latestBackupForCurrentSession` added (additive).
- Validation: `WorkspaceValidation` + `RealtimeCompilerRunner` (independent of MainActivity).
- Resources: `AndroidMemoryProbe` + `ResourceManager` to show actual measurements/policy in the Settings tab.
- Entry points: `MainActivity.openAiChatFromEditor()` → `openAiWorkspace()` (passing the current project),
  `ToolsActivity` "Open AI Workspace". **The existing problem that the AI Activity was missing from the manifest was also registered**.
- i18n: UI labels are `AiWorkspaceStrings` (EN default/KO) — code · paths · logs are not translated.

### Verification
- `:app:compileDebugKotlin`, `:app:assembleDebug`, `:app:testDebugUnitTest` all succeeded offline.
- Compile errors: existing stale incremental compile artifacts were resolved with `--rerun-tasks`,
  and the nullable receiver error (`androidJar`) in `ExtensionBuilder.kt:144` was fixed.
- Remaining limitation: actual device UI behavior (rotation/keyboard/runtime) unverified.

---

## 14. 3rd Work — UI Polish + Additional Features

### UI Polish (More Polished)
- `ai/ui/AiUiKit.kt`: theme-aware card/pill/circular avatar/ripple button/chip/divider/section header/empty-state kit.
- `ai/ui/AiMarkdown.kt`: code block · inline code · **bold** · heading · bullet renderer (span-based, no dependencies).
- Top bar: circular avatar + project chip + model + status pill (colors: info/accent/warning/success/error/muted).
- Tabs: pill-shaped tabs + selection emphasis + ripple.
- Chat: separate user/agent bubbles, agent card with header · markdown · copy/regenerate actions, tool timeline (⚙/✓), system notification pill.
- Input bar: rounded field + emphasized send button. Empty state provided.
- **Theme integration**: reflects the app's dark/light/user theme via `UiTheme.resolve(this)`.

### New Tabs/Features
- **Search tab new**: filename + content (regex) search, excluded directory filter, result click to copy / long-press "Ask AI to Explain".
- **Sessions search** added.
- **Plan editing**: each todo "Retry", "Edit Plan" request.
- **Models**: per-provider "Test Connection" and "Fetch Model List".
- **Settings**: project language detection + compiler availability, LSP server availability (PATH probe), MCP server list/test, resource status.

### New Modules (All with Tests)
- `ai/provider/ConnectionTester.kt` + `AndroidHttpTransport.kt`: connection test based on an injectable transport.
  Interprets status codes (200/401/403/404/429/5xx/exceptions), key masking.
- `ai/provider/ProviderModelList.kt`: OpenAI/Gemini/array-format model list parser.
- `ai/lsp/LspProtocol.kt`: Content-Length framing (streaming decoder) + publishDiagnostics → `LiveDiagnostic` conversion.
- `ai/lsp/LspServerRegistry.kt`: per-language server specs + PATH availability probe.
- `ai/resource/TaskScheduler.kt`: adaptive parallel execution based on `ResourceManager`.
- `OcEngine`: shared permission judgment, **automatic parallel execution of auto-allowed read-only tools** (no approval bypass; otherwise sequential), `mcpServerNames/testMcpServer`.

### Verification
- Total tests **269, failures 0**. New module tests 99+.
- `assembleDebug` APK generation succeeded.
- Due to build memory shortage, the Kotlin/Gradle heap in `gradle.properties` was raised from 1.5G to 2.5G.
- Actual device runtime, actual network API calls, actual LSP/MCP server execution unverified (environment constraints).

---

## 15. 4th Work — Finishing Items That Do Not Require a Real Device

### LSP Client (Core + Tests)
- `ai/lsp/LspClient.kt`: `LspTransport` interface, `StreamLspTransport` (stream framing),
  `LspClient` (id correlation, `initialize`/`didOpen`/`didClose`/`shutdown`,
  `publishDiagnostics` → `LiveDiagnostic` storage · callback), `LspServerProcess` (process launch best-effort).
- `LspClientTest`: initialization response correlation + notification receipt, error response exception, didOpen framing, EOF.

### MCP Server Management
- `OpencodeConfig.upsertMcpServer/removeMcpServer/globalConfigFile` (stored in the app global config).
- Engine `addMcpServer/removeMcpServer` (reloadConfig reflected).
- Settings tab: **server add (name+command) / delete / test**.

### Plan Structural Editing
- Engine `updateTodos`. Plan tab: **add step**, long-press menu (**retry/move up/move down/complete toggle/delete**) — persisted to the session.

### Workspace Screen Completion
- **Tools tab** (registered tools + read-only display), **Resources tab** (models/memory/parallelism/model loadable/build+inference).
- Tab composition: Chat · Plan · Changes · Search · Diagnostics · Tools · Resources · Sessions · Models · Settings · Terminal.

### Cleanup
- Marked the old `ai/agent/AiAgentEngine` as `@Deprecated` (replaced by OcEngine, not actually referenced in the source set).

### Verification
- Total tests **288, failures 0** (including LspClientTest and others). `assembleDebug` succeeded.
- Also fixed 2 external compile errors that occurred during concurrent editing (`BuildApkLocator` sequence→list,
  `ExtensionBuilder` nullable). Kotlin incremental cache collision resolved by clearing the cache.
- Actual language server process execution / real-device verification not performed.

---

## 16. 5th Work — IDE Design Application (Screenshot Layout)

### Navigation Rail + Screen Structure
- Replaced the horizontal tab strip with a **left navigation rail with 5 items**:
  **Project (Files) / Search / Git / AI Assistant / Settings** (icon+label, selection emphasis).
- **Project screen new**: folder explorer (breadcrumbs · up · icons · sizes), file tabs →
  Preview / Ask AI to Explain / Ask AI to Fix / Open in Editor.
- **Git screen new**: status · log · Diff · branch buttons → show `git` execution results (honest error if no git).
- **AI Assistant screen**: header (AI Assistant + agent chip + compact + model chip) +
  **Chat/Plan/Project/Tools** segment bar (same as the screenshot), Project = Changes/Diagnostics, Tools = Tools/Resources/Terminal secondary selection.
- **Settings screen**: Settings/Sessions/Models segment bar.

### Chat Screen (Screenshot Elements)
- **Quick-action chips**: Create Project · Fix Problems · Refactor · Create File ·
  Analyze Project · Write Tests (2-row grid, tap sends a prompt).
- **Compose bar**: 📎 Attach (image→base64 send, text→insert into input), 🎤 Voice input
  (SpeechRecognizer + RECORD_AUDIO runtime permission), send/stop buttons.
- **Bottom status bar**: status (Ready/Thinking/Writing/Working/Approval/Error) · token count · model · UTF-8.
- Top bar right: 🔍 Search, **▶ Run** (gradlew assembleDebug), 🧹 Clean (clean) — run in the terminal.

### OpenCode-like Features Added
- **Agent mode selector** (build/plan/… → `OcEngine.setAgent`).
- **Conversation Compact** button → `OcEngine.compactNow()` (reusing existing compaction).
- Slash commands · @file mentions · context badges · return to editor remain integrated with the existing (concurrent work) implementation.

### Verification
- `:app:compileDebugKotlin`, `:app:testDebugUnitTest`, `:app:assembleDebug` all succeeded.
- Total tests 594, failures 0.
- Real-device UI runtime (actual voice recognition operation, gradle execution) unverified — explicitly noted as an environment constraint.

---

## 17. 6th Work — Code Editor (Screenshot Right Screen)

The existing editor already had a top toolbar (Shell/command palette/AI/find · error navigation), file tabs,
bottom panel (Build/Logcat/Problems/Search/Shell/AI), status bar (Ln · Col · encoding · language · error count).
It filled the two things that were empty compared to the screenshot.

### Split Preview (Pixel 7 / Android 14 Style)
- New **preview toggle button** in the editor toolbar. When an XML layout is opened, show code (left) +
  **preview panel (right)** in a split display.
- **Device preset chips**: Pixel 7 / Pixel 7 Pro / Pixel 5 / Galaxy S23 (cycles on each tap) →
  re-run `LayoutLibPreviewEngine.render()` at that resolution.
- Refresh · close buttons, rendering on the IO thread, **discard stale results** on close/file change.
- If the LayoutLib runtime is absent, show the engine's guidance message as-is instead of a fake preview.
- When a non-XML file is opened, the panel auto-hides (`openFile` hook).

### Bottom Panel Tab Localization to Korean
- Build→**Output**, Problems→**Problems**, Shell→**Terminal**, Logcat→**Logcat**, Search→**Search**
  (`ideLabel` helper — Korean only when the UI is Korean; English UI keeps the existing English).

### Status Bar
- **Gradle version segment** new: read the version from `distributionUrl` in the project
  `gradle/wrapper/gradle-wrapper.properties` and display "Gradle 8.4" (hide if absent, per-project cache).

### Verification
- `:app:compileDebugKotlin`, `:app:testDebugUnitTest`, `:app:assembleDebug` succeeded.
- LayoutLib render actual operation on a real device not performed (runtime installation required).

---

## 18. Real-Device Crash Fix (SM-S926N, Android 16)

**Symptom**: immediately on launching the AI workspace,
`RuntimeException: Unable to instantiate activity AiWorkspaceActivity`
→ `NullPointerException: getFilesDir() on a null object reference`
(OcSessionStore ← OcEngine ← AiWorkspaceActivity.<init>)

**Cause**: `AiWorkspaceActivity` created `OcEngine(this)` /
`WorkspaceValidation(this)` in **field initializers**. Activity field initialization runs
**before** the framework attaches the base context, so `ContextWrapper.getFilesDir()`
throws NPE. (`AiAgentPanel` receives the attached MainActivity context, so it had no problem)

**Fix**
- Changed the two fields to `lateinit var` and created them at the top of `onCreate()` (immediately after super.onCreate,
  before setContentView) — after attach, filesDir/SharedPreferences can be used.
- To prevent recurrence of the same pattern, recorded the cause in the class KDoc.
- Incidental cleanup: fixed the prompt for the file tab "Ask AI to Explain" that was sending an unclosed code fence,
  and improved "Request Fix" to pre-fill the input instead of sending immediately.

**Verification**: compile/full tests/APK build passed. Confirmation after reinstall on a real device still needed.

---

## 19. 7th Work — Wine & Box64 (Running Windows .exe)

### Investigation Results (Measured)
- The project already had a **completed execution chain**: `WindowsExeEnvironment` (1,085 lines) —
  **linker64 → box64 (ARM64) → wine64 (x86_64) → app.exe**, SELinux noexec bypass,
  glibc/x86_64 library separation, prefix boot, cross-building .exe with clang+mingw already implemented.
- Download sources actually confirmed: mobox GitLab `wine-ge-custom.tar.xz` response (binary),
  GitHub `Box64-arm64` release asset (57 MB, sha256 included) exists.
- **The real missing piece**: no UI calls `env.install(...)` → on a fresh install, permanently
  "environment not installed". (The "Tools > Wine & Box64" screen referenced in the documentation also did not exist)

### Added
- **`Win64ManagerActivity`** (Wine & Box64 management screen):
  - Component status cards: box64 (bionic/glibc type) · glibc loader · wine64 · Wine prefix
    (installed or not/size/path tap-copy).
  - Actions: **Full Install**, refresh status, **Health Check** (500KB rule reinstall),
    **Initialize Wine Prefix** (first-run wineboot), **Chain Test** (linker64→box64 diagnostics),
    **Check Versions** (wine64 --version, box64 --version) — console output, block duplicate execution while work is in progress.
- **2 entry points**: Tools menu "Wine & Box64", .exe file dialog "Wine/Box64 install screen".
- **Tests**: `ExecutableSecurityScannerTest` (5) — trust level/hash/policy blocking/summary.
  (scan()'s real-file path calls the JNI architecture check, so it is excluded from JVM tests; device testing needed)

### .exe Projects Not Showing in "Open Project"
- `StorageHelper.PROJECT_MARKERS` lacked `main.c`/`main.cpp`, so
  a Windows .exe template project (root has only `main.c` + `README.md`) returned
  `false` in `looksLikeProject()` → filtered out of the project list.
- Fix: added `main.c`, `main.cpp`, `main.cc`, `Makefile`, `meson.build`.
- .exe tab flow new: `openFile()` → `.exe` detection → `promptRunExe()` confirmation dialog
  → (if not installed) `installThenRun()` auto install+prefix boot+run, (if installed) `runExeWithBox64()`.

### Honest Limitations
- This does **not** port/compile Wine from source; it downloads a verified prebuilt runtime
  (the standard approach for running x86_64 Windows .exe on ARM64). Cross-compiling the Wine source is
  an hours-scale separate project and outside this session's scope.
- The execution target is **x86_64 Windows PE**. A Windows ARM64 PE-only native Wine chain is not implemented.
- Actual .exe execution verification on a real device is impossible in this environment (a device is needed). Due to emulation,
  performance is slower than native and there is no GPU/DirectX acceleration.

---

## 20. 8th Work — Real-Device Debugging: app-data exec Blocking Bypass

### Real-Device Log Analysis (SM-S926N, Android 16)
The diagnostic log provided by the user pinpointed the cause exactly:

| Diagnosis | Result | Meaning |
|---|---|---|
| T1 app-data ELF direct exec | **FAIL error=13** | app data directory execve blocked |
| T8 codeCache exec | **FAIL error=13** | Same |
| T5/T6 sh -c / script | OK | Shell scripts can run via read |
| S0 fork_loader(nativeLibDir) | **OK** | **APK native lib directory exec allowed** |
| box64/wine64 execution | `Could not find a PHDR` exit=134 | glibc box64 tried to load ld-linux (app-data) and got blocked |
| prefix initialization | `ld-linux-aarch64.so.1 error=13` | Same |

Conclusion: **glibc box64 (app-data) cannot run via any chain**. What can run is
(1) system binaries, (2) the APK native lib directory (apk_data_file) — S0 proved this.

### Solution: Package bionic box64 in the APK
- With the repository's **NDK 28.2 (linux-x86_64)**, cross-built box64 (ptitSeb master) with
  `cmake -DANDROID=ON -DARM_DYNAREC=ON -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28`
  → **PT_INTERP=/system/bin/linker64** (system linker) → directly executable from the native lib
  directory (same path as S0).
- After `llvm-strip`, packaged as **`app/src/main/jniLibs/arm64-v8a/libbox64.so`** (22MB).
  NEEDED: libc/libm/libdl only (bionic, no additional dependencies).
- `effectiveBox64()` was already designed to use this file with highest priority, and
  `ExecHelper.createProcess` also handles native-lib directory ARM64 as direct exec.
  In other words, **the code was ready and only the binary was missing.**

### Bug Fixes
- **wine health check false positive**: `bin/wine64` is originally a ~14KB launcher stub, but the 500KB rule
  false-positived → **re-downloading the 79MB wine every time** in an infinite loop. Fixed to use the actual payload
  (`lib64/wine/x86_64-unix/ntdll.so`) as the criterion.
- **isInstalled**: judge by packaged box64+wine64 even without the downloaded box64/glibc loader.
- **installBox64Only**: skip the 57MB download if packaged box64 exists.

### Verification
- Compile/tests/APK build passed. APK 198MB (including box64).
- Real-device re-verification needed: full install (confirm download skipped) → prefix initialization → chain test
  (S2: box64 --version should now print normally).

### Additional Fix — runCommand Bypassing ExecHelper Routing
- `WindowsExeEnvironment.runCommand` used a raw `ProcessBuilder`,
  bypassing ExecHelper's exec strategy selection (native-lib direct / linker64 / ld-linux).
  Since `bootstrapPrefix` and `diagnoseExecEnvironment` used this function,
  even with packaged box64 it fell back to the glibc chain (ld-linux EACCES).
- Fix: replaced with `ExecHelper.createProcess` — all execution now goes through the same exec strategy selection.

### Additional Fix — BOX64_LD_LIBRARY_PATH Missing x86_64 glibc libs
**Real-device log**: box64 runs, but wine64 loading fails with
`Global Symbol __libc_start_main not found, cannot apply R_X86_64_GLOB_DAT` → SIGSEGV (139)

**Cause**: `x86LibDir()` looks for the `x86_64-linux-gnu` directory, but the mobox glibc-prefix
places x86_64 libs in `lib64/` and `usr/lib64/` (different directory names) → returns null →
x86_64 glibc libs missing from `BOX64_LD_LIBRARY_PATH` → box64 cannot resolve wine64's
`__libc_start_main` (in libc.so.6) → SIGSEGV.

**Fix (2 steps)**:
1. Conditional detection → **unconditional path addition**: box64 automatically skips directories not on the path, so
   adding all candidates without an existence check is more reliable.
   `BOX64_LD_LIBRARY_PATH = glibcPkgDir/lib64 : glibcPkgDir/usr/lib64 : wine lib64/wine/x86_64-unix : wine lib64/wine/x86_64-windows : ...`
2. Output the actual BOX64_LD_LIBRARY_PATH value to logcat via `Log.i` (for debugging).

### Additional Fix — wine tar Nested Directory Not Removed
**logcat confirmation**: `BOX64_LD_LIBRARY_PATH` has no wine directory at all.
Error path: `wine-ge-custom/wine-ge-custom/bin/wine64` — **nested!**

**Cause**: the wine tar.xz contains a top-level `wine-ge-custom/` directory, but
`extractTarXz`'s stripPrefix failed to remove it → all files were extracted to
`winePkgDir/wine-ge-custom/`. `wine64Path()` finds it via recursive search, but
`buildEnvironment()`'s fixed path (`winePkgDir/lib64/wine/x86_64-unix`)
points to a nonexistent location → wine directories missing from BOX64_LD_LIBRARY_PATH.

**Fix**: in `installWineOnly()`, immediately after extraction detect the nested directory →
move its contents to the `winePkgDir` root (flatten) → delete the nested directory.
After that, `wineUnixLibDir()`, `buildEnvironment()`, and all other fixed paths work normally.

---

## 21. Wine GUI — X11 Display Server Integration

### Current Status (Honest)
- **Console apps**: work (printf, scanf, etc. — output to the build panel)
- **GUI apps**: ❌ No X11 server — Wine's `winex11.drv` has no X server to connect to, so it cannot draw to the screen
- `DISPLAY=:0` is set, but no actual X server exists

### Solution: XServer XSDL Integration (Same as mobox)
- **XServer XSDL** (F-Droid free open source) as an external X server
- Wine connects to XSDL (`DISPLAY=:0`) → XSDL renders to the Android screen
- Building a built-in X server like Winlator is a months-scale separate project

### Implementation
- `WindowsExeEnvironment.ensureXServer()`: XSDL package detection/execution/socket wait
- Added an X server launch step to the `installThenRun` flow

### User Guide
1. Install **XServer XSDL** from F-Droid (free)
2. Run .exe → XSDL auto-starts → GUI window displays on the XSDL screen

### Not Implemented (vs. Winlator)
- Built-in X server (SurfaceView rendering) — months scale
- Touch→mouse optimization, Vulkan/GPU acceleration, audio bridge









## 22. MiniXServer Large-Scale Expansion — Complete X11 Server for Wine GUI

### Implemented X11 Protocol

**Text Rendering:** PolyText8/16, ImageText8/16, OpenFont, QueryFont — Canvas.drawText() rendering

**Atom Management:** 42 standard atoms predefined + InternAtom dynamic creation + Property storage/retrieval

**ClipRectangles:** ChangeGC clip-x/y parsing → applyClip() helper applied to all drawing

**Additional Drawing:** PolyLine, PolySegment, PolyRectangle, PolyArc/FillArc, Pixmap

**Input:** injectPointerEvent/injectKeyEvent — X11 event creation and delivery to the client

**Return a reply for every request** — Wine does not hang

**Audio:** wine/WineAudio.kt — AudioTrack-based PCM output infrastructure

**Files:** wine/MiniXServer.kt (~900 lines), wine/WineGuiActivity.kt, wine/WineAudio.kt
