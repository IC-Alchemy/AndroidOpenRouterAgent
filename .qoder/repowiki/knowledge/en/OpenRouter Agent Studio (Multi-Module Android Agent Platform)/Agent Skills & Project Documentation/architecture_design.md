Two parallel but unrelated content trees live side by side:

- `.agents/skills/` — each subdirectory is one self-contained skill with a frontmatter `SKILL.md` (the manifest loaded by agents) plus supporting assets:
  - `document-to-narration/SKILL.md` declares a multi-step Deno + Python 3.12 venv pipeline (split → TTS via narrate-full.py → whisper-cpp transcription → scene-boundary extraction), with scripts under `scripts/`, VTT/audio/TTS assets under `tts/`, adaptation rules in `data/adaptation-rules.json`, and a spoken-adaptation guide in `references/`.
  - `openrouter-decisions/SKILL.md` documents the choice/noul/score/box decision primitives and ships runnable Node/TypeScript tooling (`scripts/lib.ts`, `decide.ts`, `models.ts`) plus reference docs for the Decisions API, models catalog, and question design.
  - `openrouter-typescript-sdk/SKILL.md` is a long-form reference for `@openrouter/agent` / `@openrouter/sdk` authentication, callModel, OAuth PKCE, streaming, and tools.

- `docs/` — human-oriented project documentation organized by theme: `handlers/` describes Ask and Webhook handlers with Markdown templates, `superpowers/plans/` and `superpowers/specs/` hold paired plan/spec pairs named by date, and the top-level files cover the Play Store listing/plan, user guide, privacy policy draft, builtin tools, cloud swarm dev workflow, and model-layer guidance (`WHICH_LAYER.md`, `OPENAI_VS_OPENROUTER_TOOLS.md`).

Dependency direction is one-way: `SKILL.md` files describe and point at their sibling script/reference/data assets; no code module imports from this tree.