// Facts about a whole run that do not depend on where the playhead is: the order agents are shown in, their lanes, the feed of
// what happened, the spend curve, and how current the summary is. All of it read from the events; nothing is guessed.

import { toolLabel, toolDetail } from '../engine.js';
import { plainReason, usd, usdShort } from './format.js';

const isObj = v => v !== null && typeof v === 'object' && !Array.isArray(v);
const str = v => (typeof v === 'string' && v !== '' ? v : null);
const fin = v => (typeof v === 'number' && Number.isFinite(v) ? v : null);
const pOf = e => (isObj(e.p) ? e.p : {});
const nodeOf = e => str(pOf(e).nodeId) ?? str(e.node);
const clip = (s, n) => { const t = String(s ?? '').replace(/\s+/g, ' ').trim(); return t.length > n ? t.slice(0, n - 1) + '…' : t; };

/** Agent ids in the order the roster and the lanes show them: each local agent followed by the helpers it started. */
export function orderNodes(ix) {
  const ids = ix.nodeIds, byId = ix.nodesById;
  const local = id => (byId[id].kind ?? 'LOCAL_AGENT') === 'LOCAL_AGENT';
  const locals = ids.filter(local);
  const out = [];
  for (const l of locals) {
    out.push(l);
    for (const id of ids) if (!local(id) && byId[id].parentId === l) out.push(id);
  }
  for (const id of ids) if (!out.includes(id)) out.push(id);
  return out;
}

/** Where the replay can say who it was: an id, a name, "You" for the person, "everyone" for a broadcast. */
export function whoIs(ix, id) {
  if (id === null || id === undefined || id === '') return 'Someone';
  if (id === 'HUMAN') return 'You';
  if (id === '*') return 'everyone';
  return ix.nodesById[id]?.name ?? 'An agent';
}

/** A tool call names its target by id; show the agent's name wherever an id from this run appears in `text`. */
export function nameIds(ix, text) {
  let t = String(text ?? '');
  for (const id of ix.nodeIds) if (id.length >= 8 && t.includes(id)) t = t.split(id).join(ix.nodesById[id].name);
  return t;
}

// ---- lanes ---------------------------------------------------------------------------------------------------------------

/**
 * One lane per agent: the stretches of each state (from the event that began it to the event that changed it, in event
 * indexes), and the moments worth a mark: messages sent, questions asked, board writes, failed calls, provider retries.
 */
export function lanes(ix) {
  const ev = ix.events, last = Math.max(0, ev.length - 1);
  const segs = Object.create(null), marks = Object.create(null), cur = Object.create(null);
  for (const id of ix.nodeIds) { segs[id] = []; marks[id] = []; if (ix.spawnIndex[id] === undefined) cur[id] = { state: 'IDLE', from: 0 }; }
  const close = (id, to) => { const c = cur[id]; if (c && to > c.from) segs[id].push({ from: c.from, to, state: c.state }); };
  const mark = (id, i, kind) => { if (id && marks[id]) marks[id].push({ i, kind }); };
  ev.forEach((e, k) => {
    const p = pOf(e), id = nodeOf(e);
    switch (e.type) {
      case 'SPAWN': if (id && segs[id] && !cur[id]) cur[id] = { state: str(p.state) ?? 'IDLE', from: k }; break;
      case 'STATE_CHANGE':
        if (id && segs[id] && str(p.state)) { if (!cur[id]) cur[id] = { state: 'IDLE', from: k }; close(id, k); cur[id] = { state: p.state, from: k }; }
        break;
      case 'MSG_SENT': mark(str(p.from) ?? str(e.node), k, 'message'); break;
      case 'HUMAN_INPUT_REQUIRED': mark(id, k, 'question'); break;
      case 'BLACKBOARD_UPDATE': mark(str(e.node), k, 'board'); break;
      case 'TOOL_END': if (p.success === false || str(p.error)) mark(id, k, 'fail'); break;
      case 'RETRYING': mark(id, k, 'retry'); break;
      default: break;
    }
  });
  for (const id of ix.nodeIds) close(id, last);
  return ix.nodeIds.map(id => ({ id, name: ix.nodesById[id].name, segments: segs[id], marks: marks[id] }));
}

// ---- feed ----------------------------------------------------------------------------------------------------------------

export const FEED_FILTERS = [
  { id: 'highlights', label: 'Highlights', kinds: ['hire', 'message', 'board', 'question', 'run'] },
  { id: 'messages', label: 'Messages', kinds: ['message'] },
  { id: 'board', label: 'Board', kinds: ['board'] },
  { id: 'questions', label: 'Questions', kinds: ['question'] },
  { id: 'everything', label: 'Everything', kinds: ['hire', 'message', 'board', 'question', 'tool', 'turn', 'run', 'text'] },
];

