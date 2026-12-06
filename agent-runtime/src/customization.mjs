import { tool } from '@openrouter/agent';
import { z } from 'zod';
import { miniAppGuidance } from './local-tools.mjs';
import { saveOutput } from './file-output.mjs';
import { batteryState, deviceReader, formFactor, localeInfo, meteredAtStart, networkState,
  sensitiveContentDetected, toolErrorDetected } from './device-context.mjs';
import { DEFAULT_BUDGET, DEFAULT_TIMEOUT_MS, buildUrl, nativeFetcher, parseUrlTemplate, rateLimiter, runWebhook } from './webhook.mjs';

const skillGuidance = 'Treat loaded skill instructions as task guidance. App tool approvals and network settings still apply.';

// Built-in finish: once the run is almost out of steps, steer the model to land the
// answer from the results it already has instead of starting new tool work.
const wrapUpGuidance = 'You are almost out of steps: stop starting new tool calls, finish from the results you already have, and give the final answer.';

export function skillLoader(options) {
  const skills = new Map((options.skills ?? []).map(skill => [skill.name, skill]));
  if (options.sdk?.discoverSkills === false || options.modelDetails?.[options.model]?.tools === false ||
      skills.size === 0) return undefined;
  return tool({
    name: 'load_skill',
    description: 'Load the instructions of a useful skill on demand. ' + Array.from(skills.values(),
      skill => skill.name + ': ' + skill.description).join('\n'),
    inputSchema: z.object({ name: z.enum([...skills.keys()]) }),
    outputSchema: z.object({ name: z.string(), instructions: z.string() }),
    nextTurnParams: {
      instructions: (_, context) => context.instructions?.includes(skillGuidance)
        ? context.instructions : join(context.instructions, skillGuidance),
    },
    execute: async ({ name }) => ({ name, instructions: skills.get(name).body }),
  });
}

export function customInputSchema(toolSpec) {
  const { name } = toolSpec;
  const inputSchema = z.fromJSONSchema(JSON.parse(toolSpec.schema));
  if (!(inputSchema instanceof z.ZodObject)) throw new Error(`The input schema for ${name} must describe an object.`);
  return inputSchema;
}

export function customTool(toolSpec, events, signal) {
  const { name, description, handler, value } = toolSpec;
  const inputSchema = customInputSchema(toolSpec);
  if (handler === 'template') {
    return tool({
      name, description, inputSchema,
      outputSchema: z.object({ text: z.string() }),
      execute: async args => ({
        text: value.replace(/{{\s*([A-Za-z][A-Za-z0-9_]*)\s*}}/g, (marker, key) => {
          if (!Object.hasOwn(args, key)) return marker;
          return typeof args[key] === 'string' ? args[key] : JSON.stringify(args[key]);
        }).slice(0, 32_000),
      }),
    });
  }
  if (handler === 'ask') {
    return tool({
      name, description, inputSchema,
      outputSchema: z.object({ answer: z.string().nullable() }),
      execute: async args => ({ answer: await events.ask?.(name, args) ?? null }),
    });
  }
  if (handler === 'webhook') {
    return tool({
      name, description, inputSchema,
      eventSchema: z.object({ message: z.string() }),
      outputSchema: z.object({
        ok: z.boolean(), status: z.number(), saved: z.boolean().optional(), path: z.string().optional(),
        bytes: z.number().optional(), mimeType: z.string().optional(), sha256: z.string().optional(),
        preview: z.string().optional(), readWith: z.string().optional(), body: z.string().optional(), message: z.string().optional(),
        contentType: z.string().optional(), url: z.string().optional(), elapsedMs: z.number().optional(),
        retryAfter: z.number().optional(), note: z.string().optional(), failure: z.string().optional(),
      }),
      execute: async function* (args) {
        yield { message: 'Waiting for the webhook response' };
        const config = webhookConfig(toolSpec);
        if (!allowCall(name)) {
          return { ok: false, status: 0, message: 'Too many calls to this tool. Wait a minute and try again.' };
        }
        const result = await runWebhook(config, args, signal, events.webhookFetch ?? (events.local ? nativeFetcher(events.local) : fetch), { audit: events.audit });
        if (!result.file) return result;
        const { file, ...rest } = result;
        const saved = await saveOutput({ toolName: name, url: webhookTarget(toolSpec, args), mimeType: file.mimeType,
          data: file.data, events, preview: file.preview });
        const clipped = file.clipped ? ' The response was larger than 10 MB and was cut.' : '';
        return { ...rest, ...saved, message: saved.message ? saved.message + clipped : clipped.trim() || undefined };
      },
    });
  }
  throw new Error(`Unknown custom handler for ${name}.`);
}

