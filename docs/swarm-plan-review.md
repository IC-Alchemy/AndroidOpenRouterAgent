# Swarm plan review: app ↔ server contract

Before a swarm run starts, the app asks the swarm server to rewrite the user's prompt as a clearer plan and to propose a team for it: existing agents it picks, plus new agents it makes for this prompt. The app shows the plan and the team together, once. The user can approve as is, or edit the plan and add, remove, rename, re-role or re-model agents. Only an approved plan starts a run, and the run uses exactly what was approved.

This is what the Android client sends and expects. The server side must match it.

## 1. Propose: `POST /v1/swarms/proposals`

Headers: `X-Swarm-Dev-Secret` (as for every swarm call) and `X-OpenRouter-Key` (planning calls a model, so it spends the user's credit). Same HTTPS, no-redirect rules as launch. The client waits up to 120 s for the answer.

Request body:

```json
{
  "prompt": "the user's own words",
  "maxBudget": 0.5,
  "maxTurns": 12,
  "defaultModel": "provider/model-id",
  "outputType": "miniapp"
}
```

The server also accepts an optional `plannerModel` for the planning call; the app doesn't send it, so the server plans with `defaultModel`.

`maxBudget` and `maxTurns` are the limits the user set for the run, so the server can size the team. `defaultModel` is the model the user chose for agents; the server may use it for the agents it proposes.

Response body (`200`):

```json
{
  "proposalId": "optional, opaque",
  "originalPrompt": "the user's own words",
  "improvedPlan": "the rewritten, clearer plan",
  "agents": [
    {
      "id": "producer",
      "catalogId": "producer",
      "name": "Producer",
      "role": "Leads",
      "description": "One line on what this agent does here",
      "isNew": false,
      "model": "optional; blank means use defaultModel",
      "instructions": "",
      "entrypoint": true,
      "tools": [
        {"type": "openrouter:subagent", "catalogId": "datasheet_reader", "name": "datasheet_reader", "model": "provider/model-id"}
      ],
      "enableAdvisor": false
    }
  ]
}
```

- Required per agent: `id`, `name`, `role`, `description`, `isNew`. The rest are optional.
- `isNew: false` means an existing agent the server picked (keep its stable `id`). `isNew: true` means one the server made for this prompt.
- A library agent carries `catalogId` and empty `instructions`: its prompt stays on the server. A new agent has no `catalogId` and comes with its own `instructions`.
- Hosted workers come as `openrouter:subagent` entries in `tools` on the agent that uses them, with `catalogId` and a `model`. The app passes them through unchanged.
- Names use only letters, digits, spaces, `_` and `-`, and are unique ignoring case, because the launch rejects anything else.
- Mark one agent `entrypoint: true`. If none is marked, the app makes the first agent the lead.
- `deliverable` (optional, may be `null`): the end product the server proposes for the run. See [Deliverable](#deliverable) below.
- Unknown fields are ignored. A missing `originalPrompt` or `improvedPlan` falls back to the user's prompt.
- Proposing must not start a run or spend beyond the planning call.
- If the server answers 404 or 405, the app tells the user this server can't review plans yet and offers the fixed team.
- A missing key or bad body is 400. A planning failure is 502 `{"error": "proposal_failed", "reason": "..."}`; the app shows it as a failed request.

## 2. Approve: the existing `POST /v1/swarms`

Approval goes through the launch endpoint that already exists, so no second new route is needed. The approved plan becomes `goal`, and the approved agents, in order, become `agents`. Two optional fields are added, and each agent may carry four more. They are left out entirely on a direct launch, which does carry a `deliverable` for the output chosen on New swarm.

```json
{
  "goal": "the approved (possibly edited) plan",
  "maxBudget": 0.5,
  "maxTurns": 12,
  "proposalId": "from step 1, when there was one",
  "originalPrompt": "the user's own words",
  "agents": [
    {
      "id": "ux_writer",
      "name": "UX Writer",
      "model": "provider/model-id",
      "kind": "LOCAL_AGENT",
      "entrypoint": false,
      "instructions": "You are UX Writer, the Copy writer. Writes the screen text",
      "tools": [],
      "enableAdvisor": false,
      "role": "Copy writer",
      "description": "Writes the screen text",
      "isNew": true
    },
    {
      "id": "producer",
      "catalogId": "producer",
      "name": "Producer",
      "model": "provider/model-id",
      "kind": "LOCAL_AGENT",
      "entrypoint": true,
      "instructions": "",
      "tools": [],
      "enableAdvisor": false,
      "isNew": false
    }
  ]
}
```

What the server should do with it:

- Run exactly this `goal` and these `agents`. The user may have edited anything, so don't re-plan or swap agents back from the proposal.
- For an agent with `catalogId`, the server uses the library prompt and appends `instructions`, if any, as extra direction from the owner. For any other agent, `instructions` is always filled in; if the user left it blank, the app builds it from name, role and description.
- `role`, `description`, `isNew`, `proposalId` and `originalPrompt` are informational; the server ignores fields it doesn't use. A missing `role` falls back to the library name or the agent's name.
- The app checks names against the server's rule before it enables Approve.
- Exactly one agent has `entrypoint: true`. Ids are unique; the app adds `-2`, `-3` to duplicates. Agents the user added have ids made from their name.
- An agent with `isNew: false` keeps its library `id`, but its name, role, description, instructions or model may have been edited for this run.
- Saving approved new agents to the server's library is up to the server; the app doesn't ask for it.
- `deliverable`: the approved, possibly edited, end product. The app always sends one, from plan review and from a direct (by-hand) launch alike.
- Response is a `SwarmRun`, as today.
- A `400` (`invalid_run_config`, `invalid_approval`) started nothing. The app shows the first entry of `details` (`path: message`, e.g. `deliverable.files.0: use a relative path such as index.html or src/app.py`) and keeps the review, so the user can fix it and approve again.

## Where it lives in the app

- `data/swarm/SwarmModels.kt`: `SwarmProposalRequest`, `ProposedAgent`, `SwarmProposal`, `SwarmDraft`, `Deliverable`, `DeliverableCheck`, and `SwarmProposal.toLaunch()`, which turns the approved plan, team and deliverable into the launch body.
- `data/swarm/SwarmApiClient.kt`: `propose()` / `proposeRequest()`.
- `data/swarm/SwarmViewModel.kt`: `propose()`, `discardDraft()`, and `launch(spec, key, approved)`. A pending proposal stays in the view model until a run is confirmed, so edits survive closing the sheet or a failed launch.
- `ui/swarm/SwarmLauncherSheet.kt` and `ui/swarm/SwarmPlanReview.kt`: the prompt, then the one-time review.
- The launcher's run settings are not part of the review, but every launch, an approved one included, also carries `hiring`, `questionWaitMinutes` and `backupModel` (the server ignores fields it doesn't use). They are edited on the same sheet, before and during the review, and `toLaunch` takes them as optional arguments.
- If the server answers 404 or 405 to `/proposals`, the launcher opens its by-hand team builder (library agents, optional `POST /v1/swarms/plan` suggestion, direct launch with no `proposalId`).
- Tests: `app/src/test/.../SwarmPlanReviewTest.kt` (wire, `toLaunch` and the deliverable) and `SwarmPlanReviewFlowTest.kt` (the launcher and review screens, failure states).


## Chosen output

New swarm has an **Output** choice, Mini app by default. The proposal request carries it as `outputType`; the server plans for it and forces the returned deliverable to that type. The app sets the deliverable to the chosen type too, so a server that ignores `outputType` cannot change it. A by-hand launch sends a deliverable of that type with no `acceptance`.

## Deliverable

What a run promises to hand over. The proposal may carry one, the review lets the user edit it or change its type, and the launch sends it back.

```json
{
  "type": "miniapp",
  "primary": "index.html",
  "files": ["index.html", "manifest.json"],
  "checks": [
    {"kind": "command", "command": "node --check app.js", "timeoutSeconds": 120, "label": "app.js parses"},
    {"kind": "json", "path": "manifest.json"}
  ],
  "acceptance": "A tip calculator that splits a bill between up to 8 people."
}
```

- `type`: `document`, `website`, `miniapp`, `code` or `data`.
- `primary` (may be `null`): the file to open first. The server uses `index.html` for a website or mini app when it is `null`, else the first file.
- `files`: relative paths such as `index.html` or `src/app.py` (no leading `/`, no `..`), at most 40. A mini app always gets `manifest.json` added by the server.
- `checks`, at most 12: `{"kind": "command", "command", "timeoutSeconds"?, "label"?}` runs in the server's sandbox when the lead finishes and passes on exit 0 (command up to 2000 characters, timeout 1 to 600 s). `{"kind": "exists" | "json" | "miniapp", "path"}` checks a file. The planner normally proposes only command checks, and only when `shellAvailable` is true. The app keeps `kind` as text, so a kind it doesn't know still decodes and is sent back unchanged.
- `acceptance` (may be `null`): what done means, up to 1000 characters.

In the review (`ui/swarm/SwarmPlanReview.kt`), the **Deliverable** section has type chips (Mini app, Website, Document, Code, Data), **Main file**, **Files, one per line**, **Done means** and, when the proposal says `shellAvailable` or already has command checks, **Check commands, one per line**. Picking another type starts that type's files afresh (a mini app is `index.html` and `manifest.json`) and says the plan was written for the earlier one. Editing the commands replaces only the command checks; a command left unchanged keeps its `timeoutSeconds` and `label`, and the other checks stay as the server proposed them. Every run has a type; there is no "none". Before Approve is enabled, `Deliverable.forLaunch()` trims everything, drops blank lines, and refuses paths and sizes the server would reject.

### The deliverable in the result

`GET /v1/swarms/:runId/result` adds these fields:

- `deliverable`: the run's deliverable as the server normalized it, or `null`.
- `checks`: `null`, or `{"checkedAt", "attempt", "passed", "failed", "skipped", "results": [{"kind", "label", "path"?, "command"?, "status": "passed" | "failed" | "skipped", "detail"?}], "ranAtFinish"}`. `ranAtFinish: false` means the run ended some other way and the server worked out the file checks afterwards, skipping the command checks.
- `miniApp`: `true` when the result can be downloaded as a mini app, which needs a page that passes the mini app rules.
- `report`: the lead's report to the owner in full (cut at 8000 characters, and then it says so), only for a completed run; otherwise `null`.

Once the server marks the result `ended`, an ended run's card shows a **Handover** (`ui/swarm/SwarmHandover.kt`): the result's `report` in full ("The team left no report." without one; a server that sends no report gets its `summary` labelled as a preview), a **Next step** worked out by the app from the result, **Done meant** from `acceptance`, marked not tested (under the report, in the same short scrolling region), the failed mini app rules under the next step, and **Checked**, the counts by kind ("2 files exist · page follows mini app rules · nothing was run"). Until the final result arrives the card says it is being fetched, or offers Retry. Tapping the Checked line lists each check with Passed, Failed or Skipped, and a failed check's `detail` in a few monospace lines ("Worked out after the run ended" under it when `ranAtFinish` is false).

When the run has ended and `miniApp` is true, the card offers **Add to mini apps**. It downloads `GET /v1/swarms/:runId/result/miniapp` (an `application/zip` `.miniapp`: `manifest.json`, `index.html` and maybe a few more files; `404 {"error": "not_a_miniapp"}` otherwise; same secret header as the other result calls, no key), installs it with `MiniAppRepository.inspectImport` and `installImport` (saved with network off, like any import), and opens it. The view model remembers which result version it installed, so a second tap says **Open mini app** and opens the same app instead of installing a copy.

## Initial assignments and sandbox access

A proposal can return `shellAvailable` and each local agent can return `initialTask` and `enableShell`. Android shows the sandbox option when the server reports the broker is configured. The approved launch sends the task for each peer and the sandbox grant for selected agents. The server queues assigned peers at launch and gives only approved local agents the sandbox tools. Older clients and servers can omit these fields.

The sandbox is a persistent per-run and per-agent workspace on the configured VPS. Python and npm package installs use the dedicated package tools. When the prompt specifies a team size, the lead counts as one local agent. The hosted workers are attached helpers.

## Skills and the single shell agent

A skill is a short block of instructions the server adds to an agent's prompt for one part of its role (Python, code review, embedded C++ …). The server keeps the list; the app only shows names and summaries and sends ids.

- `GET /v1/catalog` and every proposal carry `skills: [{"id", "name", "summary", "auto"?}]`. `auto: true` marks the built-in `shell` skill: nobody assigns it, it goes by itself to the agent with `enableShell`. A catalog agent may carry `skills: ["id", ...]`, its defaults.
- Each proposed agent carries `skills: ["id", ...]`: a library agent's defaults plus the planner's picks.
- The launch sends each agent's `skills` as the owner left them (at most 6, never `shell`), replacing the agent's skills. It sends them only when the proposal had a skill list, so a server from before skills gets none. An agent with no list at all (one the owner added and gave none) sends none: a library agent then keeps its defaults and a new agent gets none. An unknown id fails with 400 `agents.N.skills.M: unknown skill`.
- Only one agent per run may have `enableShell`; a second one fails with 400 `agents.N.enableShell: only one agent can use the shell`. The proposal never turns it on for more than one, and if one does, the app keeps only the first.

In the review, each agent shows its skills as small chips under its description. Tapping a chip (or its ×) removes it; **Add skill** lists the server's other skills with their summaries, leaving out `auto` ones and those the agent has, and disappears at 6. The shell agent also shows a **Sandbox shell** chip marked *auto* with a lock: it can't be removed there, because it follows the shell. Turning the shell on for one agent, from its menu or its editor, turns it off for every other agent (the editor says which one loses it). The by-hand team builder follows the same one-shell rule and sends no skills, so its library agents keep their defaults.

A launch refused for one agent names it in the notice, e.g. "this server has no skill "rust" for UX Writer; remove it" or "only one agent can use the sandbox shell; turn it off for Coder" (`launchRefusal` in `SwarmModels.kt`). Tests: `SwarmPlanReviewTest.kt` (decoding, the launch body, the six-skill limit, the shell rule, the refusals), `SwarmTeamDraftTest.kt` and `SwarmPlanReviewFlowTest.kt` (the chips and the shell switch).
