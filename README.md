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

Add an OpenAI-compatible provider under **Settings → Keys → Custom providers**. Choose the OpenUncensored or UncensoredLLM preset, or enter an HTTPS base URL and API key. After you save, its chat models appear in **Models** with prices where available. See the [custom provider guide](docs/USER_GUIDE.md#use-custom-providers).

The [user guide](docs/USER_GUIDE.md) covers every feature, plus streaming, recovery and provider routing.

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

A run ends if Android kills the app, and its partial reply is lost. SDK telemetry isn't available. Images that OpenRouter returns only as links stay as links. For a Play Store release, declare the `dataSync` foreground service type.
