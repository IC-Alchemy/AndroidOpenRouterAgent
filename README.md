# OpenRouter Agent Studio for Android

An Android app that runs OpenRouter's official TypeScript Agent SDK on the phone. The SDK lives in a bundled, isolated WebView, and requests go straight from the phone to the selected provider. Kotlin handles the UI, model discovery, key storage and file downloads.

## Get started

1. Install `app/APK/app-debug.apk` on Android 8.0 or later with a current Android System WebView. It upgrades Studio 2.3 in place and imports its saved chats.
2. Open **Settings** and tap **Sign in with OpenRouter**, or paste an [API key](https://openrouter.ai/settings/keys). The model list comes from the models your key is allowed to use.
3. Try: "Use the sandbox to save the Python version to outputs/version.txt." Then open **Sandbox files** to see the result.

## What it does

- **Agent or chat mode** per conversation. Agent mode can use a hosted shell, web search, files, MCP, subagents and your own tools over several steps. Chat mode sends no tools, so replies start sooner and cost less.
- **Runs keep going in the background**, with a notification for progress, approvals and replies.
- **Mini apps:** ask for a small tool and the agent builds a single offline HTML file you can open, share or pin to the home screen.
- **Files and projects:** per-project folders, the OpenRouter Files API, a hosted sandbox per project, and an optional GitHub repo the agent can read and commit to.
- **Saved prompts** for Text, Image and Video: tap the bookmark under the message box to save what you typed under one of the three tabs, search them, and tap one to put it back in the box. Each can be edited, deleted (with Undo) or added to the end of the message. They stay on the phone.
- **Photos, PDFs, audio and voice input**, plus image generation and OpenRouter's decision models.
- **Conversation mode:** set a topic and two models take turns discussing it, each with its own beliefs and each with its own memory of the exchange. See the [user guide](docs/USER_GUIDE.md#conversation-mode).
- **OpenAI models** with your own OpenAI key, billed by OpenAI. Each key only goes to its own host.
- **Cloud swarm:** a team of agents works on one goal on your own swarm server while the phone watches live. See [Cloud swarm](#cloud-swarm).

Add an OpenAI-compatible provider under **Settings → Keys → Custom providers**. Choose the OpenUncensored or UncensoredLLM preset, or enter an HTTPS base URL and API key. After you save, its chat models appear in **Models** with prices where available. See the [custom provider guide](docs/USER_GUIDE.md#use-custom-providers).

The [user guide](docs/USER_GUIDE.md) covers every feature, plus streaming, recovery and provider routing.

## Cloud swarm

A swarm is several agents working together on one goal: a lead that hands out work, peers that message each other and share a task board, and optional hosted subagents and advisors. The agents run on a swarm server you host, not on the phone, so a run keeps going when the app is closed. The app starts runs, shows them live and lets you step in.

The server's code is in [IC-Alchemy/swarm-server](https://github.com/IC-Alchemy/swarm-server). This repository is only the Android client.

### Connect the app to your server

1. Run the swarm server on a machine you control, behind HTTPS.
2. In the app, open **Settings → Swarm (Dev)**. Enter the server's base URL and its dev secret, tap **Test connection**, then **Save swarm**.
3. Open **Tools & apps → Cloud swarm** and tap **New swarm**.

The app only accepts an HTTPS URL with no user name, password or query in it, and never follows redirects. The dev secret is encrypted with Android Keystore like your other keys.

### Start a run

Type what you want done, or pick a saved goal. Set the run settings (hiring during the run, budget in US dollars, turn limit, how long a question waits, the agent model and a backup model). Then tap **Plan and review team**:

1. The server rewrites your request as a clearer plan and proposes a team: agents it already has that fit, plus new agents it makes for this job.
2. The app shows the plan and the team together, once. Edit the plan, add or remove agents, change an agent's role, instructions or model, or choose which agent leads.
3. Tap **Approve and launch**. The run uses exactly what you approved. Nothing runs before that.

While the request is out the button reads **Planning…**, and it only does while the request is really in flight. If planning fails, the sheet says what failed and nothing is launched. A pending plan is kept until a run starts, so closing the sheet doesn't lose it; **Review plan** brings it back.

**Build the team yourself** skips the plan: add agents from the server's library, or ask for a suggestion (**Suggest from library**), then **Launch swarm** starts exactly that team. It opens by itself when the server answers 404 or 405 to plan review, because that server can't review plans yet.

### What makes a swarm different from chat

The lead is the entry point for the goal. Other local agents wake up when assigned work or messaged, keep their own conversation histories and can ask peers for replies. They can update shared tasks and publish artifacts to the blackboard. The lead can combine the results into one deliverable; this is not Conversation mode (two models taking turns), or a single chat with delegated subagents.

The swarm server runs the collaboration loop using the OpenRouter Responses API. Local peers have swarm tools for sending messages (`send_agent_message`), reading inboxes, updating tasks, writing artifacts and requesting human input. Configured OpenRouter-hosted subagents can use tools such as web search and web fetch; advisors can also be attached. Availability depends on the server's agent configuration and the selected model. These hosted nodes are visible under their parent but cannot be controlled independently. Phone-side chat tools, custom webhooks, project files and MCP settings are not automatically inherited by the swarm. The current server schedules one paid model request at a time per run; collaboration does not promise parallel inference or faster wall-clock completion.

### Choose run settings

| Setting | What it controls |
| --- | --- |
| Hiring: Off | Keep the approved local team fixed. |
| Hiring: Library only | Allow agents to recruit additional local specialists from the server library. |
| Hiring: Invent | Allow library recruitment and newly defined local specialists. |
| Budget | Total run spending limit in USD, checked by the server before each request. An in-flight request can take spending past it. Planning and team suggestions can incur separate charges before launch. |
| Turns | Maximum model turns per local agent, not a single shared turn count. |
| Wait | Minutes an important human question can hold its asker before proceeding with an assumption. |
| Agent model | Default OpenRouter model for agents without an individual selection. Choose models that support tool calling. |
| Backup model | Optional OpenRouter fallback for provider failures; clear it to disable. This is not a live model swap. |

Save a useful goal with the star beside the launcher goal controls and reuse it through **Choose a goal**. Saved goals include the goal text, budget, turn limit, hiring mode and question wait; review model selections separately.

### When to use a swarm

Use a swarm for work with distinct specialties and meaningful handoffs: research that informs a design, implementation planning that depends on technical constraints, or a report assembled from several sources. For one straightforward question, regular chat or agent mode usually costs less and is simpler.

Try this cooperative test goal:

> Design a four-voice synthesizer control system that updates an RP2350 audio hub from I2C control satellites. Assign a firmware specialist to verify bus timing, a DSP specialist to set latency constraints and a controls specialist to propose the message format. Have them exchange findings directly, reconcile conflicting assumptions, and update the shared task board. The lead should produce one integrated design, timing budget and validation checklist, with sources for external claims. Use hosted research tools where configured. Do not run a contest or produce unrelated reports.

For a small smoke test, start with hiring Off, a low-cost tool-capable model, $0.50 and 12 turns per agent; larger goals may need more. Review the team before approving. Inspect the timeline for actual peer messages and task updates, then check that the final deliverable incorporates the handoffs rather than just listing separate opinions.

### While it runs

- **Topology** draws the agents and the messages between them. Tap an agent to see its live output and messages, answer its questions, message it, or pause, resume or stop it.
- **Timeline** lists every event, and the scrubber replays the run up to any point.
- **Analytics** shows cost and tokens per agent, who messaged whom, and the shared task board.
- **Pause all**, **Resume** and **Emergency stop** act on the whole run.

### Questions, continuation and recovery

Agents can ask the owner questions. FYI questions do not block work; important questions wait up to the configured time before the asker proceeds with its stated assumption (other agents can continue, possibly more slowly); critical questions pause the swarm until resolved. Answer from the question banner or the agent inspector. Late answers to noncritical questions may be delivered as inbox messages.

Use **Back to live** after replaying the timeline to regain live controls. Pausing is cooperative and may let a request already in flight finish; stopping does not refund prior spending. If a finished or interrupted run offers **Continue**, it can resume under the same run ID with saved history and cumulative spend. Set a total budget above what has already been spent, adjust turns per agent or the backup model if needed, and optionally leave a note to the lead (required when all agents finished). Not every ended run is resumable.

If the connection drops, the app reconnects to the event stream from its last applied event. A missing stream does not mean the server has stopped. If a launch response is lost, inspect server runs before trying again; duplicate launches can cost money. If connection testing fails, check the HTTPS certificate, base URL, dev secret and server health. A 401 suggests a secret mismatch; 404/405 on plan review opens the by-hand team builder. For provider errors, check the OpenRouter key, credit, selected model and tool support. Use a spending-limited test key and verify the actual deployed server with the [device smoke test](docs/cloud-swarm-dev.md#verification).

### Budget-aware completion

With the updated swarm server, every agent receives live shared spend and remaining budget on every turn. At 50% they should cut optional scope; at 75% they consolidate and hiring stops; at 90% the server stops ordinary work and reserves one tool-free lead synthesis turn. The lead's last allowed turn is also reserved for delivery when work is unfinished. **Finish now** in the live swarm toolbar forces the same process immediately, instead of asking agents to negotiate another review. You can also send `/finish` to a local agent. The current paid request may finish first. Check the completion summary for unresolved or unverified work. If no affordable turn remains, the server saves the available work as a current-state delivery. The reserve is best effort, not a guaranteed price cap or wall-clock deadline; use a spending-limited key. Requires the updated server.

### How the app talks to the server

| Call | Purpose |
| --- | --- |
| `GET /health` | Connection test: status and number of active runs |
| `POST /v1/swarms/proposals` | Improve the prompt and propose a team (plan review) |
| `GET /v1/catalog` | The server's agent library, for building a team by hand |
| `POST /v1/swarms/plan` | Suggest a team from the library (the by-hand path) |
| `POST /v1/swarms` | Start a run with a goal, limits and agents |
| `POST /v1/swarms/{id}/continue` | Continue an ended run, optionally with a higher budget or a note |
| `GET /v1/swarms/{id}/snapshot` | Current state of a run |
| `GET /v1/swarms/{id}/stream?afterEventId=N` | Live events (server-sent events), resumed from the last one the app applied |
| `POST /v1/swarms/{id}/interject` | Messages, answers, pause, resume and stop for one agent or all |
| `POST /v1/swarms/{id}/stop` | Stop the run |

The Android client sends `X-Swarm-Dev-Secret` on every swarm call, including its health check. Your OpenRouter key goes to your swarm server only for plan review, library team suggestions, launch and continuation. Planning can spend credit even without launching. The standalone development server is intended for one trusted owner, not a multi-tenant service; it holds the OpenRouter key in memory for active work, while run history, messages and artifacts are stored on the server. Use HTTPS, a trusted server, a private dev secret and a spending-limited key. The server, not the app, must enforce the budget and turn limit. If a launch gets no answer, check the server's runs before trying again, so you don't pay for the same run twice.

The plan review request and response are in [docs/swarm-plan-review.md](docs/swarm-plan-review.md). Event and control details are in [docs/cloud-swarm-dev.md](docs/cloud-swarm-dev.md).

## Privacy

Chats are stored in SQLite on the phone. Provider keys and the optional MCP token are encrypted with Android Keystore. Shell commands run in OpenRouter's hosted container with network access off by default. OpenRouter's [container retention](https://openrouter.ai/docs/guides/features/containers) applies to sandbox files.

## Build

Needs JDK 17+, Android SDK Platform 37.1 and Build-Tools 36.0.0. In Android Studio, open the repository root and sync with the checked-in Gradle wrapper. For terminal builds, point Gradle at the SDK with `ANDROID_HOME` or `sdk.dir` in `local.properties`.

```sh
./gradlew :app:assembleDebug                      # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest :app:lintDebug   # tests and lint
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

On Windows, `.\gradlew.bat :app:assembleDebug` or `.\scripts\build.ps1`. Pass `-PagentDebugKeystore=/path/to/debug.keystore` to keep app data across upgrades.

The prebuilt SDK bundle `app/src/main/assets/agent/agent.js` is checked in. To rebuild it you need Node.js 22+:

```sh
cd agent-runtime && npm ci && npm run build && npm test
```

To receive **Report response** submissions, set `moderationReportUrl` in your Gradle user properties to a webhook. The guide has an [n8n setup](docs/USER_GUIDE.md#receive-moderation-reports-in-n8n).

## Limits

A phone-side chat run ends if Android kills the app; cloud swarm runs execute on the server and are not cancelled just because the phone disconnects. SDK telemetry isn't available. Images that OpenRouter returns only as links stay as links. For a Play Store release, declare the `dataSync` foreground service type.
