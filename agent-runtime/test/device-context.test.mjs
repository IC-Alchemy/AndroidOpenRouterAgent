// Built-in dynamic parameters driven by the live Android device snapshot:
// battery/thermal, network, driving, TalkBack, form factor, privacy, input
// modality, and tool-failure self-healing. The snapshot comes from the
// AndroidAgent bridge or the run options; with neither, every adjustment stays off.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { sdkParameters } from '../src/customization.mjs';
import { buildTools } from '../src/runtime.mjs';

const details = {
  'a/m': { tools: true, parameters: ['temperature', 'max_tokens', 'max_output_tokens', 'top_p', 'reasoning'] },
};
const baseDevice = {
  batteryLevel: 80, charging: true, powerSave: false, deviceIdle: false, thermal: 'none',
  network: 'wifi', metered: false, roaming: false, downstreamKbps: 50000,
  carMode: false, talkBack: false, fontScale: 1, smallestWidthDp: 800, dnd: false,
  localHour: 14, calendarGranted: true, workProfile: false, foreground: true,
};

const call = (overrides = {}) => sdkParameters({
  model: 'a/m', modelDetails: details, sdk: {}, instructions: 'Base.',
  ...overrides,
}, true);

function withBridge(snapshot, run) {
  const before = globalThis.AndroidAgent;
  let reads = 0;
  globalThis.AndroidAgent = { deviceState: () => { reads += 1; return JSON.stringify(snapshot); } };
  try {
    return run(() => reads);
  } finally {
    if (before === undefined) delete globalThis.AndroidAgent;
    else globalThis.AndroidAgent = before;
  }
}

test('no device signal means no built-in adjustment', () => {
  const params = call({ temperature: 1 });
  assert.equal(params.instructions({ numberOfTurns: 0 }), 'Base.');
  assert.equal(params.temperature({ numberOfTurns: 0 }), 1);
  assert.equal(params.maxOutputTokens({ numberOfTurns: 0 }), undefined);
  assert.equal(params.topP({ numberOfTurns: 0 }), undefined);
  assert.equal(params.provider({ numberOfTurns: 0 }), undefined);
  assert.equal(params.metadata({ numberOfTurns: 0 }), undefined);
});

test('battery state caps tokens and reasoning effort', () => {
  const critical = call({ device: { ...baseDevice, batteryLevel: 10, charging: false } });
  assert.equal(critical.maxOutputTokens({ numberOfTurns: 0 }), 250);
  assert.deepEqual(critical.reasoning({ numberOfTurns: 0 }), { summary: 'auto', effort: 'none' });
  const powerSave = call({ device: { ...baseDevice, powerSave: true } });
  assert.equal(powerSave.maxOutputTokens({ numberOfTurns: 0 }), 250);
  assert.deepEqual(powerSave.reasoning({ numberOfTurns: 0 }), { summary: 'auto', effort: 'none' });
  const low = call({ device: { ...baseDevice, batteryLevel: 18, charging: false } });
  assert.equal(low.maxOutputTokens({ numberOfTurns: 0 }), 800);
  assert.deepEqual(low.reasoning({ numberOfTurns: 0 }), { summary: 'auto', effort: 'low' });
  // Charging and healthy: the tablet cap, not the battery cap, is the limit.
  const ok = call({ device: baseDevice });
  assert.equal(ok.maxOutputTokens({ numberOfTurns: 0 }), 2048);
  assert.deepEqual(ok.reasoning({ numberOfTurns: 0 }), { summary: 'auto' });
});

test('roaming and slow networks route for latency and shrink token caps', () => {
  const roaming = call({ device: { ...baseDevice, network: 'cellular', roaming: true } });
  assert.deepEqual(roaming.provider({ numberOfTurns: 0 }), { sort: 'latency', preferredMaxLatency: 1500 });
  assert.equal(roaming.maxOutputTokens({ numberOfTurns: 0 }), 220);
  const metered = call({ device: { ...baseDevice, network: 'cellular', metered: true } });
  assert.equal(metered.provider({ numberOfTurns: 0 }), undefined);
  assert.equal(metered.maxOutputTokens({ numberOfTurns: 0 }), 500);
  const slow = call({ device: { ...baseDevice, downstreamKbps: 1500 } });
  assert.deepEqual(slow.provider({ numberOfTurns: 0 }), { sort: 'latency', preferredMaxLatency: 1500 });
  // A user-chosen provider sort wins over the built-in latency routing.
  const userSort = call({ sdk: { providerSort: 'price' }, device: { ...baseDevice, roaming: true } });
  assert.equal(userSort.provider({ numberOfTurns: 0 }).sort, 'price');
  // A user-set token cap is never lowered by the built-in network cap.
  const userCap = call({ sdk: { outputTokens: 3000 }, device: { ...baseDevice, roaming: true } });
  assert.equal(userCap.maxOutputTokens({ numberOfTurns: 0 }), 3000);
});

