import test from 'node:test';
import assert from 'node:assert/strict';
import { builtinTools } from '../src/builtin-tools.mjs';

const find = (tools, name) => tools.find(t => t.function.name === name).function.execute;
test('ask_user waits for the answer and represents a skipped question', async () => {
  let answer;
  const tools = builtinTools({}, { ask: () => new Promise(resolve => { answer = resolve; }) });
  const pending = find(tools, 'ask_user')({ question: 'Which one?' });
  answer('blue');
  assert.deepEqual(await pending, { answer: 'blue', skipped: false });
  assert.deepEqual(await find(builtinTools({}, { ask: async () => null }), 'ask_user')({ question: 'Which?' }), { answer: null, skipped: true });
});
test('writes and network calls require approval; reads do not', async () => {
  const calls = [];
  const tools = builtinTools({ appActions: true }, { approval: async () => false, appAction: async (name,args) => { calls.push(name); return args; } });
  assert.equal((await find(tools, 'http_request')({ url: 'https://example.com', method: 'GET' })).declined, true);
  assert.equal((await find(tools, 'memory_write')({ key: 'k', text: 'v' })).declined, true);
  await find(tools, 'memory_search')({ query: 'k' });
  assert.deepEqual(calls, ['memory_search']);
});
test('HTTP approval masks authorization but passes original only after approval', async () => {
  let preview, actual;
  const tools = builtinTools({ appActions: true }, {
    approval: async (_name, args) => { preview = args; return true; },
    appAction: async (_name, args) => { actual = args; return { ok: true }; },
  });
  await find(tools, 'http_request')({ url: 'https://example.com', method: 'POST', headers: { Authorization: 'Bearer secret' }, body: '{}' });
  assert.equal(preview.headers.Authorization, '[redacted]');
  assert.equal(actual.headers.Authorization, 'Bearer secret');
});
