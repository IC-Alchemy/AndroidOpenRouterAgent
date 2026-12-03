import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { index, stateAt, schedule, toolSummary, indexAtPlayTime } from '../src/engine.js';

const fixture = () => JSON.parse(readFileSync(new URL('../fixtures/real-run.json', import.meta.url), 'utf8'));

const bundleOf = (events, nodes = [], extra = {}) => ({
  format: 'swarm-run-bundle', version: 1, exportedAt: 0, inProgress: false,
  run: { id: 'r1', status: 'COMPLETED', goal: 'g', maxBudget: 1, maxTurns: 10, spent: 0, totalTokens: 0, createdAt: 0, updatedAt: 0 },
  nodes, events, summary: null, ...extra,
});
let nextId = 1;
const ev = (type, node, p = {}, t = 0, target) => ({ id: nextId++, t, type, node, ...(target ? { target } : {}), p });
const spawn = (id, t = 0, extra = {}) => ev('SPAWN', id, { nodeId: id, name: id, role: id, kind: 'LOCAL_AGENT', model: 'm/' + id, state: 'IDLE', ...extra }, t);
const msg = (from, to, text, t) => ev('MSG_SENT', from, { from, to, subject: 's', text, timestamp: t }, t, to);

// ---- the brief's tests ----------------------------------------------------------------------------------------------

test('stateAt end matches bundle run totals', () => {
  const b = fixture();
  const ix = index(b);
  assert.equal(ix.events.length, b.events.length);
  const s = stateAt(ix, ix.events.length - 1);
  assert.equal(s.run.spent, b.run.spent);
  assert.equal(s.run.totalTokens, b.run.totalTokens);
  assert.equal(s.run.status, b.run.status);          // the server's FAILED is the bundle's ERROR
  assert.equal(s.run.reason, b.run.reason);
  for (const n of b.nodes) {
    const got = s.nodes[n.id];
    assert.ok(got, 'node present at the end: ' + n.name);
    assert.equal(got.costUsd, n.costUsd, n.name + ' cost');
    assert.equal(got.tokens, n.promptTokens + n.completionTokens, n.name + ' tokens');
    assert.equal(got.model, n.model, n.name + ' model after its model changes');
    assert.equal(got.state, n.state, n.name + ' final state');
  }
});

test('edges fire only on MSG_SENT between those nodes', () => {
  const events = [
    spawn('A'), spawn('B'), spawn('C'),
    ev('STATE_CHANGE', 'A', { nodeId: 'A', previous: 'IDLE', state: 'THINKING' }, 10),
    ev('TOOL_START', 'C', { name: 'send_agent_message', callId: 'c1', args: '{}' }, 20),   // a call is not a delivered message
    msg('A', 'B', 'hello', 30),
    ev('STATE_CHANGE', 'B', { nodeId: 'B', previous: 'IDLE', state: 'THINKING' }, 40),
    msg('B', 'A', 'hi back', 50),
    msg('A', 'B', 'again', 60),
  ];
  const ix = index(bundleOf(events));
  assert.deepEqual({ ...stateAt(ix, 4).edgesFiredAt }, {});
  assert.deepEqual({ ...stateAt(ix, 5).edgesFiredAt }, { 'A>B': 5 });
  assert.deepEqual({ ...stateAt(ix, 7).edgesFiredAt }, { 'A>B': 5, 'B>A': 7 });
  const end = stateAt(ix, 8).edgesFiredAt;
  assert.deepEqual({ ...end }, { 'A>B': 8, 'B>A': 7 }, 'a repeat message moves the edge to the latest message');
  assert.equal(end['A>C'], undefined);
});

test('edges on the real run are exactly the MSG_SENT pairs', () => {
  const b = fixture();
  const ix = index(b);
  const s = stateAt(ix, ix.events.length - 1);
  const pairs = new Set(b.events.filter(e => e.type === 'MSG_SENT').map(e => e.p.from + '>' + e.p.to));
  assert.ok(pairs.size > 3);
  assert.deepEqual(new Set(Object.keys(s.edgesFiredAt)), pairs);
});

test('a broadcast fires an edge to each node that exists at that moment, never to an unspawned one', () => {
  const events = [spawn('A'), spawn('B'), msg('A', '*', 'all hands', 10), spawn('C', 20)];
  const ix = index(bundleOf(events));
  assert.deepEqual({ ...stateAt(ix, 2).edgesFiredAt }, { 'A>B': 2 });
  assert.deepEqual({ ...stateAt(ix, 3).edgesFiredAt }, { 'A>B': 2 });
});

test('schedule skips gaps >10s to 1s and records realMs', () => {
  const events = [
    spawn('A', 0),
    ev('STATE_CHANGE', 'A', { nodeId: 'A', state: 'THINKING' }, 2000),
    ev('STATE_CHANGE', 'A', { nodeId: 'A', state: 'TOOL_CALL' }, 12000),    // exactly 10s: not skipped
    ev('STATE_CHANGE', 'A', { nodeId: 'A', state: 'THINKING' }, 72000),    // 60s quiet: skipped
    ev('STATE_CHANGE', 'A', { nodeId: 'A', state: 'DONE' }, 72500),
  ];
  const ix = index(bundleOf(events));
  const s = schedule(ix, { skipGaps: true, gapMs: 10000, gapPlayMs: 1000 });
  assert.deepEqual(s.playTimes, [0, 2000, 12000, 13000, 13500]);
  assert.deepEqual(s.gaps, [{ atIndex: 3, realMs: 60000, playMs: 1000 }]);
  const raw = schedule(ix, { skipGaps: false });
  assert.deepEqual(raw.playTimes, [0, 2000, 12000, 72000, 72500]);
  assert.deepEqual(raw.gaps, []);
  const d = schedule(ix);                                                    // defaults: skip on, 10s, 1s
  assert.deepEqual(d.playTimes, s.playTimes);
});

