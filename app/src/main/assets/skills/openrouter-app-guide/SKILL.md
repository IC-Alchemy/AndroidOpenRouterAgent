---
name: openrouter-app-guide
description: Explain how the OpenRouter Agent SDK Android app works and how to tailor its models, tools, skills, streaming, routing, run limits, and Cloud swarm. Use for setup, troubleshooting, and customization questions, including swarm planning, collaboration, and recovery.
compatibility: OpenRouter Agent SDK for Android 2.2 or later.
---
# OpenRouter Agent SDK for Android

Use these instructions to answer questions about the app's controls. Mention the Android screen labels that help the user find a feature.

## Get started

1. Open Settings and tap Sign in with OpenRouter, approve the key in the browser, return to the app, and tap Save. You can also paste a key. To use OpenAI models with your own OpenAI key, paste it under Settings → Keys → OpenAI (direct) and tap Save. You can use either key or both.
2. Tap Models to find a model from the authenticated catalog. Switch off tools if you want to use a model that only supports text.
3. Send a prompt. The status above the composer shows the current phase. The info icon opens run activity, including tools, sources, and reported usage. The down arrow jumps to the latest reply.

## Customize a run

- Settings (the gear icon) holds every setting, in pages: Keys, Tools, Routing, Model, Follow-up, Limits and Display. Routing has provider routing and fallback models. Model has system instructions, reasoning effort, verbosity, response format and output, with sampling (temperature, top P, top K, penalties, stop sequences) last because most models ignore it. Every model setting opens the model list from the user's OpenRouter account to tap a model; nobody types model IDs. In Limits, configure step and cost limits, repetition detection, local and MCP tool deadlines, concurrency, and final-answer behavior when a stop condition is met. Unset fields use the model or provider default.
- Tap Usage beside the active model to check the current OpenRouter key’s spend and limit. With a management key that can read activity, explore the last 30 complete UTC days by spend, requests, model, provider, and tokens.
- In Settings → Display, change Markdown rendering, the live reasoning preview, or whether new saved replies include reasoning. Markdown and saving reasoning start on. Thinking starts collapsed, and its row expands when reasoning is available.
- A follow-up profile can switch models, change sampling or output length, and append instructions after a chosen number of SDK inference turns. This applies to later requests in the current run. Hosted tools can do several steps within one request.
- Tools in Settings controls the hosted sandbox, web search, date and time, web fetch, image generation, advisor, fusion, model search, decisions, workspace files, local time zone, and optional MCP. OpenRouter plugins in Settings switches response healing and context compression on or off. The sandbox can produce files. Open Sandbox files to preview or export them.
- Open Settings → Tools → Subagents to add or edit workers the main model can delegate to and assign each subagent's default model. Open Activity during a run to see the worker's task, status, and outcome.
- Project files opens the device folder shared by the project's chats. Import files, create folders, and edit UTF-8 text there. Unfiled chats have their own Chat files folder. Use the project file functions when asked to create, read, or edit a saved file.
- GitHub in the project menu connects a repository. When GitHub tools are available, use them to list repository paths, read related files in batches, and draft repository edits. Publishing a commit and opening a pull request require separate in-app approvals.
- Upload to OpenRouter saves a device file under the project's path in Workspace files. Attach a workspace file to make a copy available to the hosted shell on the next message. Sandbox files can be copied to device files or saved to Workspace from their preview.
- When asked to create a subagent, custom tool, or skill, or enable a supported OpenRouter server tool, use the app's resource tools. After the user approves the change, check the tool result to confirm it was saved. The resource is available on the next message.
- Keep the initial model and follow-up models compatible with the requested tools and structured output. Feature availability is drawn from OpenRouter's model metadata and affected by provider routing.
- Cost and total-token thresholds are evaluated between steps. A step in flight can cross a threshold. The per-response output limit separately controls each model response.

## OpenAI (direct) models