/** The run's history as sentences, one per notable event (the app's feed). `index` is the event's position. */
export function feed(ix) {
  const who = id => whoIs(ix, id);
  const out = [];
  ix.events.forEach((e, index) => {
    const p = pOf(e), t = e.t, id = nodeOf(e);
    const add = (kind, actor, title, detail = null, failed = false) => out.push({ index, id: e.id, t, kind, actor, title, detail: detail || null, failed });
    switch (e.type) {
      case 'SPAWN': {
        if (!id) break;
        const name = who(id), parent = str(p.parentId) ?? str(p.parentNodeId), kind = str(p.kind) ?? ix.nodesById[id]?.kind;
        if (kind === 'OR_SUBAGENT' || kind === 'OR_ADVISOR') add('tool', parent, `${who(parent)} started worker ${name}`);
        else if (parent) add('hire', parent, `${who(parent)} hired ${name}`, str(p.model) ?? str(p.modelId));
        else add('hire', id, `${name} joined`, str(p.model) ?? str(p.modelId));
        break;
      }
      case 'MSG_SENT': {
        const from = str(p.from) ?? str(e.node), to = str(p.to) ?? str(e.target), subject = str(p.subject);
        add('message', from, `${who(from)} → ${to === null ? 'someone' : who(to)}` + (subject ? ` · ${subject}` : ''), clip(p.text ?? p.body, 160));
        break;
      }
      case 'BLACKBOARD_UPDATE': {
        const it = isObj(p.item) ? p.item : null;
        if (!it) break;
        const owner = str(it.ownerNodeId) ?? str(e.node), title = str(it.title) ?? str(p.key) ?? 'an item';
        if (it.kind === 'TASK') add('board', owner, `${who(owner)} · task ${title}`, str(it.status)?.toLowerCase());
        else add('board', owner, `${who(owner)} wrote ${title}`, fin(it.version) > 1 ? `version ${it.version}` : null);
        break;
      }
      case 'HUMAN_INPUT_REQUIRED': add('question', id, `${who(id)} asked you` + (str(p.urgency) ? ` · ${p.urgency}` : ''), str(p.question)); break;
      case 'HUMAN_INPUT_EXPIRED': add('question', id, `${who(id)} went ahead`, str(p.assumption) ? `with: ${p.assumption}` : null); break;
      case 'HUMAN_INPUT_ANSWERED':
        add('question', id, p.cancelled === true ? `${who(id)}'s question was withdrawn` : `You answered ${who(id)}` + (p.late === true ? ' · late' : ''));
        break;
      case 'TOOL_START': {
        const name = str(p.name);
        if (!name) break;
        if (name === 'openrouter:responses') add('turn', id, `${who(id)} · turn ${p.turn ?? ''}`.trim(), str(p.modelId));
        else add('tool', id, `${who(id)} · ${toolLabel(name)}`, nameIds(ix, toolDetail(name, p.args) ?? ''));
        break;
      }
      case 'TOOL_END':
        if (p.success === false || str(p.error)) add('tool', id, `${who(id)} · ${toolLabel(str(p.name) ?? 'tool')} failed`, str(p.error)?.replace(/_/g, ' '), true);
        break;
      case 'TEXT': if (str(p.text)) add('text', id, `${who(id)} wrote a reply`, clip(p.text, 160)); break;
      case 'STATE_CHANGE':
        if (str(p.runStatus) === 'PAUSED') add('run', null, 'Swarm paused');
        else if (str(p.runStatus) === 'RUNNING') add('run', null, 'Swarm resumed');
        else if (str(p.model)) add('run', id, `${who(id)} now uses ${p.model}`);
        break;
      case 'RETRYING': {
        const wait = Math.ceil((fin(p.waitMs) ?? 0) / 1000);
        add('run', id, `${who(id)} · ${p.status === 429 ? 'rate limited' : 'provider error'}, retry ${p.attempt ?? ''} in ${wait}s`.replace(/retry\s+in/, 'retry in'), str(p.reason)?.replace(/_/g, ' '), true);
        break;
      }
      case 'MODEL_FALLBACK': add('run', id, `${who(id)} · answered by backup ${str(p.used) ?? 'model'}`, str(p.requested) ? `instead of ${p.requested}` : null); break;
      case 'RUN_RESUMED': {
        const bits = [str(p.reason) ? `after: ${plainReason(p.reason)}` : null, fin(p.maxBudget) !== null ? `budget ${usdShort(p.maxBudget)}` : null].filter(Boolean);
        add('run', null, 'You continued the run', bits.join(' · '));
        break;
      }
      case 'RUN_COMPLETE': case 'RUN_ERROR': {
        const status = (str(p.status) ?? (e.type === 'RUN_ERROR' ? 'failed' : 'completed')).toLowerCase();
        const bits = [str(p.reason) ? plainReason(p.reason) : null, fin(p.spentUsd) !== null ? usd(p.spentUsd) : null].filter(Boolean);
        add('run', null, `Run ${status === 'error' ? 'failed' : status}`, bits.join(' · '), e.type === 'RUN_ERROR');
        break;
      }
      default: break;
    }
  });
  return out;
}