test('schedule: a long streamed TEXT is not a quiet gap, only the silence after it is', () => {
  const events = [
    spawn('A', 0),
    ev('TEXT', 'A', { text: 'a long answer', tEnd: 40000 }, 1000),          // streams for 39s
    ev('COST_TICK', 'A', { costUsd: 1, promptTokens: 1, completionTokens: 1, spent: 1, totalTokens: 2 }, 40001),
    ev('STATE_CHANGE', 'A', { nodeId: 'A', state: 'DONE' }, 100001),        // then 60s of silence
  ];
  const ix = index(bundleOf(events));
  const s = schedule(ix);
  assert.deepEqual(s.playTimes, [0, 1000, 40001, 41001]);                   // the 39s of real streaming plays at real length
  assert.deepEqual(s.gaps, [{ atIndex: 3, realMs: 60000, playMs: 1000 }]);
});

test('schedule on the real run: gaps are real, play time never runs backwards, and totals add up', () => {
  const b = fixture();
  const ix = index(b);
  const s = schedule(ix);
  assert.equal(s.playTimes.length, ix.events.length);
  assert.equal(s.playTimes[0], 0);
  for (let i = 1; i < s.playTimes.length; i++) assert.ok(s.playTimes[i] >= s.playTimes[i - 1]);
  assert.ok(s.gaps.length > 5);
  for (const g of s.gaps) {
    assert.ok(g.realMs > 10000);
    assert.equal(s.playTimes[g.atIndex] - s.playTimes[g.atIndex - 1] >= 1000, true);
  }
  const raw = schedule(ix, { skipGaps: false });
  const skipped = s.gaps.reduce((a, g) => a + g.realMs - g.playMs, 0);
  assert.equal(raw.totalMs - s.totalMs, skipped, 'the shortening equals exactly what the markers report');
});

test('indexAtPlayTime finds the last event that has played', () => {
  const events = [spawn('A', 0), spawn('B', 1000), spawn('C', 5000)];
  const ix = index(bundleOf(events));
  const s = schedule(ix);
  assert.equal(indexAtPlayTime(s, -5), -1);
  assert.equal(indexAtPlayTime(s, 0), 0);
  assert.equal(indexAtPlayTime(s, 999), 0);
  assert.equal(indexAtPlayTime(s, 1000), 1);
  assert.equal(indexAtPlayTime(s, 4999), 1);
  assert.equal(indexAtPlayTime(s, 1e9), 2);
});

test('empty bundle', () => {
  for (const b of [bundleOf([]), { format: 'swarm-run-bundle', version: 1 }, {}, null, undefined, 'garbage', 42]) {
    const ix = index(b);
    assert.equal(ix.events.length, 0);
    const s = stateAt(ix, -1);
    assert.deepEqual(Object.keys(s.nodes), []);
    assert.deepEqual(s.transcript, []);
    assert.deepEqual(Object.keys(s.board), []);
    assert.deepEqual(Object.keys(s.edgesFiredAt), []);
    assert.equal(s.run.spent, 0);
    assert.equal(s.run.totalTokens, 0);
    assert.doesNotThrow(() => stateAt(ix, 0));
    assert.doesNotThrow(() => stateAt(ix, 99));
    const sch = schedule(ix);
    assert.deepEqual(sch.playTimes, []);
    assert.deepEqual(sch.gaps, []);
    assert.equal(indexAtPlayTime(sch, 10), -1);
    assert.ok(Number.isFinite(ix.start) && Number.isFinite(ix.end));
  }
});

function synthetic(n) {
  const events = [];
  const ids = ['a', 'b', 'c', 'd', 'e'];
  let t = 1_000_000, id = 1;
  const push = (type, node, p, target) => events.push({ id: id++, t: (t += 37), type, node, ...(target ? { target } : {}), p });
  for (const x of ids) push('SPAWN', x, { nodeId: x, name: x, role: x, kind: 'LOCAL_AGENT', model: 'm/' + x, state: 'IDLE' });
  let spent = 0, tokens = 0, turn = 0;
  while (events.length < n) {
    const x = ids[turn % ids.length], y = ids[(turn + 1) % ids.length];
    turn++;
    push('STATE_CHANGE', x, { nodeId: x, previous: 'IDLE', state: 'THINKING' });
    push('TOOL_START', x, { name: 'openrouter:responses', turn });
    push('TEXT', x, { text: 'thinking about step ' + turn + ' with **some** markdown', tEnd: t + 5 });
    spent += 0.001; tokens += 100;
    push('COST_TICK', x, { costUsd: spent / 2, promptTokens: tokens, completionTokens: 10, spent, totalTokens: tokens, turn });
    push('TOOL_END', x, { name: 'openrouter:responses', turn, status: 'completed' });
    push('STATE_CHANGE', x, { nodeId: x, previous: 'THINKING', state: 'TOOL_CALL' });
    push('TOOL_START', x, { name: 'board_write_artifact', callId: 'c' + turn, args: '{"key":"k' + (turn % 30) + '","title":"t"}' });
    push('BLACKBOARD_UPDATE', x, { key: 'k' + (turn % 30), item: { id: 'i' + (turn % 30), kind: 'ARTIFACT', title: 't', content: 'body ' + turn, status: 'READY', version: Math.floor(turn / 30) + 1, ownerNodeId: x, updatedAt: t } });
    push('TOOL_END', x, { name: 'board_write_artifact', callId: 'c' + turn, success: true });
    push('MSG_SENT', x, { from: x, to: y, subject: 's', text: 'msg ' + turn, timestamp: t }, y);
  }
  events.length = n;
  return { bundle: bundleOf(events), spent, tokens };
}