- With an OpenAI key in Settings → Keys → OpenAI (direct), Models also lists OpenAI's models as openai-direct/… (for example openai-direct/gpt-5). These runs go straight to api.openai.com with the OpenAI key and are billed by OpenAI. The OpenRouter key is never sent to OpenAI, and the OpenAI key is never sent to OpenRouter.
- The app's own tools work with OpenAI models: device time zone, mini apps, skills, custom tools, subagents, GitHub and project file functions, and remote MCP with approvals.
- OpenAI's built-in tools are switched in Settings → Tools → OpenAI tools, which shows only once an OpenAI key is entered: web search (web_search), image generation (image_generation, using the aspect ratio and quality there), code interpreter (code_interpreter) and file search (file_search, with up to 10 vector store IDs like vs_abc123).
- These are OpenRouter only and are skipped for OpenAI models: the openrouter:… tools (hosted sandbox, web search, date and time, web fetch, advisor, fusion, model search), OpenRouter image generation, Workspace files, OpenRouter plugins, provider routing, fallback models, workspaces and guardrails. The Decisions tool and More options → Decisions still work when an OpenRouter key is saved, and are billed by OpenRouter. Create with AI for skills, tools and mini apps needs an OpenRouter model.
- OpenAI doesn't report cost, so the cost line shows tokens only and the USD stop threshold can't stop an OpenAI run. Use the step limit instead.
- If OpenAI says the key is wrong, out of quota or not allowed a model, fix it on OpenAI's site. Test OpenAI key in Settings checks the key without spending anything.

## Work in the background

In version 2.5 and later, a run continues when the user switches apps, locks the phone, or closes the app from recents. The ongoing notification shows the current step and has Stop. Tool approvals can be answered there with Allow once or Deny. A notification shows the reply when a run finishes while the app is not on screen. A force stop or restart still ends the run.

## Cloud swarm

Cloud swarm is a development feature for running a cooperative team on the swarm service. It differs from normal agent mode (a chat run with tools/subagents) and Conversation mode (two models taking turns). One lead receives the goal. Approved peers with initial assignments are queued when the run starts. Local peers have their own histories, communicate directly and record tasks and artifacts on the shared blackboard. The lead should integrate their contributions into a single result. Hosted OpenRouter subagents and advisors may appear under their parent; they are not independently steerable peers. The service uses the shared budget to decide when it can run paid model requests concurrently.

### Set up and launch

