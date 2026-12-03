import { test } from 'node:test';
import assert from 'node:assert/strict';
import { gzipSync } from 'node:zlib';
import { readBundle, LoadError } from '../src/load.js';

const bundle = { format: 'swarm-run-bundle', version: 1, run: { id: 'r', goal: 'café ☃ 🚀 </script>' }, nodes: [], events: [], summary: null };
const json = JSON.stringify(bundle);
const gz = text => gzipSync(Buffer.from(text, 'utf8')).toString('base64');
const fails = async (text, code) => assert.rejects(readBundle(text), e => e instanceof LoadError && e.code === code && e.message.length > 10, `expected ${code}`);

test('gzip + base64 is what the app writes', async () => {
  const r = await readBundle(gz(json));
  assert.deepEqual(r.bundle, bundle);
  assert.equal(r.newer, false);
});

test('whitespace around or inside the base64 does not matter', async () => {
  const b = gz(json);
  assert.deepEqual((await readBundle(`\n  ${b.slice(0, 20)}\n${b.slice(20)}  \n`)).bundle, bundle);
});

test('plain JSON (development, or a viewer that passes JSON) is read as it is', async () => {
  assert.deepEqual((await readBundle(json)).bundle, bundle);
  assert.deepEqual((await readBundle('  ' + json.replace(/</g, '\u003c') + '\n')).bundle, bundle, 'with < written as \u003c');
});

test('base64 of plain JSON (no gzip) is read too', async () => {
  assert.deepEqual((await readBundle(Buffer.from(json, 'utf8').toString('base64'))).bundle, bundle);
});

test('a newer bundle version is flagged, not refused', async () => {
  const r = await readBundle(JSON.stringify({ ...bundle, version: 2 }));
  assert.equal(r.newer, true);
});

test('an empty element, damaged data and other files say what is wrong', async () => {
  await fails('', 'empty');
  await fails('   \n ', 'empty');
  await fails(undefined, 'empty');
  await fails('this is !!! not base64', 'encoding');
  await fails(gz(json).slice(0, 40), 'gzip');                                   // a cut-off gzip stream
  await fails(gz('{"format": '), 'json');
  await fails('{"format": "swarm-run-bundle", ', 'json');
  await fails(gz('[1,2]'), 'format');
  await fails(gz('{"format":"something-else"}'), 'format');
  await fails('{"version":1}', 'format');
  await fails('null', 'json');                                                  // not an object; read as base64 it is four junk bytes
});

test('a big bundle decodes', async () => {
  const events = Array.from({ length: 20000 }, (_, i) => ({ id: i + 1, t: i, type: 'COST_TICK', node: 'a', p: { costUsd: i / 1e6, text: 'é'.repeat(20) } }));
  const r = await readBundle(gz(JSON.stringify({ ...bundle, events })));
  assert.equal(r.bundle.events.length, 20000);
  assert.equal(r.bundle.events[19999].p.text, 'é'.repeat(20));
});