test('20k events stateAt end < 200ms', () => {
  const { bundle } = synthetic(20000);
  assert.equal(bundle.events.length, 20000);
  const ix = index(bundle);
  const t0 = performance.now();
  const s = stateAt(ix, 19999);
  const ms = performance.now() - t0;
  assert.ok(s.transcript.length > 5000);
  assert.ok(ms < 200, `stateAt(end) took ${ms.toFixed(1)}ms`);
  // scrubbing afterwards is cheap too: random positions come from the nearest checkpoint
  const t1 = performance.now();
  for (let k = 0; k < 50; k++) stateAt(ix, (k * 7919) % 20000);
  const scrub = (performance.now() - t1) / 50;
  assert.ok(scrub < 20, `a scrub step took ${scrub.toFixed(2)}ms on average`);
});

test('20k events: index and schedule are fast too', () => {
  const { bundle } = synthetic(20000);
  const t0 = performance.now();
  const ix = index(bundle);
  const s = schedule(ix);
  const ms = performance.now() - t0;
  assert.equal(s.playTimes.length, 20000);
  assert.ok(ms < 200, `index+schedule took ${ms.toFixed(1)}ms`);
});

// ---- correctness beyond the brief -------------------------------------------------------------------------------------

test('scrubbing in any order gives the same state as replaying from the start', () => {
  const b = fixture();
  const scrubbed = index(b);
  const n = b.events.length;
  const probes = [n - 1, 3, 500, 499, 501, 0, 830 - 1, 250, 1000 - 1, 120, 700, 499, n - 1, 1, 499];
  for (const i of probes) {
    const j = Math.min(i, n - 1);
    const fresh = stateAt(index(b), j);                     // a new index: no checkpoints, no cursor
    assert.deepEqual(JSON.parse(JSON.stringify(stateAt(scrubbed, j))), JSON.parse(JSON.stringify(fresh)), 'position ' + j);
  }
});

test('on the 20k run, checkpoints agree with a straight replay', () => {
  const { bundle } = synthetic(20000);
  const a = index(bundle), b = index(bundle);
  stateAt(a, 19999);
  for (const i of [19999, 12345, 500, 499, 9999, 10000, 10001, 3]) {
    assert.deepEqual(JSON.parse(JSON.stringify(stateAt(a, i))), JSON.parse(JSON.stringify(stateAt(b, i))), 'at ' + i);
    if (i === 12345) stateAt(b, 19999);
  }
});

test('a returned state is a stable snapshot: later calls never change it', () => {
  const ix = index(fixture());
  const s1 = stateAt(ix, 100);
  const frozen = JSON.stringify(s1);
  stateAt(ix, 700);
  stateAt(ix, 50);
  stateAt(ix, 828);
  assert.equal(JSON.stringify(s1), frozen);
  // and mutating a snapshot cannot poison the engine
  s1.run.spent = 999;
  for (const id of Object.keys(s1.nodes)) s1.nodes[id].costUsd = 999;
  s1.transcript.length = 0;
  const again = stateAt(ix, 100);
  assert.notEqual(again.run.spent, 999);
  assert.ok(again.transcript.length > 0);
});

test('transcript items, board versions and retry info are frozen: shared between snapshots, so they cannot be edited', () => {
  const events = [
    spawn('A'),
    ev('TOOL_START', 'A', { name: 'openrouter:responses', turn: 1 }, 1),
    ev('RETRYING', 'A', { nodeId: 'A', attempt: 1, waitMs: 5, status: 429 }, 2),
    ev('BLACKBOARD_UPDATE', 'A', { key: 'k', item: { content: 'c', version: 1, kind: 'ARTIFACT' } }, 3),
    ev('HUMAN_INPUT_REQUIRED', 'A', { nodeId: 'A', question: 'q?', options: ['y', 'n'] }, 4),
  ];
  const s = stateAt(index(bundleOf(events)), 4);
  assert.throws(() => { s.transcript[0].title = 'x'; }, TypeError);
  assert.throws(() => { s.board.k[0].content = 'x'; }, TypeError);
  assert.throws(() => { s.nodes.A.retry.attempt = 9; }, TypeError);
  assert.throws(() => { s.transcript.find(x => x.kind === 'question').options.push('z'); }, TypeError);
});

test('node state is derived at time t, never taken from the export-time fields', () => {
  const b = fixture();
  const ix = index(b);
  const early = stateAt(ix, 10);
  const prod = early.nodes['1033f125-18b7-4196-b3e7-addf831cd9e0'];
  assert.equal(prod.model, 'amazon/ergo-1.0', 'the model it was spawned with, not the one it ends with');
  assert.notEqual(prod.state, 'ERROR');
  assert.equal(prod.costUsd <= b.nodes[0].costUsd, true);
  assert.ok(!('turnsUsed' in prod) && !('unreadCount' in prod));
  // a node that has not been spawned yet is not on the map
  const justFirst = stateAt(ix, 0);
  assert.deepEqual(Object.keys(justFirst.nodes), ['1033f125-18b7-4196-b3e7-addf831cd9e0']);
  // the model change shows up exactly at its event
  const swap = ix.events.findIndex(e => e.type === 'STATE_CHANGE' && e.p.model);
  assert.equal(stateAt(ix, swap - 1).nodes[ix.events[swap].node].model, ix.events[swap].p.previousModel);
  assert.equal(stateAt(ix, swap).nodes[ix.events[swap].node].model, ix.events[swap].p.model);
});

test('export-time fields only fill the end when the events never said', () => {
  const nodes = [{ id: 'A', name: 'A', role: 'r', kind: 'LOCAL_AGENT', parentId: null, model: 'm/final', state: 'DONE', costUsd: 0.25, promptTokens: 10, completionTokens: 5 }];
  const b = bundleOf([ev('TEXT', 'A', { text: 'hi', tEnd: 5 }, 1)], nodes, { run: { id: 'r', status: 'COMPLETED', spent: 0.25, totalTokens: 15, maxBudget: 1 } });
  const ix = index(b);
  const before = stateAt(ix, -1);                    // before anything: no history is invented
  assert.equal(before.nodes.A.state, 'IDLE');
  assert.equal(before.nodes.A.costUsd, 0);
  assert.equal(before.run.spent, 0);
  const end = stateAt(ix, 0);                        // the end: events said nothing about state or cost, so the export fills it
  assert.equal(end.nodes.A.state, 'DONE');
  assert.equal(end.nodes.A.costUsd, 0.25);
  assert.equal(end.nodes.A.tokens, 15);
  assert.equal(end.run.spent, 0.25);
  assert.equal(end.run.status, 'COMPLETED');
});

