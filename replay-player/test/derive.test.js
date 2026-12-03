import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { index } from '../src/engine.js';
import { orderNodes, whoIs, lanes, feed, FEED_FILTERS, costSeries, prevChapter, nextChapter, chapterAt, summaryInfo } from '../src/ui/derive.js';

const fixture = () => JSON.parse(readFileSync(new URL('../fixtures/real-run.json', import.meta.url), 'utf8'));
let nextId = 1;
const ev = (type, node, p = {}, t = 0, target) => ({ id: nextId++, t, type, node, ...(target ? { target } : {}), p });
const bundleOf = (events, nodes = [], extra = {}) => ({ format: 'swarm-run-bundle', version: 1, exportedAt: 0, inProgress: false, run: { id: 'r' }, nodes, events, summary: null, ...extra });
const spawn = (id, t = 0, extra = {}) => ev('SPAWN', id, { nodeId: id, name: id.toUpperCase(), kind: 'LOCAL_AGENT', model: 'm', state: 'IDLE', ...extra }, t);

test('agents are ordered with their helpers right after them', () => {
  const ix = index(bundleOf([spawn('a'), spawn('w1', 1, { kind: 'OR_SUBAGENT', parentId: 'a' }), spawn('b', 2), spawn('w2', 3, { kind: 'OR_ADVISOR', parentId: 'a' }), spawn('orphan', 4, { kind: 'OR_SUBAGENT', parentId: 'gone' })]));
  assert.deepEqual(orderNodes(ix), ['a', 'w1', 'w2', 'b', 'orphan']);
  assert.deepEqual(orderNodes(index(null)), []);
});

test('whoIs names people, broadcasts and agents the log never introduced', () => {
  const ix = index(bundleOf([spawn('a')]));
  assert.deepEqual(['a', 'HUMAN', '*', null, 'zz'].map(id => whoIs(ix, id)), ['A', 'You', 'everyone', 'Someone', 'An agent']);
});

test('lanes follow STATE_CHANGE per agent and mark messages, questions, board writes and failures', () => {
  const events = [spawn('a'), spawn('b'),
    ev('STATE_CHANGE', 'a', { nodeId: 'a', state: 'THINKING' }, 10),
    ev('MSG_SENT', 'a', { from: 'a', to: 'b', text: 'hi' }, 20, 'b'),
    ev('STATE_CHANGE', 'a', { nodeId: 'a', state: 'TOOL_CALL' }, 30),
    ev('TOOL_END', 'a', { name: 'x', callId: 'c', success: false, error: 'boom' }, 40),
    ev('HUMAN_INPUT_REQUIRED', 'b', { nodeId: 'b', question: 'q?' }, 50),
    ev('BLACKBOARD_UPDATE', 'b', { key: 'k', item: { id: 'i', kind: 'ARTIFACT', title: 't', content: '', version: 1 } }, 60),
    ev('STATE_CHANGE', 'a', { nodeId: 'a', state: 'DONE' }, 70),
    ev('RUN_COMPLETE', null, { status: 'COMPLETED' }, 80)];
  const l = lanes(index(bundleOf(events)));
  const a = l.find(x => x.id === 'a'), b = l.find(x => x.id === 'b');
  assert.deepEqual(a.segments, [{ from: 0, to: 2, state: 'IDLE' }, { from: 2, to: 4, state: 'THINKING' }, { from: 4, to: 8, state: 'TOOL_CALL' }, { from: 8, to: 9, state: 'DONE' }]);
  assert.deepEqual(a.marks.map(m => [m.i, m.kind]), [[3, 'message'], [5, 'fail']]);
  assert.deepEqual(b.marks.map(m => [m.i, m.kind]), [[6, 'question'], [7, 'board']]);
  assert.deepEqual(b.segments, [{ from: 1, to: 9, state: 'IDLE' }], 'an agent that never changes state is idle to the end');
});

test('lanes on the real run: every agent has segments and they never overlap', () => {
  const ix = index(fixture());
  const l = lanes(ix);
  assert.equal(l.length, 6);
  for (const lane of l) {
    assert.ok(lane.segments.length > 0, lane.name);
    for (let k = 1; k < lane.segments.length; k++) assert.ok(lane.segments[k].from >= lane.segments[k - 1].to, lane.name + ' segment order');
    assert.ok(lane.segments.every(s => s.to > s.from && s.to <= ix.events.length - 1));
  }
});

