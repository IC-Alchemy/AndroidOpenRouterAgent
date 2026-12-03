// The Stats tab: totals at the playhead, how spend and tokens grew over the run, and who spent what.

import { h, s, setText, setStyle, setAttr } from './dom.js';
import { usd, usdShort, compactTokens, clock, duration } from './format.js';
import { costSeries, whoIs, orderNodes } from './derive.js';

const CH = 120;                                                   // chart height in viewBox units

function tile(label) {
  const value = h('div', { class: 'tile-value' }), sub = h('div', { class: 'tele muted tile-sub' });
  return { el: h('div', { class: 'tile card' }, h('div', { class: 'label' }, label), value, sub), value, sub };
}

function barRow() {
  const label = h('span', { class: 'bar-label' }), sub = h('span', { class: 'tele muted' }), value = h('span', { class: 'tele bar-value' });
  const fill = h('div', { class: 'bar-fill' });
  return { el: h('div', { class: 'bar-row' }, h('div', { class: 'bar-top' }, label, h('span', { class: 'grow' }), sub, value), h('div', { class: 'bar-track' }, fill)), label, sub, value, fill };
}

export function createStats(ix, { seekRatio }) {
  const series = costSeries(ix);
  const n = ix.events.length;
  const tiles = { spent: tile('Spent'), tokens: tile('Tokens'), messages: tile('Messages'), board: tile('Board') };

  // ---- charts ----
  const x = (sched, i) => (sched.totalMs > 0 ? sched.playTimes[i] / sched.totalMs : (i + 1) / n) * 1000;
  function chart(title, id, pick, fmt) {
    const clipRect = s('rect', { x: 0, y: 0, width: 1000, height: CH });
    const dim = s('path', { class: 'ch-line dim' }), lit = s('path', { class: 'ch-line lit', 'clip-path': `url(#clip-${id})` });
    const area = s('path', { class: 'ch-area', 'clip-path': `url(#clip-${id})` });
    const svg = s('svg', { class: 'chart-svg', viewBox: `0 0 1000 ${CH}`, preserveAspectRatio: 'none', 'aria-hidden': 'true' },
      s('defs', {}, s('clipPath', { id: `clip-${id}` }, clipRect)), area, dim, lit);
    const head = h('div', { class: 'playhead' });
    const top = h('span', { class: 'tele muted' }), end = h('span', { class: 'tele muted' });
    const plot = h('div', { class: 'chart-plot' }, svg, head);
    const note = h('p', { class: 'small muted chart-note', hidden: true });
    const card = h('section', { class: 'chart card', 'aria-label': title },
      h('div', { class: 'chart-head' }, h('h3', { class: 'section-title' }, title), top), plot, h('div', { class: 'chart-axis' }, h('span', { class: 'tele muted' }, '0:00'), h('span', { class: 'grow' }), end), note);
    let drag = false;
    const at = e => { const r = plot.getBoundingClientRect(); if (r.width > 0) seekRatio(Math.max(0, Math.min(1, (e.clientX - r.left) / r.width))); };
    plot.addEventListener('pointerdown', e => { drag = true; plot.setPointerCapture?.(e.pointerId); at(e); });
    plot.addEventListener('pointermove', e => { if (drag) at(e); });
    plot.addEventListener('pointerup', () => { drag = false; });
    plot.addEventListener('pointercancel', () => { drag = false; });
    let key = '';
    return {
      el: card,
      draw(sched, skipGaps) {
        const k = `${sched.totalMs}|${skipGaps}`;
        if (k === key) return;
        key = k;
        const pts = series.filter(p => pick(p) !== null);
        if (pts.length < 2) { setAttr(plot, 'hidden', true); setAttr(note, 'hidden', null); note.textContent = pts.length ? 'Only one cost report in this run, so there is no curve to draw.' : 'This run has no cost reports to draw.'; return; }
        setAttr(plot, 'hidden', null); setAttr(note, 'hidden', true);
        const max = Math.max(...pts.map(pick), 1e-12);
        const y = v => (CH - 4 - (v / max) * (CH - 10)).toFixed(2);
        // A step line: the total is only known when a report arrives, so it holds flat until the next one.
        let d = `M0 ${y(0)}`;
        for (const p of pts) { const px = x(sched, p.i).toFixed(2); d += ` H${px} V${y(pick(p))}`; }
        d += ` H1000`;
        dim.setAttribute('d', d); lit.setAttribute('d', d);
        area.setAttribute('d', `${d} V${CH} H0 Z`);
        setText(top, `up to ${fmt(max)}`);
        setText(end, clock(ix.end - ix.start));
        setAttr(note, 'hidden', skipGaps && sched.gaps.length ? null : true);
        note.textContent = `Quiet gaps are shortened here, as in playback (${sched.gaps.length} skipped, ${duration(sched.gaps.reduce((a, g) => a + g.realMs, 0))} in all).`;
      },
      mark(sched, pos) {
        const px = pos < 0 ? 0 : x(sched, pos);
        clipRect.setAttribute('width', px.toFixed(2));
        setStyle(head, 'left', (px / 10).toFixed(3) + '%');
      },
    };
  }
  const spendChart = chart('Spend over the run', 'spend', p => p.spent, usd);
  const tokenChart = chart('Tokens over the run', 'tokens', p => p.tokens, v => compactTokens(v));

  // ---- bars ----
  const agentBars = new Map(), pairBars = new Map();
  const agentList = h('div', { class: 'bars' }), pairList = h('div', { class: 'bars alt' });
  const agentEmpty = h('p', { class: 'small muted', hidden: true }, 'No agents yet at this point.');
  const pairEmpty = h('p', { class: 'small muted', hidden: true }, 'No messages between agents yet.');
  const order = orderNodes(ix);

  const el = h('section', { class: 'panel stats', id: 'panel-stats', role: 'tabpanel', 'aria-label': 'Stats' },
    h('div', { class: 'tiles' }, tiles.spent.el, tiles.tokens.el, tiles.messages.el, tiles.board.el),
    spendChart.el, tokenChart.el,
    h('h3', { class: 'section-title' }, 'Spend by agent'), agentList, agentEmpty,
    h('h3', { class: 'section-title' }, 'Busiest conversations'), pairList, pairEmpty);

  function syncBars(map, host, rows) {                            // rows: [{key, label, sub, value, frac}] already sorted
    const want = new Set(rows.map(r => r.key));
    for (const [k, b] of map) if (!want.has(k)) { b.el.remove(); map.delete(k); }
    rows.forEach((r, i) => {
      let b = map.get(r.key);
      if (!b) { b = barRow(); map.set(r.key, b); }
      if (host.children[i] !== b.el) host.insertBefore(b.el, host.children[i] ?? null);
      setText(b.label, r.label); setText(b.sub, r.sub); setText(b.value, r.value);
      setStyle(b.fill, 'width', `${Math.max(1, r.frac * 100).toFixed(1)}%`);
    });
  }

  function update({ state, sched, skipGaps, pos }) {
    spendChart.draw(sched, skipGaps); tokenChart.draw(sched, skipGaps);
    spendChart.mark(sched, pos); tokenChart.mark(sched, pos);
    const nodes = Object.values(state.nodes);
    const tin = nodes.reduce((a, b) => a + b.promptTokens, 0), tout = nodes.reduce((a, b) => a + b.completionTokens, 0);
    setText(tiles.spent.value, usd(state.run.spent));
    setText(tiles.spent.sub, state.run.maxBudget ? `of ${usdShort(state.run.maxBudget)}` : 'budget not recorded here');
    setText(tiles.tokens.value, compactTokens(state.run.totalTokens || tin + tout));
    setText(tiles.tokens.sub, `${compactTokens(tin)} in · ${compactTokens(tout)} out`);
    const pairs = new Map();
    let messages = 0;
    for (const it of state.transcript) if (it.kind === 'message') { messages++; if (it.to && it.to !== '*' && it.from) { const k = it.from + '>' + it.to; pairs.set(k, (pairs.get(k) ?? 0) + 1); } }
    setText(tiles.messages.value, String(messages));
    setText(tiles.messages.sub, `${pairs.size} conversation${pairs.size === 1 ? '' : 's'}`);
    const items = Object.values(state.board).map(v => v[v.length - 1]);
    const tasks = items.filter(v => v.kind === 'TASK').length;
    setText(tiles.board.value, String(items.length));
    setText(tiles.board.sub, `${tasks} task${tasks === 1 ? '' : 's'} · ${items.length - tasks} artifact${items.length - tasks === 1 ? '' : 's'}`);

    const byCost = order.filter(id => state.nodes[id]).sort((a, b) => state.nodes[b].costUsd - state.nodes[a].costUsd);
    const maxCost = Math.max(1e-9, ...byCost.map(id => state.nodes[id].costUsd));
    syncBars(agentBars, agentList, byCost.map(id => ({ key: id, label: state.nodes[id].name, sub: `${compactTokens(state.nodes[id].tokens)} tok`, value: usd(state.nodes[id].costUsd), frac: state.nodes[id].costUsd / maxCost })));
    setAttr(agentEmpty, 'hidden', byCost.length ? true : null);
    const top = [...pairs].sort((a, b) => b[1] - a[1]).slice(0, 6);
    const maxPair = Math.max(1, ...top.map(p => p[1]));
    syncBars(pairBars, pairList, top.map(([k, c]) => { const at = k.indexOf('>'); return { key: k, label: `${whoIs(ix, k.slice(0, at))} → ${whoIs(ix, k.slice(at + 1))}`, sub: '', value: String(c), frac: c / maxPair }; }));
    setAttr(pairEmpty, 'hidden', top.length ? true : null);
  }
  return { el, update };
}