test('tolerates unknown event types, missing payloads and missing nodes without throwing', () => {
  const events = [
    { ...spawn('A'), id: 99 },
    { id: 100, t: 5, type: 'FROM_THE_FUTURE', node: 'A', p: { whatever: 1 } },
    { id: 101, t: 6, type: 'STATE_CHANGE', node: 'ghost', p: { state: 'THINKING' } },   // never spawned, not in nodes
    { id: 102, t: 7, type: 'COST_TICK', node: 'A' },                                     // no payload
    { id: 103, t: 8, type: 'MSG_SENT', node: null, p: null },
    { id: 104, t: 9, type: 'BLACKBOARD_UPDATE', node: 'A', p: { key: '__proto__' } },     // hostile key, no item
    { id: 105, t: 10, type: 'BLACKBOARD_UPDATE', node: 'A', p: { key: '__proto__', item: { content: 'x', version: 1 } } },
    { id: 106, t: 11, type: 'TOOL_END', node: 'A', p: { name: 'x', callId: 'never-started' } },
    { id: 107, t: 12, type: 'HUMAN_INPUT_ANSWERED', node: 'A', p: { requestId: 'nope' } },
    { id: 108, t: 13, type: 'TEXT', node: 'A', p: { text: 42 } },
    null, 'junk', { type: 'COST_TICK' },
  ];
  const ix = index(bundleOf(events));
  assert.doesNotThrow(() => { for (let i = -1; i <= ix.events.length; i++) stateAt(ix, i); });
  const s = stateAt(ix, ix.events.length - 1);
  assert.ok(s.nodes.A);
  assert.ok(s.board['__proto__']);
  assert.equal(Object.getPrototypeOf(s.board), null);
  assert.equal(Object.getPrototypeOf(s.nodes), null);
  assert.equal(Object.prototype.hasOwnProperty.call(Object.prototype, 'content'), false);
});

test('events out of id order are put in order; a bad or missing time carries the previous one', () => {
  const events = [
    { id: 3, t: 30, type: 'STATE_CHANGE', node: 'A', p: { nodeId: 'A', state: 'DONE' } },
    { id: 1, t: 10, type: 'SPAWN', node: 'A', p: { nodeId: 'A', name: 'A', state: 'IDLE' } },
    { id: 2, t: 'oops', type: 'STATE_CHANGE', node: 'A', p: { nodeId: 'A', state: 'THINKING' } },
  ];
  const ix = index(bundleOf(events));
  assert.deepEqual(ix.events.map(e => e.id), [1, 2, 3]);
  assert.deepEqual(ix.events.map(e => e.t), [10, 10, 30]);
  assert.equal(stateAt(ix, 1).nodes.A.state, 'THINKING');
  assert.equal(events[0].id, 3, 'the input is not mutated');
  assert.equal(events[2].t, 'oops');
});

test('chapters map to event indexes; ones pointing at nothing are dropped', () => {
  const events = [spawn('A', 0), spawn('B', 1), ev('STATE_CHANGE', 'A', { nodeId: 'A', state: 'DONE' }, 2)];
  const summary = {
    model: 'x/y', generatedAt: 1, uptoEventId: events[2].id, title: 'T', overview: 'O',
    chapters: [
      { eventId: events[2].id, title: 'Last', detail: 'd3' },
      { eventId: 99999, title: 'Nowhere', detail: '' },
      { eventId: events[0].id, title: 'First', detail: 'd1' },
      { title: 'No id' },
    ],
    agents: [],
  };
  const ix = index(bundleOf(events, [], { summary }));
  assert.deepEqual(ix.chapters.map(c => [c.title, c.index]), [['First', 0], ['Last', 2]]);
  assert.equal(ix.summary.title, 'T');
  assert.equal(ix.droppedChapters, 2);
  assert.equal(ix.eventIndexById(events[1].id), 1);
  assert.equal(ix.eventIndexById(424242), -1);
  assert.deepEqual(index(bundleOf(events)).chapters, []);
});

test('start and end are the real first and last moments, including a streamed text that ends later', () => {
  const events = [spawn('A', 1000), ev('TEXT', 'A', { text: 'x', tEnd: 9000 }, 2000), ev('STATE_CHANGE', 'A', { nodeId: 'A', state: 'DONE' }, 3000)];
  const ix = index(bundleOf(events));
  assert.equal(ix.start, 1000);
  assert.equal(ix.end, 9000);
});

