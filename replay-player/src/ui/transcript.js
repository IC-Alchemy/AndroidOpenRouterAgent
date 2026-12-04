// The Transcript tab: what each agent said, chat style, for everyone or for one agent. Back-to-back tool calls fold into one line
// (the same summary the app shows) that opens to a readable list of arguments. Model text goes through the safe markdown renderer.

import { h, setAttr, icon } from './dom.js';
import { clock, duration, initials } from './format.js';
import { whoIs, nameIds } from './derive.js';
import { toolSummary } from '../engine.js';
import { prettyArgs } from './args.js';
import { tokenize, render } from '../markdown.js';

const PAGE = 500;                                                 // rows drawn at first, and added per "show earlier"
const QUESTION_STATUS = {
  open: ['Waiting for you', 'open'], answered: ['Answered', 'done'], expired: ['Expired · the agent went ahead', 'warn'],
  cancelled: ['Withdrawn', 'muted'], closed: ['Closed · the run ended', 'muted'],
};

const sameItems = (a, b) => a.length === b.length && a.every((x, k) => x === b[k]);

export function createTranscript(ix, { seek, openBoard, setFilter }) {
  const who = id => whoIs(ix, id);
  const named = text => nameIds(ix, text);
  const expanded = new Set();                                    // row keys the viewer opened; they stay open as rows are redrawn
  let limit = PAGE;

  const chipBar = h('div', { class: 'chips scroll-x', role: 'group', 'aria-label': 'Whose transcript' });
  const earlier = h('button', { type: 'button', class: 'btn tonal-btn show-earlier', hidden: true, onclick: () => { limit += PAGE; reRender(); } });
  const list = h('div', { class: 'rows' });
  const empty = h('p', { class: 'empty small muted', hidden: true });
  const el = h('section', { class: 'panel transcript', id: 'panel-transcript', role: 'tabpanel', 'aria-label': 'Transcript' }, chipBar, earlier, empty, list);

  // ---- pieces ----
  const timeBtn = item => h('button', { type: 'button', class: 'time-btn tele muted', title: 'Jump to this moment', onclick: e => { e.stopPropagation(); seek(item.i); } }, clock(item.t - ix.start));
  const avatar = (id, state) => id === 'HUMAN'
    ? h('span', { class: 'avatar sm you', 'aria-hidden': 'true' }, 'You')
    : h('span', { class: `avatar sm ${state ? 'st-' + state : ''}`, 'aria-hidden': 'true' }, initials(who(id)));
  const md = text => { const d = h('div', { class: 'md' }); d.append(render(tokenize(text), document)); return d; };
  const plainText = text => h('p', { class: 'plain' }, text);

  function textRow(item) {
    return h('article', { class: 'bubble agent' }, h('div', { class: 'bubble-head' }, avatar(item.node), h('strong', {}, who(item.node)), timeBtn(item)), md(item.text));
  }

  function messageRow(item) {
    const to = item.to === null ? 'someone' : who(item.to);
    return h('article', { class: 'bubble mail' + (item.human ? ' human' : '') },
      h('div', { class: 'bubble-head' }, avatar(item.from), h('strong', {}, who(item.from)), h('span', { class: 'muted arrow' }, '→'), h('strong', {}, to),
        item.expectReply ? h('span', { class: 'pill muted-pill', title: 'The sender asked for a reply' }, 'reply wanted') : null, h('span', { class: 'grow' }), timeBtn(item)),
      item.subject ? h('div', { class: 'subject' }, item.subject) : null,
      item.text ? md(item.text) : h('p', { class: 'small muted' }, 'No message text in the log.'));
  }

  function questionRow(item) {
    const [label, tone] = QUESTION_STATUS[item.status] ?? [item.status, 'muted'];
    const closedAfterExpiry = item.status === 'closed' && item.expiredAt !== undefined;
    return h('article', { class: 'qcard' },
      h('div', { class: 'bubble-head' }, h('span', { class: 'q-icon' }, icon('ask', 18)), h('strong', {}, `${who(item.node)} asked you`),
        item.urgency ? h('span', { class: `pill urgency u-${item.urgency}` }, item.urgency) : null,
        h('span', { class: `pill status ${tone}` }, closedAfterExpiry ? 'Expired · the run ended' : label), h('span', { class: 'grow' }), timeBtn(item)),
      plainText(item.question),
      item.options.length ? h('div', { class: 'options' }, item.options.map(o => h('span', { class: 'option' }, o))) : null,
      item.assumption ? h('p', { class: 'small muted' }, h('strong', {}, item.status === 'expired' || closedAfterExpiry ? 'It went ahead assuming: ' : 'If there is no answer it assumes: '), item.assumption) : null);
  }

  function answerRow(item) {
    const head = item.cancelled ? `${who(item.node)}'s question was withdrawn` : `You answered ${who(item.node)}` + (item.late ? ' · after the agent had gone ahead' : '');
    return h('article', { class: 'bubble human' },
      h('div', { class: 'bubble-head' }, avatar('HUMAN'), h('strong', {}, head), h('span', { class: 'grow' }), timeBtn(item)),
      item.cancelled ? null : item.answer !== null ? plainText(item.answer) : h('p', { class: 'small muted' }, 'The answer text is not recorded in this run’s log.'));
  }

  function boardRow(item) {
    const task = item.itemKind === 'TASK';
    return h('button', { type: 'button', class: 'boardnote', onclick: () => openBoard(item.key, item.version) },
      h('span', { class: 'bn-icon' }, icon(task ? 'task' : 'pen', 18)),
      h('span', { class: 'grow bn-text' }, h('strong', {}, who(item.node)), task ? ' updated task ' : ' wrote ', h('em', {}, item.title)),
      h('span', { class: 'tele muted' }, task ? (item.status ? String(item.status).toLowerCase() : `v${item.version}`) : `v${item.version}`),
      h('span', { class: 'tele muted' }, clock(item.t - ix.start)));
  }

  // tool calls
  const TOOL_ICON = { done: ['check', 'ok'], failed: ['close', 'bad'], stopped: ['warn', 'stop'], running: ['clock', 'run'] };
  function toolStatusLine(t) {
    if (t.status === 'failed') return `Failed${t.error ? ' · ' + t.error.replace(/_/g, ' ') : ''}`;
    if (t.status === 'stopped') return 'Never answered: the agent ended first.';
    if (t.status === 'running') return 'Still running at this point.';
    return 'Done';
  }
  function argsBlock(t) {
    const a = prettyArgs(t.args);
    const box = h('div', { class: 'args' });
    box.append(h('p', { class: `tool-status ${t.status}` }, toolStatusLine(t)));
    if (!a) { box.append(h('p', { class: 'small muted' }, 'This call had no arguments.')); return box; }
    const dl = h('dl', { class: 'args-list' });
    for (const f of a.fields) {
      dl.append(h('dt', {}, f.label), h('dd', {}, f.kind === 'text' ? named(f.value) : h('div', { class: f.kind === 'code' ? 'code-block' : 'text-block' }, named(f.value))));
    }
    box.append(dl);
    if (a.truncated) box.append(h('p', { class: 'small muted' }, 'The log keeps only the start of long arguments, so this is cut off.'));
    return box;
  }
  function toolLine(t, key) {
    const [ic, tone] = TOOL_ICON[t.status] ?? TOOL_ICON.done;
    const open = expanded.has(key);
    const body = h('div', { class: 'tool-body', hidden: !open });
    const btn = h('button', { type: 'button', class: 'tool-line', 'aria-expanded': String(open) },
      h('span', { class: `tool-ic ${tone}` }, icon(ic, 16)), h('span', { class: 'tool-name' }, t.label),
      h('span', { class: 'grow tool-detail small muted' }, named(t.detail)), h('span', { class: 'chev' }, icon('down', 18)));
    const fill = () => { if (!body.childElementCount) body.append(argsBlock(t)); };
    if (open) fill();
    btn.addEventListener('click', () => {
      const now = body.hidden;
      body.hidden = !now;
      setAttr(btn, 'aria-expanded', String(now));
      if (now) { expanded.add(key); fill(); } else expanded.delete(key);
    });
    return h('div', { class: `tool-item ${t.status}` }, btn, body);
  }
  function toolGroup(items, rowKey) {
    if (items.length === 1) return h('div', { class: 'tools single' }, toolLine(items[0], 't' + items[0].id));
    const open = expanded.has(rowKey);
    const failed = items.some(t => t.status === 'failed'), running = items.some(t => t.status === 'running'), stopped = items.some(t => t.status === 'stopped');
    const [ic, tone] = running ? TOOL_ICON.running : failed ? TOOL_ICON.failed : stopped ? TOOL_ICON.stopped : TOOL_ICON.done;
    const inner = h('div', { class: 'tools-list', hidden: !open });
    const fill = () => { if (!inner.childElementCount) items.forEach(t => inner.append(toolLine(t, 't' + t.id))); };
    if (open) fill();
    const head = h('button', { type: 'button', class: 'tools-head', 'aria-expanded': String(open) },
      h('span', { class: `tool-ic ${tone}` }, icon(ic, 16)), h('span', { class: 'grow tools-summary' }, toolSummary(items)), h('span', { class: 'chev' }, icon('down', 18)));
    head.addEventListener('click', () => {
      const now = inner.hidden;
      inner.hidden = !now;
      setAttr(head, 'aria-expanded', String(now));
      if (now) { expanded.add(rowKey); fill(); } else expanded.delete(rowKey);
    });
    return h('div', { class: 'tools group' }, h('div', { class: 'tools-meta' }, avatar(items[0].node), h('strong', {}, who(items[0].node)), h('span', { class: 'grow' }), timeBtn(items[0])), head, inner);
  }

  function gapRow(gap) {
    return h('div', { class: 'gap-row' }, h('span', { class: 'gap-rule' }), h('span', { class: 'gap-label tele' }, `skipped ${duration(gap.realMs)}`), h('span', { class: 'gap-rule' }));
  }

  // ---- rows ----
  function matches(item, node) {
    if (node === null) return true;
    if (item.kind === 'message') return item.from === node || item.to === node || item.to === '*';
    return item.node === node;
  }

  function planRows(state, filterNode, gaps) {
    const rows = [];
    let g = 0;
    const items = state.transcript.filter(it => matches(it, filterNode));
    let group = null;
    const flushGroup = () => { if (group) { rows.push({ key: 'tools:' + group[0].id, type: 'tools', items: group }); group = null; } };
    const gapsBefore = idx => { while (g < gaps.length && gaps[g].atIndex <= idx) { flushGroup(); rows.push({ key: 'gap:' + gaps[g].atIndex, type: 'gap', items: [], gap: gaps[g] }); g++; } };
    for (const it of items) {
      gapsBefore(it.i);
      if (it.kind === 'tool') {
        if (group && group[0].node !== it.node) flushGroup();
        (group ??= []).push(it);
        continue;
      }
      flushGroup();
      rows.push({ key: `${it.kind}:${it.id}`, type: it.kind, items: [it] });
    }
    flushGroup();
    return rows;
  }

  function build(row) {
    switch (row.type) {
      case 'text': return textRow(row.items[0]);
      case 'message': return messageRow(row.items[0]);
      case 'question': return questionRow(row.items[0]);
      case 'answer': return answerRow(row.items[0]);
      case 'board': return boardRow(row.items[0]);
      case 'tools': return toolGroup(row.items, row.key);
      case 'gap': return gapRow(row.gap);
      default: return null;
    }
  }

  let shown = [];                                                 // [{key, items, el}]
  let ctxNow = null, lastFilter = undefined;
  const chipKey = () => ix.nodeIds.join('|');
  let chipsBuilt = '';

  function buildChips(filterNode) {
    const key = chipKey() + '#' + filterNode;
    if (key === chipsBuilt) return;
    chipsBuilt = key;
    const mk = (id, label) => h('button', { type: 'button', class: 'chip' + (filterNode === id ? ' on' : ''), 'aria-pressed': String(filterNode === id), onclick: () => setFilter(id) }, label);
    chipBar.replaceChildren(mk(null, 'Everyone'), ...ix.nodeIds.map(id => mk(id, ix.nodesById[id].name)));
  }

  function reRender() { if (ctxNow) update(ctxNow); }

  function update(ctx) {
    ctxNow = ctx;
    const { state, filterNode, skipGaps, sched, follow } = ctx;
    if (filterNode !== lastFilter) { lastFilter = filterNode; limit = PAGE; }
    buildChips(filterNode);
    const gaps = skipGaps ? sched.gaps : [];
    const all = planRows(state, filterNode, gaps);
    const hidden = Math.max(0, all.length - limit);
    const plan = hidden ? all.slice(hidden) : all;
    setAttr(earlier, 'hidden', hidden ? null : true);
    if (hidden) earlier.textContent = `Show ${Math.min(PAGE, hidden)} earlier (${hidden} not shown)`;

    // Keep every row whose key and items are unchanged; redraw one whose items changed (a tool call finished); cut the rest.
    let k = 0;
    for (; k < plan.length && k < shown.length; k++) {
      const a = plan[k], b = shown[k];
      if (a.key !== b.key) break;
      if (!sameItems(a.items, b.items) || (a.type === 'gap' && a.gap.realMs !== b.gap.realMs)) {
        const el = build(a);
        b.el.replaceWith(el);
        shown[k] = { ...a, el };
      }
    }
    for (let j = shown.length - 1; j >= k; j--) shown[j].el.remove();
    shown.length = k;
    const frag = document.createDocumentFragment();
    for (; k < plan.length; k++) {
      const el = build(plan[k]);
      shown.push({ ...plan[k], el });
      frag.append(el);
    }
    list.append(frag);

    setAttr(empty, 'hidden', plan.length ? true : null);
    empty.textContent = state.index < 0 ? 'Nothing has been said yet at this point in the run.' : filterNode === null ? 'Nothing has been said yet at this point in the run.' : `${who(filterNode)} has not said or done anything yet at this point.`;
    if (follow && list.lastElementChild) list.lastElementChild.scrollIntoView({ block: 'nearest' });
  }
  return { el, update };
}
