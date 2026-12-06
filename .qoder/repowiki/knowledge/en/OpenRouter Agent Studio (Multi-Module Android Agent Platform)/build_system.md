## What system/approach is used

The project is a Gradle workspace (`settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`) centered on one Android application module (`:app`). A single PowerShell wrapper (`scripts/build.ps1`) wraps the Gradle wrapper for local builds, and two GitHub Actions workflows drive CI:

- `.github/workflows/ci.yml` — installs JDK 17 (temurin) plus Android SDK platform `android-37.1` / build-tools `36.0.0`, installs Node 22 with npm cache keyed by `agent-runtime/package-lock.json`, then builds the agent runtime via `npm ci && npm run build` inside `agent-runtime/` **before** `./gradlew :app:assembleDebug`. It runs unit tests + lint, uploads the debug APK and test/lint reports as artifacts, and additionally checks that the committed bundle under `app/src/main/assets/agent` matches the freshly built output — failing if it does not.
- `.github/workflows/rebuild-agent-runtime.yml` — a manual-dispatch workflow that installs Node 22, runs `npm ci && npm test && npm run build` in `agent-runtime/`, then auto-commits pushed changes to `app/src/main/assets/agent` using the `github-actions[bot]` identity.

Non-Gradle Node tools are used for bundling and asset generation:
- `agent-runtime/build.mjs` bundles the browser-facing agent runtime (entry `src/webview.mjs`) with esbuild into `app/src/main/assets/agent/agent.js` and generates `THIRD_PARTY_NOTICES.txt` by scanning `node_modules` licenses plus the SDK's own Apache-2.0 notice.
- `replay-player/build.mjs` is a self-contained custom ES-module joiner (no framework) that inlines JS/CSS into a single HTML file under `app/src/main/assets/reply/player.html`, embedding a gzip+base64 run bundle via an empty `<script type="application/octet-stream" id="bundle">` element.
- `scripts/export_moderation_model.py` produces the moderation vocabulary asset shipped inside the APK.

Version numbering and dependency pinning: agent runtime dependencies are declared in `agent-runtime/package.json` (Node 22 runtime dependencies plus `esbuild` + `typescript` dev deps), and its lockfile `agent-runtime/package-lock.json` is explicitly used as the npm cache key in CI.

## Key files and packages

- `agent-runtime/package.json` — defines the private `sandbox-agent-runtime` package, `type: "module"`, and the `build`/`test`/`typecheck` scripts consumed by CI.
- `agent-runtime/tsconfig.json` — TypeScript configuration for the runtime sources (the skills subsystem lives here).
- `agent-runtime/src/skills/` — the dedicated TypeScript skills package introduced to replace the older JS `load_skill` approach: `index.ts` (exports tool factories and context-injection helpers such as `createSkillTools`, `buildSkillMessage`, `injectSkillsIntoInput`), `types.ts` (shared types like `SkillSystemOptions`, `SkillToolName`, `SkillDefinition`), `repository.ts` (`createMemorySkillRepository` and discovery helpers), `context-injection.ts` (skill marker/formatting and message normalization), `tools.ts` (tool factories including `createConfigurableSkillTool`, `createMultiSkillTool`, `createSkillDiscoveryTool`).
- `agent-runtime/src/*.mjs` — the runtime modules consumed by the bundle entry (`webview.mjs`, `runtime.mjs`, `builtin-tools.mjs`, `customization.mjs`, `local-tools.mjs`, `resource-actions.mjs`, `run-status.mjs`, etc.). Note that `src/body-builder.mjs` no longer exists; consumers were migrated to the new skills layer instead.
- `.github/workflows/ci.yml`, `.github/workflows/rebuild-agent-runtime.yml` — CI orchestration described above.
- `scripts/build.ps1` — local wrapper that calls `./gradlew :app:assembleDebug` and validates the resulting APK path `app\build\outputs\apk\debug\app-debug.apk`.

## Architecture and conventions

The build pipeline is layered by concern rather than being a single monolithic script:
1. **Runtime packaging** — `agent-runtime/npm` runs esbuild to produce `app/src/main/assets/agent/`. This step runs before any Gradle task because the Android manifest references the bundled JS.
2. **Android packaging** — Gradle assembles the debug APK.
3. **Validation** — CI runs `:app:testDebugUnitTest` and `:app:lintDebug`, plus a separate `agent-runtime` job that runs `npm test` and `npm run build` and asserts `git diff --exit-code` over `app/src/main/assets/agent` is clean. This makes the generated bundle a first-class checked-in artifact whose staleness fails the build.
4. **Refresh flow** — a dedicated manual workflow performs the same steps and commits regenerated assets, so contributors do not need to rebuild locally to keep the bundle fresh.

The skills subsystem is decoupled from the old JS `load_skill` pattern: it has its own `tsconfig.json` alongside `src/skills/`, exposes a typed factory API through `skills/index.ts`, and is consumed by the existing runtime modules via imports rather than dynamic loading. Test coverage lives under `agent-runtime/test/` (`skills.test.ts`, plus per-module tests such as `builtin-tools.test.mjs`, `resource-actions.test.mjs`, `run-status.test.mjs`, etc.) wired up through `npm test` which uses `node --test`.