test('transcript: text, tool calls with their outcome, messages, board writes', () => {
  const events = [
    spawn('A'), spawn('B'),
    ev('TEXT', 'A', { text: 'Plan the work', tEnd: 5 }, 1),
    ev('TOOL_START', 'A', { name: 'send_agent_message', callId: 'c1', args: '{"to_agent":"B","subject":"Hello","body":"please review"}' }, 6),
    msg('A', 'B', 'please review', 7),
    ev('TOOL_END', 'A', { name: 'send_agent_message', callId: 'c1', success: true }, 8),
    ev('TOOL_START', 'A', { name: 'board_write_artifact', callId: 'c2', args: '{"key":"code/svf.h","title":"SVF header"}' }, 9),
    ev('BLACKBOARD_UPDATE', 'A', { key: 'code/svf.h', item: { id: 'x', kind: 'ARTIFACT', title: 'SVF header', content: '#pragma once', status: 'READY', version: 1, ownerNodeId: 'A', updatedAt: 10 } }, 10),
    ev('TOOL_END', 'A', { name: 'board_write_artifact', callId: 'c2', success: false, error: 'invalid_key' }, 11),
    ev('TOOL_START', 'A', { name: 'read_agent_inbox', callId: 'c3', args: '{}' }, 12),
    ev('TOOL_START', 'A', { name: 'openrouter:responses', turn: 2 }, 13),
  ];
  const ix = index(bundleOf(events));
  const early = stateAt(ix, 3).transcript;
  assert.deepEqual(early.map(x => x.kind), ['text', 'tool']);
  assert.equal(early[1].status, 'running');
  assert.equal(early[1].label, 'Message');
  assert.match(early[1].detail, /to B/);

  const mid = stateAt(ix, 7).transcript;
  assert.deepEqual(mid.map(x => x.kind), ['text', 'tool', 'message', 'tool', 'board']);
  const [text, t1, m, t2, board] = mid;
  assert.equal(text.text, 'Plan the work');
  assert.equal(text.node, 'A');
  assert.equal(t1.status, 'done', 'its TOOL_END (event 5) has played');
  assert.equal(t2.status, 'running', 'its TOOL_END (event 8) has not');
  assert.deepEqual([m.from, m.to, m.text], ['A', 'B', 'please review']);
  assert.deepEqual([board.key, board.version, board.title, board.itemKind], ['code/svf.h', 1, 'SVF header', 'ARTIFACT']);

  const end = stateAt(ix, 10).transcript;
  assert.deepEqual(end.filter(x => x.kind === 'tool').map(x => [x.callId, x.status]), [['c1', 'done'], ['c2', 'failed'], ['c3', 'running']]);
  assert.equal(end.find(x => x.callId === 'c2').error, 'invalid_key');
  assert.equal(end.some(x => x.name === 'openrouter:responses'), false, 'the model call is not a tool row');
  assert.equal(stateAt(ix, 3).transcript[1].status, 'running', 'earlier positions keep their earlier statuses');
});

test('a tool that never reported back is "stopped" once its agent has ended, not "running" forever', () => {
  const events = [
    spawn('A'),
    ev('TOOL_START', 'A', { name: 'request_human_input', callId: 'c1', args: '{}' }, 1),
    ev('STATE_CHANGE', 'A', { nodeId: 'A', state: 'ERROR' }, 2),
  ];
  const ix = index(bundleOf(events));
  assert.equal(stateAt(ix, 1).transcript[0].status, 'running');
  assert.equal(stateAt(ix, 2).transcript[0].status, 'stopped');
});

test('streamed TOKEN_DELTAs from older logs merge into one text per model turn', () => {
  const events = [
    spawn('A'),
    ev('TOOL_START', 'A', { name: 'openrouter:responses', turn: 1 }, 1),
    ev('TOKEN_DELTA', 'A', { delta: 'Hel' }, 2),
    ev('TOKEN_DELTA', 'A', { delta: 'lo' }, 3),
    ev('TOOL_START', 'A', { name: 'openrouter:responses', turn: 2 }, 4),
    ev('TOKEN_DELTA', 'A', { delta: 'Again' }, 5),
  ];
  const ix = index(bundleOf(events));
  assert.deepEqual(stateAt(ix, 2).transcript.map(x => x.text), ['Hel']);
  assert.deepEqual(stateAt(ix, 3).transcript.map(x => x.text), ['Hello']);
  assert.deepEqual(stateAt(ix, 5).transcript.map(x => x.text), ['Hello', 'Again']);
  assert.equal(stateAt(ix, 5).nodes.A.lastText, 'Again');
});

test('board keeps every version in order; tasks and artifacts share the board', () => {
  const upd = (key, kind, version, content, t) => ev('BLACKBOARD_UPDATE', 'A', { key, item: { id: key, kind, title: key.toUpperCase(), content, status: 's' + version, version, ownerNodeId: 'A', updatedAt: t } }, t);
  const events = [spawn('A'), upd('doc', 'ARTIFACT', 1, 'one', 1), upd('doc', 'ARTIFACT', 2, 'two', 2), upd('t1', 'TASK', 1, 'do it', 3)];
  const ix = index(bundleOf(events));
  const s = stateAt(ix, 3);
  assert.deepEqual(s.board.doc.map(v => [v.version, v.content, v.status]), [[1, 'one', 's1'], [2, 'two', 's2']]);
  assert.deepEqual(s.board.t1.map(v => v.kind), ['TASK']);
  assert.equal(stateAt(ix, 1).board.doc.length, 1);
  assert.equal(stateAt(ix, 0).board.doc, undefined);
});

test('human questions: open, answered on time, answered late (answer read from the delivered message), expired, closed by the end', () => {
  const events = [];
  const add = e => { events.push(e); return e; };
  const ask = (node, q, t) => add(ev('HUMAN_INPUT_REQUIRED', node, { nodeId: node, sourceNodeId: node, question: q, options: ['yes', 'no'], urgency: 'important', assumption: 'assume yes', expiresAt: t + 600000 }, t));
  add(spawn('A')); add(spawn('B'));
  const q1 = ask('A', 'Ship it?', 10);                                                                                                        // 2
  add(ev('HUMAN_INPUT_ANSWERED', 'A', { requestId: String(q1.id), nodeId: 'A', late: false, answer: 'yes, ship' }, 15));                       // 3
  const q2 = ask('A', 'Which sync?', 20);                                                                                                     // 4
  add(ev('HUMAN_INPUT_EXPIRED', null, { requestId: String(q2.id), nodeId: 'A', assumption: 'assume yes' }, 25));                              // 5
  add(ev('MSG_SENT', 'HUMAN', { from: 'HUMAN', to: 'A', subject: 'Answer to your question', text: 'Q: Which sync?\nA: the 2-tap one', timestamp: 26 }, 26, 'A')); // 6
  add(ev('HUMAN_INPUT_ANSWERED', null, { requestId: String(q2.id), nodeId: 'A', late: true }, 27));                                           // 7
  const q3 = ask('B', 'Spare change?', 30);                                                                                                   // 8
  add(ev('RUN_ERROR', null, { status: 'FAILED', reason: 'upstream_http_429', spentUsd: 0.5 }, 40));                                           // 9
  const ix = index(bundleOf(events));
  const at = k => stateAt(ix, k);
  assert.deepEqual(at(2).openQuestions, [String(q1.id)]);
  assert.equal(at(2).transcript.at(-1).status, 'open');

  const onTime = at(3);
  assert.deepEqual(onTime.openQuestions, []);
  assert.equal(onTime.transcript.find(x => x.kind === 'question').status, 'answered');
  const a1 = onTime.transcript.find(x => x.kind === 'answer');
  assert.deepEqual([a1.answer, a1.late], ['yes, ship', false]);

  assert.equal(at(5).transcript.find(x => x.question === 'Which sync?').status, 'expired');
  assert.deepEqual(at(5).openQuestions, []);

  const late = at(7);
  const a2 = late.transcript.filter(x => x.kind === 'answer')[1];
  assert.deepEqual([a2.answer, a2.late], ['the 2-tap one', true]);
  assert.equal(late.transcript.find(x => x.kind === 'message').human, true);
  assert.equal(late.transcript.find(x => x.question === 'Which sync?').status, 'answered');

  assert.deepEqual(at(8).openQuestions, [String(q3.id)]);
  const ended = at(9);
  assert.deepEqual(ended.openQuestions, []);
  assert.equal(ended.transcript.find(x => x.question === 'Spare change?').status, 'closed', 'the run ended with it unanswered');
});