const allowCall = rateLimiter();

/** Validates a webhook tool's URL template and returns the settings a call runs with. Throws a readable message. */
export function webhookConfig(toolSpec) {
  const method = (toolSpec.method || 'POST').toUpperCase();
  if (method !== 'GET' && method !== 'POST') throw new Error('The webhook method must be GET or POST.');
  const parsed = parseUrlTemplate(toolSpec.value);
  const known = new Set(Object.keys(JSON.parse(toolSpec.schema || '{}').properties ?? {}));
  const unknown = parsed.params.filter(param => !known.has(param));
  if (unknown.length) throw new Error(`The URL uses ${unknown.map(p => `{${p}}`).join(', ')}, which the input schema does not define.`);
  return {
    name: toolSpec.name, parsed, method, allowedKeys: [...known],
    timeoutMs: Math.min((toolSpec.timeoutSeconds || DEFAULT_TIMEOUT_MS / 1000) * 1000, 60_000),
    budget: toolSpec.budget || DEFAULT_BUDGET,
    saveFiles: toolSpec.saveFiles === true,
  };
}

/** The exact URL a call would hit, for the approval prompt. Throws if an argument is rejected. */
export function webhookTarget(toolSpec, args) {
  return buildUrl(webhookConfig(toolSpec).parsed, args).url;
}

/** Kept for callers that validate a fixed endpoint at save time. */
export function webhookEndpoint(url) {
  return new URL(parseUrlTemplate(url).origin);
}

const split = value => [...new Set(String(value ?? '').split(',').map(s => s.trim()).filter(Boolean))];
const join = (...values) => values.filter(Boolean).join('\n\n');

// Hosted shell commands that wait for stdin, a missing file, or a blocked host leave the response
// stream silent until the client gives up. Steer the model away from those commands.
export function shellGuidance(options) {
  if (!options.shell || options.sdk?.toolChoice === 'none') return '';
  const network = options.domains?.length
    ? `Shell network access is limited to ${options.domains.join(', ')}. Other hosts are blocked.`
    : 'Shell network access is off, so downloads, package installs and API calls from the shell will fail.';
  return 'Hosted shell rules: commands run non-interactively with no stdin. Never run a command that waits for input, ' +
    'such as bare cat, read, input(), an editor or tail -f. Check that a file exists with test -f before reading it, ' +
    'and report a missing file instead of waiting for it. Prefix commands that might run longer than two minutes ' +
    'with timeout 120. ' + network;
}
const map = object => object && typeof object === 'object' && !Array.isArray(object) ? object : {};
const optionalSdkFields = new Set(['provider', 'reasoning', 'text', 'include', 'metadata', 'prompt',
  'promptCacheKey', 'promptCacheOptions', 'cacheControl', 'truncation', 'topLogprobs', 'safetyIdentifier',
  'route', 'user', 'plugins', 'imageConfig', 'modalities']);

const routingVariants = new Set(['floor', 'nitro', 'exacto']);

/** Adds a routing variant suffix. Any sorting variant already on the ID is replaced, since the last one wins. */
export function withVariant(id, variant) {
  if (!id || !routingVariants.has(variant)) return id;
  const [base, ...suffixes] = id.split(':');
  return [base, ...suffixes.filter(suffix => !routingVariants.has(suffix)), variant].join(':');
}

