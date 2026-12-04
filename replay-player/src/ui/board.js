// The Board tab: the tasks and artifacts agents wrote, as they were at the playhead. Every artifact keeps all its versions;
// pick one, read it rendered, or see what changed from the version before it.

import { h, setAttr, setClass, icon } from './dom.js';
import { clock } from './format.js';
import { whoIs } from './derive.js';
import { diffLines, diffStats } from './diff.js';
import { tokenize, render } from '../markdown.js';

export function createBoard(ix, { seek }) {
  const who = id => whoIs(ix, id);
  const sel = { key: null, version: null, view: 'rendered' };       // version null: follow the newest one
  const list = h('div', { class: 'board-list' });
  const detail = h('div', { class: 'board-detail', hidden: true });
  const empty = h('p', { class: 'empty small muted', hidden: true }, 'The board is empty at this point: no agent has written a task or an artifact yet.');
  const el = h('section', { class: 'panel board', id: 'panel-board', role: 'tabpanel', 'aria-label': 'Board' }, empty, list, detail);

  let listSig = '', detailSig = '', lastBoard = null;

  function select(key, version = null) { sel.key = key; sel.version = version; sel.view = 'rendered'; detailSig = ''; listSig += '!'; if (lastBoard) update(lastBoard); }
  function back() { sel.key = null; detailSig = ''; listSig += '!'; if (lastBoard) update(lastBoard); }

  function row(key, versions) {
    const v = versions[versions.length - 1], task = v.kind === 'TASK';
    const first = v.content.split('\n').find(l => l.trim()) ?? '';
    return h('button', { type: 'button', class: 'board-item' + (sel.key === key ? ' selected' : ''), onclick: () => select(key) },
      h('span', { class: 'bi-icon' + (task && String(v.status).toLowerCase() === 'done' ? ' done' : ''), 'aria-hidden': 'true' }, icon(task ? 'task' : 'pen', 22)),
      h('span', { class: 'grow bi-main' }, h('span', { class: 'bi-title' }, v.title),
        h('span', { class: 'bi-sub tele muted' }, [task ? (v.status ?? 'task').toLowerCase() : `v${v.version}`, who(v.owner), first.slice(0, 60)].filter(Boolean).join(' · '))));
  }

  function renderList(board) {
    const keys = Object.keys(board).sort((a, b) => board[b][board[b].length - 1].i - board[a][board[a].length - 1].i);
    const tasks = keys.filter(k => board[k][0].kind === 'TASK'), arts = keys.filter(k => board[k][0].kind !== 'TASK');
    const section = (title, ks) => ks.length ? h('div', { class: 'board-section' }, h('h3', { class: 'section-title' }, `${title} · ${ks.length}`),
      h('div', { class: 'board-rows card' }, ks.map(k => row(k, board[k])))) : null;
    list.replaceChildren(...[section('Artifacts', arts), section('Tasks', tasks)].filter(Boolean));
  }

  function renderDetail(board) {
    const versions = board[sel.key];
    const latest = versions.length - 1;
    const at = sel.version === null ? latest : Math.max(0, Math.min(latest, versions.findIndex(v => v.version === sel.version) >= 0 ? versions.findIndex(v => v.version === sel.version) : latest));
    const v = versions[at];
    const task = v.kind === 'TASK';
    const backBtn = h('button', { type: 'button', class: 'btn text-btn back-btn', onclick: back }, icon('back', 18), 'Board');
    const pick = h('div', { class: 'chips scroll-x', role: 'group', 'aria-label': 'Versions' }, versions.map((x, k) =>
      h('button', { type: 'button', class: 'chip' + (k === at ? ' on' : ''), 'aria-pressed': String(k === at), title: `Written at ${clock(x.t - ix.start)}`,
        onclick: () => { sel.version = k === latest ? null : x.version; detailSig = ''; update(lastBoard); } }, `v${x.version}`)));
    const views = at > 0 ? h('div', { class: 'seg-control', role: 'group', 'aria-label': 'View' },
      ['rendered', 'changes'].map(m => h('button', { type: 'button', class: 'seg-btn' + (sel.view === m ? ' on' : ''), 'aria-pressed': String(sel.view === m),
        onclick: () => { sel.view = m; detailSig = ''; update(lastBoard); } }, m === 'rendered' ? 'Text' : `Changes from v${versions[at - 1].version}`))) : null;
    let body;
    if (sel.view === 'changes' && at > 0) {
      const d = diffLines(versions[at - 1].content, v.content);
      if (d === null) body = h('p', { class: 'small muted' }, 'These versions are too long to compare line by line here.');
      else {
        const st = diffStats(d);
        body = h('div', {}, h('p', { class: 'small muted' }, st.add + st.del === 0 ? 'No lines changed.' : `${st.add} line${st.add === 1 ? '' : 's'} added, ${st.del} removed.`),
          h('div', { class: 'diff', role: 'table', 'aria-label': 'Changes' }, d.map(l => h('div', { class: `diff-line ${l.type}`, role: 'row' },
            h('span', { class: 'sign', 'aria-hidden': 'true' }, l.type === 'add' ? '+' : l.type === 'del' ? '−' : ' '),
            h('span', { class: 'diff-text' }, l.text === '' ? ' ' : l.text)))));
      }
    } else if (v.content.trim() === '') body = h('p', { class: 'small muted' }, 'This version has no text.');
    else { body = h('div', { class: 'md' }); body.append(render(tokenize(v.content), document)); }

    detail.replaceChildren(backBtn,
      h('div', { class: 'card detail-card' },
        h('div', { class: 'detail-head' }, h('span', { class: 'bi-icon' }, icon(task ? 'task' : 'pen', 22)), h('h3', { class: 'detail-title' }, v.title)),
        h('div', { class: 'tele muted detail-meta' }, [task ? 'task' : 'artifact', v.status ? String(v.status).toLowerCase() : null, who(v.owner), `written at ${clock(v.t - ix.start)}`].filter(Boolean).join(' · ')),
        h('div', { class: 'detail-tools' }, pick, h('button', { type: 'button', class: 'btn tonal-btn', onclick: () => seek(v.i) }, 'Go to this moment')),
        views, body));
  }

  function update(ctx) {
    lastBoard = ctx;
    const board = ctx.state.board;
    const keys = Object.keys(board);
    setAttr(empty, 'hidden', keys.length ? true : null);
    if (sel.key !== null && !board[sel.key]) { sel.key = null; sel.version = null; }      // scrubbed back to before it was written
    setClass(el, 'has-selection', sel.key !== null);
    const sig = keys.map(k => k + ':' + board[k].length + ':' + board[k][board[k].length - 1].i).join('|') + '#' + sel.key;
    if (sig !== listSig) { listSig = sig; renderList(board); }
    setAttr(list, 'hidden', keys.length ? null : true);
    if (sel.key === null) { setAttr(detail, 'hidden', true); detailSig = ''; return; }
    const dsig = `${sel.key}|${sel.version}|${sel.view}|${board[sel.key].length}`;
    if (dsig !== detailSig) { detailSig = dsig; renderDetail(board); }
    setAttr(detail, 'hidden', null);
  }
  return { el, update, select };
}
