import { test } from 'node:test';
import assert from 'node:assert/strict';
import { prettyArgs, labelOf } from '../src/ui/args.js';

test('labels read like words', () => {
  assert.equal(labelOf('to_agent'), 'To agent');
  assert.equal(labelOf('initialTask'), 'Initial task');
  assert.equal(labelOf('key'), 'Key');
  assert.equal(labelOf(''), 'Value');
});

test('whole JSON becomes labelled fields, with real newlines instead of escapes', () => {
  const r = prettyArgs('{"to_agent":"Oscillator Smith","subject":"Spec","body":"Line one\\nLine \\"two\\"","expect_reply":true,"retries":3}');
  assert.equal(r.truncated, false);
  assert.deepEqual(r.fields.map(f => [f.label, f.value, f.kind]), [
    ['To agent', 'Oscillator Smith', 'text'],
    ['Subject', 'Spec', 'text'],
    ['Body', 'Line one\nLine "two"', 'block'],
    ['Expect reply', 'true', 'text'],
    ['Retries', '3', 'text'],
  ]);
  assert.ok(r.fields.every(f => !f.value.includes('\\n') && !f.value.includes('\\"')), 'nothing is left escaped');
});

test('nested values are pretty-printed, not squashed into one escaped line', () => {
  const r = prettyArgs('{"options":["a","b"],"meta":{"k":1}}');
  assert.deepEqual(r.fields.map(f => f.kind), ['code', 'code']);
  assert.equal(r.fields[0].value, '[\n  "a",\n  "b"\n]');
  assert.equal(r.fields[1].value, '{\n  "k": 1\n}');
});

test('a preview cut off mid-string still gives readable fields and says it was cut', () => {
  const cut = '{"key":"osc-design","title":"Oscillator design","content":"# Design\\n\\nBand-limited saw using PolyBLEP with a long explanation that goes on and on until the preview sto';
  const r = prettyArgs(cut);
  assert.equal(r.truncated, true);
  assert.deepEqual(r.fields.map(f => f.key), ['key', 'title', 'content']);
  assert.ok(r.fields[2].value.startsWith('# Design\n\nBand-limited saw'), 'escapes in the cut text are read too');
  assert.ok(r.fields[2].value.endsWith('until the preview sto'));
  assert.equal(r.fields[2].kind, 'block');
  const dangling = prettyArgs('{"a":"x\\');
  assert.equal(dangling.fields[0].value, 'x', 'a lone backslash at the cut is dropped');
});

test('a preview cut between fields', () => {
  const r = prettyArgs('{"task_id":"t1","status":"DONE","n":4,');
  assert.equal(r.truncated, true);
  assert.deepEqual(r.fields.map(f => [f.key, f.value]), [['task_id', 't1'], ['status', 'DONE'], ['n', '4']]);
});

test('arguments that are not an object, or not JSON at all, are shown as they are', () => {
  assert.deepEqual(prettyArgs('"just text"').fields, [{ key: 'value', label: 'Value', value: 'just text', kind: 'text' }]);
  assert.deepEqual(prettyArgs('[1,2]').fields.map(f => f.kind), ['code']);
  const raw = prettyArgs('echo hello');
  assert.deepEqual(raw.fields.map(f => [f.label, f.value]), [['Arguments', 'echo hello']]);
  assert.equal(raw.truncated, true);
});

test('nothing to show gives null', () => {
  for (const v of [undefined, null, '', '   ', 3, {}]) assert.equal(prettyArgs(v), null, String(v));
  assert.equal(prettyArgs('{}'), null);
});

test('hostile argument text stays text and a hostile key stays a label', () => {
  const r = prettyArgs('{"<img src=x onerror=alert(1)>":"<script>alert(1)</script>","__proto__":"x"}');
  assert.equal(r.fields[0].value, '<script>alert(1)</script>');
  assert.equal(r.fields[0].key, '<img src=x onerror=alert(1)>');
  assert.equal(typeof ({}).x, 'undefined');
});