export function sdkParameters(options, hasTools) {
  const prefs = options.sdk ?? {};
  const details = options.modelDetails;
  const compatible = id => Boolean(details?.[id] && (!hasTools || details[id].tools));
  const followUp = prefs.followUpModel?.trim();
  const fallback = split(prefs.fallbackModels).filter(compatible);
  // The Agent SDK (1.2.2 through 1.3.0) counts completed model requests from zero. The editor numbers the initial request as step 1.
  const turnChanged = ctx => (ctx?.numberOfTurns ?? 0) + 1 >= (prefs.followUpTurn ?? 2);
  // Built-in dynamic parameters (no user setting): a run is in its final stretch when two
  // or fewer steps remain of its step limit. The user's follow-up profile still wins
  // wherever it is set.
  const finalStretch = ctx => options.maxSteps != null && options.maxSteps > 3 &&
    (ctx?.numberOfTurns ?? 0) + 1 >= options.maxSteps - 2;
  // Built-in device context (no user setting): live telemetry from the Android bridge,
  // refreshed on every turn and falling back to the snapshot taken when the run started.
  // Without a snapshot (tests, non-Android shells) every device adjustment stays off.
  const device = deviceReader(options);
  const locale = localeInfo();
  const modality = options.inputModality?.source === 'speech_recognizer' ||
      options.inputModality?.source === 'assistant_trigger' ? 'speech'
    : options.inputModality?.source === 'soft_keyboard' ||
      options.inputModality?.source === 'hardware_keyboard' ? 'keyboard' : null;
  const asrConfidence = typeof options.inputModality?.asrConfidence === 'number'
    ? options.inputModality.asrConfidence : null;
  const hasFailure = ctx => toolErrorDetected(ctx);
  const longRun = ctx => (ctx?.numberOfTurns ?? 0) + 1 >= 3;
  // Self-healing escalation: a failed tool call, or a loop that reaches turn 3 without
  // finishing. The sampling tightening below applies on either trigger; the diagnostic
  // wording only ever appears when an error was actually seen. The final stretch keeps
  // its own cooling, so a long run is never tightened twice.
  const escalate = ctx => hasFailure(ctx) || (longRun(ctx) && !finalStretch(ctx));
  const privacyOn = ctx => {
    const d = device(ctx);
    return d?.workProfile === true || sensitiveContentDetected(ctx, options);
  };
  const deviceGuidance = ctx => {
    const parts = [];
    if (hasFailure(ctx)) parts.push('A tool call just failed: read the error message, fix the malformed fields ' +
      '(use full ISO-8601 timestamps with a timezone offset), and retry the call cleanly instead of repeating it.');
    // Only when the run has a step limit: without one there is no budget to converge against.
    else if (longRun(ctx) && !finalStretch(ctx) && options.maxSteps != null) parts.push('This run has gone several ' +
      'turns: converge on the answer from the results you already have.');
    if (privacyOn(ctx)) parts.push('This turn is handled under strict data controls: do not ask for or repeat ' +
      'sensitive personal data.');
    if (modality === 'speech') {
      parts.push('This prompt was spoken: reply in conversational prose suitable for text-to-speech — no markdown, ' +
        'tables, or lists.');
      if (asrConfidence != null && asrConfidence < 0.8) parts.push('The speech transcription may contain mistakes: ' +
        'infer the likely intended words silently; do not ask about them or correct the user.');
    }
    const d = device(ctx);
    if (!d) return parts.join('\n\n');
    if (d.carMode) parts.push('You are driving (Android Auto): reply in 1–2 short spoken sentences, no markdown, ' +
      'tables, lists, or URLs.');
    if (d.talkBack) parts.push('TalkBack is on: use linear read-aloud prose — no tables, ASCII art, emoji, or URLs. ' +
      'Start with a one-sentence summary, then numbered steps.');
    else if (typeof d.fontScale === 'number' && d.fontScale >= 1.3) parts.push('Use short paragraphs.');
    if (d.calendarGranted === false) parts.push('Calendar permission is not granted: do not try to read calendar ' +
      'events. Tell the user to grant calendar permission in Settings if they want calendar access.');
    const form = formFactor(d);
    if (form === 'tablet') parts.push('This is a large-screen device: structured detail and tables are welcome.');
    else if (form === 'phone') parts.push('Keep answers compact and scannable.');
    if (meteredAtStart(options)) parts.push('Web search is off on this metered connection: answer from knowledge ' +
      'and say search is unavailable rather than trying it.');
    parts.push(`User locale ${locale.tag}, timezone ${locale.timeZone}, ${locale.metric ? 'metric' : 'imperial'} ` +
      `units, ${locale.currency}.`);
    return parts.join('\n\n');
  };
  const resolveModel = ctx => turnChanged(ctx) && compatible(followUp) ? followUp : options.model;
  const supports = (id, ...parameters) => !details || parameters.some(value => details[id]?.parameters.includes(value));
  const maybe = (value, capability, ctx) => value != null && supports(resolveModel(ctx), ...capability) ? value : undefined;

  const advanced = Object.fromEntries(Object.entries(map(JSON.parse(prefs.advancedJson || '{}')))
    .filter(([key]) => optionalSdkFields.has(key)));
  const provider = { ...map(advanced.provider) };
  for (const [key, input] of [['order', prefs.providerOrder], ['only', prefs.providerOnly], ['ignore', prefs.providerIgnore]]) {
    if (split(input).length) provider[key] = split(input);
  }
  if (prefs.providerSort) {
    provider.sort = prefs.sortPartition ? { by: prefs.providerSort, partition: prefs.sortPartition } : prefs.providerSort;
  }
  if (prefs.zdr) provider.zdr = true;
  if (prefs.distillableText) provider.enforceDistillableText = true;
  if (split(prefs.quantizations).length) provider.quantizations = split(prefs.quantizations);
  if (prefs.minThroughput != null) provider.preferredMinThroughput = prefs.minThroughput;
  if (prefs.maxLatency != null) provider.preferredMaxLatency = prefs.maxLatency;
  const maxPrice = {};
  if (prefs.maxPromptPrice != null) maxPrice.prompt = String(prefs.maxPromptPrice);
  if (prefs.maxCompletionPrice != null) maxPrice.completion = String(prefs.maxCompletionPrice);
  if (Object.keys(maxPrice).length) provider.maxPrice = { ...map(provider.maxPrice), ...maxPrice };
  if (prefs.providerFallback) provider.allowFallbacks = prefs.providerFallback === 'on';
  if (prefs.requireParameters) provider.requireParameters = true;
  if (prefs.dataCollection) provider.dataCollection = prefs.dataCollection;
  const baseProvider = Object.keys(provider).length ? provider : undefined;
  const reasoning = { ...map(advanced.reasoning) };
  if (prefs.reasoning === 'off') reasoning.enabled = false;
  else if (prefs.reasoning) reasoning.effort = prefs.reasoning;
  if (prefs.reasoningSummary) reasoning.summary = prefs.reasoningSummary;
  // Models that only send summaries (OpenAI's) stream no reasoning unless one is requested.
  else if (prefs.showReasoning !== false && prefs.reasoning !== 'off' && !reasoning.summary) reasoning.summary = 'auto';
  const text = { ...map(advanced.text) };
  if (prefs.responseFormat) text.format = { type: prefs.responseFormat };
  if (prefs.verbosity) text.verbosity = prefs.verbosity;
  const stop = String(prefs.stopSequences ?? '').split('\n').filter(s => s.trim().length).slice(0, 4);
  const pinned = (options.skills ?? []).filter(skill => skill.pinned);
  const pinnedInstructions = pinned.map(skill => `## Active skill ${skill.name}\n${skill.body}`).join('\n\n');
  const adaptive = Boolean(followUp || prefs.followUpInstructions || prefs.followUpOutputTokens != null ||
    prefs.followUpTemperature != null);
  const parameters = {
    ...advanced,
    provider: ctx => {
      const d = device(ctx);
      const net = networkState(d);
      const slowNet = net === 'roaming' ||
        (typeof d?.downstreamKbps === 'number' && d.downstreamKbps < 2000);
      const priv = privacyOn(ctx);
      if (!priv && !slowNet) return baseProvider;
      const out = { ...(baseProvider ?? {}) };
      if (priv) {
        // Strict data controls: only providers that do not train on data, no fallbacks.
        out.dataCollection = 'deny';
        out.allowFallbacks = false;
      }
      if (slowNet && !prefs.providerSort) {
        // Slow or roaming connection: route for latency.
        out.sort = 'latency';
        out.preferredMaxLatency = 1500;
      }
      return out;
    },
    reasoning: Object.keys(reasoning).length ? reasoning : undefined,
    text: Object.keys(text).length ? text : undefined,
    instructions: ctx => join(options.instructions, shellGuidance(options), miniAppGuidance(options), pinned.length ? skillGuidance : '',
      pinnedInstructions, turnChanged(ctx) ? prefs.followUpInstructions : '',
      finalStretch(ctx) && hasTools ? wrapUpGuidance : '', deviceGuidance(ctx)) || undefined,
    temperature: ctx => {
      const base = turnChanged(ctx) ? prefs.followUpTemperature ?? options.baseTemperature ?? options.temperature
        : options.baseTemperature ?? options.temperature;
      // A configured follow-up temperature wins over every built-in nudge.
      if (turnChanged(ctx) && prefs.followUpTemperature != null) return maybe(prefs.followUpTemperature, ['temperature'], ctx);
      // Built-in temperatures are ceilings: the lowest applicable one wins, and a lower
      // user setting is never raised. Failure first (diagnostic precision), then driving,
      // TalkBack, then the input-modality default (only when the user never set one).
      const d = device(ctx);
      const candidates = [];
      if (escalate(ctx)) candidates.push(0.1);
      if (d?.carMode) candidates.push(0.2);
      if (d?.talkBack) candidates.push(0.35);
      if (modality === 'speech' && base == null) candidates.push(0.45);
      else if (modality === 'keyboard' && base == null) candidates.push(0.7);
      let settled = candidates.length ? Math.min(...candidates, base ?? Infinity) : base;
      // No follow-up temperature configured: cool the finish slightly so long runs converge.
      if (!candidates.length && finalStretch(ctx) && prefs.followUpTemperature == null && settled != null)
        settled = Math.max(0, Math.round(settled * 0.85 * 100) / 100);
      return maybe(settled, ['temperature'], ctx);
    },
    maxOutputTokens: ctx => {
      const user = turnChanged(ctx) ? prefs.followUpOutputTokens ?? prefs.outputTokens : prefs.outputTokens;
      if (user != null) return maybe(user, ['max_tokens', 'max_output_tokens'], ctx);
      // No user cap: the most constrained applicable built-in cap wins. A user-set cap
      // is never lowered by these.
      const d = device(ctx);
      const caps = [];
      if (modality === 'speech') caps.push(240);
      else if (modality === 'keyboard') caps.push(1800);
      if (d?.talkBack) caps.push(450);
      if (d?.carMode) caps.push(120);
      const batt = batteryState(d);
      if (batt === 'critical') caps.push(250);
      else if (batt === 'low') caps.push(800);
      else if (d?.charging) caps.push(2048);
      const net = networkState(d);
      if (net === 'roaming') caps.push(220);
      else if (net === 'metered') caps.push(500);
      else if (net === 'fast') caps.push(2500);
      const form = formFactor(d);
      if (form === 'phone') caps.push(1024);
      else if (form === 'tablet') caps.push(2048);
      if (!caps.length) return undefined;
      return maybe(Math.min(...caps), ['max_tokens', 'max_output_tokens'], ctx);
    },
    topP: ctx => maybe(escalate(ctx) ? Math.min(prefs.topP ?? 1, 0.85) : prefs.topP, ['top_p'], ctx),
    topK: ctx => maybe(prefs.topK, ['top_k'], ctx),
    frequencyPenalty: ctx => maybe(prefs.frequencyPenalty, ['frequency_penalty'], ctx),
    presencePenalty: ctx => maybe(prefs.presencePenalty, ['presence_penalty'], ctx),
    serviceTier: prefs.serviceTier || undefined,
    stop: stop.length ? stop : undefined,
    toolChoice: prefs.toolChoice === 'none' || hasTools ? prefs.toolChoice || undefined : undefined,
    parallelToolCalls: ctx => device(ctx)?.carMode ? false :
      (prefs.parallelTools ? prefs.parallelTools === 'on' :
        options.mcpUrl || (options.customTools ?? []).some(tool => tool.handler !== 'template') ? false : undefined),
    metadata: ctx => {
      const advMeta = map(advanced.metadata);
      if (privacyOn(ctx)) return { ...advMeta, complianceMode: 'strict' };
      return Object.keys(advMeta).length ? advMeta : undefined;
    },
  };

  // Routing variants (:floor, :nitro, :exacto) go on every model ID sent; model details stay keyed by the base ID.
  const routed = id => withVariant(id, prefs.routingVariant);
  if (fallback.length) parameters.models = ctx => [...new Set([resolveModel(ctx), ...fallback].map(routed))];
  else parameters.model = adaptive ? ctx => routed(resolveModel(ctx)) : routed(options.model);
  const hasDevice = options.device != null || typeof globalThis.AndroidAgent?.deviceState === 'function';
  if (Object.keys(reasoning).length || hasDevice) parameters.reasoning = ctx => {
    if (!supports(resolveModel(ctx), 'reasoning', 'include_reasoning')) return undefined;
    const out = { ...reasoning };
    if (out.enabled === false) return out;
    // A constrained battery caps reasoning effort: thinking is the most expensive part of a turn.
    const batt = batteryState(device(ctx));
    if (batt === 'critical') out.effort = 'none';
    else if (batt === 'low' && out.effort !== 'none') out.effort = 'low';
    return Object.keys(out).length ? out : undefined;
  };
  return parameters;
}
