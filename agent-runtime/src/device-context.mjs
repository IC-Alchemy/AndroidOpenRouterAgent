// Built-in device context for the agent runtime's dynamic parameters.
//
// The Android app supplies a live read-only telemetry snapshot two ways:
//   - `globalThis.AndroidAgent.deviceState()` — a synchronous WebView bridge call,
//     read fresh on every turn (battery, network, driving, TalkBack, permissions...).
//   - `options.device` — the same snapshot taken when the run started, sent in the
//     run options; the fallback when the bridge is absent.
// Outside Android (tests, desktop shells) there is no bridge and no snapshot, so
// every helper here degrades to "unknown" and the built-in adjustments stay off.
// Production code never ships mock device data: an unknown signal means no
// adjustment, not a fabricated value.

const SENSITIVE_PATTERNS = [
  /\b\d{3}-\d{2}-\d{4}\b/, // US Social Security number
  /\b(?:\d[ -]?){13,19}\b/, // card-like number runs
  /\baccount\s*(number|no\.?)\b/i,
  /\bsalary\b/i,
  /\bdiagnos(is|ed|ing)\b/i,
  /\bprescription\b/i,
  /\bpassword\b/i,
  /\bssn\b/i,
  /\bsocial\s*security\b/i,
];

const TOOL_ERROR_PATTERNS = [
  /"ok"\s*:\s*false/,
  /"error"\s*:/,
  /INVALID_DATETIME_FORMAT/i,
];

/** Locale, timezone, units and currency from the runtime's Intl data. Always available. */
export function localeInfo() {
  try {
    const resolved = Intl.DateTimeFormat().resolvedOptions();
    const currency = Intl.NumberFormat().resolvedOptions().currency ?? 'USD';
    const tag = resolved.locale ?? 'en-US';
    const metric = !/^(en-US|en-LR|en-MM)\b/i.test(tag);
    return { tag, timeZone: resolved.timeZone ?? 'UTC', metric, currency };
  } catch {
    return { tag: 'en-US', timeZone: 'UTC', metric: false, currency: 'USD' };
  }
}

/** Live snapshot first, run-start snapshot second, null when neither exists. Never throws. */
export function readDeviceSnapshot(options) {
  try {
    const bridge = globalThis.AndroidAgent;
    if (typeof bridge?.deviceState === 'function') {
      const parsed = JSON.parse(bridge.deviceState());
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) return parsed;
    }
  } catch {
    // Fall through to the run-start snapshot.
  }
  const snapshot = options?.device;
  return snapshot && typeof snapshot === 'object' && !Array.isArray(snapshot) ? snapshot : null;
}

/** One bridge read per turn: every dynamic parameter function for a turn shares it. */
export function deviceReader(options) {
  let turn = -1;
  let cached = null;
  return ctx => {
    const n = ctx?.numberOfTurns ?? 0;
    if (n === turn) return cached;
    turn = n;
    cached = readDeviceSnapshot(options);
    return cached;
  };
}

export function batteryState(device) {
  if (!device) return 'unknown';
  if (device.powerSave || device.thermal === 'severe' || device.thermal === 'critical') return 'critical';
  if (!device.charging && typeof device.batteryLevel === 'number') {
    if (device.batteryLevel <= 15) return 'critical';
    if (device.batteryLevel < 20) return 'low';
  }
  return 'ok';
}

export function networkState(device) {
  if (!device) return 'unknown';
  if (device.network === 'none') return 'offline';
  if (device.roaming) return 'roaming';
  if (device.metered) return 'metered';
  return 'fast';
}

export function formFactor(device) {
  if (!device || typeof device.smallestWidthDp !== 'number') return 'unknown';
  return device.smallestWidthDp >= 600 ? 'tablet' : 'phone';
}

/** Whether the run started on a metered or roaming connection (run-start snapshot only). */
export function meteredAtStart(options) {
  const state = networkState(options?.device ?? null);
  return state === 'metered' || state === 'roaming';
}

/** The request being sent this turn. Undefined on turn 1; the tail carries the latest tool results. */
export function turnItems(ctx) {
  const input = ctx?.turnRequest?.input;
  if (typeof input === 'string') return [input];
  if (!Array.isArray(input)) return [];
  const outputs = input.filter(item => item && typeof item === 'object' && item.type === 'function_call_output');
  return (outputs.length ? outputs : input).slice(-3);
}

export function turnText(ctx) {
  try {
    // A tool result's output is a raw string, so scan it as-is: stringifying the whole
    // item would escape its quotes and hide the error markers.
    return turnItems(ctx).map(item => typeof item === 'string' ? item
      : typeof item.output === 'string' ? item.output : JSON.stringify(item)).join('\n');
  } catch {
    return '';
  }
}

/** A tool call failed on an earlier turn: structured error markers in the recent tool outputs. */
export function toolErrorDetected(ctx) {
  return TOOL_ERROR_PATTERNS.some(pattern => pattern.test(turnText(ctx)));
}

function recentInputText(ctx) {
  const input = ctx?.turnRequest?.input;
  if (typeof input === 'string') return input;
  if (!Array.isArray(input)) return '';
  try {
    return JSON.stringify(input.slice(-3));
  } catch {
    return '';
  }
}

/**
 * Sensitive personal data in the recent turn input or the current prompt.
 * Fail-safe: a scan error counts as sensitive, so the strict routing applies.
 */
export function sensitiveContentDetected(ctx, options) {
  try {
    const text = recentInputText(ctx) + ' ' + String(options?.prompt ?? '');
    return SENSITIVE_PATTERNS.some(pattern => pattern.test(text));
  } catch {
    return true;
  }
}
