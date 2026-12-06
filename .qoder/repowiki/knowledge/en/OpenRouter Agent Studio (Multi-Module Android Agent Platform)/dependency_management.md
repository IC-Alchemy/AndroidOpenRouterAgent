# Dependency Management

OpenRouter Agent Studio is a multi-module Gradle workspace containing an Android application, a bundled Node.js agent runtime with its own TypeScript build graph, and a standalone replay player. Dependencies are managed through the native tools of each language ecosystem rather than a single transitive manager.

## What system/approach is used

- **Android/Java/Kotlin dependencies**: Declared in `app/build.gradle.kts` under `implementation`, `testImplementation`, and `debugImplementation`; version pins are centralized via the AndroidX Compose BOM (`androidx.compose:compose-bom:2026.11.01`) plus explicit versions for other libraries.
- **Gradle build toolchain & plugins**: Version-pinned in the root `build.gradle.kts` (`com.android.application` 9.5.3, Kotlin Android + compose plugin + serialization plugin 2.4.21). The Gradle distribution itself is pinned in `gradle/wrapper/gradle-wrapper.properties` (Gradle 9.9.3) with SHA-256 validation enabled.
- **Node.js dependencies** (agent runtime only): Declared in `agent-runtime/package.json` with exact versions; `package-lock.json` is committed alongside it. The runtime now owns a dedicated TypeScript build graph via `agent-runtime/tsconfig.json` (`target: ES2022`, `module: NodeNext`, `strict: true`, `verbatimModuleSyntax`, `allowImportingTsExtensions`, `skipLibCheck`), compiled by `node build.mjs` and type-checked by `npm run typecheck` (`tsc --noEmit`).
- **Skills definitions**: Managed by a project-local `skills-lock.json` tracking third-party SKILL.md sources fetched from GitHub, and a local `.agents/skills/` directory holding inline skill definitions (document-to-narration, openrouter-decisions, openrouter-typescript-sdk).

## Key files and packages

| File | Role |
|---|---|
| `settings.gradle.kts` | Enforces centralized repository configuration; disables per-project repo declarations (`RepositoriesMode.FAIL_ON_PROJECT_REPOS`). Only `google()` and `mavenCentral()` are allowed as dependency sources. Includes the `:app` module only. |
| `build.gradle.kts` | Root script that pins AGP 9.5.3 and Kotlin 2.4.21 plugins (`apply false`). |
| `app/build.gradle.kts` | Android module's dependency block: Compose BOM alignment, Kotlinx Serialization JSON 1.13.0, OkHttp 5.5.1 (+okhttp-sse), SnakeYAML 2.7, Play Services TFLite 16.5.0, WebKit 1.18.0, AndroidSVG 1.4, CommonMark 0.33.x, JUnit 4.13.2, Robolectric 4.18.1, kotlinx-coroutines-test 1.11.0, Bytedeco tensorflow-lite-platform 2.21.0-1.5.14. |
| `gradle.properties` | JVM args, `android.useAndroidX=true`, Kotlin code style, and an empty `moderationReportUrl` default. |
| `gradle/wrapper/gradle-wrapper.properties` | Pins Gradle 9.9.3 distribution URL with SHA-256 checksum and `validateDistributionUrl=true`. |
| `agent-runtime/package.json` | Runtime deps: `@openrouter/agent@1.3.0`, `@openrouter/mcp@1.1.8`, `@openrouter/sdk@1.5.136`, `zod@4.3.6`; devDeps `esbuild@0.25.12`, `typescript^7.0.2`, `@types/node^26.6.11`. Uses ESM (`"type": "module"`). Scripts: `build` (node build.mjs), `typecheck` (tsc --noEmit), `test` (node --test). |
| `agent-runtime/tsconfig.json` | TypeScript compiler options for the runtime (`ES2022` target, `NodeNext` module/moduleResolution, strict, noEmit, verbatimModuleSyntax); include patterns cover `src/**/*.ts` and `test/**/*.ts`. |
| `agent-runtime/package-lock.json` | Committed lockfile for deterministic installs. |
| `replay-player/package.json` | Minimal manifest for the replay player; no runtime dependencies (self-contained bundle). |
| `skills-lock.json` | Tracks three imported skill definitions from GitHub repositories, each with a computed hash for integrity checking. |
| `.github/workflows/ci.yml` | CI verifies wrapper checksums, caches npm deps keyed on `agent-runtime/package-lock.json`, and runs a preflight check that rejects stale `app/src/main/assets/agent` bundles. |

