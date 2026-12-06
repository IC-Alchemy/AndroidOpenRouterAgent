import assert from 'node:assert/strict';
import test from 'node:test';
import { buildTools } from '../src/runtime.mjs';

const signal = new AbortController().signal;
const named = (tools, name) => tools.find(item => item.function?.name === name);

test('list_agent_resources reports custom tools, skills, app tools and limits', async () => {
  const options = {
    appActions: true, model: 'm', maxSteps: 12, maxCost: 0.5,
    customTools: [
      { name: 'by_doi', description: 'Look up a DOI', handler: 'webhook', method: 'GET', value: 'https://api.crossref.org/works/{doi+}',
        schema: '{"type":"object","properties":{"doi":{"type":"string"}},"required":["doi"]}' },
      { name: 'fmt', description: 'Format', handler: 'template', value: 'x', schema: '{"type":"object","properties":{}}' },
    ],
    skills: [{ name: 'notes', description: 'Take  notes\nwell', pinned: true, body: 'secret body' }],
    webSearch: true,
  };
  const tools = buildTools(options, { appAction: async () => ({}) }, signal);
  const result = await named(tools, 'list_agent_resources').function.execute({}, { numberOfTurns: 0 });
  assert.deepEqual(result.customTools[0], { name: 'by_doi', handler: 'webhook', description: 'Look up a DOI',
    host: 'api.crossref.org', method: 'GET', params: ['doi'], saveFiles: false });
  assert.equal(result.customTools[1].handler, 'template');
  assert.deepEqual(result.skills, [{ name: 'notes', description: 'Take notes well', pinned: true }]);
  assert.ok(result.appTools.includes('read_project_file'));
  assert.ok(!result.appTools.includes('by_doi'));
  assert.ok(result.serverTools.includes('openrouter:web_search'));
  assert.deepEqual(result.limits, { maxSteps: 12, maxCostDollars: 0.5 });
  assert.ok(!JSON.stringify(result).includes('secret body'));
  assert.match(result.runStatus, /^\[step 1\/12 · \$0\.00\/\$0\.50 · \d+s\]$/);
});

test('without app actions there is no listing tool, and the name is reserved', () => {
  assert.equal(named(buildTools({ model: 'm' }, {}, signal), 'list_agent_resources'), undefined);
});

test('file tools accept line windows and line edits', () => {
  const tools = buildTools({ appActions: true, model: 'm' }, { appAction: async () => ({}) }, signal);
  const read = named(tools, 'read_project_file').function.inputSchema;
  assert.equal(read.safeParse({ path: 'a.md', offset: 10, limit: 50 }).success, true);
  assert.equal(read.safeParse({ path: 'a.md', limit: 5000 }).success, false);
  assert.equal(read.safeParse({ path: 'a.md', offset: 0 }).success, false);
  const edit = named(tools, 'edit_project_file').function.inputSchema;
  assert.equal(edit.safeParse({ path: 'a.md', oldText: 'x', newText: 'y' }).success, true);
  assert.equal(edit.safeParse({ path: 'a.md', startLine: 3, endLine: 4, newText: 'y', expectedText: 'old' }).success, true);
  assert.equal(edit.safeParse({ path: 'a.md', startLine: 0, newText: 'y' }).success, false);
});