test('the feed reads as sentences, with a failed call and a late answer', () => {
  const events = [spawn('a'), spawn('b', 1, { parentId: 'a', parentNodeId: 'a' }),
    ev('MSG_SENT', 'a', { from: 'a', to: 'b', subject: 'Plan', text: 'x'.repeat(300) }, 10, 'b'),
    ev('BLACKBOARD_UPDATE', 'b', { key: 'doc', item: { id: 'i', kind: 'ARTIFACT', title: 'Design', content: '', version: 2, ownerNodeId: 'b' } }, 20)];
  const q = ev('HUMAN_INPUT_REQUIRED', 'a', { nodeId: 'a', question: 'Which sync?', urgency: 'important' }, 30);
  events.push(q,
    ev('HUMAN_INPUT_ANSWERED', 'a', { requestId: String(q.id), nodeId: 'a', late: true }, 40),
    ev('TOOL_START', 'a', { name: 'send_agent_message', callId: 'c1', args: '{"to_agent":"B","subject":"S","body":"hello"}' }, 50),
    ev('TOOL_END', 'a', { name: 'send_agent_message', callId: 'c1', success: false, error: 'tool_rejected' }, 51),
    ev('RETRYING', 'b', { nodeId: 'b', attempt: 2, waitMs: 4200, status: 429, reason: 'rate_limited' }, 60),
    ev('RUN_ERROR', null, { status: 'FAILED', reason: 'upstream_http_429', spentUsd: 0.5 }, 70));
  const f = feed(index(bundleOf(events)));
  const by = k => f.filter(x => x.kind === k);
  assert.deepEqual(f.map(x => x.title), ['A joined', 'A hired B', 'A → B · Plan', 'B wrote Design', 'A asked you · important', 'You answered A · late',
    'A · Message', 'A · Message failed', 'B · rate limited, retry 2 in 5s', 'Run failed']);
  assert.equal(by('message')[0].detail.length, 160);
  assert.ok(by('message')[0].detail.endsWith('…'));
  assert.equal(f.find(x => x.title === 'B wrote Design').detail, 'version 2');
  assert.equal(f.find(x => x.title === 'A · Message').detail, 'to B · S · hello');
  const failed = f.filter(x => x.failed).map(x => x.title);
  assert.deepEqual(failed, ['A · Message failed', 'B · rate limited, retry 2 in 5s', 'Run failed']);
  assert.equal(f.at(-1).detail, 'The provider rate-limited an agent and retries ran out. · $0.500');
  assert.ok(f.every((x, k) => k === 0 || x.index >= f[k - 1].index), 'in event order');
});

test('feed filters: highlights leave out tool calls and turns, everything keeps them', () => {
  const f = feed(index(fixture()));
  const hi = FEED_FILTERS[0].kinds, all = FEED_FILTERS.at(-1).kinds;
  assert.ok(f.some(x => x.kind === 'tool') && f.some(x => x.kind === 'turn'));
  assert.ok(f.filter(x => hi.includes(x.kind)).length < f.length);
  assert.ok(f.every(x => all.includes(x.kind)));
  assert.equal(f.filter(x => x.kind === 'message').length, 80);
  assert.equal(f.filter(x => x.kind === 'question').length, 4, '3 asked and 1 answered');
  assert.equal(f.at(-1).title, 'Run failed');
});

test('cost series: the run total after each report, plus the final figure', () => {
  const events = [spawn('a'),
    ev('COST_TICK', 'a', { costUsd: 0.1, spent: 0.1, totalTokens: 100 }, 5),
    ev('COST_TICK', 'a', { costUsd: 0.3 }, 6),                                   // no run total in this one: skipped
    ev('COST_TICK', 'a', { costUsd: 0.4, spent: 0.4, totalTokens: 250 }, 7),
    ev('RUN_COMPLETE', null, { status: 'COMPLETED', spentUsd: 0.45 }, 9)];
  assert.deepEqual(costSeries(index(bundleOf(events))), [{ i: 1, spent: 0.1, tokens: 100 }, { i: 3, spent: 0.4, tokens: 250 }, { i: 4, spent: 0.45, tokens: 250 }]);
  const real = costSeries(index(fixture()));
  assert.ok(real.length > 50);
  assert.equal(real.at(-1).spent, 0.51177075147);
  assert.deepEqual(costSeries(index(bundleOf([spawn('a')]))), []);
});

test('chapters: previous and next are strict, and the current one is the last that started', () => {
  const evs = Array.from({ length: 10 }, (_, k) => ev('COST_TICK', 'a', {}, k));
  const ix = index(bundleOf(evs, [], { summary: { model: 'm', uptoEventId: 5, title: 't', overview: 'o', chapters: [
    { eventId: evs[7].id, title: 'C', detail: '' }, { eventId: evs[2].id, title: 'A', detail: '' }, { eventId: 99999, title: 'ghost', detail: '' }, { eventId: evs[5].id, title: 'B', detail: '' }] } }));
  assert.deepEqual(ix.chapters.map(c => [c.title, c.index]), [['A', 2], ['B', 5], ['C', 7]]);
  assert.equal(ix.droppedChapters, 1);
  assert.equal(prevChapter(ix, 5).title, 'A', 'standing on B, previous is A');
  assert.equal(prevChapter(ix, 6).title, 'B');
  assert.equal(prevChapter(ix, 2), null);
  assert.equal(nextChapter(ix, 5).title, 'C');
  assert.equal(nextChapter(ix, 7), null);
  assert.equal(nextChapter(ix, -1).title, 'A');
  assert.equal(chapterAt(ix, 1), null);
  assert.equal(chapterAt(ix, 6).title, 'B');
  assert.equal(chapterAt(ix, 9).title, 'C');
});

