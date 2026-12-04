// The Team tab: the agent map (who is on the team, who is talking to whom, who is working) and a roster under it.
//
// Honest motion. A node gets a ring only while its state is THINKING or TOOL_CALL. An edge pulses only when the playhead moves
// forward past a message that really was sent on it. Nothing here repeats on its own: when playback is paused, nothing moves.

import { h, s, setText, setClass, setAttr } from './dom.js';
import { usd, compactTokens, stateLabel, isActive, initials, duration, retryWhat } from './format.js';
import { orderNodes, graphLayout } from './derive.js';
import { tokenize, render } from '../markdown.js';

const PULSE_MS = 700;
const MAX_PULSES = 8;
const STATES = ['IDLE', 'THINKING', 'TOOL_CALL', 'SUSPENDED', 'WAITING_PEER', 'WAITING_HUMAN', 'PAUSED', 'DONE', 'ERROR'];
const reduceMotion = () => typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches;

const curve = (a, b) => ({ x: (a.x + b.x) / 2 - (b.y - a.y) * 0.15, y: (a.y + b.y) / 2 + (b.x - a.x) * 0.15 });
const bezier = (a, b, t) => { const k = curve(a, b), u = 1 - t; return { x: u * u * a.x + 2 * u * t * k.x + t * t * b.x, y: u * u * a.y + 2 * u * t * k.y + t * t * b.y }; };
const edgePath = (a, b) => { const k = curve(a, b); return `M${a.x.toFixed(1)} ${a.y.toFixed(1)} Q${k.x.toFixed(1)} ${k.y.toFixed(1)} ${b.x.toFixed(1)} ${b.y.toFixed(1)}`; };
function arc(r, frac) {
  const f = Math.max(0, Math.min(0.9999, frac)), a = -Math.PI / 2 + f * 2 * Math.PI;
  return `M0 ${-r} A${r} ${r} 0 ${f > 0.5 ? 1 : 0} 1 ${(Math.cos(a) * r).toFixed(2)} ${(Math.sin(a) * r).toFixed(2)}`;
}
const lastLine = t => { for (const l of String(t ?? '').split('\n').reverse()) if (l.trim()) return l.trim(); return null; };
const stateClass = st => 'st-' + (STATES.includes(st) ? st : 'IDLE');

