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
test('HTTP request returns the status, headers and parsed body the app sent back', async () => {
  let approvalUrl, sent;
  const tools = builtinTools({ appActions: true }, {
    approval: async (_name, _args, url) => { approvalUrl = url; return true; },
    appAction: async (_name, args) => {
      sent = args;
      return { ok: true, status: 201, statusText: 'Created', url: args.url, redirects: [], headers: [['Content-Type', 'application/json'], ['X-Rate-Limit', '9']],
        bodyBase64: Buffer.from('{"id":7}').toString('base64'), truncated: false };
    },
  });
  const reply = await find(tools, 'http_request')({ url: 'https://example.com/items', method: 'PUT', query: { token: 'abc' }, json: { name: 'x' } });
  assert.equal(sent.method, 'PUT');
  assert.equal(sent.headers['Content-Type'], 'application/json');
  assert.equal(approvalUrl, 'https://example.com/items?token=%5Bredacted%5D');
  assert.equal(reply.status, 201);
  assert.equal(reply.headers['x-rate-limit'], '9');
  assert.deepEqual(reply.json, { id: 7 });
});
test('HTTP request refuses a connection header without asking', async () => {
  let asked = false;
  const tools = builtinTools({ appActions: true }, { approval: async () => { asked = true; return true; }, appAction: async () => ({ ok: true }) });
  const reply = await find(tools, 'http_request')({ url: 'https://example.com', headers: { Host: 'other.example' } });
  assert.equal(reply.ok, false);
  assert.equal(asked, false);
});