test('a question that did not say how urgent it was has no urgency: nothing is invented for the badge', () => {
  const events = [spawn('A'),
    ev('HUMAN_INPUT_REQUIRED', 'A', { nodeId: 'A', question: 'Which?', options: [] }, 1),
    ev('HUMAN_INPUT_REQUIRED', 'A', { nodeId: 'A', question: 'Really?', options: [], urgency: 'blocking' }, 2)];
  const qs = stateAt(index(bundleOf(events)), 2).transcript.filter(x => x.kind === 'question');
  assert.equal(qs[0].urgency, null);
  assert.equal(qs[1].urgency, 'blocking');
});

test('a message with neither a recipient nor a target is still shown, but fires no edge', () => {
  const events = [spawn('A'), spawn('B'), spawn('C'),
    ev('MSG_SENT', 'A', { from: 'A', subject: 's', text: 'to nobody we can name' }, 10),
    ev('MSG_SENT', 'A', { from: 'A', to: '*', subject: 's', text: 'to everyone' }, 20)];
  const ix = index(bundleOf(events));
  const noOne = stateAt(ix, 3);
  assert.deepEqual({ ...noOne.edgesFiredAt }, {}, 'no recipient, so no edge to every node');
  const m = noOne.transcript.find(x => x.kind === 'message');
  assert.equal(m.text, 'to nobody we can name');
  assert.equal(m.to, null);
  assert.deepEqual(Object.keys(stateAt(ix, 4).edgesFiredAt).sort(), ['A>B', 'A>C'], 'a real broadcast still reaches the others');
});

test('an expired question is closed once the run ends: it is not left looking answerable', () => {
  for (const end of ['error', 'complete']) {
    const q = ev('HUMAN_INPUT_REQUIRED', 'A', { nodeId: 'A', question: 'Sync how?', options: ['1', '2'], urgency: 'important', assumption: 'use 1' }, 10);
    const events = [spawn('A'), q, ev('HUMAN_INPUT_EXPIRED', null, { requestId: String(q.id), nodeId: 'A' }, 20), ev('TEXT', 'A', { text: 'going with 1', tEnd: 25 }, 25),
      end === 'error' ? ev('RUN_ERROR', null, { status: 'FAILED', reason: 'x' }, 40) : ev('RUN_COMPLETE', null, { status: 'COMPLETED' }, 40)];
    const ix = index(bundleOf(events));
    assert.equal(stateAt(ix, 3).transcript.find(x => x.kind === 'question').status, 'expired', end + ': before the end it is expired');
    assert.deepEqual(stateAt(ix, 3).openQuestions, []);
    const ended = stateAt(ix, 4).transcript.find(x => x.kind === 'question');
    assert.equal(ended.status, 'closed', end + ': after the end it is closed');
    assert.equal(ended.expiredAt, 20, 'and still knows when it expired');
  }
});

test('the real run: three questions, one late answer, whose text comes from the delivered message', () => {
  const ix = index(fixture());
  const s = stateAt(ix, ix.events.length - 1);
  const qs = s.transcript.filter(x => x.kind === 'question');
  assert.equal(qs.length, 3);
  const ans = s.transcript.filter(x => x.kind === 'answer');
  assert.equal(ans.length, 1);
  assert.equal(ans[0].late, true);
  assert.equal(ans[0].answer, 'plan-phase outline check note-sample signal block-stage block');
  assert.deepEqual(s.openQuestions, []);
});

test('retry and fallback show only while real', () => {
  const events = [
    spawn('A'),
    ev('TOOL_START', 'A', { name: 'openrouter:responses', turn: 1 }, 1),
    ev('RETRYING', 'A', { nodeId: 'A', attempt: 1, waitMs: 5000, status: 429, reason: 'rate' }, 2),
    ev('TOOL_START', 'A', { name: 'openrouter:responses', turn: 1 }, 7),
    ev('MODEL_FALLBACK', 'A', { nodeId: 'A', requested: 'm/A', used: 'm/backup', turn: 1 }, 8),
    ev('TOOL_START', 'A', { name: 'openrouter:responses', turn: 2 }, 9),
  ];
  const ix = index(bundleOf(events));
  assert.equal(stateAt(ix, 1).nodes.A.retry, null);
  assert.deepEqual([stateAt(ix, 2).nodes.A.retry.attempt, stateAt(ix, 2).nodes.A.retry.waitMs], [1, 5000]);
  assert.equal(stateAt(ix, 3).nodes.A.retry, null, 'the next model call ends the wait');
  assert.equal(stateAt(ix, 4).nodes.A.answeredBy, 'm/backup');
  assert.equal(stateAt(ix, 5).nodes.A.answeredBy, null);
});