test('driving forces short spoken replies and no parallel tool calls', () => {
  const driving = call({ temperature: 1, device: { ...baseDevice, carMode: true } });
  assert.match(driving.instructions({ numberOfTurns: 0 }), /driving \(Android Auto\)/);
  assert.equal(driving.temperature({ numberOfTurns: 0 }), 0.2);
  assert.equal(driving.maxOutputTokens({ numberOfTurns: 0 }), 120);
  assert.equal(driving.parallelToolCalls({ numberOfTurns: 0 }), false);
});

test('TalkBack and large font change the reply shape', () => {
  const talkBack = call({ device: { ...baseDevice, talkBack: true } });
  assert.match(talkBack.instructions({ numberOfTurns: 0 }), /TalkBack is on/);
  assert.equal(talkBack.temperature({ numberOfTurns: 0 }), 0.35);
  assert.equal(talkBack.maxOutputTokens({ numberOfTurns: 0 }), 450);
  const bigFont = call({ device: { ...baseDevice, fontScale: 1.5 } });
  assert.match(bigFont.instructions({ numberOfTurns: 0 }), /short paragraphs/);
});

test('form factor sets the token cap and the reply shape', () => {
  const tablet = call({ device: baseDevice });
  assert.match(tablet.instructions({ numberOfTurns: 0 }), /large-screen/);
  assert.equal(tablet.maxOutputTokens({ numberOfTurns: 0 }), 2048);
  const phone = call({ device: { ...baseDevice, smallestWidthDp: 400 } });
  assert.match(phone.instructions({ numberOfTurns: 0 }), /compact and scannable/);
  assert.equal(phone.maxOutputTokens({ numberOfTurns: 0 }), 1024);
});

test('locale, timezone and units are injected into the instructions', () => {
  const params = call({ device: baseDevice });
  assert.match(params.instructions({ numberOfTurns: 0 }),
    /locale \S+, timezone \S+, (metric|imperial) units, [A-Z]{3}/);
});

test('a denied calendar permission is named in the instructions', () => {
  const params = call({ device: { ...baseDevice, calendarGranted: false } });
  assert.match(params.instructions({ numberOfTurns: 0 }), /Calendar permission is not granted/);
});

test('privacy routing applies on a work profile or sensitive content', () => {
  const work = call({ device: { ...baseDevice, workProfile: true } });
  assert.deepEqual(work.provider({ numberOfTurns: 0 }), { dataCollection: 'deny', allowFallbacks: false });
  assert.deepEqual(work.metadata({ numberOfTurns: 0 }), { complianceMode: 'strict' });
  assert.match(work.instructions({ numberOfTurns: 0 }), /strict data controls/);
  const sensitive = call({ prompt: 'My salary is 120000 and my diagnosis is listed here' });
  assert.deepEqual(sensitive.provider({ numberOfTurns: 0 }), { dataCollection: 'deny', allowFallbacks: false });
  assert.deepEqual(sensitive.metadata({ numberOfTurns: 0 }), { complianceMode: 'strict' });
  const plain = call({ prompt: 'What is the weather in Denver?' });
  assert.equal(plain.provider({ numberOfTurns: 0 }), undefined);
  assert.equal(plain.metadata({ numberOfTurns: 0 }), undefined);
});

test('voice modality speaks plainly at 240 tokens; keyboard restores markdown and depth', () => {
  const voice = call({ inputModality: { source: 'speech_recognizer' } });
  assert.match(voice.instructions({ numberOfTurns: 0 }), /suitable for text-to-speech/);
  assert.equal(voice.temperature({ numberOfTurns: 0 }), 0.45);
  assert.equal(voice.maxOutputTokens({ numberOfTurns: 0 }), 240);
  const lowAsr = call({ inputModality: { source: 'speech_recognizer', asrConfidence: 0.7 } });
  assert.match(lowAsr.instructions({ numberOfTurns: 0 }), /infer the likely intended words silently/);
  const confident = call({ inputModality: { source: 'speech_recognizer', asrConfidence: 0.95 } });
  assert.doesNotMatch(confident.instructions({ numberOfTurns: 0 }), /infer the likely intended words/);
  const typed = call({ inputModality: { source: 'soft_keyboard' } });
  assert.equal(typed.temperature({ numberOfTurns: 0 }), 0.7);
  assert.equal(typed.maxOutputTokens({ numberOfTurns: 0 }), 1800);
  // A temperature the user set is never lowered by the voice default.
  const userTemp = call({ temperature: 1, baseTemperature: 1, inputModality: { source: 'speech_recognizer' } });
  assert.equal(userTemp.temperature({ numberOfTurns: 0 }), 1);
});