export function createTeam(ix, { selectNode, openTranscript }) {
  const layout = graphLayout(ix);
  const order = orderNodes(ix);
  const { box, points } = layout;
  const takeaways = new Map();
  if (ix.summary && Array.isArray(ix.summary.agents)) for (const a of ix.summary.agents) if (a && typeof a.takeaway === 'string' && a.takeaway.trim() && ix.nodesById[a.nodeId]) takeaways.set(a.nodeId, a.takeaway.trim());

  // ---- the map ----
  const links = s('g', { class: 'links' }), edgeLayer = s('g', { class: 'edges' }), nodeLayer = s('g', { class: 'nodes' }), pulses = s('g', { class: 'pulses' });
  const boardLabel = s('text', { class: 'board-text', x: 0, y: 4, 'text-anchor': 'middle' }, 'Board · 0');
  const board = s('g', { class: 'board' }, s('rect', { x: -38, y: -13, width: 76, height: 26, rx: 13 }), boardLabel);
  const svg = s('svg', { class: 'graph', viewBox: `${box.x.toFixed(1)} ${box.y.toFixed(1)} ${box.w.toFixed(1)} ${box.h.toFixed(1)}`, role: 'group', 'aria-label': 'Team map' },
    links, edgeLayer, board, nodeLayer, pulses);

  const nodeEls = new Map();
  for (const id of order) {
    const p = points[id], n = ix.nodesById[id], r = p.r;
    const label = n.name.length > 18 ? n.name.slice(0, 17) + '…' : n.name;
    const g = s('g', { class: 'node st-IDLE', transform: `translate(${p.x.toFixed(1)} ${p.y.toFixed(1)})`, tabindex: 0, role: 'button', 'aria-label': `${n.name}. Open details` },
      s('circle', { class: 'halo', r: r + 7 }),
      s('circle', { class: 'disc', r }),
      s('path', { class: 'ctx', d: arc(r + 4, 0) }),
      s('text', { class: 'init', y: 4, 'text-anchor': 'middle' }, initials(n.name)),
      s('text', { class: 'lbl', y: r + 14, 'text-anchor': 'middle' }, label));
    g.addEventListener('click', () => selectNode(id));
    g.addEventListener('keydown', e => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); e.stopPropagation(); selectNode(id); } });
    nodeLayer.append(g);
    const link = s('line', { class: 'link', x1: 0, y1: 0, x2: p.x.toFixed(1), y2: p.y.toFixed(1) });
    links.append(link);
    nodeEls.set(id, { g, link, ctx: g.querySelector('.ctx'), r, state: 'st-IDLE', ctxFrac: -1 });
    if (n.kind && n.kind !== 'LOCAL_AGENT') g.classList.add('helper');
  }
  // A helper's link runs to its parent, the others to the board.
  for (const id of order) {
    const n = ix.nodesById[id], parent = points[n.parentId];
    if (parent && n.kind && n.kind !== 'LOCAL_AGENT') { const l = nodeEls.get(id).link; l.setAttribute('x1', parent.x.toFixed(1)); l.setAttribute('y1', parent.y.toFixed(1)); l.classList.add('dashed'); }
  }

  const edgeEls = new Map();                                     // 'from>to' -> {path, a, b, firedTimer}
  function edgeFor(key) {
    let e = edgeEls.get(key);
    if (e !== undefined) return e;
    const at = key.indexOf('>');
    const a = points[key.slice(0, at)], b = points[key.slice(at + 1)];
    e = a && b ? { path: s('path', { class: 'edge', d: edgePath(a, b) }), a, b, timer: null, shown: false } : null;
    edgeEls.set(key, e);
    if (e) edgeLayer.append(e.path);
    return e;
  }

  function pulse(e) {
    clearTimeout(e.timer);
    setClass(e.path, 'fired', true);
    e.timer = setTimeout(() => setClass(e.path, 'fired', false), PULSE_MS + 200);
    if (reduceMotion() || typeof e.path.animate !== 'function') return;
    const frames = [];
    for (let k = 0; k <= 14; k++) { const p = bezier(e.a, e.b, k / 14); frames.push({ transform: `translate(${p.x.toFixed(1)}px, ${p.y.toFixed(1)}px)` }); }
    const halo = s('circle', { class: 'pulse-halo', r: 9 }), dot = s('circle', { class: 'pulse-dot', r: 4 });
    pulses.append(halo, dot);
    const opts = { duration: PULSE_MS, easing: 'cubic-bezier(0.4, 0, 0.2, 1)', fill: 'forwards' };
    const done = () => { halo.remove(); dot.remove(); };
    halo.animate(frames, opts);
    dot.animate(frames, opts).onfinish = done;
    setTimeout(done, PULSE_MS + 300);                           // if the animation never reports back
  }

  // ---- the inspector (the agent you tapped) ----
  const inspector = h('section', { class: 'inspect card', hidden: true, 'aria-live': 'off' });
  const inspName = h('div', { class: 'inspect-name' }), inspRole = h('div', { class: 'small muted' }), inspPill = h('span', { class: 'pill' });
  const inspFacts = h('dl', { class: 'facts' });
  const inspNote = h('p', { class: 'inspect-note small' });
  const inspTake = h('p', { class: 'inspect-take small' });
  const inspText = h('div', { class: 'inspect-text md clamp-box' });
  const inspAvatar = h('span', { class: 'avatar lg' });
  const inspect = {
    head: h('div', { class: 'inspect-head' }, inspAvatar, h('div', { class: 'grow' }, inspName, inspRole), inspPill),
  };
  const closeBtn = h('button', { type: 'button', class: 'btn text-btn', onclick: () => selectNode(null) }, 'Close');
  const transcriptBtn = h('button', { type: 'button', class: 'btn tonal-btn' }, 'View transcript');
  inspector.append(inspect.head, inspFacts, inspNote, inspTake, inspText, h('div', { class: 'inspect-actions' }, transcriptBtn, closeBtn));
  let inspTextSource = null;

  // ---- the roster ----
  const rows = new Map();
  const roster = h('div', { class: 'roster', role: 'list', 'aria-label': 'Agents' });
  for (const id of order) {
    const n = ix.nodesById[id], helper = !!n.kind && n.kind !== 'LOCAL_AGENT';
    const avatar = h('span', { class: 'avatar' }, initials(n.name));
    const name = h('span', { class: 'agent-name' }, n.name);
    const pill = h('span', { class: 'pill' });
    const sub = h('div', { class: 'agent-sub small muted' });
    const cost = h('span', { class: 'tele' }), tokens = h('span', { class: 'tele muted' });
    const row = h('div', { class: 'agent-row' + (helper ? ' helper' : ''), role: 'listitem', tabindex: 0, 'aria-label': `${n.name}. Open details`, onclick: () => selectNode(id),
      onkeydown: e => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); e.stopPropagation(); selectNode(id); } } },
      avatar, h('div', { class: 'grow agent-main' }, h('div', { class: 'agent-line' }, name, pill), sub), h('div', { class: 'agent-nums' }, cost, tokens));
    roster.append(row);
    rows.set(id, { row, avatar, pill, sub, cost, tokens, state: '', shownPill: '' });
  }

  const empty = h('div', { class: 'empty small muted', hidden: true }, 'No agent has joined yet at this point in the run.');
  const el = h('section', { class: 'panel team', id: 'panel-team', role: 'tabpanel', 'aria-label': 'Team' },
    h('div', { class: 'graph-card card' }, svg, h('div', { class: 'hint tele muted' }, 'Tap an agent to look closer')), empty, inspector, roster);

  const stateCls = (el, from, to) => { if (from !== to) { if (from) el.classList.remove(from); el.classList.add(to); } return to; };
  let lastSelected, lastInspKey = '';

  function update({ ix: _ix, state, stepFrom, selected, playing }) {
    const ids = Object.keys(state.nodes);
    setAttr(empty, 'hidden', ids.length ? true : null);
    // Pairs that really exchanged messages, counted from the transcript; a delivery with no named sender or recipient counts for none.
    const counts = Object.create(null);
    for (const it of state.transcript) if (it.kind === 'message' && it.to && it.to !== '*') { const k = it.from + '>' + it.to; counts[k] = (counts[k] ?? 0) + 1; }

    for (const id of order) {
      const n = state.nodes[id], ne = nodeEls.get(id), re = rows.get(id);
      const present = n !== undefined;
      setAttr(ne.g, 'display', present ? null : 'none');
      setAttr(ne.link, 'display', present ? null : 'none');
      setAttr(re.row, 'hidden', present ? null : true);
      if (!present) continue;
      const cls = stateClass(n.state);
      ne.state = stateCls(ne.g, ne.state, cls);
      re.state = stateCls(re.row, re.state, cls);
      setClass(ne.g, 'active', isActive(n.state));                // the ring: only while really thinking or using a tool
      const frac = n.contextUtilization === null ? -1 : Math.max(0, Math.min(1, n.contextUtilization));
      if (frac !== ne.ctxFrac) { ne.ctxFrac = frac; setAttr(ne.ctx, 'd', arc(ne.r + 4, frac)); setAttr(ne.ctx, 'display', frac > 0 ? null : 'none'); }
      setClass(ne.g, 'selected', selected === id);
      setClass(re.row, 'selected', selected === id);

      const pillText = n.retry ? `${retryWhat(n.retry.status)} · retrying` : stateLabel(n.state);
      if (pillText !== re.shownPill) { re.shownPill = pillText; setText(re.pill, pillText); }
      setClass(re.pill, 'retry', n.retry !== null);
      setText(re.sub, n.answeredBy ? `answered by ${n.answeredBy}` : lastLine(n.lastText) ?? n.model ?? '—');
      setText(re.cost, usd(n.costUsd));
      setText(re.tokens, n.tokens ? `${compactTokens(n.tokens)} tok` : '');
      setText(re.avatar, initials(n.name));
    }
    setText(boardLabel, `Board · ${Object.keys(state.board).length}`);

    // edges
    const fired = state.edgesFiredAt, seen = new Set();
    const fresh = [];
    for (const key in fired) {
      const e = edgeFor(key);
      if (!e) continue;
      seen.add(key);
      if (!e.shown) { e.shown = true; setAttr(e.path, 'display', null); }
      const w = 1 + Math.log(1 + (counts[key] ?? 1));
      setAttr(e.path, 'stroke-width', w.toFixed(2));
      // A forward step that crossed the message that last fired this edge: that message was just "sent".
      if (playing && stepFrom !== null && stepFrom !== undefined && fired[key] > stepFrom && fired[key] <= state.index) fresh.push([fired[key], e]);
    }
    for (const [key, e] of edgeEls) if (e && e.shown && !seen.has(key)) { e.shown = false; setAttr(e.path, 'display', 'none'); }
    fresh.sort((a, b) => b[0] - a[0]);
    for (const [, e] of fresh.slice(0, MAX_PULSES)) pulse(e);

    // inspector
    const sel = selected && state.nodes[selected] ? selected : null;
    setAttr(inspector, 'hidden', sel ? null : true);
    if (sel) {
      const n = state.nodes[sel], idn = ix.nodesById[sel];
      setText(inspName, n.name); setText(inspRole, [n.role, idn.kind && idn.kind !== 'LOCAL_AGENT' ? 'helper' : null].filter(Boolean).join(' · '));
      setText(inspAvatar, initials(n.name));
      inspAvatar.className = 'avatar lg ' + stateClass(n.state);
      inspPill.className = 'pill ' + stateClass(n.state);
      setText(inspPill, stateLabel(n.state));
      const key = [sel, n.state, n.model, n.costUsd, n.tokens, n.turn, n.contextUtilization, n.retry?.at, n.answeredBy, n.lastText?.length].join('|');
      if (key !== lastInspKey) {
        lastInspKey = key;
        inspFacts.replaceChildren(...[
          ['Model', n.model ?? '—'], ['Cost', usd(n.costUsd)],
          ['Tokens', `${compactTokens(n.promptTokens)} in · ${compactTokens(n.completionTokens)} out`],
          ['Turn', n.turn ? String(n.turn) : '—'],
          ['Context used', n.contextUtilization === null ? '—' : `${Math.round(n.contextUtilization * 100)}%`],
        ].flatMap(([k, v]) => [h('dt', {}, k), h('dd', { class: 'mono' }, v)]));
        const bits = [];
        if (n.retry) bits.push(`${retryWhat(n.retry.status)}: attempt ${n.retry.attempt ?? '?'}${n.retry.waitMs !== null ? `, waiting ${duration(n.retry.waitMs)} before trying again` : ''}${n.retry.reason ? ` (${n.retry.reason.replace(/_/g, ' ')})` : ''}.`);
        if (n.answeredBy) bits.push(`The last reply came from the backup model ${n.answeredBy}.`);
        setText(inspNote, bits.join(' '));
        setAttr(inspNote, 'hidden', bits.length ? null : true);
        const take = takeaways.get(sel);
        setText(inspTake, take ? `Summary: ${take}` : '');
        setAttr(inspTake, 'hidden', take ? null : true);
        const text = n.lastText;
        if (text !== inspTextSource) {
          inspTextSource = text;
          inspText.replaceChildren(...(text ? [h('div', { class: 'label' }, 'Latest reply'), render(tokenize(text), document)] : []));
          setAttr(inspText, 'hidden', text ? null : true);
        }
      }
      if (lastSelected !== sel) { transcriptBtn.onclick = () => openTranscript(sel); }
    } else lastInspKey = '';
    lastSelected = sel;
  }
  return { el, update };
}
