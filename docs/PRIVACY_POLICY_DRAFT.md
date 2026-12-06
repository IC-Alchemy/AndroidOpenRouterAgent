# Privacy policy draft for review

**Not ready to publish.** Replace each bracketed item with verified information,
review the actual release build and all service-provider terms, and obtain an
appropriate legal review. Publish the finished policy at a publicly accessible
URL and make it accessible inside the app. Do not submit this draft to Play as
the finished policy.

---

# Privacy policy for [final app name]

Effective date: [date]

[Developer or company name] provides [final app name]. Contact us at [privacy
contact email or other working contact method] with privacy questions or data
requests.

## Information used by the app

The app processes the prompts and messages you enter, AI responses, project
content, files and other media you select, and settings you choose. Depending
on the features you use, this may include photos, documents, audio, video,
repository content, tool inputs and outputs, or generated images. Please avoid
including sensitive information that you do not want the relevant service
providers to receive.

You can enter API keys and other credentials to connect services. Saved
credentials are encrypted using a key in Android Keystore. The app also keeps
conversation data and project files in app-private device storage. This does
not mean that all chat data is separately encrypted by the app.

When you use voice input, Android's selected speech-recognition service
processes your speech; its processing and network behavior depend on that
service and your device settings. Read-aloud uses the device's selected
text-to-speech service.

## Services receiving information

- **OpenRouter and model providers:** When you use OpenRouter, your requests,
  relevant chat context, attachments and tool data are sent to OpenRouter and
  may be processed by the providers and services involved in your chosen
  model or tools. See [OpenRouter's privacy policy](https://openrouter.ai/privacy).
- **OpenAI:** If you use a direct OpenAI model, the request and relevant
  context are sent to OpenAI. See [OpenAI's API data controls](https://developers.openai.com/api/docs/guides/your-data)
  and the terms applicable to your API account.
- **GitHub, MCP servers and webhooks:** If you configure and use these
  integrations, the information needed for the action is sent to the chosen
  service or endpoint. GitHub's and other endpoint operators' own policies
  apply.
- **Content reports:** If you submit an AI response report, the prompt, response
  text and selected reason are sent to [report-service operator and location].
  [Describe who can access reports, the review purpose, retention period, and
  deletion process. Confirm what happens for generated images.]
- **Other services:** [List any actual analytics, diagnostics, billing,
  hosting, model, or support providers in the release build, their purposes,
  and the categories they receive; remove this item only after verification.]

Providers may retain or use information under their own terms and the settings
on your account. This app's developer does not control their retention policies.
Consult their current policies and account controls.

## Retention, deletion and security

You can delete individual chats in the app and remove locally saved
credentials through the app's settings. Uninstalling the app removes its
app-private data from that device. Copies you exported, shared with other apps,
or uploaded to external services may remain outside the app and must be
managed through those destinations.

[Describe retention and deletion for reports, support requests and any other
data held by the developer, including how to request deletion and any
applicable exceptions.] [Describe the actual security measures used for each
developer-operated service; do not promise absolute security.]

## Accounts and children

[Describe whether the app creates an account operated by the developer. If it
does, explain the applicable account-deletion method and provide the required
public deletion link. Distinguish this from separate provider accounts.]

[Describe the actual intended audience and treatment of children's data,
consistent with the Play target-audience declaration and applicable policies.]

## Changes and contact

We may update this policy as the app changes. [Describe how users will be
notified of material changes.] Contact [privacy contact] with questions or
requests.
