import assert from 'node:assert/strict';
import test from 'node:test';
import { readFile } from 'node:fs/promises';
import { StreamEvents$inboundSchema } from '@openrouter/sdk/models';
import { runAgent } from '../src/runtime.mjs';

// These Responses streams are what Android's ChatStreamTranslator makes from the matching *.chat.sse fixtures.
// ChatCompletionsStreamTest checks the translator still produces them; this file checks the SDK accepts them.
const fixture = name => readFile(new URL(`./fixtures/chat-completions/${name}.responses.sse`, import.meta.url), 'utf8');

function blocks(text) {
  return text.split('\n\n').filter(Boolean).map(block => {
    const lines = block.split('\n');
    return {
      event: lines.find(line => line.startsWith('event: '))?.slice(7),
      data: lines.find(line => line.startsWith('data: ')).slice(6),
    };
  });
}

const sse = text => new Response(text, { headers: { 'Content-Type': 'text/event-stream' } });

for (const name of ['tool-call', 'answer', 'length', 'error']) {
  test(`every translated ${name} event matches the SDK stream schema`, async () => {
    const parsed = blocks(await fixture(name));
    assert.equal(parsed.at(-1).data, '[DONE]');
    parsed.slice(0, -1).forEach(({ event, data }, index) => {
      const value = StreamEvents$inboundSchema.parse(JSON.parse(data));
      assert.notEqual(value.isUnknown, true, `${name} event ${index} (${event}) did not match its schema`);
      assert.equal(value.type, event);
      assert.equal(value.sequenceNumber, index);
    });
  });
}

const base = {
  apiKey: 'mock-key', history: [], model: 'mock/tool-capable', prompt: 'Read the plan',
  sessionId: 'chat-completions', maxSteps: 4, maxCost: 0.25,
};

test('the agent runs a tool call and an answer from translated Chat Completions streams', async () => {
  const rounds = [await fixture('tool-call'), await fixture('answer')];
  const requests = [];
  const calls = [];
  const deltas = [];
  const updates = [];
  const events = {
    fetcher: async request => {
      requests.push(await request.json());
      return sse(rounds[requests.length - 1]);
    },
    text: text => deltas.push(text),
    update: update => updates.push(update),
    appAction: async (name, args) => {
      calls.push([name, args]);
      return { path: args.path, text: 'Plan contents' };
    },
  };
  const result = await runAgent({ ...base, appActions: true, projectFolder: 'projects/p1' }, events,
    new AbortController().signal);
  assert.deepEqual(calls, [['read_project_file', { path: 'notes/plan.md' }]]);
  assert.equal(requests.length, 2);
  const output = requests[1].input.find(item => item.type === 'function_call_output');
  assert.equal(output.call_id, 'call_read');
  assert.match(output.output, /Plan contents/);
  assert.equal(deltas.join(''), 'The plan is ready — ship it ✅.');
  assert.equal(result.response.status, 'completed');
  assert.equal(result.response.output_text, 'The plan is ready — ship it ✅.');
  assert.equal(result.response.usage.input_tokens, 320);
  assert.equal(result.response.usage.output_tokens, 39);
  assert.ok(Math.abs(result.response.usage.cost - 0.00072) < 1e-12);
  assert.ok(updates.some(update => update.kind === 'reasoning' && update.text.includes('I\'ll read it.')));
  assert.ok(updates.some(update => update.kind === 'tool' && update.id === 'call_read'));
});

test('a translated length stop reaches the agent as an incomplete response', async () => {
  const stream = await fixture('length');
  const result = await runAgent(base, { fetcher: async () => sse(stream), text() {} },
    new AbortController().signal);
  assert.equal(result.response.status, 'incomplete');
  assert.equal(result.response.incomplete_details.reason, 'max_output_tokens');
  assert.equal(result.response.output_text, 'This answer is cut');
});

test('a translated provider error fails the run with its message', async () => {
  const stream = await fixture('error');
  await assert.rejects(
    runAgent(base, { fetcher: async () => sse(stream), text() {} }, new AbortController().signal),
    /Upstream provider overloaded/);
});
