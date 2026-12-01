import assert from 'node:assert/strict';
import test from 'node:test';
import { tool } from '@openrouter/agent';
import { z } from 'zod';
import { formatDuration, formatStatus, withRunStatus } from '../src/run-status.mjs';

test('status line formats step, cost and time', () => {
  assert.equal(formatStatus({ step: 7, maxSteps: 20, cost: 0.14, maxCost: 0.5, elapsedMs: 192_000 }), '[step 7/20 · $0.14/$0.50 · 3m12s]');
  assert.equal(formatStatus({ step: 1, maxSteps: 8, cost: 0, elapsedMs: 4_000 }), '[step 1/8 · 4s]');
  assert.equal(formatStatus({ step: 2, maxSteps: 8, cost: 0.031, elapsedMs: 61_000 }), '[step 2/8 · $0.03 · 1m01s]');
  assert.equal(formatDuration(-5), '0s');
});

test('results from app tools get a status line; server tools and disabled runs are untouched', async () => {
  const meter = { started: Date.now() - 65_000, cost: 0.2, workerUsage: { cost: 0.05 } };
  const options = { maxSteps: 20, maxCost: 0.5 };
  const plain = tool({ name: 'plain', description: 'd', inputSchema: z.object({}), execute: async () => ({ ok: true }) });
  const typed = tool({ name: 'typed', description: 'd', inputSchema: z.object({}),
    outputSchema: z.object({ text: z.string() }), execute: async () => ({ text: 'hi' }) });
  const text = tool({ name: 'text', description: 'd', inputSchema: z.object({}), execute: async () => 'done' });
  const stream = tool({ name: 'stream', description: 'd', inputSchema: z.object({}), eventSchema: z.object({ message: z.string() }),
    outputSchema: z.object({ status: z.number() }), execute: async function* () { yield { message: 'working' }; return { status: 200 }; } });
  const server = { type: 'openrouter:shell', config: { type: 'openrouter:shell' } };
  const tools = withRunStatus([plain, typed, text, stream, server], meter, options);
  const context = { numberOfTurns: 6 };
  const expected = '[step 7/20 · $0.25/$0.50 · 1m05s]';
  assert.deepEqual(await plain.function.execute({}, context), { ok: true, runStatus: expected });
  const out = await typed.function.execute({}, context);
  assert.equal(out.runStatus, expected);
  assert.equal(typed.function.outputSchema.safeParse(out).data.runStatus, expected, 'widened schema keeps the field');
  assert.equal(await text.function.execute({}, context), `done\n${expected}`);
  const iterator = stream.function.execute({}, context);
  assert.deepEqual(await iterator.next(), { value: { message: 'working' }, done: false });
  assert.deepEqual(await iterator.next(), { value: { status: 200, runStatus: expected }, done: true });
  assert.equal(tools[4], server);
  const off = tool({ name: 'off', description: 'd', inputSchema: z.object({}), execute: async () => ({ ok: true }) });
  withRunStatus([off], meter, { ...options, sdk: { runFooter: false } });
  assert.deepEqual(await off.function.execute({}, context), { ok: true });
  const noBudget = tool({ name: 'nb', description: 'd', inputSchema: z.object({}), execute: async () => ({ ok: true }) });
  withRunStatus([noBudget], meter, {});
  assert.deepEqual(await noBudget.function.execute({}, context), { ok: true });
});

test('the step never exceeds the limit', async () => {
  const t = tool({ name: 't', description: 'd', inputSchema: z.object({}), execute: async () => 'x' });
  withRunStatus([t], { started: Date.now(), cost: 0 }, { maxSteps: 3 });
  assert.match(await t.function.execute({}, { numberOfTurns: 9 }), /\[step 3\/3 · 0s\]$/);
});
