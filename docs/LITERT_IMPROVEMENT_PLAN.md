# LiteRT implementation improvement plan

## Goal

Modernize the app's optional on-device text moderation runtime while preserving its current moderation behavior and user-facing default. Keep inference on device, keep moderation disabled by default, and make runtime failures diagnosable instead of silently treating every failure as a successful check.

## Current implementation

- `app/build.gradle.kts` uses `com.google.android.gms:play-services-tflite-java:16.5.0`. `minSdk` is 26, and `.tflite` assets are uncompressed.
- `ContentModerator.kt` initializes Play services with `TfLite.initialize`, then creates the legacy `InterpreterApi` with `FROM_SYSTEM_ONLY`. The model is memory-mapped from the uncompressed asset when possible, with a direct-buffer fallback.
- The bundled moderation model is an int8-named asset (about 2.1 MB) with a separate WordPiece vocabulary (about 232 KB). The moderator derives sequence length and tensor types from the interpreter, tokenizes text, checks overlapping chunks, and dequantizes quantized outputs.
- Inference is serialized with a `Mutex`, but the default dispatcher is `Dispatchers.Default`, so creation, inference, and close are not guaranteed to use one thread. `AgentViewModel.onCleared()` closes the moderator synchronously.
- Every chunk currently creates fresh input arrays, output arrays, and a map. There is no explicit warm-up before the first moderation request.
- Fail-open behavior is deliberate and documented: missing assets or an unavailable runtime allow the text through. Initialization failure is cached for the moderator lifetime; the `LiteRtInitializer` also caches its first result. Call sites in the main chat and side conversation catch other checker failures and also allow text through. The UI does not distinguish “moderation ready” from “moderation enabled but unavailable.”
- JVM tests run the real model through a Bytedeco TFLite engine and cover benign/unsafe examples, chunking, quantized output, and unavailable-runtime behavior. They do not exercise the production Google Play services runtime on an Android device.

## Recommended work, in order

### 1. Capture a reference before migration

Record the current production runtime's output for a small, fixed corpus on a physical Android device before changing dependencies or inference code. Include benign text, clear unsafe examples, threshold-near examples, Unicode and punctuation, empty input, and long input that spans several chunks. Save both the model scores and final decisions where the current runtime exposes them.

Also lock down the model contract from the actual asset: input and output counts, names, shapes, data types, quantization scale and zero point, output meaning, and which output represents the unsafe class. The current implementation infers several of these at runtime; `extractUnsafeProbability` assumes a scalar output is already a probability and assumes class index 1 is unsafe for a multi-class output. Make those assumptions explicit and fail initialization with a useful diagnostic if the asset does not match them.

### 2. Migrate the production adapter to LiteRT `CompiledModel`

Keep the Google Play services runtime because the app already depends on the Play services TFLite runtime. Replace `play-services-tflite-java` with `com.google.android.gms:play-services-litert:17.0.0` and add `kotlinx-coroutines-play-services:1.10.2` for awaiting initialization. The app's current `minSdk` already exceeds LiteRT's minimum. Do not include the bundled LiteRT runtime in the same build variant.

Replace `TfLite.initialize` with one process-wide `PlayServicesEnvironment` that initializes `LiteRt` once and enables GPU support only if GPU evaluation is pursued. Replace `InterpreterApi` and `DataType` use with `CompiledModel` and `TensorBuffer`; remove the legacy production dependency and all `org.tensorflow.lite.*` imports. Keep the Bytedeco engine test-only as a reference backend if it remains useful for JVM model tests.

Use CPU execution for the first migration and compare its output against the captured baseline. Then benchmark GPU as an optional execution path on physical devices. If GPU is retained, configure the Play services environment for GPU, request GPU with CPU fallback, and record which accelerator actually ran. Do not infer GPU use merely from a successful model load.

### 3. Confine model lifecycle and reuse buffers

Give the model a dedicated single-thread executor/dispatcher. Create the environment, create the `CompiledModel`, allocate buffers, warm up, run inference, and close all buffers and the model on that same worker. Keep the existing initialization/inference serialization, but rely on the confined worker for native handle ownership. Make shutdown asynchronous from `onCleared()` so disposal does not run on the main thread; close input and output buffers before closing the model.

Allocate `TensorBuffer` inputs and outputs once after model creation and reuse them for all chunks. Reuse fixed-shape staging arrays where practical. Run one warm-up inference before declaring moderation ready. Keep tokenization and chunking separate from the native model adapter so they can be measured and tested without LiteRT.

### 4. Make availability and policy explicit

Replace the permanent Boolean unavailable flags with a small internal state such as `disabled`, `loading`, `ready`, and `unavailable`, including a safe, non-sensitive reason for the unavailable state. Distinguish a transient Play services initialization/download failure from a missing or incompatible model asset and an inference error. Permit a bounded retry for transient failures, with backoff and no retry on every prompt.

Preserve fail-open behavior for this migration because it is the current documented product policy. Surface when moderation is enabled but degraded, and make clear in Settings or the moderation status UI that text may pass unchecked. Keep cancellation propagating instead of converting it into a successful moderation result. Decide separately whether the product should ever offer a fail-closed option; do not silently change that policy as part of the runtime migration.

### 5. Verify output parity, then optimize

Add Android instrumentation coverage for the production LiteRT adapter on a physical device. Compare new CPU results with the captured legacy outputs, including classification decisions around the configured threshold. Test cold initialization, warm inference, multi-chunk text, repeated calls, closing during lifecycle teardown, unavailable Play services, and an invalid or mismatched model contract. Run `assembleDebug` after the dependency change and confirm no legacy Interpreter imports or production artifacts remain.

Measure end-to-end moderation latency as tokenization plus model execution and output readback. For GPU runs, include buffer readback in the timing because `CompiledModel.run` can return before GPU work completes. Report cold-start separately from warm inference, and compare short text with multi-chunk input. Keep the existing 0.85 threshold until the reference corpus demonstrates parity; only recalibrate it with an agreed validation set that measures both false positives and false negatives.

The current asset is small and already loaded through a mapped asset path where supported. Do not add model staging or an XNNPack weight cache in the first migration; revisit path-based loading only if device memory profiling shows a meaningful benefit for this model.

## Acceptance criteria

- The production app uses one LiteRT runtime and the `CompiledModel` API, with no legacy `InterpreterApi` or `org.tensorflow.lite.*` imports in app code.
- Native model creation, inference, and disposal are confined to one background thread; reusable input/output buffers are closed before the model.
- The model contract is checked explicitly, startup warm-up happens before moderation is reported ready, and CPU output decisions match the captured baseline on the reference corpus.
- Runtime unavailability remains fail-open for compatibility but is visible, distinguishable from “moderation off,” and retryable after transient failures.
- Physical-device measurements report cold-start and warm end-to-end latency; GPU is enabled only if it improves measured results without unacceptable output drift.

## Files likely to change during implementation

- `app/build.gradle.kts` — runtime dependencies.
- `app/src/main/java/com/example/openrouteragent/ContentModerator.kt` — Play services environment, `CompiledModel` adapter, buffer lifecycle, status, and inference contract.
- `app/src/main/java/com/example/openrouteragent/AgentViewModel.kt` and `SideConversationModel.kt` — status exposure and lifecycle-safe shutdown/failure handling.
- `app/src/test/java/com/example/openrouteragent/ContentModeratorTest.kt` and Android instrumentation tests — reference parity and production-runtime coverage.
- `docs/USER_GUIDE.md` — explain the moderation availability indicator and preserved fail-open behavior.
