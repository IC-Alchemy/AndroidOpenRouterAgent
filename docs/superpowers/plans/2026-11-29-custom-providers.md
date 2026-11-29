# Custom Providers Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let the user save OpenAI-compatible providers (base URL + key), chat with their models, and see model prices filled in as soon as the key is saved.

**Architecture:** A `ModelProvider` record (non-secret, in `AgentConfig`) plus an encrypted key map. Models are listed as `custom/<providerId>/<model>` and merged into the picker like `openai-direct/…`. The WebView agent runtime only speaks the OpenResponses format, so Android translates each request into `POST {baseUrl}/chat/completions` and translates the chat SSE stream back into Responses SSE events (inside the transport, so the key never enters the WebView). Prices come from layered sources.

**Tech Stack:** Kotlin, OkHttp, org.json, Compose, JUnit4 (`./gradlew :app:testDebugUnitTest`).

**Spec:** `docs/superpowers/specs/2026-11-29-custom-providers-design.md`

## Global Constraints

- Presets: OpenUncensored `https://api.openuncensored.com/v1` (`/v1/models` is public, prices in `pricing.prompt`/`pricing.completion`, USD per token strings); UncensoredLLM `https://api.uncensoredllm.ai/v1` (`/v1/models` needs `Authorization: Bearer sk-ullm-…`; pricing page `https://uncensoredllm.ai/pricing`; per-request cost header `x-uplink-charge`).
- A provider's key is sent only to that provider's base-URL host over HTTPS. Never in the WebView, logs, error text (use `String.redact`) or other providers' requests.
- Keys stored encrypted like `openAiKey` (`AgentStorage.putSecret`), never in the plain `config` JSON.
- Do NOT name the config field `customProviders`: `AgentStorage.removeLegacyProviderSettings` deletes that key. Use `modelProviders`.
- Price unknown must never fail the model list or hide a model.
- Existing OpenAI-direct and OpenRouter behavior and tests must not change.
- Build/test: `./gradlew :app:testDebugUnitTest`; runtime JS untouched.

## Review Focus

- Base URL typed with trailing slash, without `/v1`, or `http://` → normalised or rejected with a clear message.
- `/models` entries with `pricing` missing, `null`, non-numeric strings, or negative values → price unknown, model still listed.
- Chat stream that ends without `[DONE]`, sends `usage` only in the last chunk, or tool-call arguments split across chunks → complete Responses events, no crash.
- Provider deleted or key blanked while its model is selected → selection falls back, clear "add key" error instead of a request.
- Two providers exposing the same model name → distinct IDs via provider prefix.

---

### Task 1: Provider record, validation, storage

**Files:**
- Create: `app/src/main/java/com/example/openrouteragent/ModelProviders.kt`
- Modify: `AgentModels.kt` (add fields + `settingsError` rules), `AgentStorage.kt` (load/save keys)
- Test: `app/src/test/java/com/example/openrouteragent/ModelProvidersTest.kt`

**Interfaces:**
- Produces:
  - `@Serializable data class ModelProvider(val id: String, val name: String, val baseUrl: String, val priceSource: PriceSource = PriceSource.ModelsList, val pricingPageUrl: String = "", @Transient val apiKey: String = "")`
  - `@Serializable enum class PriceSource { ModelsList, ModelsListThenPage }`
  - `AgentConfig.modelProviders: List<ModelProvider> = emptyList()`
  - `const val CUSTOM_MODEL_PREFIX = "custom/"`; `fun customModelId(providerId: String, model: String): String`; `fun isCustomModel(id: String?): Boolean`; `fun customModelParts(id: String): Pair<String, String>?` (providerId, upstream model)
  - `fun normalizeBaseUrl(raw: String): String?` (trim, strip trailing `/`, require https and no credentials/fragment, return null otherwise)
  - `val PROVIDER_PRESETS: List<ModelProvider>` (OpenUncensored: `ModelsList`; UncensoredLLM: `ModelsListThenPage`, pricingPageUrl above)
  - `fun ModelProvider.settingsError(): String?`