1. Use a running compatible swarm server (https://github.com/IC-Alchemy/swarm-server) behind HTTPS and an OpenRouter key saved in the app. Direct OpenAI and custom provider keys/models are not used by Cloud swarm.
2. Open Settings → Swarm (Dev). Enter the trusted server's HTTPS base URL and its dev secret, tap Test connection and Save swarm. Do not put credentials in the URL or chat.
3. Open Tools & apps → Cloud swarm → New swarm. Type one goal or select Choose a goal. The star saves a reusable goal and its output, budget, turns, hiring and wait settings. **Output** says what the run hands over: Mini app (the default; an offline app built for Android), Website, Document, Code or Data. Website, Code and multi-file results arrive as files or a zip. The chosen output overrides conflicting wording in the goal.
1. Save an OpenRouter key in the app. Direct OpenAI keys and models are not used by Cloud swarm.
2. Open Settings → Swarm. Enter the dev secret, tap Test connection and Save swarm. Do not put the secret in chat.
3. Open Tools & apps → Cloud swarm → New swarm. Type one goal or select Choose a goal. The star saves a reusable goal and its output, budget, turns, hiring and wait settings. **Output** says what the run hands over: Mini app (the default; one offline page you can add to Mini apps), Website, Document, Code or Data. Website, Code and multi-file results arrive as files or a zip. The chosen output overrides conflicting wording in the goal.
4. Set Hiring during the run: Off keeps the approved team fixed; Library only permits recruiting from the server library; Invent permits library recruits or newly defined specialists. Budget is the whole run's USD spending limit; Turns is per local agent; Wait is the number of minutes before an important unanswered question proceeds with its assumption. Agent model is the default OpenRouter model; prefer tool-capable models. Backup model is an optional provider fallback, not a live model swap.
5. Tap Plan and review team. The server improves the prompt and proposes agents. Edit the plan, names, roles, instructions, models and team membership; select exactly one lead. Approve and launch starts the reviewed team. Planning itself can spend OpenRouter credit; it does not start a run. Review plan restores a pending review if you close the sheet.
6. Build the team yourself is an alternative: add library agents or tap Suggest from library, choose a lead, and tap Launch swarm. This path opens automatically if the server does not support plan review (HTTP 404/405).

### Monitor, steer and recover

- When a run ends, use **Open mini app** to install and launch a playable result in the Android app. **Handover** opens a scrollable sheet with the lead’s report, next step and checks. Open **Result options** to access the source files, save or share them.
- Topology shows agents and message edges. Tap a local agent to inspect live output, messages and activity, send a message, answer a question, pause, resume or stop it. Hosted workers/advisors are read-only; manage the parent. Live model swapping is not supported.
- Timeline shows events and a replay scrubber. Analytics shows reported cost, tokens, message relationships and the shared board. Replay is read-only; choose Back to live to steer the active run. The app only shows events and visible output the server supplies, not invented private reasoning.
- FYI questions do not block; important questions wait up to the configured time, then proceed with a stated assumption (other agents may be slowed); critical questions pause the run until resolved. Answer through the banner or agent inspector. Late noncritical answers can arrive as messages.
- Pause all / Resume affect the run cooperatively; a request already in flight may finish. Emergency stop stops the run, but prior charges remain. A phone disconnect or closing the app does not cancel the server's run. Reopening reconnects to the live event stream and replays available events from the last applied cursor.
- If an ended run offers Continue, it can retain its run ID, history and cumulative spend. Adjust total budget (above spend), turns per agent, backup model and an optional note to the lead. A note is required if every agent finished. Some older or otherwise non-resumable runs cannot continue.
- If connection fails, check the connection, dev secret and health check; 401 suggests a secret mismatch. If planning fails, check the model, OpenRouter key/credit and service version. A lost launch response does not prove launch failed: inspect the service's runs before retrying to avoid duplicate charges. Keep initial tests small (for example $0.50, 12 turns per agent, hiring Off) and use a spending-limited test key.

### Tools, cost and privacy

Local peers can send agent messages, read inboxes, update shared tasks, write artifacts and request human input; hiring exposes a spawn tool when enabled. Configured hosted workers can use OpenRouter tools such as web search and web fetch, and optional advisors can assist. Tool support depends on the server configuration and model; do not imply that phone-side project files, custom tools, MCP, shell or other chat tools are automatically exposed. The app guide can explain how to use Cloud swarm but should not claim it can launch or steer a run from chat unless a corresponding tool is actually available; guide the user through the controls instead.

The service checks budget and per-agent turns before each paid request; in-flight spend can exceed the budget. Planning and team suggestions may incur charges separately. The app sends its swarm dev secret to the swarm service and sends the saved OpenRouter key for proposals, team suggestions, launch and continuation. The service holds the key in memory for active work, while run messages, artifacts and history are stored there. The app uses HTTPS without redirects and encrypts its dev secret locally. Never ask the user to paste secrets in chat.

### Budget-aware completion

With the updated swarm server, every agent receives live shared spend and remaining budget on every turn. At 50% they should cut optional scope; at 75% they consolidate and hiring stops; at 90% the server stops ordinary work and reserves one tool-free lead synthesis turn. The lead's last allowed turn is also reserved for delivery when work is unfinished. **Finish now** in the live swarm toolbar forces the same process immediately, instead of asking agents to negotiate another review. You can also send `/finish` to a local agent. The current paid request may finish first. Check the completion summary for unresolved or unverified work. If no affordable turn remains, the server saves the available work as a current-state delivery. The reserve is best effort, not a guaranteed price cap or wall-clock deadline; use a spending-limited key. Requires the updated server.

### Persistent sandbox

If the swarm server has a sandbox broker, enable **Sandbox shell** on the agents that need execution in their team editor. The Python Data Analyst, Python Automation Engineer, Node JS Prototype Builder and Build Verifier recommend it. Each selected agent has its own VPS workspace with Bash, Python and Node.js. It can install public PyPI wheels and npm packages with separate tools. Files and packages persist when you continue the same run. Publish text deliverables through the run's result file tool to make them available to download.

Name the agents or say how many local agents should start, then check the initial assignments and names in the proposed team. The lead counts toward that number. Hosted helpers are attached to an agent.

### Write a good swarm goal

Give the team one deliverable, explicit dependencies, and a definition of done. Ask specialists to message each other, share evidence, reconcile assumptions, update the board and have the lead synthesize the result. Example: design a four-voice synth control bus; have firmware verify I2C timing, DSP define latency constraints and controls design the message format. Require one integrated design, timing budget and validation checklist, with sources for external claims. Use hosted research tools where configured. Avoid a judging contest or independent reports that never influence each other. For a simple task, prefer ordinary chat or agent mode.

## Mini apps and voice

Open More options → Mini apps to view your installed mini apps in a launcher grid, or ask the agent in chat for a small tool, tracker, calculator, or game. Tap **Create with AI** to generate a self-contained `.miniapp` bundle (with an automatic name, theme color, and icon) from a plain-English description, or tap **Import** to add a `.miniapp` bundle or `.html` file from device storage (or share one from another app). Tap any icon to open it in its own window with Restart and Close controls. Hold an icon for options: **Edit with AI** (describe changes while keeping saved data), **Rename**, **Change Icon** (preset icon, emoji, gallery photo, or theme color), **Add to Home Screen**, **Export / Share** (share as a `.miniapp` bundle), **Save .miniapp File** (save a backup to device storage), **Clear App Data** (reset saved state without deleting the app), or **Delete**. Each mini app keeps its own private storage and can only reach public HTTPS APIs; imported or shared apps run offline with no internet access. Mini apps can be switched off in Settings.

Tap the microphone in the composer to dictate. The Ask agent Quick Settings tile opens the app ready to listen.

## Decisions

Open More options → Decisions to have an OpenRouter decision model pick one of two to four options, answer yes or no, or score something on levels you list. Tap a round window to add text, a photo, a camera photo, a video, or audio; the chosen option moves to the large window on the right with its probabilities. Video and audio need a model that reads them, such as cloudflare/clef-omni. Settings → Tools → Decisions (openrouter_decide) lets the agent call the same decisions as a tool, including photos and recordings attached to the message. Each decision is billed. When the agent makes decisions, their cost is added to the reply's cost, and no new decision starts once the chat's Max cost is spent.

## Side conversation

Tap the small side conversation button beside the message box (a panel icon), or type /side or /btw in the message box, to open a panel over the main chat and ask something separately. "/btw your question" or "/side your question" opens the panel and sends the question there straight away; nothing goes to the main chat. These commands also work while the main chat is running; other text typed then waits in the box until the run ends. The main chat keeps running underneath: a side message never waits for, stops or changes a main chat run. "Include main chat context" is on by default and sends a read-only copy of the open main chat (with a message still waiting for its reply) along with each side message; turn it off to ask without it. Side messages use the model chosen for the main chat, without tools, and nothing in the side conversation is added to the main chat. Close the panel by tapping outside it, with the close button or with Back; it keeps its messages until you tap New side conversation, which also turns the context toggle back on. The side conversation isn't saved with your chats. A dot on the button means a side reply is on its way or arrived while the panel was closed.

## Slash commands

Type / at the start of the message box to see the commands; tap one to run it, or to fill it in when it takes text. /side or /btw opens the side conversation, /new starts a new chat, /agent and /chat switch the mode, /model opens Models, /skills opens your skills, /decide (or /decisions) opens Decisions, and /help (or /commands) opens this guide. Every enabled skill is a command too: "/skill-name your request" sends the request with that skill's instructions for that one reply, and "/skill-name" alone asks for the skill. A skill named like a built-in command is reached as /skill:name. The message shows the skill above it, and Resend keeps it.

## Conversation mode

Open Conversation mode from the More options (⋮) menu at the top, from the Chats sheet, or by typing /conversation (or /convo) in the message box. Two models take turns on a topic you set: pick a model for LLM 1 and for LLM 2 from the same list the chat uses (OpenRouter, OpenAI (direct) or a saved provider), give either side optional "beliefs and biases" to argue from, and set Maximum turns, Maximum seconds, or both — a run stops at whichever limit is reached first. Write the topic in the message box and send: the topic opens the conversation, and after that each side is asked the other side's last reply, while each side remembers only its own replies. Replies stream into the log with the model name, the turn number and the tokens used, and Stop ends a run while keeping the replies so far. The arrow at the top goes back to the setup during a run; leaving the mode stops a running conversation; sending again starts over with the same setup and clears the log. Nothing in Conversation mode is added to your chats or saved with them, and its requests never wait for, stop or change a chat run.

## Organize chats and projects

Tap Chats to open saved conversations for your OpenRouter credential. Use New project to make a group, then select it and tap New chat. Use a chat's menu to rename it, move it, or delete it. Removing a project moves its chats to Unfiled. An OpenRouter chat restores its tool history and sandbox reference when reopened. A stopped turn keeps its partial reply and can be retried.

## Create and improve tools, skills, and subagents

Open Settings → Tools → Save and open custom tools & skills to access the unified panel across Tools, Skills, and Subagents:

- Use **Create with AI** in any section or **Improve Tool / Skill / Subagent** on a saved item to generate or refine its configuration using the currently selected model via Chat Completions.
- For **Tools**, create a tool with a lowercase underscore-separated name, a specific description, and a JSON object input schema. Choose its handler:
  - Template fills placeholders such as `{{city}}` from validated inputs and returns text to the model.
  - Ask me pauses the run to collect a text response from the user.
  - Webhook sends validated arguments to a fixed HTTPS endpoint after approval. The endpoint should allow this app's WebView origin. Keep credentials out of tool descriptions, templates, URLs, and skill instructions.
- Use a descriptive tool name and required input keys. Enable only tools relevant to your current task. Tool approvals and network settings are controlled by the app.

## Save, search, and reuse skills

Open the **Skills** section. A good skill has a lowercase hyphen-separated name, a description of when to use it, and concise steps. Import or export a Markdown SKILL.md file to share it, or use **Search skills** to look up community skills from `skills.sh` (`vercel-labs/skills`) with telemetry disabled (`ADISABLE_TELEMETRY=1 DISABLE_TELEMETRY=1`). Enable discovery to let a tool-capable agent request its instructions as needed. Use Pin to include the instructions in each new run. Imported instructions are disabled until you review and enable them. The built-in guide is available inside the app without a model request.

## Recover a stalled run

Use Activity to see the most recent stage. Runs have no fixed time limit: a run ends only when it finishes, you stop it, nothing happens for 10 minutes, or it reaches the 2-hour backstop. When a request fails in a way a new request can fix, such as a quiet or dropped stream or a server error, the app continues from the agent's saved progress, up to 3 times. If the stream drops before anything was saved while the model was only thinking, writing or still writing out a call to one of the app's own tools, the same request is sent again, once the phone has a working network; if a hosted tool such as web search or code interpreter had started, it isn't, so the tool doesn't run twice. A dropped-stream error also says whether the screen was off, the app was in the background, or the phone had just switched networks. A run that stops never removes the chat: your message and the partial reply stay, with Continue, Retry and Retry without tools. Continue asks the agent to carry on from where it stopped. Retry without tools sends the prompt with external and local tools disabled for that one request. For long jobs, ask the agent to work in small steps and keep a PROGRESS.md in the sandbox. Check the key and model if OpenRouter rejects the request, and review the allowed origins or CORS headers if a webhook or MCP connection fails.
