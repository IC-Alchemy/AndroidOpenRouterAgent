## What system/approach is used

The app uses a **two-tier runtime configuration system** built on Android primitives — no external config framework:

1. **User settings as JSON** in `SharedPreferences` under the name `agent_settings`, key `config`. The whole setting object is `kotlinx.serialization` encoded (`json.encodeToString(AgentConfig.serializer(), it)`).
2. **Secrets are base64-AES-GCM encrypted and stored separately** in the same `SharedPreferences`: each secret has a paired `_iv` (initialization vector) key, e.g. `encrypted_key` / `key_iv`, `encrypted_mcp_token` / `mcp_token_iv`, etc.
3. The AES key itself is **derived from AndroidKeyStore** (alias `openrouter_agent_api_key`) using `AES/GCM/NoPadding`. It is lazily generated if absent via `androidKey()`.

A second, unrelated persistence path exists for swarm-specific data: plain `SharedPreferences` keys `swarm_base`, `swarm_secret`, `swarm_goals`, `swarm_run`; plus an `AtomicFile` at `noBackupFilesDir/workspace.json` holding legacy workspace state.

There is **no `.env`, `.properties` (other than Gradle properties), feature-flag manifest, or runtime YAML loader**. Build-time overrides come only through Gradle user properties (`moderationReportUrl=` in `gradle.properties`, documented as "keep checked-in default empty; set via `-PmoderationReportUrl"`).

## Key files and packages

- `app/src/main/java/com/example/openrouteragent/AgentStorage.kt` — `AgentStorage` class; encrypt/decrypt helpers, `loadConfig()`/`saveConfig()`, swarm & GitHub credential stores.
- `app/src/main/java/com/example/openrouteragent/AgentModels.kt` — top-level `@Serializable data class AgentConfig` with all persisted user flags, plus `SdkSettings`, custom tools/skills lists, and the `DEFAULT_MODEL` constant.
- `app/src/main/java/com/example/openrouteragent/AutoSaveKeys.kt` — `ConnectionFields`, auto-save delay constants, `keyLooksComplete()`, `httpsAddressLooksComplete()` that gate which fields may be persisted without a manual Save button.
- `app/src/main/java/com/example/openrouteragent/ModelProviders.kt` — `data class ModelProvider(... apiKey = ...)` where provider keys live alongside non-secret metadata.
- `app/src/main/java/com/example/openrouteragent/AgentCustomization.kt` — nested `SdkSettings` data class (fallback models, topP/topK, penalty values, toolChoice, stopSequences, etc.), plus `CustomAgentTool` record format with `version`/`migrated()` for forward compatibility.
- `app/src/main/java/com/example/openrouteragent/AgentViewModel.kt` — only place that reads/writes `AgentConfig` through storage; `init {}` calls `storage.loadConfig()` and every setter wraps `storage.saveConfig(...)` inside a mutex + `Dispatchers.IO` block.
- `gradle.properties` — build-time switch `moderationReportUrl=`.
- `.zcode/config.json` — internal ZCode plugin toggles (unrelated to the agent app settings).

## Architecture and conventions

**Layering.** Configuration is split into *settings* (`config` JSON string) and *secrets* (per-field base64+IV pairs). `loadConfig()` reconstructs a full `AgentConfig` by decoding the JSON and then filling in `apiKey`, `mcpToken`, `managementKey`, `activityManagementKey`, `openAiKey`, the per-provider API keys, and the `workspaceKeys` map via `readSecret()`. On save, `saveConfig()` strips every secret field from the serialized JSON before writing — only non-sensitive fields survive in `config`.

**Forward-compatibility.** Because the JSON is decoded with `ignoreUnknownKeys = true`, adding new fields to `AgentConfig` silently ignores old records. Migration logic lives in `removeLegacyProviderSettings()`, which prunes obsolete `encrypted_provider_*` / `provider_iv_*` pref keys and drops the deprecated `activeProviderId` / `customProviders` entries. There is also a version bump of `customTools` records via `saved.customTools.map { it.migrated() }` — `CUSTOM_TOOL_VERSION` is bumped when the record shape changes, and `migrated()` maps old handler synonyms (`http`, `prompt`, `text`, …) onto the closed `CUSTOM_TOOL_HANDLERS` set.

**Default-values convention.** Every property on `AgentConfig` has an explicit default (e.g. `apiKeypath = ""`, `webFetch: Boolean = false`, `maxSteps: Int = 12`, `enableShellSandbox: Boolean = true`). An empty `AgentConfig()` is therefore a fully-populated runtime object, which means missing prefs never cause NPEs.

**Transient / in-memory-only fields.** Fields marked `@kotlinx.serialization.Transient` (currently `activityManagementKey`) are kept in memory only — they are not round-tripped through storage. This pattern documents that such values are derived, not persisted.

**Auto-save vs explicit-save gating.** Auto-saving happens per keystroke when the edited value "looks complete", enforced by `AutoSaveKeys.keyLooksComplete(kind)`:
- OpenRouter keys must start with `sk-or-` and be ≥ 20 chars.
- OpenAI keys must start with `sk-` and be ≥ 20 chars.
- Other keys (MCP token) pass through unchanged when present.
An MCP token is only auto-saved when `mcpUrl` is non-blank, and the URL must be HTTPS with no embedded credentials.

**Thread-safety.** All mutations go through `AgentViewModel.settingsMutex` and execute on `Dispatchers.IO`, so concurrent UI changes cannot corrupt the persisted blob.

## Conventions and constraints

- Secrets are **never written into the `config` JSON**: `saveConfig()` clears `apiKey`, `mcpToken`, `managementKey`, `openAiKey`, `workspaceKeys`, and maps over providers stripping their `apiKey` before encoding.
- Each secret is always accompanied by its IV: `putSecret()` writes both `valueKey` and `ivKey`; `readSecret()` throws `IOException("A saved credential could not be read.")` if the IV is missing.
- Deleting a secret simply removes both `{value}_iv` and `{value}` keys from prefs rather than zeroing them.
- Encryption scheme is fixed per-module: `TRANSFORMATION = "AES/GCM/NoPadding"`, block mode `GCM`, IV stored base64-encoded; this is hard-coded, not configurable.
- Workspace keys, management keys, activity management key, and per-workspace `Map<String,String>` are stored under separate prefixed prefs (`encrypted_workspace_keys`, `encrypted_management_key`, `encrypted_activity_management_key`) because they are larger blobs.
- Provider keys use a dedicated compound pair: one key holds all provider secrets as base64, paired with a single IV (`encrypted_model_provider_keys` / `model_provider_keys_iv`), decoded via `decodeProviderKeys()` on load.
- Legacy artifact cleanup is mandatory on every load: `removeLegacyProviderSettings()` runs unconditionally.
- Swarm config is isolated in its own namespace (`swarm_*`), but note the asymmetry: `swarm_base` is plaintext while `swarm_secret` is encrypted — an inconsistency worth noting.
- Build-time only: `gradle.properties` `moderationReportUrl=` defaults to empty and is intended to be overridden via Gradle user properties or `-PmoderationReportUrl`; the comment explicitly states to keep the checked-in value empty.
- No runtime environment-variable reading or feature-flag file parsing exists in the Kotlin codebase — the only file-based config outside prefs is `.zcode/config.json`, which drives the developer-facing ZCode plugin, not the running agent.
