# Custom providers (design)

## Intent
Let the user add OpenAI-compatible providers by base URL + key, starting with OpenUncensored
(`https://api.openuncensored.com/v1`) and UncensoredLLM (`https://api.uncensoredllm.ai/v1`). Model prices must
populate automatically once the key is saved and the model list loads.

## Goals
- Several saved providers: name, base URL, key (encrypted like the OpenAI key), price source. Presets for the two above.
- Models appear in the picker as `<providerId>/<model>` with the existing price label.
- Chats run through the existing agent loop via a Chat Completions adapter (streaming, tool calls, images where supported).
- Key goes only to that provider's host; never into the WebView or other providers.

## Non-goals
Per-reply cost footer from `x-uplink-charge` (follow-up). Image/video models. OpenRouter-only features on custom models.

## Approaches
1. Reuse the OpenAI Responses path: fails, these hosts document `/chat/completions`.
2. Generic provider + Chat Completions adapter, layered prices (chosen, option A).
3. Prices from `/models` only: UncensoredLLM may never show a price.

## Price sources (layered, per provider)
1. `pricing.prompt` / `pricing.completion` (USD per token strings) in `/v1/models` entries. OpenUncensored: public, no key needed.
2. If absent: parse the provider's pricing page (UncensoredLLM: `https://uncensoredllm.ai/pricing`), best effort.
3. Else price unknown (label hidden); do not fail the model list.

## Decisions left to the builder
Storage format for provider list, adapter placement beside `OpenAiDirect.kt`/`AgentHttpTransport.kt`, Settings UI layout,
pricing-page parser (verify the real page format at implementation time; unverified here).