test('run status follows runStatus changes, resumes and endings', () => {
  const events = [
    spawn('A'),
    ev('STATE_CHANGE', null, { runStatus: 'PAUSED' }, 1),
    ev('STATE_CHANGE', null, { runStatus: 'RUNNING' }, 2),
    ev('RUN_COMPLETE', null, { status: 'COMPLETED', reason: 'all_done', spentUsd: 0.1 }, 3),
    ev('RUN_RESUMED', null, { reason: 'user_continue', maxBudget: 2, maxTurns: 20, backupModel: null }, 4),
    ev('RUN_ERROR', null, { status: 'FAILED', reason: 'x', spentUsd: 0.3 }, 5),
  ];
  const ix = index(bundleOf(events, [], { run: { id: 'r', status: 'ERROR', maxBudget: 2, maxTurns: 20, spent: 0.3, totalTokens: 0 } }));
  assert.equal(stateAt(ix, -1).run.status, null);
  assert.equal(stateAt(ix, 0).run.status, 'RUNNING');
  assert.equal(stateAt(ix, 1).run.status, 'PAUSED');
  assert.equal(stateAt(ix, 2).run.status, 'RUNNING');
  const done = stateAt(ix, 3);
  assert.deepEqual([done.run.status, done.run.reason, done.run.spent], ['COMPLETED', 'all_done', 0.1]);
  const resumed = stateAt(ix, 4);
  assert.deepEqual([resumed.run.status, resumed.run.reason, resumed.run.maxBudget], ['RUNNING', null, 2]);
  assert.deepEqual([stateAt(ix, 5).run.status, stateAt(ix, 5).run.spent], ['ERROR', 0.3]);
  // the cap before a resume that changed it is not known, so it is not shown
  assert.equal(stateAt(ix, 2).run.maxBudget, null);
});

test('run spend and tokens come from COST_TICK; per-node figures are cumulative', () => {
  const events = [
    spawn('A'), spawn('B'),
    ev('COST_TICK', 'A', { costUsd: 0.1, promptTokens: 100, completionTokens: 20, contextUtilization: 0.05, spent: 0.1, totalTokens: 120, turn: 1 }, 1),
    ev('COST_TICK', 'B', { costUsd: 0.2, promptTokens: 50, completionTokens: 10, contextUtilization: 0.01, spent: 0.3, totalTokens: 180, turn: 1 }, 2),
    ev('COST_TICK', 'A', { costUsd: 0.15, promptTokens: 150, completionTokens: 30, contextUtilization: 0.07, spent: 0.35, totalTokens: 240, turn: 2 }, 3),
  ];
  const ix = index(bundleOf(events));
  const s = stateAt(ix, 4);
  assert.deepEqual([s.run.spent, s.run.totalTokens], [0.35, 240]);
  assert.deepEqual([s.nodes.A.costUsd, s.nodes.A.tokens, s.nodes.A.turn, s.nodes.A.contextUtilization], [0.15, 180, 2, 0.07]);
  assert.deepEqual([s.nodes.B.costUsd, s.nodes.B.tokens], [0.2, 60]);
  assert.deepEqual([stateAt(ix, 2).run.spent, stateAt(ix, 3).run.spent], [0.1, 0.3]);
});

test('old logs without run totals in COST_TICK: the run total is the sum of the nodes', () => {
  const events = [
    spawn('A'), spawn('B'),
    ev('COST_TICK', 'A', { costUsd: 0.1, promptTokens: 100, completionTokens: 20 }, 1),
    ev('COST_TICK', 'B', { costUsd: 0.2, promptTokens: 50, completionTokens: 10 }, 2),
  ];
  const s = stateAt(index(bundleOf(events)), 3);
  assert.equal(s.run.spent.toFixed(6), '0.300000');
  assert.equal(s.run.totalTokens, 180);
});

// ---- toolSummary ----------------------------------------------------------------------------------------------------

const tool = (name, status = 'done') => ({ kind: 'tool', name, status });

// The app's folded row (toolGroupSummary): "7 tool calls · shell ×6, web search · 1 running", names as the swarm screens label them.
test('toolSummary uses the app format: count, labels in order of first use with ×n, then running and failed', () => {
  assert.equal(toolSummary([tool('board_write_artifact'), tool('send_agent_message')]), '2 tool calls · Write artifact, Message');
  assert.equal(toolSummary([tool('board_write_artifact'), tool('board_write_artifact'), tool('send_agent_message'), tool('send_agent_message'), tool('send_agent_message')]),
    '5 tool calls · Write artifact ×2, Message ×3');
  assert.equal(toolSummary([tool('board_write_artifact')]), '1 tool call · Write artifact');
  assert.equal(toolSummary([tool('send_agent_message'), tool('board_update_task'), tool('read_agent_inbox'), tool('request_human_input'), tool('spawn_local_agent')]),
    '5 tool calls · Message, Update task, Read inbox, Ask you, Hire agent');
  assert.equal(toolSummary([tool('read_agent_inbox'), tool('read_agent_inbox')]), '2 tool calls · Read inbox ×2');
  assert.equal(toolSummary([tool('web_search'), tool('web_search'), tool('web_search')]), '3 tool calls · web search ×3');
  assert.equal(toolSummary([tool('send_agent_message'), tool('read_agent_inbox'), tool('send_agent_message')]), '3 tool calls · Message ×2, Read inbox', 'a name is counted where it first appears');
  assert.equal(toolSummary([{ kind: 'tool', name: 'x_y', label: 'Custom label', status: 'done' }]), '1 tool call · Custom label', 'the item label wins when there is one');
});

