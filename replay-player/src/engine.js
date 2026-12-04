// The replay engine: a run bundle plus a position gives the state of the run at that moment. Pure JS: no DOM, no
// network, no clock. Everything returned comes from the bundle's events; nothing is invented.
//
//   index(bundle)            -> ix        one pass over the bundle: ordered events, nodes, chapters, start/end
//   stateAt(ix, i)           -> state     the run after events[0..i]  (i = -1: before anything happened)
//   schedule(ix, opts)       -> {playTimes, gaps, totalMs}   when each event plays, with quiet gaps shortened
//   indexAtPlayTime(sch, ms) -> i         the last event that has played at ms
//   toolSummary(items)       -> string    "7 tool calls · Message ×6, Write artifact · 1 failed"
//
// Node state is always derived from events. The bundle's node list also carries export-time fields (state, turnsUsed,
// contextUtilization, unreadCount, retry, answeredBy); those describe the moment of export, not history, so they are
// never shown at an earlier position. They fill the last position only where the events never said (an older log).

const CHECKPOINT_EVERY = 500;

const dict = () => Object.create(null);                       // keys come from model output ("__proto__"): no prototype
const isObj = v => v !== null && typeof v === 'object' && !Array.isArray(v);
const str = v => (typeof v === 'string' && v !== '' ? v : null);
const fin = v => (typeof v === 'number' && Number.isFinite(v) ? v : null);
const EMPTY = Object.freeze({});
const payload = e => (isObj(e.p) ? e.p : EMPTY);
/** The server's FAILED is the app's (and the bundle's) ERROR. */
const normStatus = s => (s === 'FAILED' ? 'ERROR' : s);

// Event types that change what one agent is doing; an agent only they mention still gets a place on the map.
const NODE_EVENTS = new Set(['STATE_CHANGE', 'COST_TICK', 'TEXT', 'TOKEN_DELTA', 'TOOL_START', 'TOOL_END', 'RETRYING', 'MODEL_FALLBACK']);
const nodeIdOf = e => str(payload(e).nodeId) ?? str(e.node);

// ---- tool labels (the app's swarmToolName / swarmToolDetail) -------------------------------------------------------------

const TOOL_LABELS = Object.assign(dict(), {
  send_agent_message: 'Message', read_agent_inbox: 'Read inbox', board_update_task: 'Update task',
  board_write_artifact: 'Write artifact', spawn_local_agent: 'Hire agent', request_human_input: 'Ask you',
});
export function toolLabel(name) {
  const n = typeof name === 'string' ? name : '';
  return TOOL_LABELS[n] ?? n.replace(/^openrouter:/, '').replace(/_/g, ' ');
}

const STRING_FIELD = /"([a-z_]+)"\s*:\s*"((?:[^"\\]|\\.)*)/g;   // no closing quote: the args preview is cut at 280 chars