test('a failed tool call escalates sampling and adds diagnostic guidance', () => {
  const ctx = {
    numberOfTurns: 1,
    turnRequest: { input: [{ type: 'function_call_output',
      output: '{"ok": false, "error": "INVALID_DATETIME_FORMAT: Expected full ISO-8601 timestamp"}' }] },
  };
  const params = call({ temperature: 1, device: baseDevice });
  assert.equal(params.temperature(ctx), 0.1);
  assert.equal(params.topP(ctx), 0.85);
  assert.match(params.instructions(ctx), /read the error message, fix the malformed fields/);
  // Turn 3 without an error converges, but gets no diagnostic wording.
  const longRun = call({ temperature: 1, maxSteps: 20, device: baseDevice });
  assert.equal(longRun.temperature({ numberOfTurns: 2 }), 0.1);
  assert.match(longRun.instructions({ numberOfTurns: 2 }), /converge on the answer/);
  assert.doesNotMatch(longRun.instructions({ numberOfTurns: 2 }), /read the error message/);
  // Turn 1 with no error is untouched.
  const clean = call({ temperature: 1 });
  assert.equal(clean.temperature({ numberOfTurns: 0 }), 1);
  assert.equal(clean.topP({ numberOfTurns: 0 }), undefined);
});

test('a user-set follow-up temperature wins over failure escalation', () => {
  const ctx = { numberOfTurns: 1,
    turnRequest: { input: [{ type: 'function_call_output', output: '{"ok": false}' }] } };
  const params = call({ temperature: 1, sdk: { followUpTemperature: 0.9 } });
  assert.equal(params.temperature(ctx), 0.9);
});

test('the bridge is read once per turn, and the run-start snapshot is the fallback', () => {
  withBridge(baseDevice, reads => {
    const params = call({});
    params.instructions({ numberOfTurns: 0 });
    params.temperature({ numberOfTurns: 0 });
    params.maxOutputTokens({ numberOfTurns: 0 });
    assert.equal(reads(), 1);
    params.instructions({ numberOfTurns: 1 });
    assert.equal(reads(), 2);
  });
  const before = globalThis.AndroidAgent;
  globalThis.AndroidAgent = { deviceState: () => { throw new Error('bridge down'); } };
  try {
    const params = call({ device: baseDevice });
    assert.match(params.instructions({ numberOfTurns: 0 }), /large-screen/);
  } finally {
    if (before === undefined) delete globalThis.AndroidAgent;
    else globalThis.AndroidAgent = before;
  }
});

test('the final stretch still cools the finish, and failure still escalates inside it', () => {
  const params = call({ temperature: 1, maxSteps: 5, device: baseDevice });
  // Turn 4 of 5: the final stretch cools 1.0 to 0.85.
  assert.equal(params.temperature({ numberOfTurns: 3 }), 0.85);
  // A tool error in the final stretch still escalates to the diagnostic sampling.
  const ctx = { numberOfTurns: 3,
    turnRequest: { input: [{ type: 'function_call_output', output: '{"ok": false}' }] } };
  assert.equal(params.temperature(ctx), 0.1);
  assert.match(params.instructions(ctx), /read the error message/);
});

test('a denied calendar permission removes the calendar tool and it is blocked at call time', async () => {
  const events = { approval: async () => true, appAction: async () => ({}) };
  const denied = buildTools({
    model: 'a/m', modelDetails: details, sdk: {}, appActions: true,
    device: { ...baseDevice, calendarGranted: false },
  }, events, new AbortController().signal);
  assert.ok(!denied.some(tool => tool.function?.name === 'calendar'));
  const granted = buildTools({
    model: 'a/m', modelDetails: details, sdk: {}, appActions: true, device: baseDevice,
  }, events, new AbortController().signal);
  assert.ok(granted.some(tool => tool.function?.name === 'calendar'));
});

test('web search is off on a metered connection at run start', () => {
  const events = { approval: async () => true };
  const metered = buildTools({
    model: 'a/m', modelDetails: details, sdk: {}, webSearch: true,
    device: { ...baseDevice, network: 'cellular', metered: true },
  }, events, new AbortController().signal);
  assert.ok(!metered.some(tool => tool.id === 'server:openrouter:web_search'));
  const wifi = buildTools({
    model: 'a/m', modelDetails: details, sdk: {}, webSearch: true, device: baseDevice,
  }, events, new AbortController().signal);
  assert.ok(wifi.some(tool => tool.id === 'server:openrouter:web_search'));
});