## Architecture and conventions

**Centralized repository policy.** `settings.gradle.kts` uses `dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS) }`, which forces every module to obtain its dependencies exclusively from the centrally declared `google()` and `mavenCentral()` repositories. Any module trying to declare its own `repositories { ... }` block will fail the build — this is an enforced invariant rather than a convention.

**Version pinning strategy differs by layer:**
- Android Jetpack Compose artifacts are version-aligned through `platform("androidx.compose:compose-bom:2026.11.01")` so feature modules pick consistent Compose component versions without repeating the BOM version.
- Non-Compose Android/Java libs (OkHttp, kotlinx-serialization-json, snakeyaml, commonmark, okhttp-sse, play-services-tflite-java, webkit, androidsvg-aar) are declared with explicit individual version strings, e.g. `implementation("com.squareup.okhttp3:okhttp:5.5.1")`.
- Gradle plugins are pinned once in the root script; submodules apply them without version arguments.
- Gradle distribution itself is pinned by both the wrapper `distributionUrl` and the matching `distributionSha256Sum`, with `validateDistributionUrl=true` forcing verification at fetch time.
- Node.js dependencies in `agent-runtime` use strict semver-pinned exact versions in `package.json` and a committed `package-lock.json`; CI resolves deterministically with `npm ci` (not `npm install`).
- TypeScript source within `agent-runtime` is compiled against a strict `tsconfig.json` using `NodeNext` module resolution and `verbatimModuleSyntax`, and the same `package.json` exposes `typecheck` (`tsc --noEmit`) as a lint step.

**Agent runtime asset synchronization as a build-time dependency boundary.** The agent runtime (`agent-runtime`) is built into a JavaScript bundle by `esbuild` (via `npm run build` → `node build.mjs`) and checked in as `app/src/main/assets/agent/`. CI compares the directory against HEAD (`git diff --exit-code --stat -- app/src/main/assets/agent`) and fails if the committed bundle is out of sync with the rebuilt output. A secondary workflow (`rebuild-agent-runtime.yml`) re-bundles and uploads the rebuilt assets so maintainers can commit the regenerated bundle without a local Node environment.

**Skills are treated as external, hashed dependencies.** `skills-lock.json` records each skill's source repository, path within that repo, and a `computedHash`, serving as a content-addressed lock for imported `SKILL.md` definitions. Skills loaded at runtime come from two places: the inline set in `.agents/skills/*/SKILL.md` (bundled into the app under `app/src/main/assets/skills/...`) and the remote, hash-gated entries in `skills-lock.json`; the runtime exposes `createSkillTools`, `load_skills`, `configure_skill`, and `list_skills` tools via `agent-runtime/src/skills/index.ts`.

## Conventions and constraints

1. **Only `google()` and `mavenCentral()` are accepted as Maven repositories**, enforced at build time by `RepositoriesMode.FAIL_ON_PROJECT_REPOS` in `settings.gradle.kts`. Private registries must be added in the central block.
2. **No per-module `repositories { }` blocks are permitted**; they cause `FAILURE: Repository entry already exists.` during dependency resolution.
3. **The Gradle wrapper checksum is validated**: `gradle/wrapper/gradle-wrapper.properties` declares `distributionSha256Sum=...` and `validateDistributionUrl=true`; any mismatch aborts the build.
4. **CI enforces deterministic npm installs** in `agent-runtime` via `npm ci` (fail-fast when the lockfile does not match) and caches the tree keyed on `cache-dependency-path: agent-runtime/package-lock.json`.
5. **CI enforces a fresh agent bundle**: if `npm run build` in `agent-runtime` produces different output than what is committed at `app/src/main/assets/agent/`, the job fails and prints instructions to rebuild/commit the generated artifact or use the uploaded artifact.
6. **Android minSdk/targetSdk**: the app sets `minSdk = 26`, `targetSdk = 36`, `compileSdk` using the `release(37)` DSL helper, and requires Java 17 toolchains; Compose BOM `2026.11.01` is aligned with the documented constraint that "Compose 1.13 and core 1.19 refuse to build against anything older than Android 17 QPR1 (37.1)."
7. **Plugin versions are hoisted to the root script** and applied with `apply false` where appropriate, so upgrading a plugin changes behavior across the whole workspace from one location.