test('toolSummary reports what is still running, failed or never finished', () => {
  assert.equal(toolSummary([tool('send_agent_message'), tool('send_agent_message', 'failed')]), '2 tool calls · Message ×2 · 1 failed');
  assert.equal(toolSummary([tool('board_write_artifact', 'running'), tool('read_agent_inbox')]), '2 tool calls · Write artifact, Read inbox · 1 running');
  assert.equal(toolSummary([tool('board_write_artifact', 'running'), tool('read_agent_inbox', 'failed')]), '2 tool calls · Write artifact, Read inbox · 1 running · 1 failed');
  // An agent that ended without hearing back is "stopped": not still running, and not claimed to have failed either.
  assert.equal(toolSummary([tool('request_human_input', 'stopped')]), '1 tool call · Ask you · 1 stopped');
  assert.equal(toolSummary([tool('send_agent_message', 'failed'), tool('request_human_input', 'stopped')]), '2 tool calls · Message, Ask you · 1 failed · 1 stopped');
});

test('toolSummary is tolerant', () => {
  assert.equal(toolSummary([]), '');
  assert.equal(toolSummary(null), '');
  assert.equal(toolSummary(undefined), '');
  assert.equal(toolSummary([null, 'x', 3]), '');
  assert.equal(toolSummary([{ kind: 'tool' }, null]), '1 tool call · tool');
  assert.equal(toolSummary([{ kind: 'text', text: 'hi' }, { kind: 'message' }, tool('send_agent_message')]), '1 tool call · Message', 'other transcript rows are ignored');
});

// ---- generated input ------------------------------------------------------------------------------------------------------

function rng(seed) {                                  // mulberry32: the same "random" log on every run
  let a = seed >>> 0;
  return () => { a = (a + 0x6D2B79F5) >>> 0; let t = a; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
}

test('garbage logs: any mix of types and payload shapes never throws, and scrubbing equals replaying', () => {
  const rand = rng(1203);
  const pick = a => a[Math.floor(rand() * a.length)];
  const types = ['SPAWN', 'STATE_CHANGE', 'MSG_SENT', 'TOOL_START', 'TOOL_END', 'SUBAGENT_SUSPEND', 'SUBAGENT_RESUME', 'TOKEN_DELTA', 'TEXT', 'COST_TICK',
    'BLACKBOARD_UPDATE', 'HUMAN_INPUT_REQUIRED', 'HUMAN_INPUT_EXPIRED', 'HUMAN_INPUT_ANSWERED', 'RETRYING', 'MODEL_FALLBACK', 'RUN_RESUMED', 'RUN_COMPLETE', 'RUN_ERROR', 'NEW_THING'];
  const nodes = ['a', 'b', 'c', '__proto__', 'HUMAN', 'constructor', null, undefined, 7];
  const junk = () => pick([undefined, null, 0, 1, -1, 1e308, NaN, '', 'x', 'PAUSED', 'DONE', 'ERROR', 'FAILED', '*', true, false, [], {}, [1, 'a'], { a: 1 }, 'openrouter:responses', 'send_agent_message', 'constructor', '__proto__']);
  const keys = ['nodeId', 'state', 'previous', 'model', 'previousModel', 'runStatus', 'name', 'callId', 'args', 'success', 'error', 'turn', 'text', 'delta', 'tEnd', 'costUsd',
    'promptTokens', 'completionTokens', 'spent', 'totalTokens', 'contextUtilization', 'from', 'to', 'subject', 'key', 'item', 'question', 'options', 'requestId', 'late', 'answer',
    'cancelled', 'attempt', 'waitMs', 'status', 'reason', 'used', 'maxBudget', 'maxTurns', 'spentUsd', 'timestamp', 'expectReply', 'msgId', 'urgency', 'assumption', 'expiresAt'];
  const events = [];
  for (let k = 0; k < 600; k++) {
    const p = {};
    for (let j = Math.floor(rand() * 6); j > 0; j--) p[pick(keys)] = pick([junk(), pick(nodes), { id: junk(), kind: junk(), title: junk(), content: junk(), version: junk(), status: junk() }]);
    const e = { id: rand() < 0.9 ? k + 1 : junk(), t: rand() < 0.9 ? 1000 + k * 37 : junk(), type: rand() < 0.95 ? pick(types) : junk(), node: pick(nodes), p: rand() < 0.95 ? p : junk() };
    if (rand() < 0.3) e.target = pick(nodes);
    events.push(rand() < 0.02 ? junk() : e);
  }
  const bundle = bundleOf(events, [{ id: 'a', name: 'A', model: 'm/a', state: 'DONE' }, null, { id: 5 }, { id: 'b' }]);
  const ix = index(bundle);
  const n = ix.events.length;
  assert.ok(n > 500);
  let last;
  assert.doesNotThrow(() => { for (let i = -1; i <= n; i++) last = stateAt(ix, i); });
  assert.doesNotThrow(() => { schedule(ix); schedule(ix, { skipGaps: false }); schedule(ix, null); });
  const snap = s => JSON.stringify(s);
  for (const i of [n - 1, 10, 499, 500, 250, n - 2, 0, 333, 501]) {
    const fresh = index(bundle);
    assert.equal(snap(stateAt(ix, i)), snap(stateAt(fresh, i)), 'position ' + i);
  }
  assert.equal(Object.getPrototypeOf(last.nodes), null);
  assert.equal(typeof ({}).polluted, 'undefined');
});

test('toolSummary on the real run never throws and always names something', () => {
  const ix = index(fixture());
  const s = stateAt(ix, ix.events.length - 1);
  const tools = s.transcript.filter(x => x.kind === 'tool');
  assert.ok(tools.length > 100);
  const line = toolSummary(tools);
  // In this run two send_agent_message calls were rejected, and two request_human_input calls never came back because the
  // run ended while they waited. Both are reported as what they are, and neither is shown as still running.
  assert.equal(line, '140 tool calls · Update task ×21, Message ×81, Read inbox ×6, Write artifact ×29, Ask you ×3 · 2 failed · 2 stopped');
  assert.doesNotMatch(line, /running/);
});