- [ ] **Step 1: Write failing tests** in `ModelProvidersTest`: `normalizeBaseUrlStripsTrailingSlashAndRejectsHttp` (`" https://api.x.com/v1/ "`→`https://api.x.com/v1`; `http://…`, `https://u:p@h/v1`, `""`→null); `customModelIdRoundTrips` (`customModelId("ou","a/b")=="custom/ou/a/b"`, parts → `("ou","a/b")`, `isCustomModel("openai-direct/x")` false); `presetsHaveTheDocumentedUrls`; `settingsErrorRejectsKeyWithSpacesAndDuplicateIds`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*ModelProvidersTest'` → FAIL (unresolved).
- [ ] **Step 3: Implement** the types/functions above in `ModelProviders.kt`; add `modelProviders` to `AgentConfig` and wire `settingsError` (also: provider key must differ from `apiKey` and `openAiKey`; ids unique, `[a-z0-9-]{1,24}`).
- [ ] **Step 4: Storage test + impl.** In `ModelProvidersTest` add a pure test for `encodeProviderKeys(providers): String` / `decodeProviderKeys(raw, providers): List<ModelProvider>` (JSON map id→key). Implement them in `ModelProviders.kt`, then in `AgentStorage` save keys with `putSecret(edit, "encrypted_provider_keys_map", "provider_keys_map_iv", …)` (names must NOT start with `encrypted_provider_` or `provider_iv_`, which the legacy cleanup deletes) and clear `apiKey` in the plain JSON; load them back in `loadConfig`.
- [ ] **Step 5: Run tests → PASS. Commit** `feat: model provider record, validation and encrypted key storage`.

### Task 2: Model list and price reading

**Files:**
- Create: `app/src/main/java/com/example/openrouteragent/ModelProviderClient.kt`
- Test: `app/src/test/java/com/example/openrouteragent/ModelProviderClientTest.kt`

**Interfaces:**
- Consumes: Task 1 types; `CatalogModel`, `ModelPricing` (`ModelCatalog.kt`).
- Produces:
  - `internal fun parseProviderModels(provider: ModelProvider, raw: String): List<CatalogModel>` — id via `customModelId`, name `"<provider.name>: <id>"`, `contextLength` from `context_length`, parameters always include `tools` and `max_tokens`, modalities `text` (+`image` when `architecture.input_modalities` lists it), `pricing` from `pricing.prompt/completion` (string or number; non-finite/negative → null).
  - `internal fun parsePricingPage(html: String): Map<String, ModelPricing>` — best effort: finds model id → in/out USD per 1M tokens in the page text/embedded JSON; empty map when unrecognised.
  - `internal fun applyPrices(models: List<CatalogModel>, prices: Map<String, ModelPricing>): List<CatalogModel>` — fills only models whose `pricing == null`; keys are upstream ids.
  - `internal class ModelProviderClient(http: OkHttpClient = …, ) { suspend fun models(provider: ModelProvider): List<CatalogModel> }` — GET `{baseUrl}/models` (Bearer key only when non-blank; OpenUncensored works without), then for `ModelsListThenPage` and any model still without a price GET `pricingPageUrl` (no key sent) and `applyPrices`. A pricing-page failure is swallowed. `followRedirects(false)`, same timeouts as `OpenAiClient`. Errors: `ApiStatusException(code, "<name> HTTP <code>. …")` mirroring `openAiStatusMessage`.

- [ ] **Step 1: Failing tests** with raw JSON: OpenUncensored sample (`"pricing":{"prompt":"0.00000033","completion":"0.00000132"}`) → `priceLabel` == `"$0.33 in · $1.32 out per 1M tokens"`; entry with no `pricing`, `"pricing":null`, `"prompt":"abc"`, `"prompt":"-1"` → `pricing == null` and still listed; `applyPrices` leaves existing prices alone; `parsePricingPage` returns an empty map for `"<html>nothing</html>"`; a client test using `okhttp3.mockwebserver` if already a test dependency (check `app/build.gradle.kts`; otherwise inject a fake `Call.Factory`, as `OpenRouterAgentClientTest` does) asserting the Authorization header is absent with a blank key and present otherwise, and that a failing pricing page still returns models.
- [ ] **Step 2: Run → FAIL.**
- [ ] **Step 3: Implement.** Before writing `parsePricingPage`, fetch the real `https://uncensoredllm.ai/pricing` (via a `web-fetch` agent, no key needed), save a trimmed sample under `app/src/test/resources/uncensoredllm-pricing.html`, and write the parser and a test against that real sample. If the page is client-rendered with no prices in the HTML, say so in the commit message and keep `parsePricingPage` returning empty (price then comes from `/models` or stays unknown).
- [ ] **Step 4: Run → PASS. Commit** `feat: read model lists and prices from custom providers`.