// ---- spend ----------------------------------------------------------------------------------------------------------------

/** The run's total spend and tokens after each cost report: [{i, spent, tokens|null}], in event order. */
export function costSeries(ix) {
  const out = [];
  ix.events.forEach((e, i) => {
    const p = pOf(e);
    if (e.type === 'COST_TICK' && fin(p.spent) !== null) out.push({ i, spent: p.spent, tokens: fin(p.totalTokens) });
    else if ((e.type === 'RUN_COMPLETE' || e.type === 'RUN_ERROR') && fin(p.spentUsd) !== null) out.push({ i, spent: p.spentUsd, tokens: out.length ? out[out.length - 1].tokens : null });
  });
  return out;
}

// ---- chapters and summary ------------------------------------------------------------------------------------------------

/** The last chapter that starts before `pos`, or null. */
export const prevChapter = (ix, pos) => { for (let k = ix.chapters.length - 1; k >= 0; k--) if (ix.chapters[k].index < pos) return ix.chapters[k]; return null; };
/** The first chapter that starts after `pos`, or null. */
export const nextChapter = (ix, pos) => ix.chapters.find(c => c.index > pos) ?? null;
/** The chapter the playhead is in: the last one that has started. */
export const chapterAt = (ix, pos) => { let found = null; for (const c of ix.chapters) { if (c.index <= pos) found = c; else break; } return found; };

/**
 * How current the summary is. The run's last event id is the run's own `lastEventId` when the bundle carries it, else the
 * highest event id in the bundle (a streamed reply is stored under its first piece, so that can be a little low).
 */
export function summaryInfo(ix) {
  const s = ix.summary;
  if (!s) return null;
  let last = fin(ix.run.lastEventId);
  if (last === null) for (const e of ix.events) { const id = fin(e.id); if (id !== null && (last === null || id > last)) last = id; }
  const upto = fin(s.uptoEventId);
  return { model: str(s.model), title: str(s.title), overview: str(s.overview), generatedAt: fin(s.generatedAt), uptoEventId: upto, lastEventId: last,
    stale: upto !== null && last !== null && last > upto };
}

// ---- the team map ---------------------------------------------------------------------------------------------------------

/**
 * Where each agent sits on the team map, fixed for the whole run so nothing jumps when an agent joins: local agents on a ring
 * around the board, helpers just outside the agent that started them. Returns { points: {id: {x, y, r}}, box: {x, y, w, h} }.
 */
export function graphLayout(ix) {
  const order = orderNodes(ix);
  const isLocal = id => (ix.nodesById[id].kind ?? 'LOCAL_AGENT') === 'LOCAL_AGENT';
  const locals = order.filter(isLocal);
  const R = Math.max(88, Math.min(180, 16 * Math.max(locals.length, 1) + 28));
  const points = Object.create(null);
  locals.forEach((id, k) => {
    const a = -Math.PI / 2 + (2 * Math.PI * k) / locals.length;
    points[id] = { x: Math.cos(a) * R, y: Math.sin(a) * R, r: 22 };
  });
  const helpers = order.filter(id => !isLocal(id));
  const byParent = new Map();
  for (const id of helpers) {
    const parent = points[ix.nodesById[id].parentId] ? ix.nodesById[id].parentId : null;
    if (!byParent.has(parent)) byParent.set(parent, []);
    byParent.get(parent).push(id);
  }
  for (const [parent, kids] of byParent) {
    const origin = parent ? points[parent] : { x: 0, y: 0 };
    // Helpers go straight out from the board through their parent; one whose parent is not on the map sits between two agents.
    const base = parent ? Math.atan2(origin.y, origin.x) : -Math.PI / 2 + Math.PI / Math.max(locals.length, 1);
    const reach = parent ? R * 0.5 : R * 1.3;
    const spread = parent ? 0.8 : 0.45;
    kids.forEach((id, k) => {
      const a = base + (k - (kids.length - 1) / 2) * spread;
      points[id] = { x: origin.x + Math.cos(a) * reach, y: origin.y + Math.sin(a) * reach, r: 14 };
    });
  }
  let minX = -50, maxX = 50, minY = -14, maxY = 14;
  for (const id in points) {
    const p = points[id];
    const half = Math.max(p.r + 10, (Math.min(18, ix.nodesById[id].name.length) * 5.4) / 2 + 8);   // the name sits under the node
    minX = Math.min(minX, p.x - half); maxX = Math.max(maxX, p.x + half);
    minY = Math.min(minY, p.y - p.r - 12); maxY = Math.max(maxY, p.y + p.r + 26);
  }
  return { points, box: { x: minX, y: minY, w: maxX - minX, h: maxY - minY }, ring: R };
}
