## What system/approach is used

This Android project has **no central logging framework or library**. There are no dependencies on Timber, SLF4J, Logback, Sentry, Crashlytics, or any third-party logger in `app/build.gradle.kts`. Log output goes straight through the Android platform API `android.util.Log`, plus a small local file-sink for crash reports.

Two distinct concerns are covered:
- Debug / diagnostic logging: scattered direct calls to `android.util.Log.i` and `android.util.Log.w` from production Kotlin files, using plain string tags such as `"AgentHttp"`, `"AgentFiles"`, `"AgentRun"`, `"BackgroundRuns"`, `"SwarmBackground"`.
- Uncaught-crash capture: a single in-repo helper that persists a stack trace to `last_crash.txt` in the app's private files directory so the user can copy and share it on the next launch.

The bundled agent runtime (`agent-runtime/src/*.mjs`) uses Node/JS-style console APIs (`console.warn`, test `console.log`) — these are isolated from the Android logging path because the runtime is built into a bundle and consumed by WebView assets; it does not participate in the app's `logcat` output. Runtime-level logging is limited to a single `console.warn` call in `agent-runtime/src/runtime.mjs` when skipping bad custom tools: `console.warn(`Skipped custom tool ${spec?.name}: ${error?.message ?? error}`)`.

## Key files and packages

- `app/src/main/java/com/example/openrouteragent/CrashLog.kt` — defines `internal object CrashLog` with `install(context)`, `read(context)`, `clear(context)` and `report(...)`. It wraps `Thread.setDefaultUncaughtExceptionHandler`, writes version/API/manufacture/date/thread info plus the full `printStackTrace()` up to `MAX_CHARS = 24_000`, and exposes `CrashReportDialog` for copying via the clipboard.
- `app/src/main/java/com/example/openrouteragent/BackgroundRuns.kt` — calls `CrashLog.install(this)` at process start; also the heaviest producer of `Log.w(TAG, ...)` calls for lock/service start failures.
- `app/src/main/java/com/example/openrouteragent/MainActivity.kt` — reads the persisted report and shows it when present.
- `app/src/main/java/com/example/openrouteragent/AgentHttpTransport.kt` — injects a lambda log sink passed to the SDK: `{ runCatching { android.util.Log.i("AgentHttp", it) } }` (line ~113).
- `app/src/main/java/com/example/openrouteragent/OpenRouterAgentClient.kt` — passes another file-log lambda: `{ runCatching { android.util.Log.i("AgentFiles", it) } }` (line ~86).
- `app/src/main/java/com/example/openrouteragent/AgentSdkRuntime.kt` — direct `android.util.Log.w("AgentHttp", "run-stalled ...")` call with key redaction (`model.redact(run.apiKey)`).
- `app/src/main/java/com/example/openrouteragent/RunEnvironment.kt` — `Log.w("AgentRun", "Could not watch the network: …")`.
- `app/src/main/java/com/example/openrouteragent/data/swarm/SwarmBackground.kt` — `Log.w(TAG, "Could not start the swarm service: …")`.
- `app/src/main/java/com/example/openrouteragent/ContentModerator.kt` — `runCatching { Log.w(tag, message) }` wrapping.
- `agent-runtime/src/runtime.mjs` — only `console.warn` call in the runtime, guarding against malformed custom tools.
- `replay-player/test-support/smoke.mjs`, `replay-player/build.mjs` — use raw `console.log` / `process.exit`; only relevant to CLI build/test tooling.

## Architecture and conventions

- **No global logger singleton.** Each module imports `android.util.Log` directly and supplies its own tag literal.
- **Tags are per-module:** observed tags include `"AgentHttp"`, `"AgentFiles"`, `"AgentRun"`, `TAG` (from the file itself), and `SwarmBackground.TAG`. No shared constant class defines them.
- **Level usage is minimal and uniform:** only `.i(...)` for informational transport/file traces and `.w(...)` for recoverable operational warnings (lock acquisition failure, service start failure). No `.d(...)`, `.e(...)`, or `.v(...)` appears in production sources.
- **Sinks**: all Android output targets `logcat`. The only non-logcat sink is the in-app `last_crash.txt` file created under `context.filesDir`, guarded by `runCatching` on every I/O.
- **Error handling around logs:** write attempts are wrapped in `runCatching` (see `AgentHttpTransport.log` lambda, `OpenRouterAgentClient.log` lambda, `ContentModerator`, `CrashLog.report`). Logs never throw.
- **Sensitive data hygiene** in logs is done inline rather than via a formatter: e.g., `run.model.redact(run.apiKey)` before passing a model+key string into `Log.w`.
- **Test-time logging** uses Gradle `testLogging { events("failed"); exceptionFormat = FULL }` in `app/build.gradle.kts`, so unit-test failures print stack traces to CI output — this is about test harness configuration, not application logging.

## Conventions and constraints (descriptive)

- Application code paths reach `logcat` exclusively through `android.util.Log` (direct import or fully-qualified `android.util.Log.*`). No wrapper utility or `Logger` abstraction exists beyond `CrashLog`, which is crash-persistence only.
- Tags are chosen ad hoc per file, mostly matching the subsystem name (`"AgentHttp"`, `"AgentRun"`, `"AgentFiles"`, `"BackgroundRuns"`, `"SwarmBackground"`); there is no enforced hierarchy or registry of tags.
- Only `.i` and `.w` levels are used in main sources; `.d`/`.e`/`.v` are not used.
- Any log-call site is expected to handle exceptions gracefully — the observed pattern is `runCatching { Log.*(...) }` (or wrapping the whole caller like in `ContentModerator`), so log failures cannot leak into normal execution.
- Sensitive values (API keys) are scrubbed in-line before reaching the log line (see `AgentSdkRuntime`); no redaction middleware exists.
- The agent SDK receives its own log destination via a `(String) -> Unit` parameter (`log:`) injected from `AgentHttpTransport` and `OpenRouterAgentClient`; the runtime layer has no access to `android.util.Log` directly.
- For uncaught crashes the convention is: install `CrashLog.install(...)` once during startup, persist to `last_crash.txt` (capped at 24 000 chars), then expose it through `CrashReportDialog` on the next launch.
- Runtime-side JS logging uses bare `console.warn` (in `runtime.mjs`) inside `try/catch` blocks and does not cross into the Android log stream.

## Notes on scope

- Dependencies (`okhttp`, snakeyaml, compose BOM, junit, robolectric, tflite-webview, etc.) contain no logging framework declaration; `build.gradle.kts` has zero entries resembling a logging dependency.
- Because `android.util.Log` is used without an initialization/configuration step anywhere, log level filtering is entirely delegated to Android/logcat (the app does not configure it).