/** A one-line summary of a (possibly truncated) JSON argument preview: the fields a person cares about. */
export function toolDetail(name, args) {
  if (typeof args !== 'string' || args.trim() === '') return null;
  const f = dict();
  for (const m of args.matchAll(STRING_FIELD)) f[m[1]] = m[2].replace(/\\n/g, ' ').replace(/\\"/g, '"');
  const pick = Object.assign(dict(), {
    send_agent_message: () => [f.to_agent ? 'to ' + f.to_agent : null, f.subject, f.body],
    board_write_artifact: () => [f.key, f.title],
    board_update_task: () => [f.task_id, f.status, f.title],
    spawn_local_agent: () => [f.catalog_id ?? f.name, f.initial_task],
    request_human_input: () => [f.urgency, f.question],
    read_agent_inbox: () => [],
  });
  const parts = pick[name] ? pick[name]() : Object.values(f);
  return parts.filter(x => typeof x === 'string' && x.trim() !== '').join(' · ') || null;
}

// ---- index ----------------------------------------------------------------------------------------------------------------

function normalizeEvents(raw) {
  if (!Array.isArray(raw)) return [];
  let events = raw.filter(e => isObj(e) && typeof e.type === 'string');
  // The server logs in id order. If a bundle arrives shuffled, put it back; a missing id leaves the order as given.
  let sorted = true, numeric = true;
  for (let k = 0; k < events.length; k++) {
    if (fin(events[k].id) === null) { numeric = false; break; }
    if (k && events[k].id < events[k - 1].id) sorted = false;
  }
  if (numeric && !sorted) events = events.map((e, k) => [e, k]).sort((a, b) => a[0].id - b[0].id || a[1] - b[1]).map(x => x[0]);
  // A bad or missing time carries the previous one, so the clock never jumps. Copy, never mutate the input.
  let prev = null;
  for (let k = 0; k < events.length; k++) {
    const t = fin(events[k].t);
    if (t === null) events[k] = { ...events[k], t: prev ?? 0 };
    prev = events[k].t;
  }
  return events;
}

const endOf = e => (e.type === 'TEXT' ? Math.max(e.t, fin(payload(e).tEnd) ?? e.t) : e.t);

/**
 * One pass over the bundle. Never throws: a missing or malformed bundle gives an empty index.
 * Tolerates unknown event types, missing payloads and nodes the log never introduced.
 */
export function index(bundle) {
  const b = isObj(bundle) ? bundle : EMPTY;
  const run = isObj(b.run) ? b.run : EMPTY;
  const events = normalizeEvents(b.events);

  const nodesById = dict(), exportTime = dict(), spawnIndex = dict(), firstPrevModel = dict(), nodeIds = [];
  const identity = (id, n, p) => ({
    id, name: str(n.name) ?? str(p.name) ?? id, role: str(n.role) ?? str(p.role), kind: str(n.kind) ?? str(p.kind) ?? 'LOCAL_AGENT',
    parentId: str(n.parentId) ?? str(p.parentId) ?? str(p.parentNodeId), catalogId: str(n.catalogId), finalModel: str(n.model) ?? str(p.model) ?? str(p.modelId),
  });
  if (Array.isArray(b.nodes)) {
    for (const n of b.nodes) {
      if (!isObj(n) || !str(n.id) || nodesById[n.id]) continue;
      nodesById[n.id] = identity(n.id, n, EMPTY);
      nodeIds.push(n.id);
      exportTime[n.id] = { state: str(n.state), costUsd: fin(n.costUsd), promptTokens: fin(n.promptTokens), completionTokens: fin(n.completionTokens) };
    }
  }
  let hasResume = false;
  events.forEach((e, k) => {
    const p = payload(e), id = nodeIdOf(e);
    if (e.type === 'RUN_RESUMED') hasResume = true;
    if (e.type === 'SPAWN' && id) {
      if (spawnIndex[id] === undefined) spawnIndex[id] = k;
      if (!nodesById[id]) { nodesById[id] = identity(id, EMPTY, isObj(p.node) ? { ...p.node, ...p } : p); nodeIds.push(id); }
    } else if (id && NODE_EVENTS.has(e.type) && !nodesById[id]) {
      nodesById[id] = identity(id, EMPTY, EMPTY);                 // known only by id; shown by id
      nodeIds.push(id);
    }
    if (e.type === 'STATE_CHANGE' && id && str(p.previousModel) && firstPrevModel[id] === undefined) firstPrevModel[id] = p.previousModel;
  });

  const idToIndex = new Map();
  events.forEach((e, k) => { if (e.id !== undefined && !idToIndex.has(String(e.id))) idToIndex.set(String(e.id), k); });
  const eventIndexById = id => (id === undefined || id === null ? -1 : idToIndex.get(String(id)) ?? -1);

  // Chapters point at real events; a chapter whose event is not in the bundle is dropped, never shown.
  const summary = isObj(b.summary) ? b.summary : null;
  const chapters = [];
  let droppedChapters = 0;
  if (summary && Array.isArray(summary.chapters)) {
    for (const c of summary.chapters) {
      const at = isObj(c) ? eventIndexById(c.eventId) : -1;
      if (at < 0) { droppedChapters++; continue; }
      chapters.push({ eventId: events[at].id, title: str(c.title) ?? '', detail: typeof c.detail === 'string' ? c.detail : '', index: at });
    }
    chapters.sort((x, y) => x.index - y.index);
  }

  let start = events.length ? events[0].t : fin(run.createdAt) ?? 0;
  let end = start;
  for (const e of events) end = Math.max(end, endOf(e));

  return {
    run, inProgress: b.inProgress === true, exportedAt: fin(b.exportedAt), summary,
    events, nodesById, nodeIds, spawnIndex, chapters, droppedChapters, start, end, eventIndexById,
    hasResume,
    _exportTime: exportTime, _firstPrevModel: firstPrevModel, _cp: [], _cursor: null,
  };
}

// ---- state ----------------------------------------------------------------------------------------------------------------
// Working state W is mutated in place by apply(). Transcript items and board versions are immutable once pushed: an
// update replaces the item, so copying the arrays is enough to freeze a checkpoint or a snapshot.

function makeNode(ix, id, model) {
  const idn = ix.nodesById[id] ?? { id, name: id, role: null, kind: 'LOCAL_AGENT', parentId: null };
  return {
    id, name: idn.name, role: idn.role, kind: idn.kind, parentId: idn.parentId,
    state: 'IDLE', model: model ?? null, costUsd: 0, promptTokens: 0, completionTokens: 0, tokens: 0,
    turn: 0, contextUtilization: null, lastText: null, retry: null, answeredBy: null,
  };
}

function initialW(ix) {
  const run = ix.run;
  const W = {
    i: -1,
    run: {
      status: null, reason: null, spent: 0, totalTokens: 0,
      // A resume may have changed the cap; the cap before the first resume is then not in the bundle, so it is not shown.
      maxBudget: ix.hasResume ? null : fin(run.maxBudget), maxTurns: ix.hasResume ? null : fin(run.maxTurns),
    },
    nodes: dict(), meta: dict(), transcript: [], board: dict(), edges: dict(),
    open: [], openQ: [], textOpen: dict(), qIdx: dict(), humanMsg: dict(),
    flags: { costSeen: false, runStatusSet: false, ended: false },
  };
  // Agents the log never introduced with a SPAWN are on the map from the start, as they were there before it.
  for (const id of ix.nodeIds) {
    if (ix.spawnIndex[id] !== undefined) continue;
    W.nodes[id] = makeNode(ix, id, ix._firstPrevModel[id] ?? ix.nodesById[id].finalModel);
    W.meta[id] = { stateSet: false, costSet: false };
  }
  return W;
}

function cloneW(W) {
  const copy = d => { const o = dict(); for (const k in d) o[k] = d[k]; return o; };
  const nodes = dict(), meta = dict(), board = dict();
  for (const k in W.nodes) nodes[k] = { ...W.nodes[k] };
  for (const k in W.meta) meta[k] = { ...W.meta[k] };
  for (const k in W.board) board[k] = W.board[k].slice();
  return {
    i: W.i, run: { ...W.run }, nodes, meta, transcript: W.transcript.slice(), board, edges: copy(W.edges),
    open: W.open.slice(), openQ: W.openQ.slice(), textOpen: copy(W.textOpen), qIdx: copy(W.qIdx), humanMsg: copy(W.humanMsg),
    flags: { ...W.flags },
  };
}

function ensureNode(W, ix, id) {
  if (!id) return null;
  let n = W.nodes[id];
  if (!n) {
    n = W.nodes[id] = makeNode(ix, id, ix._firstPrevModel[id] ?? ix.nodesById[id]?.finalModel);
    W.meta[id] = { stateSet: false, costSet: false };
  }
  return n;
}

const replace = (W, idx, patch) => { W.transcript[idx] = Object.freeze({ ...W.transcript[idx], ...patch }); };

/** Close tool rows whose agent (or whole run) ended without ever reporting back: stopped, not running forever. */
function stopOpenTools(W, k, t, nodeId) {
  const keep = [];
  for (const idx of W.open) {
    if (nodeId === undefined || W.transcript[idx].node === nodeId) replace(W, idx, { status: 'stopped', endI: k, endT: t });
    else keep.push(idx);
  }
  W.open = keep;
}

function recomputeRunTotals(W) {
  let spent = 0, tokens = 0;
  for (const id in W.nodes) { spent += W.nodes[id].costUsd; tokens += W.nodes[id].tokens; }
  W.run.spent = spent;
  W.run.totalTokens = tokens;
}

function apply(W, ix, e, k) {
  const p = payload(e), id = nodeIdOf(e), t = e.t;
  W.i = k;
  if (W.run.status === null) W.run.status = 'RUNNING';          // an event means the run is under way
  const item = (kind, extra) => Object.freeze({ kind, ...extra, t, i: k, id: e.id });

  switch (e.type) {
    case 'SPAWN': {
      if (!id) break;
      let n = W.nodes[id];
      if (!n) {
        n = W.nodes[id] = makeNode(ix, id, str(p.model) ?? str(p.modelId) ?? str(isObj(p.node) ? p.node.model : null) ?? ix._firstPrevModel[id] ?? ix.nodesById[id]?.finalModel);
        W.meta[id] = { stateSet: false, costSet: false };
      }
      n.state = str(p.state) ?? n.state;
      break;
    }
    case 'STATE_CHANGE': {
      if (str(p.runStatus)) { W.run.status = normStatus(p.runStatus); W.flags.runStatusSet = true; break; }
      const n = ensureNode(W, ix, id);
      if (!n) break;
      if (str(p.state)) {
        n.state = p.state;
        W.meta[id].stateSet = true;
        if (p.state === 'PAUSED' || p.state === 'DONE' || p.state === 'ERROR') n.retry = null;
        if (p.state === 'DONE' || p.state === 'ERROR') stopOpenTools(W, k, t, id);
      }
      if (str(p.model)) n.model = p.model;
      break;
    }
    case 'COST_TICK': {
      const n = ensureNode(W, ix, id);
      if (!n) break;
      const cost = fin(p.costUsd), prompt = fin(p.promptTokens), completion = fin(p.completionTokens);
      if (cost !== null) n.costUsd = cost;
      if (prompt !== null) n.promptTokens = prompt;
      if (completion !== null) n.completionTokens = completion;
      n.tokens = n.promptTokens + n.completionTokens;
      if (p.contextUtilization === null || fin(p.contextUtilization) !== null) n.contextUtilization = p.contextUtilization;
      if (fin(p.turn) !== null) n.turn = p.turn;
      W.meta[id].costSet = true;
      W.flags.costSeen = true;
      recomputeRunTotals(W);                                     // old logs: the run total is the sum of its agents
      if (fin(p.spent) !== null) W.run.spent = p.spent;
      if (fin(p.totalTokens) !== null) W.run.totalTokens = p.totalTokens;
      break;
    }
    case 'TOOL_START': {
      const n = ensureNode(W, ix, id);
      if (!n) break;
      delete W.textOpen[id];
      const name = str(p.name) ?? 'tool', callId = str(p.callId);
      if (name === 'openrouter:responses') {                       // a model call: a turn begins, not a tool row
        n.retry = null; n.answeredBy = null;
        if (fin(p.turn) !== null) n.turn = p.turn;
        break;
      }
      if (!callId) break;
      W.open.push(W.transcript.length);
      W.transcript.push(item('tool', {
        node: id, name, label: toolLabel(name), callId, args: typeof p.args === 'string' ? p.args : null,
        detail: toolDetail(name, p.args), status: 'running', error: null, endT: null, endI: null,
      }));
      break;
    }
    case 'TOOL_END': {
      const callId = str(p.callId);
      if (!callId) break;
      const at = W.open.findIndex(idx => W.transcript[idx].callId === callId);
      if (at < 0) break;                                            // a subagent's end, or a start the log never had
      const idx = W.open[at];
      W.open.splice(at, 1);
      const error = str(p.error);
      replace(W, idx, { status: p.success === false || error ? 'failed' : 'done', error, endT: t, endI: k });
      break;
    }
    case 'TEXT': {
      const n = ensureNode(W, ix, id);
      if (!n || typeof p.text !== 'string' || p.text === '') break;
      delete W.textOpen[id];
      n.lastText = p.text;
      W.transcript.push(item('text', { node: id, text: p.text, tEnd: Math.max(t, fin(p.tEnd) ?? t) }));
      break;
    }
    case 'TOKEN_DELTA': {                                           // older logs, before the server merged them into TEXT
      const n = ensureNode(W, ix, id);
      const delta = typeof p.delta === 'string' ? p.delta : '';
      if (!n || delta === '') break;
      const open = W.textOpen[id];
      if (open !== undefined) {
        const text = W.transcript[open].text + delta;
        replace(W, open, { text, tEnd: t });
        n.lastText = text;
      } else {
        W.textOpen[id] = W.transcript.length;
        W.transcript.push(item('text', { node: id, text: delta, tEnd: t }));
        n.lastText = delta;
      }
      break;
    }
    case 'MSG_SENT': {
      const from = str(p.from) ?? str(e.node), to = str(p.to) ?? str(e.target);   // to: null when the log never said
      if (!from) break;
      const text = typeof p.text === 'string' ? p.text : typeof p.body === 'string' ? p.body : '';
      W.transcript.push(item('message', {
        node: str(e.node) ?? from, from, to, subject: typeof p.subject === 'string' ? p.subject : '', text,
        human: from === 'HUMAN', expectReply: p.expectReply === true, msgId: str(p.msgId),
      }));
      // An edge fires only for a message that was really delivered. A broadcast reaches whoever is on the map right then.
      // No recipient in the log: no edge (guessing "everyone" would draw traffic that was not recorded).
      if (to === '*') { for (const other in W.nodes) if (other !== from) W.edges[from + '>' + other] = k; }
      else if (to !== null) W.edges[from + '>' + to] = k;
      if (from === 'HUMAN' && to !== null) W.humanMsg[to] = text;
      break;
    }
    case 'BLACKBOARD_UPDATE': {
      const it = isObj(p.item) ? p.item : null, key = str(p.key) ?? (it ? str(it.key) : null);
      if (!it || key === null) break;
      const list = W.board[key] ?? (W.board[key] = []);
      const version = Object.freeze({
        key, version: fin(it.version) ?? list.length + 1, kind: str(it.kind), title: str(it.title) ?? key,
        content: typeof it.content === 'string' ? it.content : '', status: str(it.status),
        owner: str(it.ownerNodeId) ?? str(e.node), itemId: str(it.id), t, i: k, id: e.id,
      });
      list.push(version);
      W.transcript.push(item('board', {
        node: version.owner, key, itemKind: version.kind, title: version.title, status: version.status,
        version: version.version, chars: version.content.length,
      }));
      break;
    }
    case 'HUMAN_INPUT_REQUIRED': {
      const requestId = str(p.requestId) ?? String(e.id);
      W.qIdx[requestId] = W.transcript.length;
      W.openQ.push(requestId);
      W.transcript.push(item('question', {
        node: id, requestId, question: typeof p.question === 'string' ? p.question : '',
        options: Object.freeze(Array.isArray(p.options) ? p.options.filter(o => typeof o === 'string') : []),
        urgency: str(p.urgency), assumption: str(p.assumption), expiresAt: fin(p.expiresAt), status: 'open',   // urgency null: never recorded, never guessed
      }));
      break;
    }
    case 'HUMAN_INPUT_EXPIRED': {
      const rid = str(p.requestId), idx = rid ? W.qIdx[rid] : undefined;
      if (idx === undefined) break;
      replace(W, idx, { status: 'expired', expiredAt: t });         // the agent went on with its assumption; a late answer is still possible until the run ends
      W.openQ = W.openQ.filter(r => r !== rid);
      break;
    }
    case 'HUMAN_INPUT_ANSWERED': {
      const rid = str(p.requestId), idx = rid ? W.qIdx[rid] : undefined;
      const q = idx === undefined ? null : W.transcript[idx];
      const cancelled = p.cancelled === true;
      let answer = typeof p.answer === 'string' ? p.answer : null;
      if (answer === null && !cancelled && q) {
        // A late answer is delivered as a message "Q: <question>\nA: <answer>"; read it back only if it is that exact pair.
        const sent = W.humanMsg[q.node], prefix = 'Q: ' + q.question + '\nA: ';
        if (typeof sent === 'string' && sent.startsWith(prefix)) answer = sent.slice(prefix.length);
      }
      W.transcript.push(item('answer', { node: id ?? (q ? q.node : null), requestId: rid, answer, late: p.late === true, cancelled }));
      if (idx !== undefined) replace(W, idx, { status: cancelled ? 'cancelled' : 'answered' });
      if (rid) W.openQ = W.openQ.filter(r => r !== rid);
      break;
    }
    case 'RETRYING': {
      const n = ensureNode(W, ix, id);
      if (!n) break;
      const waitMs = fin(p.waitMs);
      n.retry = Object.freeze({ attempt: fin(p.attempt), waitMs, status: fin(p.status), reason: str(p.reason), at: t, retryAt: waitMs === null ? null : t + waitMs });
      break;
    }
    case 'MODEL_FALLBACK': {
      const n = ensureNode(W, ix, id);
      if (n) n.answeredBy = str(p.used);
      break;
    }
    case 'RUN_RESUMED': {
      W.run.status = 'RUNNING';
      W.run.reason = null;
      if (fin(p.maxBudget) !== null) W.run.maxBudget = p.maxBudget;
      if (fin(p.maxTurns) !== null) W.run.maxTurns = p.maxTurns;
      for (const nid in W.nodes) W.nodes[nid].retry = null;
      W.flags.runStatusSet = true;
      W.flags.ended = false;
      break;
    }
    case 'RUN_COMPLETE':
    case 'RUN_ERROR': {
      W.run.status = normStatus(str(p.status) ?? (e.type === 'RUN_ERROR' ? 'FAILED' : 'COMPLETED'));
      W.run.reason = str(p.reason);
      if (fin(p.spentUsd) !== null) { W.run.spent = p.spentUsd; W.flags.costSeen = true; }
      W.flags.ended = true;
      stopOpenTools(W, k, t);
      for (const rid of W.openQ) replace(W, W.qIdx[rid], { status: 'closed' });   // an ended run closes every open question
      W.openQ = [];
      // An expired one was only answerable while the run lived on; once it ends nobody is left to receive an answer.
      for (const rid in W.qIdx) if (W.transcript[W.qIdx[rid]].status === 'expired') replace(W, W.qIdx[rid], { status: 'closed' });
      break;
    }
    default: break;                                                  // SUBAGENT_SUSPEND/RESUME, unknown types: nothing to show
  }
}

/** A frozen copy of W for the caller; the engine keeps mutating its own. */
function snapshot(W, ix, k) {
  const nodes = dict(), board = dict(), edgesFiredAt = dict();
  for (const id in W.nodes) nodes[id] = { ...W.nodes[id] };
  for (const key in W.board) board[key] = W.board[key].slice();
  for (const key in W.edges) edgesFiredAt[key] = W.edges[key];
  const run = { ...W.run };

  if (k >= 0 && k === ix.events.length - 1) {
    // The last position only: where the events never said, the export-time figures are the final state.
    for (const id in nodes) {
      const x = ix._exportTime[id], m = W.meta[id];
      if (!x || !m) continue;
      if (!m.stateSet && x.state) nodes[id].state = x.state;
      if (!m.costSet && (x.costUsd !== null || x.promptTokens !== null || x.completionTokens !== null)) {
        const n = nodes[id];
        n.costUsd = x.costUsd ?? n.costUsd;
        n.promptTokens = x.promptTokens ?? n.promptTokens;
        n.completionTokens = x.completionTokens ?? n.completionTokens;
        n.tokens = n.promptTokens + n.completionTokens;
      }
    }
    if (!W.flags.costSeen) {
      run.spent = fin(ix.run.spent) ?? run.spent;
      run.totalTokens = fin(ix.run.totalTokens) ?? run.totalTokens;
    }
    if (!W.flags.runStatusSet && !W.flags.ended) {
      if (str(ix.run.status)) run.status = normStatus(ix.run.status);
      if (run.reason === null) run.reason = str(ix.run.reason);
    }
  }

  return {
    index: k, t: k >= 0 ? ix.events[k].t : null, eventId: k >= 0 ? ix.events[k].id : null,
    run, nodes, transcript: W.transcript.slice(), board, edgesFiredAt, openQuestions: W.openQ.slice(),
  };
}

/**
 * The state after events[0..i]. i = -1 is before anything happened; i past the end is the end. The returned object is a
 * snapshot: it is never changed by later calls and changing it does not affect the engine.
 *
 * Forward playback is incremental (the engine keeps a cursor), and every 500 events a checkpoint is kept so jumping or
 * scrubbing replays at most 499 events.
 */
export function stateAt(ix, i) {
  const n = ix.events.length;
  const x = Number(i);
  const k = Number.isNaN(x) ? -1 : Math.max(-1, Math.min(n - 1, Math.floor(x)));
  const c = Math.max(0, Math.min(Math.floor((k + 1) / CHECKPOINT_EVERY), ix._cp.length - 1));   // highest stored checkpoint at or before k
  const cpAt = c * CHECKPOINT_EVERY - 1;                                           // the position it holds (c = 0: the start)
  let W = ix._cursor;
  if (!W || W.i > k || W.i < cpAt) W = c > 0 ? cloneW(ix._cp[c]) : initialW(ix);
  for (let j = W.i + 1; j <= k; j++) {
    apply(W, ix, ix.events[j], j);
    if ((j + 1) % CHECKPOINT_EVERY === 0) ix._cp[(j + 1) / CHECKPOINT_EVERY] = cloneW(W);
  }
  ix._cursor = W;
  return snapshot(W, ix, k);
}

// ---- schedule -------------------------------------------------------------------------------------------------------------

/**
 * When each event plays, in ms from the start at 1x. With skipGaps, a quiet gap longer than gapMs plays as gapPlayMs and is
 * recorded with its real length. Time an agent spent streaming a TEXT (tStart..tEnd) is activity, not silence: it plays
 * at its real length, and only the silence after it can be a gap.
 */
export function schedule(ix, opts) {
  const o = isObj(opts) ? opts : EMPTY;
  const skipGaps = o.skipGaps !== false, gapMs = fin(o.gapMs) ?? 10000, gapPlayMs = fin(o.gapPlayMs) ?? 1000;
  const ev = ix.events, n = ev.length;
  const playTimes = new Array(n), gaps = [];
  if (!n) return { playTimes, gaps, totalMs: 0 };
  playTimes[0] = 0;
  let play = 0, tm = ev[0].t, frontier = endOf(ev[0]);
  for (let i = 1; i < n; i++) {
    const now = Math.max(ev[i].t, tm);                              // a clock that steps back does not rewind the replay
    const d = now - tm;
    const active = Math.min(d, Math.max(0, frontier - tm));
    const quiet = d - active;
    let delta = d;
    if (skipGaps && quiet > gapMs) {
      delta = Math.min(d, active + gapPlayMs);
      gaps.push({ atIndex: i, realMs: quiet, playMs: delta - active });
    }
    play += delta;
    playTimes[i] = play;
    tm = now;
    frontier = Math.max(frontier, now, endOf(ev[i]));
  }
  return { playTimes, gaps, totalMs: play };
}

/** The index of the last event whose play time is at or before ms; -1 if none has played yet. */
export function indexAtPlayTime(sch, ms) {
  const pt = sch.playTimes;
  let lo = 0, hi = pt.length - 1, found = -1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (pt[mid] <= ms) { found = mid; lo = mid + 1; } else hi = mid - 1;
  }
  return found;
}

