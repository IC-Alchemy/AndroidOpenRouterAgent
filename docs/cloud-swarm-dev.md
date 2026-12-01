# Cloud Swarm (development build)

Open Settings → Swarm (Dev), enter your trusted HTTPS VPS base URL and dev secret, test the connection, and select Save swarm. In Tools & apps, open Cloud swarm and launch the Research + Code + Review Team preset. Select OpenRouter models for the three peers and research worker.

The Android client sends X-OpenRouter-Key only on POST /v1/swarms; the dev secret is scoped to swarm requests and encrypted with the existing Android Keystore. Redirects are disabled. No Firebase, billing, or sign-in changes.

## Contract assumptions to validate against the VPS
The server source/OpenAPI schema was not available during this change. The models follow the supplied event names; the remaining JSON field names, nesting and control actions are provisional:
- eventId is a monotonically increasing integer, timestamp is Unix milliseconds, payload is an object; contextUtilization is 0–100.
- POST returns a SwarmRun; snapshot returns run, nodes, messages, blackboard, outputs, pending, lastEventId, and optionally the complete events list. GET /health returns status and activeRuns.
- Controls use MESSAGE, ANSWER_HUMAN_INPUT, PAUSE_ALL, RESUME_ALL, PAUSE_NODE, RESUME_NODE, STOP_NODE and SWAP_MODEL through interject. Server must implement/authorize these; no local cancellation of remote coroutines is implied.
- COST_TICK is cumulative rather than incremental; tokens/sec is derived from timestamped cumulative totals. Savings cannot be asserted without a counterfactual baseline.
- Snapshot history is replayable before the snapshot only if the complete contiguous event history is included. Otherwise replay begins at the snapshot.
- POST launch has no supplied idempotency contract. If the response is lost, inspect server runs before retrying; do not blindly retry paid launches.
- Private model reasoning is not synthesized. Tool JSON and streamed visible output are shown when actually supplied by the server.

## Verification
Run ./gradlew :app:testDebugUnitTest :app:assembleDebug. On a device: connect to a test VPS; inspect health; launch with $0.50/12 turns; verify per-agent event IDs, cost, and server enforcement; toggle airplane mode and background/foreground; ensure SSE resumes from the last applied event without duplicates; use scrubber and inspect earlier events; answer HITL; pause/resume and stop; verify server-side cancellation and check that single-agent chat works independently.
