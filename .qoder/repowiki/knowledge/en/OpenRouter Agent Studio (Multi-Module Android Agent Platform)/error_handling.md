## What approach is used

There is no single error-handling framework in this repository. The codebase combines three small, independent conventions:

- **Android / JVM side**: idiomatic Kotlin `try`/`catch`, `runCatching { ... }.getOrNull()` for optional results, and a handful of custom sealed-state classes that represent recoverable conditions (e.g. run-recovery decisions) plus one thrown `IOException` subclass for stalled runs.
- **Agent runtime (Node.js)**: raw JavaScript `try/catch` inside async functions, with errors propagated to callers; a lightweight `withRunStatus` decorator augments tool results rather than swallowing exceptions; the new TypeScript skills subsystem under `agent-runtime/src/skills/` returns structured `{status, message}` values or `loaded`/`failed` arrays instead of throwing on bad skill names.
- **Replay player (standalone HTML/JS)**: minimal, inline `try/catch` around JSON parsing only.

The dominant pattern is *exception propagation plus explicit recovery state*, not a monadic Result/Either type system or a middleware chain.

## Key files and packages

**Android app (`app/src/main/java/com/example/openrouteragent/`):**

- `CrashLog.kt` — uncaught-exception capture. Installs a `Thread.setDefaultUncaughtExceptionHandler`, serializes the full stack trace into `filesDir/last_crash.txt` (capped at 24 KB), and on the next launch shows `CrashReportDialog` so the user can copy it. It records app version, Android API level, manufacturer/model, timestamp, and thread name but deliberately excludes chat text, keys, and settings.
- `RunRecovery.kt` — defines the core recoverable-error model:
  - `AgentRunStalled(message: String, val resumable: Boolean) : IOException` — a checked-like marker thrown when a long run hits idle or ceiling limits.
  - `sealed class RunRecoveryStep { Stop, Continue(checkpoint), Resend }` — an exhaustive enum of possible responses to a failed request.
  - `resumableFailure(error: Throwable)` — inspects the message against a fixed list of strings (`"sent no data for"`, `"stream closed unexpectedly"`, `"did not answer within"`, `"connection failed"`, `"Android restarted the Agent SDK runtime"`, `"HTTP 408"`) and an `HTTP 5\d\d` regex; stops, rejected keys, moderation violations, rate limits and bad requests are intentionally NOT resumable.
  - Constants `RUN_IDLE_LIMIT_MILLIS` (=10 min), `RUN_CEILING_MILLIS` (=2 h), `MAX_AUTO_CONTINUES` (=3), plus helper constants such as `STREAM_DROP_SAFE_TO_RESEND`, `CONTINUE_MESSAGE`, `LONG_TASK_GUIDANCE`, `PROJECT_BRIEF_FILE`.
- `OpenRouterAgentClient.kt` — validates paths via `workspaceFilePathError(path)` returning a human-readable string (or null) instead of throwing, uses `Regex` patterns for container IDs, and contains ~25 occurrences of `try/catch` around HTTP/stream work.
- `SwarmRepository.kt` (in `data/swarm/`) — wraps the SSE loop in `try/catch` with backoff; catches `Terminal`, `CancellationException`, and a general `Exception`, updates `UiState.error`, then sleeps with exponential backoff capped at 30 s. Also uses `settle(...)` to repair terminal states (e.g. converting a local agent marked `ERROR` into `DONE` once the overall run `COMPLETED`).
- Other common locations for `try/catch`: `ChatStream.kt`, `GitHubClient.kt`, `NativeHttpRequest.kt`, `ModelProviderClient.kt`, `MiniAppGenerator.kt`, `ContentModerator.kt`, `SkillsDirectoryClient.kt`, `ProjectFileStore.kt`.

**Agent runtime (`agent-runtime/src/`):**