// ---- tool summary ---------------------------------------------------------------------------------------------------------

/**
 * One line over a run of tool rows, in the app's folded-row format (its toolGroupSummary):
 * "7 tool calls · Message ×6, Write artifact · 1 running · 1 failed". Labels are the swarm screens' labels in order of first
 * use. Unlike the app, a call whose agent ended without an answer is counted as "stopped", not folded into "failed".
 * Takes the transcript's tool items; anything else in the list is ignored.
 */
export function toolSummary(items) {
  if (!Array.isArray(items)) return '';
  const counts = new Map();
  let total = 0, running = 0, failed = 0, stopped = 0;
  for (const it of items) {
    if (!isObj(it) || (it.kind !== undefined && it.kind !== 'tool')) continue;       // only tool rows count
    const label = str(it.label) ?? toolLabel(str(it.name) ?? 'tool');
    counts.set(label, (counts.get(label) ?? 0) + 1);
    total++;
    if (it.status === 'running') running++;
    else if (it.status === 'failed') failed++;
    else if (it.status === 'stopped') stopped++;
  }
  if (!total) return '';
  const names = [...counts].map(([label, n]) => (n > 1 ? `${label} ×${n}` : label)).join(', ');
  return [`${total} tool ${total === 1 ? 'call' : 'calls'}`, names, running && `${running} running`, failed && `${failed} failed`, stopped && `${stopped} stopped`]
    .filter(Boolean).join(' · ');
}
