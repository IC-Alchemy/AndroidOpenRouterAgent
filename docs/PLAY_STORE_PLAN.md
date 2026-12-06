# Google Play testing and monetization plan

Reviewed 2026-11-28. This document is a working plan, not a claim that the app
has passed Google Play review. The proposed paid features and prices are **not
implemented**; the current app has no Google Play Billing integration or
purchase entitlements.

## Recommendation

Distribute the app as a free download with an optional Pro subscription. Users
bring an OpenRouter or OpenAI API key and pay their chosen provider separately
for model and tool usage. Explain that separation in the store listing and on
any future purchase screen. Start the internal test with all existing features
available so testers can judge the product and report defects.

| Free | Proposed Pro |
| --- | --- |
| Unlimited ordinary chat using the user's own API key, model selection, chat history and exports | Advanced multi-agent features, including configured subagents, advisor and model comparisons |
| Basic attachments, voice input and read-aloud, where supported | GitHub repository workflows and publishing assistance |
| Basic tools and a useful agent experience | Remote MCP and advanced custom-tool configurations |
| Spending and usage visibility, budget controls, privacy and content-safety tools | Advanced projects and workspace organization, and generated mini apps |

These are product boundaries to validate with testers, not existing limits.
Do not charge for exporting data, viewing costs, reporting content, or choosing
a provider. Keep existing users' data accessible if a subscription expires;
they should be able to view and export it. If existing users lose features when
Pro launches, disclose that early and consider grandfathering them.

**Price hypothesis:** test US $4.99/month or $39.99/year (about 33% less than
12 monthly payments). These are starting hypotheses, not market-validated
prices or revenue forecasts. Regional prices, taxes, Play fees, refunds, and
whether users believe the advanced workflow saves them time will affect the
result. Do not promise a free trial before an offer exists in Play Console.

### Alternatives

1. **One-time Pro unlock.** Consider testing a $19.99–$29.99 lifetime unlock
   if ongoing costs remain low and most paid value is local software. This is
   simple for a bring-your-own-key utility, but has no recurring revenue to fund
   maintenance. If offered, clearly define what “lifetime” includes.
2. **Subscription.** The recommendation when ongoing model/API integration,
   compatibility updates, and support justify continuing value. It avoids
   making a promise of indefinite support from a single small payment.
3. **Paid upfront.** Simple, but makes it harder for people to try a complex
   app before paying. Once an app has been offered for free on Play, it cannot
   later be converted to a paid download under the same package name; a free
   download may still sell in-app purchases or subscriptions.
4. **Ads.** Not recommended initially: the audience is paying for a focused
   productivity tool, and an ad SDK adds privacy, consent, and UX overhead.
5. **Bundled model credits.** Revisit only if the app operator is prepared to
   fund model usage and implement metering, abuse prevention, refunds, and
   unit-economics monitoring. Do not describe a Pro app purchase as including
   OpenRouter credits unless it actually does.