test('summary is out of date when the run has moved past it; the run id wins over the highest event id', () => {
  const evs = [spawn('a'), ev('COST_TICK', 'a', {}, 1), ev('COST_TICK', 'a', {}, 2)];
  const sum = upto => ({ model: 'm', uptoEventId: upto, title: 't', overview: 'o', chapters: [] });
  const last = evs.at(-1).id;
  assert.equal(summaryInfo(index(bundleOf(evs, [], { summary: sum(last) }))).stale, false, 'covers the last event');
  assert.equal(summaryInfo(index(bundleOf(evs, [], { summary: sum(last - 1) }))).stale, true);
  const withRun = bundleOf(evs, [], { summary: sum(last), run: { id: 'r', lastEventId: last + 40 } });
  const info = summaryInfo(index(withRun));
  assert.equal(info.stale, true, 'the run says it has more events than the bundle carries');
  assert.equal(info.lastEventId, last + 40);
  assert.equal(summaryInfo(index(bundleOf(evs))), null, 'no summary, nothing to be stale');
  assert.equal(summaryInfo(index(bundleOf(evs, [], { summary: { title: 'x' } }))).stale, false, 'unknown coverage is not claimed stale');
});

import { graphLayout } from '../src/ui/derive.js';

test('team map layout: every agent has a fixed place, helpers sit outside their parent, nothing overlaps', () => {
  const ix = index(bundleOf([spawn('a'), spawn('b'), spawn('c'), spawn('w', 3, { kind: 'OR_SUBAGENT', parentId: 'a' }), spawn('w2', 4, { kind: 'OR_ADVISOR', parentId: 'a' }), spawn('lost', 5, { kind: 'OR_SUBAGENT', parentId: 'nobody' })]));
  const { points, box } = graphLayout(ix);
  assert.deepEqual(Object.keys(points).sort(), ['a', 'b', 'c', 'lost', 'w', 'w2']);
  const d = (p, q) => Math.hypot(p.x - q.x, p.y - q.y);
  const ids = Object.keys(points);
  for (const id of ids) {
    const p = points[id];
    assert.ok(Number.isFinite(p.x) && Number.isFinite(p.y));
    assert.ok(p.x - p.r >= box.x && p.x + p.r <= box.x + box.w && p.y - p.r >= box.y && p.y + p.r <= box.y + box.h, id + ' is inside the box');
    for (const other of ids) if (other < id) assert.ok(d(p, points[other]) > p.r + points[other].r, `${id} and ${other} do not overlap`);
  }
  assert.ok(Math.hypot(points.w.x, points.w.y) > Math.hypot(points.a.x, points.a.y), 'a helper is further from the board than its parent');
  assert.ok(d(points.w, points.a) < d(points.w, points.b), 'and nearer its parent than the others');
  assert.deepEqual({ ...graphLayout(ix).points }, { ...points }, 'the same every time');
});

test('team map layout copes with no agents, one agent and a big team', () => {
  assert.deepEqual({ ...graphLayout(index(null)).points }, {});
  assert.equal(Object.keys(graphLayout(index(bundleOf([spawn('a')]))).points).length, 1);
  const many = index(bundleOf(Array.from({ length: 24 }, (_, k) => spawn('n' + k, k))));
  const { points } = graphLayout(many);
  const ids = Object.keys(points);
  assert.equal(ids.length, 24);
  for (const id of ids) for (const other of ids) if (other < id) assert.ok(Math.hypot(points[id].x - points[other].x, points[id].y - points[other].y) > 40, 'no two of 24 agents overlap');
  const real = graphLayout(index(fixture()));
  assert.equal(Object.keys(real.points).length, 6);
});

import { nameIds } from '../src/ui/derive.js';

test('agent ids in a tool call become agent names', () => {
  const id = '1033f125-18b7-4196-b3e7-addf831cd9e0';
  const ix = index(bundleOf([spawn(id), spawn('b')]));
  assert.equal(nameIds(ix, `to ${id} · hello ${id}`), `to ${id.toUpperCase()} · hello ${id.toUpperCase()}`);
  assert.equal(nameIds(ix, 'b says b'), 'b says b', 'short ids are left alone');
  assert.equal(nameIds(ix, null), '');
});