### Task 3: Responses request → Chat Completions request

**Files:**
- Create: `app/src/main/java/com/example/openrouteragent/ChatCompletionsAdapter.kt`
- Test: `app/src/test/java/com/example/openrouteragent/ChatCompletionsRequestTest.kt`

**Interfaces:**
- Produces: `internal fun chatCompletionsRequestBody(raw: String, upstreamModel: String): String` — input is the SDK's Responses JSON (same shape `openAiRequestBody` takes).

Mapping (decides what the implementer can't): `instructions` → first `system` message; `input` string → one `user` message; message items → `{role, content}` (`input_text`/`output_text` → text parts or a plain string when only text; `input_image` → `image_url`; `input_file` dropped); `function_call` items → assistant message with `tool_calls[{id: call_id, type: function, function:{name, arguments}}]` (consecutive calls merge into one assistant message); `function_call_output` → `{role: tool, tool_call_id, content}`; reasoning and hosted-tool items dropped; `tools` function entries → `{type: function, function:{name, description, parameters}}`, all other tool types dropped; keep `tool_choice` (`auto|none|required` or named function), `temperature`, `top_p`, `max_output_tokens`→`max_tokens`; set `model=upstreamModel`, `stream=true`, `stream_options={include_usage:true}`; drop everything else (reasoning, include, store, metadata…).

- [ ] **Step 1: Failing tests:** `instructionsBecomeSystemMessage`; `functionCallAndOutputBecomeToolMessages` (assert merged tool_calls, ids preserved); `hostedAndReasoningItemsAreDropped`; `maxOutputTokensBecomesMaxTokens`; `streamAndUsageOptionsAreAlwaysSet`; `imagesBecomeImageUrlParts`; `noToolsMeansNoToolChoice`.
- [ ] **Step 2: Run → FAIL. Step 3: Implement. Step 4: Run → PASS.**
- [ ] **Step 5: Commit** `feat: translate Responses requests to Chat Completions`.

### Task 4: Chat Completions stream → Responses stream

**Files:**
- Modify: `ChatCompletionsAdapter.kt`
- Test: `app/src/test/java/com/example/openrouteragent/ChatCompletionsStreamTest.kt`

**Interfaces:**
- Produces: `internal class ChatStreamTranslator { fun feed(bytes: ByteArray, count: Int): List<ByteArray>; fun finish(): List<ByteArray> }` — takes raw chat SSE bytes (buffering partial lines) and returns zero or more chunks of Responses SSE bytes (`event: …\ndata: {json}\n\n`). Also `val charge: Double?` (set from usage `cost` if the provider sends one).

First read `agent-runtime/src/stream-events.mjs` and `runtime.mjs` to confirm which events the SDK needs; the translator must emit: `response.created`, `response.in_progress`, `response.output_item.added`/`.done` for the message item and each function_call item, `response.output_text.delta`, `response.function_call_arguments.delta`/`.done`, and `response.completed` with `output` (message + function_call items, `call_id`, `name`, `arguments`) and `usage {input_tokens, output_tokens, total_tokens, input_tokens_details.cached_tokens}`. `delta.reasoning_content` → `response.reasoning_text.delta`. `finish_reason: length` → `response.incomplete` with `incomplete_details.reason = max_output_tokens`.

- [ ] **Step 1: Failing tests:** `textDeltasBecomeOutputTextEvents`; `toolCallArgumentsSplitAcrossChunksAreAssembled`; `partialLineAcrossFeedsIsBuffered` (split a chunk mid-line); `completedCarriesUsage`; `streamEndingWithoutDoneStillCompletes` (`finish()`); `lengthFinishBecomesIncomplete`; `reasoningContentBecomesReasoningText`.
- [ ] **Step 2: Run → FAIL. Step 3: Implement. Step 4: Run → PASS.**
- [ ] **Step 5: Optional JS check:** feed one translator output through `agent-runtime` `streamObserver` in a node test if feasible; otherwise note not done.
- [ ] **Step 6: Commit** `feat: translate Chat Completions streams to Responses events`.

### Task 5: Transport and run wiring

**Files:**
- Modify: `AgentHttpTransport.kt` (`AgentTarget`, `start`, `read`, `httpFailure`), `AgentSdkRuntime.kt` (run creation ~L113-160, request handler ~L335-365, `bodyBuilderModels`), `AgentViewModel.kt` (`refreshModels`, selected-model checks, cost note ~L445, `userMessage` redaction), `ModelProviders.kt` (`AgentConfig.forCustomRun()`)
- Test: `AgentHttpTransportTest.kt` additions, `ModelProvidersTest.kt` additions

**Interfaces:**
- Consumes: Tasks 1-4.
- Produces: `AgentTarget` becomes a sealed type or gains `Custom` carrying `ModelProvider` (label = provider name; keep `OpenRouter`/`OpenAi` usages compiling); `AgentConfig.forCustomRun(provider)` = `forOpenAiRun()`-style copy with placeholder key `"custom-provider-key-held-by-android"` and OpenRouter-only tools off.

- [ ] **Step 1: Failing tests:** transport with fake provider host posts to `{baseUrl}/chat/completions` with that provider's key and not the OpenRouter/OpenAI key; response chunks reach `emit` as Responses SSE (via `ChatStreamTranslator`); a 401 gives `"<name> HTTP 401. … Check the <name> key in Settings."`; `forCustomRun` clears OpenRouter-only settings; selecting a `custom/…` model with a blank/removed provider key throws `"Add your <name> API key in Settings to use …"`.
- [ ] **Step 2: Run → FAIL.**
- [ ] **Step 3: Implement.** In the runtime's HTTP handler, for custom runs require `route == Responses`, translate with `chatCompletionsRequestBody`, start the exchange against the provider, and in the transport read loop pass bytes through `ChatStreamTranslator` before `encode`. `refreshModels` loads each provider's models next to OpenRouter/OpenAI (`async`, errors per provider: `"<name> models couldn't load. …"` with `redact`), merges them into the model list and keeps `ModelChoices.openRouterModels` free of `custom/` models. Cost note (`AgentViewModel` ~L445): `"Billed by <name>. OpenRouter routing doesn't apply."`.
- [ ] **Step 4: Run full `./gradlew :app:testDebugUnitTest` → PASS. Commit** `feat: run chats on custom providers`.

### Task 6: Settings UI

**Files:**
- Modify: `SettingsBottomSheet.kt` (new section after the OpenAI one, ~L265), `ModelFields.kt` (`openRouterModels` filter), `AgentViewModel.kt` (`validateProviderKey`)
- Test: `SettingsLayoutTest.kt` / `OpenRouterOnlySettingsTest.kt` additions following their existing style

**Interfaces:** Consumes Tasks 1-5. Produces `suspend fun AgentViewModel.validateProviderKey(provider: ModelProvider)` (loads models; message includes how many models and how many have prices).

- [ ] **Step 1: Failing tests** mirroring existing settings tests: the section lists saved providers; preset buttons "Add OpenUncensored" / "Add UncensoredLLM" prefill name/URL; "Add custom provider" shows name, base URL, key fields; invalid URL shows the `normalizeBaseUrl` error; OpenRouter-only pickers exclude `custom/` models.
- [ ] **Step 2: Run → FAIL. Step 3: Implement** (Compose, key field with Show/Hide like OpenAI's; "Test key" shows `"Loaded 12 models, 12 with prices."`; saving a provider triggers `refreshModels()`; delete removes provider and key).
- [ ] **Step 4: Run tests → PASS. Commit** `feat: settings for custom providers`.

### Task 7: Docs and final verification

**Files:** Modify `docs/USER_GUIDE.md`, `README.md` (one short paragraph each).

- [ ] **Step 1:** Document adding a provider, presets, where prices come from, and the limits (no OpenRouter tools or hosted tools on custom models).
- [ ] **Step 2:** Run `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`; expected BUILD SUCCESSFUL. Note: if the environment lacks the Android SDK, say so and report which commands could not run.
- [ ] **Step 3: Commit** `docs: custom providers`.

---
Parallelism for subagents: after Task 1, Tasks 2, 3 and 4 touch separate files and can run in parallel; Tasks 5 and 6 follow.