Sources: [Play pricing](https://support.google.com/googleplay/android-developer/answer/6334373),
[service fees](https://support.google.com/googleplay/android-developer/answer/112622),
[payments policy](https://support.google.com/googleplay/android-developer/answer/9858738).
Fees and billing options vary by region, program, install date and product; use
the current Play Console terms instead of assuming one universal rate.

### Before selling Pro

- Create real products and prices in Play Console; add a supported Play Billing
  version and obtain localized product details from Play instead of hard-coding
  prices in the UI.
- Grant access only after a completed purchase, acknowledge purchases on time,
  restore purchases across reinstalls, and handle pending payments, refunds,
  cancellations, expiry and offline access. Use a secure backend to verify
  purchase tokens and reconcile changes where practicable.
- Explain exactly what Pro includes, recurring charges and cancellation. Test
  with Play license testers and the appropriate testing track before enabling
  real sales. Give reviewers access to gated features.
- The repository is GPL-3.0 licensed. Review distribution and source-code
  obligations, including third-party dependency licenses, before choosing a
  proprietary distribution or relicensing strategy. GPL allows charging for
  copies, but recipients retain GPL redistribution rights. A different
  proprietary license requires the necessary rights from all relevant copyright
  holders; do not assume that the repository owner holds every contributor's
  rights. See the [GNU GPL FAQ](https://www.gnu.org/licenses/gpl-faq.html).

Sources: [Billing integration](https://developer.android.com/google/play/billing/integrate),
[one-time purchase lifecycle](https://developer.android.com/google/play/billing/lifecycle/one-time),
[testing billing](https://developer.android.com/google/play/billing/test).

## Before inviting Play testers

1. **App identity and signing.** Confirm ownership and availability of
   `com.icalchemy.openrouteragent`; package names and signing keys are costly to
   change after release. Choose Play App Signing and securely keep the upload
   key. Check that the release `versionCode` is greater than every version
   already uploaded for this app. Debug builds use a different `.studio`
   application ID and are not upgrades for Play installs.
2. **Android requirements.** Build a release Android App Bundle targeting at
   least API 36 with a compatible Android Studio and Android Gradle Plugin.
   Exercise edge-to-edge layout, keyboard, back navigation, background runs, and
   notifications on Android 16. Check 16 KB page-size compatibility, including
   native libraries supplied by dependencies.
3. **AI safety and reporting.** Configure the HTTPS `moderationReportUrl`
   described in the README and verify that a report submitted from an actual
   AI response arrives in a private review queue. The checked-in URL is empty,
   so reports currently fail. The report currently contains prompt, text
   response and reason, not the generated image itself; establish a suitable,
   privacy-conscious way to review image reports. The optional on-device
   moderator defaults off and fails open if its runtime is unavailable;
   review all safeguards and their coverage before submitting. Do not claim
   that these steps alone guarantee policy compliance.
4. **Privacy and Data safety.** Publish a real, accessible privacy policy,
   identify the developer and contact, include a link or policy text inside the
   app, and complete Play's Data safety declaration from actual behavior and
   third-party SDK/provider terms. The app sends prompts and user-selected
   attachments to OpenRouter or OpenAI; optional flows can send repository
   content to GitHub, data to configured MCP/webhook endpoints, and report
   contents to the configured reporting service. Determine data retention,
   deletion, and disclosure rules for each service. Do not claim all content
   stays on the device or that every user-initiated transfer is exempt.
   [PRIVACY_POLICY_DRAFT.md](PRIVACY_POLICY_DRAFT.md) is a starting point and
   contains information the developer still needs to supply and verify.
5. **Reviewer access.** Supply Play Console with a dedicated, usable test key
   and clear instructions for entering it; keep it funded and limited to what
   reviewers need. Do not put any key in source code, screenshots or this
   repository. Provide access to any future paid functionality.
6. **Console declarations.** Declare the `dataSync` foreground service and
   provide the requested demonstration; complete target audience, content
   rating, ads, app access and other applicable App content declarations.
   Determine answers from the release build and actual operation, not from
   assumptions about SDKs. Provide a support contact.
7. **Store listing.** Review the draft in [PLAY_STORE_LISTING.md](PLAY_STORE_LISTING.md),
   confirm brand/trademark permission and relationship wording, and create
   representative screenshots and the required icon/feature graphics. Do not
   imply affiliation that has not been established. Follow Play's current
   labeling rules for AI-generated listing assets.

Relevant policies: [target API](https://support.google.com/googleplay/android-developer/answer/11926878),
[AI-generated content](https://support.google.com/googleplay/android-developer/answer/13985936),
[user data and privacy](https://support.google.com/googleplay/android-developer/answer/10144311),
[review access](https://support.google.com/googleplay/android-developer/answer/9859455),
[16 KB page sizes](https://developer.android.com/guide/practices/page-sizes),
[AI-generated listing assets](https://support.google.com/googleplay/android-developer/answer/17262077).

## Suggested testing sequence

1. Run unit tests and lint, produce and sign the release bundle, then use Play's
   internal testing track with a few trusted people.
2. Test first launch and key entry; model selection; a successful message;
   failure and cost-limit messaging; images and documents; report delivery;
   background/notification behavior; app restart; keyboard and back navigation.
   Also test a 16 KB device or emulator and a range of screen sizes.
3. Expand to closed testing. For a personal developer account created after
   November 13, 2023, Google currently requires at least 12 testers to remain
   opted in continuously for 14 days before applying for production access.
   Other account types and track requirements may differ.
4. Ask testers which advanced workflow they would pay for and what they would
   expect to remain free. Measure feature use and willingness to pay only with
   appropriate consent and an accurate privacy disclosure. Reassess the split
   and pricing before implementing a paywall.

Source: [testing requirements](https://support.google.com/googleplay/android-developer/answer/14151465).