- **skills subsystem** (`src/skills/`): a dedicated TypeScript package that owns skill loading with non-throwing validation:
  - `repository.ts` — `createMemorySkillRepository(skills)` rejects invalid names via `isValidSkillName` (rejects empty, `.`, `..`, `/`, `\`, `\0`, and non-trimmed strings); missing keys return `undefined` from `get(name)` rather than throwing.
  - `tools.ts` — exposes `createSkillTool`, `createMultiSkillTool`, `createConfigurableSkillTool`, `createSkillDiscoveryTool`, and `createSkillToolsFromRepository`. Errors returned as value types: `load_skills` returns `{ loaded: string[], failed: { name, reason }[] }`; `configure_skill` returns `{ status: 'loaded' | 'already_loaded' | 'not_found', message, configuration? }`; `Skill` returns a descriptive string like `Skill "x" not found. Available skills: [...]`.
  - `context-injection.ts` — provides `injectSkillsIntoInput`, `ensureSkillGuidance`, `isSkillLoaded`, `formatSkillMarker`.
  - `types.ts` — defines `SkillDefinition`, `SkillRepository`, `SkillSystemOptions`, etc.
  - `index.ts` — re-exports, plus `createSkillTools(options)` which short-circuits to `[]` when `sdk?.discoverSkills === false` or the active model has `tools === false`.
- `run-status.mjs` — `withRunStatus(tools, meter, options)` wraps every app-side tool's `execute`; it never swallows exceptions — it delegates to the original function and only stamps a `[step N/M · $x/$y · m]` footer onto successful output. Schemas are widened via `schema.extend({ runStatus: z.string().optional() })` so the stamp survives validation.
- `native-fetch.mjs` — throws `TypeError('The agent transport only accepts OpenRouter Responses and Chat Completions POST requests.')` on unsupported transports, re-throws `signal.reason` on abort, and wraps `fetch` in `try/catch` to convert failures to `{ ok: false, message, url }` entries pushed to stream promises.
- `local-tools.mjs` — converts cancellation into `Promise.reject(new Error('The run was cancelled.'))` per pending entry; reports invalid tool results via `new Error('Android returned an invalid tool result.')`.
- `media.mjs` — throws `Error(`The attachment ${item.name} is no longer on this device...\`)` when a previously-attached file vanished.
- `customization.mjs` — throws descriptive `Error`s for invalid schemas and unknown handler names; `resource-actions.mjs` throws `Error`s for malformed JSON, reserved names, missing template fields, schema mismatch, cancellation and user decline.
- `runtime.mjs` — validates server tools (`throw new Error('Unsupported additional server tool.')`, `throw new Error('Each additional server tool can appear once.')`) and skips custom tool load failures via `console.warn(`Skipped custom tool ${spec?.name}: ${error?.message ?? error}`)` rather than aborting the whole runtime.
- `subagent.mjs`, `webhook.mjs`, `file-output.mjs`, `builtin-tools.mjs`, `github-tools.mjs` — each has 1–3 `try/catch` blocks catching `Error` / `Exception` and reporting through the event stream or returning a failure payload.
- `http-request.mjs` — uses `try/catch` around JSON parsing and network calls.

**Replay player (`replay-player/src/`):**

- `load.js`, `markdown.js` — tiny `try/catch` around `JSON.parse` only; errors bubble out to the caller.

## Architecture and conventions

1. **Errors are values when the caller must choose between branches.** The canonical example is `RunRecoveryStep`, a sealed class whose three variants force callers to handle every possibility. This mirrors Kotlin's conventional use of sealed hierarchies instead of sentinel exceptions for control flow.

2. **Checked-ish markers are still `java.io.IOException`.** `AgentRunStalled` extends `IOException` purely to get a semantic subtype with a `resumable` flag — there is no custom exception hierarchy beyond this one class.

3. **Human-facing failures carry messages, not codes.** Path validation returns an error `String?` from `workspaceFilePathError(path)`, UI components branch on `isNullOrEmpty()`. There is no shared error-code enum for I/O / network failures.

4. **Unrecoverable crashes escape normally and are persisted off-process.** `CrashLog.install` is called once at startup. Because Android closes apps after the default handler runs, the crash report file is the durable artifact — it survives across relaunches, which the next-launch dialog consumes.

5. **Streaming layers catch, log-state, and retry.** `SwarmRepository` rethrows `CancellationException` unchanged (so structured concurrency cancellation works), lets `Terminal` break out of its `while(isActive)` loop, and treats any other `Exception` as "connection lost; retrying from last applied event." Backoff doubles each iteration up to 30 s.

6. **Tool result decoration is non-fatal.** `withRunStatus` in the runtime assumes tools succeed; errors surface through normal Promise rejection and are caught by the surrounding tool-invocation layer. Output schemas are widened (`schema.extend({ runStatus: z.string().optional() })`) so the stamp is never dropped by validation. The same pattern applies to `native-fetch` wrapping fetch and `local-tools` wrapping Android-boundary calls.

7. **UI state carries its own error fields.** Both `SwarmUiState` and `SwarmResultState` have nullable error/status flags set by the repository's catch blocks, rather than having callers handle exceptions raised from `state`/`results` flows.

8. **New skills subsystem avoids throwing for expected-bad input.** Unlike the rest of `agent-runtime/src`, the skills layer explicitly models errors as typed value payloads (`{ loaded, failed }` arrays and `{ status, message, configuration? }` objects). This keeps the `tool` invocation machinery happy (no rejected promise) while still surfacing which skills failed and why.

9. **Validation errors throw early before execution.** `isValidSkillName`, the `z.ZodObject` checks in `customization.mjs`, and the `ZodObject` constructor checks in `resource-actions.mjs` all throw descriptive `Error` instances with the offending key/name embedded in the message. These are not caught locally — they propagate up to the tool-execution wrapper.

## Conventions and constraints observed

- When validation input could be wrong, the function returns a descriptive error string or null (see `workspaceFilePathError`), or a typed status object (see skills `load_skills` / `configure_skill`). Callers branch on null or on `status`.
- Optional or best-effort operations use `runCatching { ... }.getOrNull()` / `.takeIf { ... }?.let { }` (seen in `CrashLog.read`, `CrashLog.report`, `parseRunCheckpoint`). No custom Option type is introduced.
- Long-running runs are classified by an `AgentRunStalled` subclass of `IOException` and by inspecting `Throwable.message` against a known-string whitelist (`resumableText`) plus a `HTTP 5\d\d` regex. The rule is: only these specific transient/network conditions warrant replay; all other errors (auth, moderation, rate limit, malformed request) end the turn.
- Recoverability is modelled as a `sealed class RunRecoveryStep { Stop | Continue(checkpoint) | Resend }` decided by `recoveryStep(error, checkpoint, continues)` using `MAX_AUTO_CONTINUES = 3` as a hard cap.
- A stalled run ends at `RUN_IDLE_LIMIT_MILLIS` (10 min of no updates) or `RUN_CEILING_MILLIS` (2 hours), never earlier for time spent waiting on user input — per the doc comment in `RunRecovery.kt`.
- Crash reports are truncated at `MAX_CHARS = 24_000` bytes to keep the on-disk file bounded.
- `SwarmRepository` applies backoff up to 30 s between reconnect attempts and resets to 500 ms after a successful event batch.
- There is no centralized error middleware; handlers are scattered per module, and most `catch` blocks update a local UI state field rather than rethrowing.
- Skills tool factories short-circuit early: `createSkillTools` returns `[]` when discovery is disabled or the model does not support tools; `isValidSkillName` and `get(name)` return falsy/`undefined` for bad names rather than throwing.