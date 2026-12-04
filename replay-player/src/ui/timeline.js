// The Timeline tab: one lane per agent (what each was doing, and when), and under it the run as a feed of sentences.
// Both show the whole run with the part after the playhead dimmed, so you can see where you are and jump anywhere.

import { h, s, setText, setClass, setStyle, setAttr, clear } from './dom.js';
import { clock, duration } from './format.js';
import { lanes as buildLanes, feed as buildFeed, FEED_FILTERS } from './derive.js';

const LANE_H = 26;
const MARK_KINDS = { message: 'Message sent', question: 'Asked you a question', board: 'Wrote to the board', fail: 'A tool call failed', retry: 'Waiting on the provider' };
const LEGEND = [['THINKING', 'Thinking'], ['TOOL_CALL', 'Using a tool'], ['WAITING_PEER', 'Waiting on a peer'], ['WAITING_HUMAN', 'Needs you'], ['DONE', 'Done'], ['ERROR', 'Error'], ['PAUSED', 'Paused']];
const STATES = new Set(['IDLE', 'THINKING', 'TOOL_CALL', 'SUSPENDED', 'WAITING_PEER', 'WAITING_HUMAN', 'PAUSED', 'DONE', 'ERROR']);

export function createTimeline(ix, { seek, seekRatio }) {
  const laneData = buildLanes(ix);
  const all = buildFeed(ix);
  const n = ix.events.length;

  // ---- lanes ----
  const labels = h('div', { class: 'lane-labels' }, laneData.map(l => h('div', { class: 'lane-label', title: l.name }, l.name)));
  const plotSvg = s('svg', { class: 'lane-svg', viewBox: `0 0 1000 ${Math.max(1, laneData.length) * LANE_H}`, preserveAspectRatio: 'none', 'aria-hidden': 'true' });
  const shade = h('div', { class: 'shade' }), head = h('div', { class: 'playhead' });
  const plot = h('div', { class: 'lane-plot', style: `height:${Math.max(1, laneData.length) * LANE_H}px`, role: 'slider', tabindex: -1, 'aria-label': 'Jump to a moment in the run' }, plotSvg, shade, head);
  const axis = h('div', { class: 'lane-axis tele muted' }, h('span', {}, '0:00'), h('span', { class: 'axis-note' }), h('span', { class: 'axis-end' }));
  const legendStates = new Set();
  for (const l of laneData) for (const sg of l.segments) legendStates.add(sg.state);
  const legend = h('div', { class: 'legend small muted' },
    LEGEND.filter(([st]) => legendStates.has(st)).map(([st, label]) => h('span', { class: `legend-item st-${st}` }, h('i', { class: 'swatch' }), label)),
    Object.entries(MARK_KINDS).filter(([k]) => laneData.some(l => l.marks.some(m => m.kind === k))).map(([k, label]) => h('span', { class: 'legend-item' }, h('i', { class: `mark-swatch mk-${k}` }), label)));
  const lanesCard = h('section', { class: 'lanes-card card', 'aria-label': 'Lanes' },
    h('div', { class: 'lanes' }, labels, h('div', { class: 'lane-col' }, plot, axis)), legend);

  const x = (sched, i) => (i < 0 ? 0 : sched.totalMs > 0 ? sched.playTimes[i] / sched.totalMs : (i + 1) / n) * 1000;
  let lanesKey = '';
  function drawLanes(sched, skipGaps) {
    const key = `${sched.totalMs}|${sched.gaps.length}|${skipGaps}`;
    if (key === lanesKey) return;
    lanesKey = key;
    clear(plotSvg);
    laneData.forEach((l, k) => {
      const y = k * LANE_H;
      plotSvg.append(s('line', { class: 'lane-rule', x1: 0, x2: 1000, y1: y + LANE_H - 0.5, y2: y + LANE_H - 0.5 }));
      for (const sg of l.segments) {
        const x1 = x(sched, sg.from), x2 = x(sched, sg.to);
        plotSvg.append(s('rect', { class: `seg st-${STATES.has(sg.state) ? sg.state : 'IDLE'}`, x: x1.toFixed(2), y: y + 6, width: Math.max(0.8, x2 - x1).toFixed(2), height: LANE_H - 12 }));
      }
    });
    for (const g of sched.gaps) {                                // a quiet stretch the playback skips, with its real length
      const gx = x(sched, g.atIndex).toFixed(2);
      plotSvg.append(s('line', { class: 'gap-line', x1: gx, x2: gx, y1: 0, y2: laneData.length * LANE_H }, s('title', {}, `skipped ${duration(g.realMs)}`)));
    }
    laneData.forEach((l, k) => {
      for (const m of l.marks) {
        const mx = x(sched, m.i).toFixed(2);
        plotSvg.append(s('line', { class: `mark mk-${m.kind}`, x1: mx, x2: mx, y1: k * LANE_H + 3, y2: k * LANE_H + LANE_H - 3 }));
      }
    });
    setText(axis.querySelector('.axis-end'), clock(ix.end - ix.start));
    setText(axis.querySelector('.axis-note'), skipGaps && sched.gaps.length ? `quiet gaps shortened (${sched.gaps.length})` : '');
  }

  let dragging = false;
  const seekAt = e => { const r = plot.getBoundingClientRect(); if (r.width > 0) seekRatio(Math.max(0, Math.min(1, (e.clientX - r.left) / r.width))); };
  plot.addEventListener('pointerdown', e => { dragging = true; plot.setPointerCapture?.(e.pointerId); seekAt(e); });
  plot.addEventListener('pointermove', e => { if (dragging) seekAt(e); });
  const up = () => { dragging = false; };
  plot.addEventListener('pointerup', up); plot.addEventListener('pointercancel', up);

  // ---- feed ----
  let filter = 'highlights';
  const chips = FEED_FILTERS.map(f => h('button', { type: 'button', class: 'chip', 'aria-pressed': f.id === filter ? 'true' : 'false', onclick: () => { filter = f.id; syncChips(); rebuildFeed(); setBoundary(posNow, false); } }, f.label));
  const syncChips = () => FEED_FILTERS.forEach((f, k) => { setClass(chips[k], 'on', f.id === filter); setAttr(chips[k], 'aria-pressed', f.id === filter ? 'true' : 'false'); });
  const list = h('div', { class: 'feed', role: 'list', 'aria-label': 'What happened' });
  const emptyFeed = h('p', { class: 'empty small muted', hidden: true });
  const filters = h('div', { class: 'chips scroll-x', role: 'group', 'aria-label': 'Filter the feed' }, chips);

  let rows = [], boundary = 0, lastSched = null, lastSkip = true, current = -1, posNow = -1;
  const KIND_ICON = { hire: 'check', message: 'mail', board: 'pen', question: 'ask', run: 'info', tool: 'info', turn: 'clock', text: 'mail' };
  function rebuildFeed() {
    const kinds = FEED_FILTERS.find(f => f.id === filter).kinds;
    const items = all.filter(it => kinds.includes(it.kind));
    clear(list);
    rows = [];
    const gaps = lastSkip && lastSched ? lastSched.gaps.slice() : [];
    let g = 0;
    const frag = document.createDocumentFragment();
    items.forEach(it => {
      while (g < gaps.length && gaps[g].atIndex <= it.index) {
        frag.append(h('div', { class: 'gap-row', role: 'listitem' }, h('span', { class: 'gap-rule' }), h('span', { class: 'gap-label tele' }, `skipped ${duration(gaps[g].realMs)}`), h('span', { class: 'gap-rule' })));
        g++;
      }
      const el = h('div', { class: `feed-row future k-${it.kind}${it.failed ? ' failed' : ''}`, role: 'listitem', tabindex: 0, 'aria-label': it.title,
        onclick: () => seek(it.index), onkeydown: e => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); e.stopPropagation(); seek(it.index); } } },
        h('span', { class: 'tele muted feed-time' }, clock(it.t - ix.start)),
        h('span', { class: 'rail' }, h('i', { class: 'rail-dot' })),
        h('div', { class: 'feed-text' }, h('div', { class: 'feed-title' }, it.title), it.detail ? h('div', { class: 'feed-detail small muted' }, it.detail) : null));
      rows.push({ it, el });
      frag.append(el);
    });
    for (; g < gaps.length; g++) frag.append(h('div', { class: 'gap-row', role: 'listitem' }, h('span', { class: 'gap-rule' }), h('span', { class: 'gap-label tele' }, `skipped ${duration(gaps[g].realMs)}`), h('span', { class: 'gap-rule' })));
    list.append(frag);
    boundary = 0; current = -1;
    setAttr(emptyFeed, 'hidden', rows.length ? true : null);
    setText(emptyFeed, all.length ? `Nothing to show under “${FEED_FILTERS.find(f => f.id === filter).label}” in this run.` : 'No events to list in this run.');
  }

  function setBoundary(pos, follow) {
    // rows are in event order: count the ones at or before the playhead
    let lo = 0, hi = rows.length;
    while (lo < hi) { const mid = (lo + hi) >> 1; if (rows[mid].it.index <= pos) lo = mid + 1; else hi = mid; }
    const nb = lo;
    if (nb !== boundary) {
      for (let k = Math.min(nb, boundary); k < Math.max(nb, boundary); k++) setClass(rows[k].el, 'future', k >= nb);
      boundary = nb;
    }
    const cur = nb - 1;
    if (cur !== current) {
      if (current >= 0 && rows[current]) setClass(rows[current].el, 'current', false);
      if (cur >= 0) setClass(rows[cur].el, 'current', true);
      current = cur;
      if (follow && cur >= 0) rows[cur].el.scrollIntoView({ block: 'nearest' });
    }
  }

  const el = h('section', { class: 'panel timeline', id: 'panel-timeline', role: 'tabpanel', 'aria-label': 'Timeline' },
    lanesCard, h('div', { class: 'feed-head' }, h('h3', { class: 'section-title' }, 'What happened'), filters), emptyFeed, list);
  syncChips();

  function update({ pos, sched, skipGaps, follow }) {
    posNow = pos;
    const changedSched = sched !== lastSched || skipGaps !== lastSkip;
    lastSched = sched; lastSkip = skipGaps;
    drawLanes(sched, skipGaps);
    if (changedSched || rows.length === 0 && list.childElementCount === 0) rebuildFeed();
    const px = (x(sched, pos) / 10).toFixed(3);
    setStyle(head, 'left', px + '%');
    setStyle(shade, 'left', px + '%');
    setBoundary(pos, follow);
  }
  return { el, update };
}
