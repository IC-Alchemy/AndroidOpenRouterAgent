# Cloud Swarm (development build)

Open Settings → Swarm (Dev), enter your trusted HTTPS VPS base URL and dev secret, test the connection, and select Save swarm. In Tools & apps, open Cloud swarm. **Plan and review team** sends your prompt to the server, which returns an improved plan and a proposed team for you to approve or edit before anything runs (contract: [swarm-plan-review.md](swarm-plan-review.md)). Approving launches through the ordinary `POST /v1/swarms`, with the run settings from the launcher (hiring, question wait, backup model) alongside. **Build the team yourself** skips the plan: add agents from the library or ask `POST /v1/swarms/plan` for a suggestion, then launch exactly that team. It opens by itself when the server answers 404 or 405 to `/proposals`. Pick OpenRouter models per agent, or one agent model for all.

The Android client sends X-OpenRouter-Key only on POST /v1/swarms, POST /v1/swarms/proposals, POST /v1/swarms/plan and POST /v1/swarms/{id}/continue; the dev secret is scoped to swarm requests and encrypted with the existing Android Keystore. Redirects are disabled. No Firebase, billing, or sign-in changes.

## VPS contract (Cloud Swarm server 0.2 compatibility build)
The standalone server accepts the Android launch and control DTOs and provides camelCase fields alongside the original v1 fields. Live deployment still needs verification.
- eventId is a monotonically increasing integer, timestamp is Unix milliseconds, payload is an object; contextUtilization is 0–100.
- POST returns a SwarmRun; snapshot returns run, nodes, messages, blackboard, outputs, pending, lastEventId, and optionally the complete events list. GET /health returns status and activeRuns.
- Controls use MESSAGE, ANSWER_HUMAN_INPUT, PAUSE_ALL, RESUME_ALL, PAUSE_NODE, RESUME_NODE and STOP_NODE through interject. Hosted workers/advisors are read-only; manage their parent local agent. Live model swapping is intentionally unavailable because opaque provider transcripts cannot safely be assumed portable across models. The preset advisor uses the reviewer model unless an explicit advisor model is configured through the canonical server API.
- COST_TICK is cumulative rather than incremental; tokens/sec is derived from timestamped cumulative totals. Savings cannot be asserted without a counterfactual baseline.
- Snapshot history is replayable before the snapshot only if the complete ordered event history (global SQLite IDs may have gaps between runs) is included. Otherwise replay begins at the snapshot.
- POST launch has no supplied idempotency contract. If the response is lost, inspect server runs before retrying; do not blindly retry paid launches.
- Private model reasoning is not synthesized. Tool JSON and streamed visible output are shown when actually supplied by the server.

## Verification
Run ./gradlew :app:testDebugUnitTest :app:assembleDebug. On a device: connect to a test VPS; inspect health; launch with $0.50/12 turns; verify per-agent event IDs, cost, and server enforcement; toggle airplane mode and background/foreground; ensure SSE resumes from the last applied event without duplicates; use scrubber and inspect earlier events; answer HITL; pause/resume and stop; verify server-side cancellation and check that single-agent chat works independently.
