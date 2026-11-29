# OpenRouter Agent SDK for Android

The app embeds OpenRouter’s official TypeScript Agent SDK in a bundled, isolated Android WebView. Agent requests go directly from the phone to OpenRouter. Kotlin handles Android UI, model discovery, credential storage, and sandbox file downloads.

## Run the app

1. Install the signed debug APK on Android 8.0 or later with a current Android System WebView. This build appears as OpenRouter Agent Studio and upgrades Studio 2.3 and imports its locally saved conversations. Enter your API key in Studio to connect it.
2. Open **Settings** and tap **Sign in with OpenRouter**. Approve the key on the OpenRouter page, return to the app, and tap **Save**. You can also paste an [OpenRouter API key](https://openrouter.ai/settings/keys) instead. The app loads the key’s allowed text models from `GET /api/v1/models/user`. Tap **Models** to search or refresh the list. When tools are enabled, the picker shows models that advertise tool calling.
3. Try “Use the sandbox to save the Python version to outputs/version.txt.” Follow the live response and tool activity. Open **Sandbox files** to preview and export the result.

SQLite stores saved chats on the phone, including OpenRouter agent state and tool results for follow-up turns. Android Keystore protects provider keys and the optional MCP token. Shell commands run in OpenRouter’s hosted container. Shell egress is off by default, and changing the allowlist starts a fresh container. OpenRouter’s [container retention](https://openrouter.ai/docs/guides/features/containers) applies to sandbox files.

## Sign in with OpenRouter

**Sign in with OpenRouter** uses OpenRouter's [OAuth PKCE flow](https://openrouter.ai/docs/guides/overview/auth/oauth). The app opens the OpenRouter authorization page in your browser. After you approve, the browser returns to a one-time listener on `127.0.0.1`, which closes after one sign-in or 10 minutes. The app checks the random `state`, exchanges the code with its PKCE verifier, and fills in the new key. Tap **Return to the app** on the success page, then **Save**. The key is stored with Android Keystore like a pasted key. Manage or revoke it in your OpenRouter key settings.

## Use OpenAI models with your own key

Settings → Keys → **OpenAI (direct)** takes an OpenAI API key (stored encrypted with the Android Keystore,
like the OpenRouter key). Its models appear in Models as `openai-direct/…` and run against
`https://api.openai.com/v1/responses` with that key, billed by OpenAI. Each key only ever goes to its own host.

- The app's function tools (time zone, mini apps, skills, custom tools, subagents, GitHub, project
  files, remote MCP) work the same with OpenAI.
- OpenAI's hosted tools can be switched on there: `web_search`, `image_generation`, `code_interpreter`
  and `file_search` (vector store IDs).
- OpenRouter-only features (`openrouter:*` server tools, routing, fallbacks, plugins, workspaces,
  Workspace files) are marked in the UI and skipped on OpenAI runs. The Decisions tool still
  works on OpenAI runs when an OpenRouter key is saved.
- OpenAI returns no cost, so cost-based stop thresholds don't apply.

See [docs/OPENAI_VS_OPENROUTER_TOOLS.md](docs/OPENAI_VS_OPENROUTER_TOOLS.md) for how the two tool sets differ.

## Background runs

A run keeps going when you switch apps, lock the phone, or close the app from recents. While a run is active, a foreground service keeps the app from being frozen. The ongoing notification shows the current step and has a **Stop** button. When a tool needs approval, the notification offers **Allow once** and **Deny**. Questions from the agent open the app. When a run finishes while the app is not on screen, a notification shows the start of the reply, with a **Reply** box for a follow-up in the same chat. A reply is sent only when it would go exactly as if you typed it: the chat is still open, nothing is running and the app's message box is empty. Otherwise the notification says why, and you finish in the app. The app asks for notification permission when your first run starts.

A run still ends if Android stops the app, for example after a force stop or a restart. Its partial reply is not kept in that case. For a Google Play release, declare the `dataSync` foreground service type in Play Console.

## Chat and agent mode

The switch above the message field picks how each chat works. **Agent** is the default: the model can use the tools you turned on in Settings, such as the hosted shell, web search, files, mini apps, MCP and custom tools, over several steps. **Chat** sends messages without tools. Replies start sooner and cost less, because tool definitions are not sent with every message, and models without tool calling work too. Reasoning and streaming work the same in both modes. The mode is saved with the chat, a new chat starts in the mode of the chat you were in, and you can switch at any time between messages.

The row under the chat title holds the model picker, the **Files & tools** folder button, **Aa** and **Usage**, so the chat keeps as much of the screen as possible. Web searches and sources stay folded into one line under a reply, such as “5 sources · 1 search”. Tap it to see the searches and the links.

Tap **Aa** beside the **Files & tools** folder to switch between Symbols and Labels. You can also change it in **Settings → Display**. Labels show during the first day. An explicit choice stays saved. In Symbols mode, long-press a control to see its name.

## Mini apps

Ask for a small app, for example “make a habit tracker with a streak counter”. The agent builds one HTML file and saves it with the `mini_app_save` tool. The app checks the file before saving it. It needs a title and a viewport tag, the app's own CSS and JavaScript must be inline, and it may not use frames, form actions or redirects. Problems go back to the model so it can fix them.

To use a library, the agent adds an empty `<script src>` or stylesheet `<link>` with a pinned version on `cdn.jsdelivr.net`, `cdnjs.cloudflare.com` or `unpkg.com`. When the app is saved, the phone downloads the file once, checks its `integrity` hash if one is given, and writes it into the HTML. The app stays one file: it works offline, keeps working when shared, and its code can't change after saving. Scripts from other hosts, single-file libraries over 3 MB and saved apps over 6 MB are refused. ES modules that import other files, and fonts or images that a stylesheet links to, don't load, so the agent picks a single-file build. When the agent reads an app back, each inlined library is shown as its short tag again, and the download is cached for the next save. While an app runs, a Content Security Policy blocks scripts, styles, fonts and frames from anywhere else, including script tags the app adds at runtime.

Open **More options → Mini apps** to open, update, delete or share an app, or add it to your home screen. Each app runs in its own isolated WebView with no access to the agent, your files, the camera, the microphone or your location. It keeps its own data in `localStorage` and can call public HTTPS APIs. To change an app, ask the agent; it reads the app and saves a new version under the same id, so the app's data stays. Apps shared with you, opened from a `.html` file, are saved without internet access and cannot be changed by the agent. Switch the tools off under **Settings → Tools → Mini apps**. They are skipped for models without tool calling.

## Photos and files

Tap the paperclip in the composer to attach photos from your gallery, take a photo, or pick a PDF, MP3, WAV or text file. You can also share text, photos and PDFs to **Ask the agent** from any app; they open in a new chat, ready to send. Photos are shrunk to 1600 pixels on the long edge before sending. Up to 8 files, 8 MB in total, go with one message. Text files are sent as text.

**Models** shows what each model reads and makes (Vision, PDF, Audio, Makes images), its price per million tokens, and a warning when OpenRouter plans to retire it. Photos are off in the composer when the chosen model can't read images. PDFs work with any model: when the model can't read them, OpenRouter's free PDF parser turns them into text. Attachments are kept on the phone with the chat and deleted with it; the saved conversation refers to them instead of copying them.

## Image generation

Turn on **Image generation** in settings to let the agent draw pictures with OpenRouter's `openrouter:image_generation` tool. You can name an image model, or leave it blank for OpenRouter's default, and pick an aspect ratio and quality. Each image is billed by OpenRouter. Pictures appear full width under the reply; tap one to see it full screen, share it or save it to Photos. Models that make images themselves, marked **Makes images** in the picker, are asked for images and text, and their pictures show the same way. Generated images are kept on the phone with the chat, like attachments.

## Decisions

Open **More options → Decisions** to ask one of OpenRouter's decision models a single typed question. Pick **Pick one**, **Yes or no**, or **Score**, then fill the round windows on the left: tap a window to type text, choose a photo, take one with the camera, or pick a video or audio clip. A pick-one decision takes two to four options. Tap **Decide** and the chosen option flies into the large window on the right, with each option's probability around its window and a breakdown with confidence and cost below.

The model menu lists OpenRouter's decision models with what each one reads. Photos are sent as JPEG between 256 and 1,024 pixels. Video and audio go up to 16 MB, and only a few models read them (for example `cloudflare/clef-omni` or `google/gemini-decision-1`); the app says so before sending when the catalog shows a model can't read an input, and explains OpenRouter's 400 reply if a model or provider refuses it.

In Settings, **Decisions (openrouter_decide)** gives the agent a tool for the same decisions. The agent can pass text options, a yes-or-no check, or score levels, and can include the photos and recordings attached to the current message. The decision model field sets the tool's model; it is blank by default, which uses `typesafe/jev-1.13`. Each decision is billed by OpenRouter.

## Side conversation

Tap the small **side conversation** button beside the message box, or type **/side** or **/btw** there, to open a panel that slides in over the main chat. **/btw your question** (or **/side your question**) opens the panel and sends the question there at once; nothing is sent to the main chat. It is a separate conversation: the main chat keeps running underneath, and a side message never waits for, stops, or writes to the main chat. While the main chat is running, the message box still takes **/btw** and **/side**; other text waits there until the run ends.

- **Include main chat context** is on by default. Each side message then carries a read-only copy of the open main chat, including a main chat message still waiting for its reply (newest messages first, up to about 60,000 characters). Turn it off to ask without it.
- Side messages use the model chosen for the main chat, as plain chat without tools. OpenRouter models go to OpenRouter with the OpenRouter key; `openai-direct/` models go to api.openai.com with the OpenAI key. On-device moderation applies when it is on.
- Close the panel by tapping outside it, with ✕, or with Back. Its messages stay until **New side conversation**, which also turns the context toggle back on. Side conversations are not saved to the chat library.
- A dot on the button means a side reply is in progress or arrived while the panel was closed.

## Voice

Tap the microphone in the composer to dictate a message. Android's speech recognizer is used, preferring on-device recognition. Add the **Ask agent** tile from Quick Settings to open the app straight into voice input.

When you dictate a prompt, the reply is read aloud with the phone's text-to-speech voice. Code blocks are skipped and links are read by their names. Turn this off with **Read voice replies aloud** in the top menu. Any reply can be read on demand with its **Read aloud** button, which turns into **Stop reading** while it plays. Starting the microphone stops the reading.

## Chats and projects

Open **Chats** in the header. Use **New chat** to start another conversation, or **New project** to create a group. Select a project before starting a chat to file it there automatically. Use the menu beside a chat to rename it, move it to a project, or delete it. Removing a project moves its chats to **Unfiled**.

Chats are scoped to your OpenRouter credential. Reopening an OpenRouter chat restores its SDK conversation state, tool results, and hosted sandbox reference. The app imports the legacy OpenRouter conversation for the matching credential. Storage stays on the device.

### Work with files

- **Project files** opens an editable, app-private folder shared by the project's chats. You can also open it from the selected project in **Chats**. Create folders and text files, preview them, or use Android’s document picker to import a copy or choose an export destination. Unfiled chats have their own **Chat files** folder. **More options → Device files** can reopen folders retained after a project or chat is removed.
- Ask a tool-capable OpenRouter model to list, read, create, or edit files in the current folder. For example, “Create `notes/plan.md` with a three-step plan,” then “Change the deadline in `notes/plan.md` to Friday.” The app writes the file and confirms the path. Agent mode sends file names and text read by its tools to OpenRouter during the run. Text editing supports complete UTF-8 files up to 64 KiB.
- **Upload to OpenRouter** publishes a device file through the Files API. Uploaded project files appear under `projects/<project-id>/` with their relative folders preserved. **Workspace files** lists those files within the project. **More options → All workspace files** opens the account's full list from a project. Open a workspace file to preview, export, copy, delete, or edit it as a new revision. OpenRouter makes server-generated files downloadable. The app retains a local copy of each upload made from this device. [OpenRouter Files API](https://openrouter.ai/docs/guides/features/files-api)
- Use **Attach to chat** on a workspace file to give the hosted shell a writable copy on the next message. Up to 20 files may be attached per message. **Sandbox files** opens the hosted container. Each project has a separate sandbox shared by its chats. From a sandbox preview, use **Copy to device files** to edit a local copy, or **Save to Workspace** to keep it through the Files API. Ask in chat to edit the original sandbox file. [OpenRouter containers](https://openrouter.ai/docs/guides/features/containers)

**Workspace files tool** in Settings gives unfiled OpenRouter chats the hosted `openrouter:files` tool. OpenRouter scopes that tool to the entire workspace. Project chats use app file functions scoped to their project folder. [OpenRouter Files server tool](https://openrouter.ai/docs/guides/features/server-tools/files)

### Work with a GitHub repository

1. Open **Chats**, select a project, then open the project’s **Manage project → GitHub** menu. Enter the repository URL and a fine-grained GitHub token scoped to that repository. Grant **Contents: Read and write** for publishing and **Pull requests: Read and write** for opening PRs. Find the repository, then confirm the base branch.
2. Turn on **Let the agent work with this repo** and start a message in Agent mode. Try “Find the settings screen and draft a change to its Help text.” The app lists paths first and downloads only the small text files requested by you or the agent. Text the agent reads is sent to OpenRouter.
3. Ask the agent to publish, or use **Review and publish** in the GitHub panel. Review the files, diff, commit message, and destination branch. A confirmed publish creates one commit on the project’s work branch. Use a separate review to open a PR.

Drafts and cached files are available offline. Use **Refresh** to check for upstream changes and resolve overlapping drafts. GitHub availability, token permissions, and repository rules apply to commits and pull requests.

## Agent controls

- **Body Builder** runs a text task across up to five OpenRouter models in parallel. In **Agent** mode, choose a model that supports tools and ask, for example, “Use Body Builder to compare Claude and Gemini on why stars shine.” The agent receives each reply or error and can compare the results. Generating the requests is free. Each model call is billed at its usual rate and contributes its reported usage to the run totals. [OpenRouter Body Builder](https://openrouter.ai/docs/guides/features/body-builder)
- **Settings → Tools** controls hosted shell, search, date and time, web fetch, image generation, the advisor, fusion, decisions, and the local device time-zone tool. The SDK dispatches local tools and feeds their results back to the model. Turn on **Advisor** to choose the advisor model. Without a choice, OpenRouter uses the chat's model.
- **Settings → Limits** includes a step limit and an optional USD stop threshold. The SDK and provider check the threshold between steps. A step in progress can take the total above the threshold.
- Every setting that takes a model (fallback models, the advisor, the decision model, the image model, the follow-up model and subagent models) opens the model list. You tap a model instead of typing its ID. The list is the one OpenRouter returns for your account, so it follows the provider and model preferences you set on openrouter.ai.
- The app supports one HTTPS remote MCP server with no authentication or a separate bearer token. The server must accept cross-origin requests from `https://agent-runtime.invalid`. The app shows the tool name, endpoint, and arguments before each call and offers **Allow once** or **Decline**. Tool discovery occurs on connection.
- **Additional server tools** accepts an array of SDK configuration objects using camelCase fields. Supported types include `openrouter:web_fetch`, `openrouter:image_generation`, `openrouter:experimental__search_models`, `openrouter:advisor`, `openrouter:subagent`, and `openrouter:fusion`. For example, `[{"type":"openrouter:advisor","parameters":{"model":"<allowed-model-id>"}}]`. Existing subagent entries in this field also appear in the Subagents editor.
- **Stop waiting** aborts the local agent run and restores the draft. A submitted hosted tool may continue on OpenRouter.

### Delegate work to subagents

1. Open **Settings → Tools → Subagents → Add subagent**.
2. Enter an optional name, worker model ID, and instructions. You can add several uniquely named workers and one unnamed default worker. If you leave the model blank, OpenRouter uses the main model.
3. Tap **Apply**, then **Save** in Settings. In chat, try asking the main model to delegate a focused task, such as extracting action items from meeting notes and returning them as a checklist. The model decides when to delegate. **Activity** shows each worker's task, status, result or error, and any inherited function calls.

Use **Advanced worker settings** to set `maxToolCalls` (1–25), `maxCompletionTokens`, `temperature` (0–2), or `reasoning` (`effort` and `maxTokens`). Add hosted tools in `tools`, for example `{"tools":[{"type":"openrouter:web_search"}],"maxToolCalls":3}`. Parameters nested inside those tool definitions use their own API field names.

The experimental `inheritedFunctionNames` list gives the worker access to specific enabled Android function tools by name. For example, use `{"inheritedFunctionNames":["device_time_zone"]}` with the local time-zone tool enabled. Use `"inheritFunctions":true` to inherit all the functions available in the request. Inherited webhook and MCP calls still ask for approval in the app. OpenRouter resumes the worker after Android returns the tool result.

The worker sees the task description supplied by the main model. Worker usage is included in the run's reported totals and billed at the worker model's rates. Workspace tool permissions apply. [OpenRouter Subagent documentation](https://openrouter.ai/docs/guides/features/server-tools/subagent)

## Build and test

### Prerequisites

- **Android Studio Meerkat Feature Drop 2024.3.2 or newer**, with **JDK 17**
- **Android SDK Platform 36** and **Build-Tools 36.0.0**
- *(Optional)* **Node.js 22+** — only required if you modify the bundled TypeScript Agent SDK runtime under `agent-runtime/` (the prebuilt `app/src/main/assets/agent/agent.js` bundle is checked into git).

### Open in Android Studio

Choose **File → Open**, select the repository root (the folder containing
`settings.gradle.kts`), and let Gradle sync using the checked-in wrapper. Set
the Gradle JDK to the bundled JDK or another JDK 17 installation. Use SDK
Manager to install the platform and build tools above if they are missing.
Select the `app` run configuration and a device or emulator to run the debug
build. The debug application ID ends in `.studio` and is separate from the
release application ID.

For Play testing, see the [testing and monetization plan](docs/PLAY_STORE_PLAN.md)
and the [draft store listing](docs/PLAY_STORE_LISTING.md). A release bundle
needs an upload key and the moderation reporting destination configured before
it is distributed; a debug APK is not a Play release.

### Configure the Android SDK path

If you build from the terminal outside Android Studio, point Gradle to your Android SDK using **either** a `local.properties` file at the repository root or the `ANDROID_HOME` environment variable:

- **macOS / Linux (`local.properties` or shell):**
  ```sh
  export ANDROID_HOME="$HOME/Library/Android/sdk"   # macOS default
  # or on Linux: export ANDROID_HOME="$HOME/Android/Sdk"
  ```
- **Windows PowerShell:**
  ```powershell
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  ```
  Or create `local.properties` in the project root:
  ```properties
  sdk.dir=C:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
  ```

### Build the APK

Run the `assembleDebug` Gradle task to compile the app and package the signed debug APK (`com.icalchemy.openrouteragent.studio`):

- **macOS / Linux:**
  ```sh
  ./gradlew :app:assembleDebug
  ```
- **Windows PowerShell:**
  ```powershell
  .\gradlew.bat :app:assembleDebug
  ```
- **Windows build script:**
  ```powershell
  .\scripts\build.ps1
  ```

The script builds the debug APK and verifies it was created. Optional Gradle properties supported by `app/build.gradle.kts`:
- `-PagentDebugKeystore=/path/to/debug.keystore` — sign the debug build with a specific debug keystore so upgrading an existing installation preserves local app data.

**APK output locations:**
- Gradle output: `app/build/outputs/apk/debug/app-debug.apk`
- Checked-in prebuilt copy: `app/APK/app-debug.apk`

To update the checked-in APK and install on a connected Android device via `adb`:

```sh
# Copy the newly built APK to app/APK/app-debug.apk
cp app/build/outputs/apk/debug/app-debug.apk app/APK/app-debug.apk

# Install or upgrade on a connected phone / emulator
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

On Windows PowerShell:

```powershell
Copy-Item app\build\outputs\apk\debug\app-debug.apk app\APK\app-debug.apk -Force
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

### Receive moderation reports in n8n

1. On your VPS, add an n8n **Webhook** trigger with HTTP method **POST**, path `moderation-reports`, and **Authentication** set to **None**. Use HTTPS and rate-limit this public route at your reverse proxy. Keep the n8n editor and report storage private.
2. Save `{{ $json.body.prompt }}`, `{{ $json.body.response }}`, and `{{ $json.body.reason }}` to your private review queue. Set the webhook to **Using 'Respond to Webhook' Node**. After the write succeeds, have that node respond with **No Data** and HTTP `204`. Let a failed write fail the workflow or return a non-`2xx` status. The app treats any `2xx` response as successful.
3. Publish the workflow and set its **Production URL** in your Gradle user
   properties file (`~/.gradle/gradle.properties`, or
   `%USERPROFILE%\.gradle\gradle.properties` on Windows). Keep the checked-in
   project default empty. Replace the example below with the full webhook URL,
   including the `/webhook/` path.

   ```properties
   moderationReportUrl=https://n8n.example.com/webhook/moderation-reports
   ```

4. Rebuild the app and send a report from **Report response** on an AI reply. Check that the report reached your queue. You can also set or override the URL for a build with `-PmoderationReportUrl=https://n8n.example.com/webhook/moderation-reports`. A blank URL leaves reporting unconfigured. The URL is embedded in the app and must not be treated as a secret or as authentication; protect and rate-limit the receiver accordingly.

[n8n Webhook node documentation](https://docs.n8n.io/integrations/builtin/core-nodes/n8n-nodes-base.webhook/)

### Run unit tests and lint

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug
```

The JVM/Robolectric test suite covers the Precision Studio Compose UI, account-filtered model discovery, streamed text, hosted shell and file handling, local tool execution, mini-app bundling and WebView isolation, on-device content moderation, MCP approval and denial, and tool history across turns. Live verification requires an OpenRouter API key.

### Rebuild the bundled Agent SDK runtime (optional)

Use the latest signed Studio APK as the baseline for runtime changes. Compare its bundled `assets/agent/agent.js` with the source package and run the bundled SDK bridge smoke test before revising the runtime. To rebuild `app/src/main/assets/agent/agent.js` or run its tests, use Node.js 22 or later:

```sh
cd agent-runtime
npm ci
npm run build
npm test
```

API references [Agent SDK](https://openrouter.ai/docs/agent-sdk/call-model/overview) · [Account-filtered models](https://openrouter.ai/docs/api/api-reference/models/list-models-filtered-by-user-provider-preferences-privacy-settings-and-guardrails) · [Remote MCP tools](https://openrouter.ai/docs/agent-sdk/call-model/mcp-tools) · [Hosted shell](https://openrouter.ai/docs/guides/features/server-tools/shell)

## Streaming and recovery

The SDK reads the OpenRouter Responses stream through a native Android HTTP connection. The live status distinguishes connecting, waiting for the model, reasoning, tool execution, and streaming a reply, and counts output tokens and tokens per second as they arrive. Before the provider reports usage, the count is an estimate marked with `~`.

The reply streams as a timeline in the order the model works. Replies render Markdown by default. To show the source, turn off **Render Markdown in replies** under **Settings → Display**. The copy icon copies the original reply, including its Markdown.

**Thinking** starts collapsed. Tap the row to read the reasoning the provider shares. To see a live preview, turn on **Show streamed reasoning** in **Settings → Display**. **Save reasoning in chat history** is on by default and applies to new replies and interrupted replies. Saved replies show their reasoning in a collapsed section. The app saves up to 48,000 characters of streamed reasoning per reply.

When the live preview or history setting is on, the app asks supported models for an automatic reasoning summary unless you choose a summary level or turn reasoning off. Choose a summary level under **Settings → Model → Request reasoning summaries**, or set **Reasoning effort** to `off` to disable reasoning. Models that reason privately show *Thinking privately* and a reasoning token count. Fusion runs show one row per panel model, with that panel's streamed answer. OpenAI-compatible reasoning deltas appear in the same thinking rows.

Each tool call gets a row with a spinner while it runs. Input streams into the row, then the result replaces it when the tool finishes. Tap a row to expand it. The info icon opens **Run activity**, with tool results, citations, sandbox files, and reported token and cost totals. Available events depend on the selected model and tools.

The stream connects within 10 seconds and fails after 90 seconds without any bytes. SSE keepalive comments count as activity. Change the idle limit (30–600 s) under **Settings → Limits → Stream idle timeout**. Connection failures and HTTP 408, 429 and 5xx responses that arrive before the stream starts are retried up to three times with exponential backoff and jitter. Retry-After is honoured up to 60 seconds. A stream that drops midway is not resent by the connection itself, because the agent has already read part of it. The error says whether a hosted tool (web search, code interpreter, image generation, MCP, OpenRouter server tools) had started, which decides how the run recovers (see Long runs). The app's own tool calls don't count, because they run only after the whole response has arrived. Before picking a run up again, the app waits up to 30 seconds for a working network, so a switch from Wi-Fi to mobile data doesn't make the next request fail too. For a dropped stream it also says what the phone was doing: screen on or off, app on screen or in the background, battery saver, and any network switch in the last 2 minutes. Errors include the request, model, HTTP status, OpenRouter request ID, bytes received and the last SSE event. The same line is logged under the `AgentHttp` logcat tag. The API key is never logged. Requests that ask OpenRouter itself to download or generate video are rejected before any network call. OpenRouter routes LLM requests, so name a video provider or a direct URL for that step.

The transcript follows the newest answer until you scroll back. Tap the down arrow to resume following.

### Long runs

A run has no fixed time limit. It keeps going while the agent or the network shows activity. Waiting for you to approve a tool or answer a question doesn't count against it.

- **Quiet runs:** if nothing happens for 10 minutes, the app ends that request.
- **Backstop:** any run stops after 2 hours.
- **Checkpoints:** while the agent works, the runtime saves the conversation so far about every 20 seconds and again when a request fails. Each checkpoint includes the finished tool calls and the streamed text.
- **Automatic continue:** when a request fails in a way a fresh request can fix, the app continues from the last checkpoint in a new request, with the same sandbox. Such failures include a stream that went quiet or closed, a 5xx or 408 response, a connection failure, and a restarted runtime. This happens up to 3 times, and the reply notes it. A rejected key, missing credits, a rate limit, a bad request or Stop ends the turn instead.
- **A stream that drops while the model is thinking:** if the stream closes before the first checkpoint and the model had only been reasoning or writing, the app sends the same request again, because no hosted tool could have run. If a hosted tool such as the shell or web search had started, it isn't resent, so the tool doesn't run twice.
- **Screen off:** while a run or a mini app build is going, the app keeps the CPU and Wi-Fi awake, so the phone doesn't drop the connection when the screen turns off. Both are released when the run ends.
- **Small steps:** in agent mode, the system instructions ask the agent to plan big jobs as short steps, keep tool calls short, and save its work and a `PROGRESS.md` in the sandbox, so a continued run picks up where it stopped.

### When a run stops

A run that fails, is stopped, or is cut off when the app closes never removes the chat. The app saves your message with the chat as soon as you send it.

- **What stays:** your message stays in the chat. Under it, the reply shows what the agent had done: text, reasoning, tool calls, searches and the reason it stopped. It stays there after you leave the chat or restart the app.
- **Continue:** asks the agent to carry on from its saved progress.
- **Retry:** sends the same message again.
- **Retry without tools:** sends it again with tools off for that request.
- **Next message:** anything you send next keeps the stopped reply in the chat history, and the model sees what it had done.

A run that fails before anything happens, such as a rejected key, puts your message back in the composer instead.

Touch and hold to select text in chat messages, tool output, file previews, or the message you’re composing. Adjust the Android selection handles and the selected text copies automatically. Use **Copy reply** to copy the entire response at once.

## Customize your agent

Open **Settings → Tools → Save and open custom tools & skills**. **Tools** registers validated SDK functions with a JSON object schema. Supported handlers are templates, questions answered in the app, and HTTPS JSON webhooks. Webhooks ask for approval before a request and publish a live progress event. They need a CORS-enabled endpoint. Tool results become part of the agent conversation.

**Skills & app guide** saves text instructions with a name and description. Import or export the Markdown `SKILL.md` form. The import uses the name, description, and Markdown body, and opens the skill disabled for review. A tool-capable model sees enabled skills by name and description and can load their full text on demand. Pin a skill to include its instructions on each run. The built-in app guide is readable offline.

You can also ask in chat to create a subagent, custom tool, or skill, or to enable a supported OpenRouter server tool. For example, “Create a subagent named Editor to review Markdown for clarity.” Review the proposed settings and tap **Save change**. The app validates and saves the resource to the same settings used by the configuration screens. It becomes available on the next message. Custom tools can use templates, ask for an answer, or POST to a fixed HTTPS webhook that requires approval when called.

Settings opens with the gear icon and holds every setting. Its pages run in the order you need them: **Keys**, **Tools**, **Routing**, **Model**, **Follow-up**, **Limits** and **Display**. It opens on **Keys** until an OpenRouter key is saved, then on **Tools**. OpenAI settings show only after you enter an OpenAI key. On **Model**, reasoning, verbosity and output come first. Temperature, top P, top K, the penalties and stop sequences come last under **Sampling**, because most current models ignore them. **More options** (⋮) holds places to go: device and workspace files, workspaces, mini apps, decisions and the app guide.

Tap **Usage** beside the active model to see spending and limits for the current OpenRouter API key. **Activity** adds trends, a calendar, model and provider rankings, and daily endpoint records. It covers the last 30 completed UTC days visible to the management key. Use the management key saved in **Workspaces**, or enter a read-only key for the current visit. [OpenRouter activity API](https://openrouter.ai/docs/api/api-reference/analytics/get-user-activity)

### Provider routing

**Settings → Routing** controls which provider serves each OpenRouter request. Each option shows a short description when you select it. [OpenRouter provider routing](https://openrouter.ai/docs/guides/routing/provider-selection)

- **Auto** is OpenRouter's default routing. It balances price, speed, latency and reliability, and keeps a chat on one provider while its prompt cache is warm. When tools are sent, Auto Exacto also moves providers with better tool-calling results to the front.
- **Floor**, **Nitro** and **Exacto** add the `:floor`, `:nitro` or `:exacto` routing variant to every model ID the app sends, including fallback and follow-up models.
  - **Floor:** cheapest first, and flex-tier endpoints may be used. It turns off Auto Exacto.
  - **Nitro:** fastest first, and priority-tier endpoints may be used at their higher rate.
  - **Exacto:** tool-calling quality first.
- **Price**, **Throughput** and **Latency** only sort the providers. With fallback models, **Sort across fallback models** can sort all of their endpoints together.
- **Performance preferences** (minimum throughput and maximum latency) move slower providers to the back without removing them.
- **Filters** remove providers, so a request fails if no provider is left. They cover:
  - maximum input and output prices per million tokens
  - allowed quantizations
  - data collection
  - zero data retention
  - distillable models only
  - required parameters

## OpenRouter Agent SDK coverage

OpenRouter chat runs start with `callModel` from the bundled official Agent SDK. The app uses its full-response and item streams together for live text, reasoning summaries, tool activity, sources, usage, and available sandbox files. Each chat commits the SDK's versioned conversation state and visible transcript together. New requests are appended by the SDK when a chat is reopened. A cancelled or failed turn keeps its partial reply for review and retry.

**Settings → Limits** includes SDK repetition detection, final-turn behavior, tool deadlines and concurrency, and stopping after a named function tool. Follow-up profiles use the SDK's dynamic model, instruction, and generation callbacks. Enabled skills can be discovered or pinned, and MCP and webhook calls request approval inside the app.

The Android app handles approvals during a run, including from the background notification. It does not currently resume a run after the process dies. SDK telemetry is unavailable. A generated image that OpenRouter returns only as a link is shown as a link, not downloaded. Server tool availability depends on the selected model and OpenRouter workspace.

