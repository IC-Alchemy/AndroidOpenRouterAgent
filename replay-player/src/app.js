// The player. Reads the run out of the page, then owns the playhead: where we are (an event index), whether we are playing, and
// at what speed. Every view is drawn from `stateAt(ix, pos)`; nothing is kept that the events did not say.
//
// No timer or animation frame runs unless something is playing. A paused player is a still page.

import { index, stateAt, schedule, indexAtPlayTime } from './engine.js';
import { safeHref } from './markdown.js';
import { readBundle, LoadError } from './load.js';
import { h, icon, setAttr, setClass } from './ui/dom.js';
import { dateTime } from './ui/format.js';
import { prevChapter, nextChapter } from './ui/derive.js';
import { createRunBar } from './ui/runbar.js';
import { createSummary } from './ui/summary.js';
import { createTransport, SPEEDS } from './ui/transport.js';
import { createTeam } from './ui/team.js';
import { createTimeline } from './ui/timeline.js';
import { createTranscript } from './ui/transcript.js';
import { createBoard } from './ui/board.js';
import { createStats } from './ui/stats.js';

const TABS = [['team', 'Team'], ['timeline', 'Timeline'], ['transcript', 'Transcript'], ['board', 'Board'], ['stats', 'Stats']];
const SCHEDULE = { gapMs: 10000, gapPlayMs: 1000 };            // quiet stretches over 10 s play as 1 s

// ---- keep the page itself in place ---------------------------------------------------------------------------------------

/** A click can only ever open a vetted http(s) or mailto link, in a new window; nothing may navigate the player. */
function guardNavigation() {
  const onLink = e => {
    const a = e.target instanceof Element ? e.target.closest('a') : null;
    if (!a) return;
    const href = a.getAttribute('href');
    if (!safeHref(href)) e.preventDefault();
    else { a.setAttribute('target', '_blank'); a.setAttribute('rel', 'noopener noreferrer nofollow'); }
  };
  document.addEventListener('click', onLink);
  document.addEventListener('auxclick', onLink);
  // A file dropped on the window would otherwise open in place of the replay.
  for (const type of ['dragover', 'drop']) document.addEventListener(type, e => e.preventDefault());
}

// ---- boot ----------------------------------------------------------------------------------------------------------------

function showFatal(mount, error) {
  const message = error instanceof LoadError ? error.message : 'Something went wrong while opening this replay.';
  mount.replaceChildren(h('main', { class: 'fatal card', role: 'alert' }, h('div', { class: 'fatal-icon' }, icon('warn', 28)),
    h('h1', {}, 'This replay can’t be opened'), h('p', {}, message),
    error instanceof LoadError ? null : h('p', { class: 'small muted' }, String(error && error.message ? error.message : error).slice(0, 300))));
}

async function boot() {
  const mount = document.getElementById('app');
  guardNavigation();
  let loaded;
  try { loaded = await readBundle(document.getElementById('bundle')?.textContent ?? ''); } catch (e) { showFatal(mount, e); return; }
  try { start(mount, loaded); } catch (e) { showFatal(mount, e); }
}

function start(mount, { bundle, newer }) {
  const ix = index(bundle);
  const n = ix.events.length;
  const last = n - 1;
  document.title = ('Replay · ' + (typeof ix.run.goal === 'string' && ix.run.goal.trim() ? ix.run.goal.trim().replace(/\s+/g, ' ') : 'swarm run')).slice(0, 80);

  const app = { pos: last, playing: false, speed: 1, clock: 0, skipGaps: true, tab: 'team', selected: null, filterNode: null, follow: false, lastRendered: null, raf: 0, lastT: null };
  let sched = schedule(ix, { skipGaps: true, ...SCHEDULE });
  const wide = matchMedia('(min-width: 900px)');
  const clockFor = pos => (pos < 0 ? 0 : sched.playTimes[pos] ?? 0);

  // ---- actions ----
  let queued = 0;
  const requestRender = () => { if (!queued) queued = requestAnimationFrame(() => { queued = 0; renderNow(); }); };
  let hashTimer = 0;
  const writeHash = () => {
    clearTimeout(hashTimer);
    hashTimer = setTimeout(() => {
      try { history.replaceState(null, '', app.pos >= last || app.pos < 0 ? location.pathname + location.search : '#e=' + encodeURIComponent(ix.events[app.pos].id)); } catch { /* a viewer that does not allow it */ }
    }, 250);
  };
  function seek(i) {
    app.pos = Math.max(-1, Math.min(last, Math.floor(i)));
    app.clock = clockFor(app.pos);
    app.lastT = null;
    writeHash();
    requestRender();
  }
  function seekRatio(r) {
    if (r <= 0) return seek(-1);
    seek(sched.totalMs > 0 ? indexAtPlayTime(sched, r * sched.totalMs) : Math.round(r * last));
  }
  function pause() {
    if (!app.playing) return;
    app.playing = false;
    cancelAnimationFrame(app.raf);
    writeHash();
    requestRender();
  }
  function tick(t) {
    if (!app.playing) return;
    const dt = app.lastT === null ? 0 : Math.min(250, t - app.lastT);
    app.lastT = t;
    app.clock += dt * app.speed;
    const target = Math.min(last, indexAtPlayTime(sched, app.clock));
    if (target !== app.pos) { app.pos = target; renderNow(); }
    if (app.clock >= sched.totalMs && app.pos >= last) { pause(); return; }
    app.raf = requestAnimationFrame(tick);
  }
  function play() {
    if (app.playing || n === 0) return;
    if (app.pos >= last) { app.pos = -1; app.clock = 0; } else app.clock = clockFor(app.pos);
    app.playing = true; app.follow = true; app.lastT = null;
    renderNow();
    app.raf = requestAnimationFrame(tick);
  }
  const toggle = () => (app.playing ? pause() : play());
  const cycleSpeed = () => { app.speed = SPEEDS[(SPEEDS.indexOf(app.speed) + 1) % SPEEDS.length]; requestRender(); };
  function setSkip(on) {
    app.skipGaps = on;
    sched = schedule(ix, { skipGaps: on, ...SCHEDULE });
    app.clock = clockFor(app.pos);
    requestRender();
  }
  const prevCh = () => { const c = prevChapter(ix, app.pos); if (c) seek(c.index); };
  const nextCh = () => { const c = nextChapter(ix, app.pos); if (c) seek(c.index); };
  const step = d => { pause(); seek(app.pos + d); };

  const actions = {
    seek, seekRatio, toggle, cycleSpeed, setSkip, prevChapter: prevCh, nextChapter: nextCh,
    scrubTo: r => { app.follow = false; seekRatio(r); },
  };

  // ---- the page ----
  const runbar = createRunBar();
  const summary = createSummary(ix, { seek });
  const team = createTeam(ix, {
    selectNode: id => { app.selected = app.selected === id ? null : id; requestRender(); },
    openTranscript: id => { app.filterNode = id; setTab('transcript'); },
  });
  const timeline = createTimeline(ix, { seek, seekRatio });
  const transcript = createTranscript(ix, { seek, openBoard: (key, version) => { board.select(key, version); setTab('board'); }, setFilter: id => { app.filterNode = id; requestRender(); } });
  const board = createBoard(ix, { seek });
  const stats = createStats(ix, { seekRatio });
  const panels = { team, timeline, transcript, board, stats };

  const tabButtons = new Map(TABS.map(([id, label]) => [id, h('button', { type: 'button', role: 'tab', class: `tab tab-${id}`, id: `tab-${id}`, 'aria-controls': `panel-${id}`, onclick: () => setTab(id) }, label)]));
  const tabs = h('nav', { class: 'tabs', role: 'tablist', 'aria-label': 'Views' }, [...tabButtons.values()]);
  const content = h('div', { class: 'content' }, timeline.el, transcript.el, board.el, stats.el);
  // One column on a phone (goal and summary, tabs, then the view). On a wide screen two: goal, summary and team on the left, the
  // tabs and their views on the right, each scrolling by itself.
  const mainEl = h('div', { class: 'main' });
  const colLeft = h('div', { class: 'col col-left' }), colRight = h('div', { class: 'col col-right' });
  const arrange = () => {
    if (wide.matches) { colLeft.replaceChildren(summary.el, team.el); colRight.replaceChildren(tabs, content); mainEl.replaceChildren(colLeft, colRight); }
    else mainEl.replaceChildren(summary.el, tabs, team.el, content);
  };
  arrange();
  const banners = h('div', { class: 'banners' });
  const transport = createTransport(ix, actions);

  function banner(kind, text, { dismiss = false, detail = null } = {}) {
    const b = h('div', { class: `banner ${kind}`, role: kind === 'warn' ? 'alert' : 'status' }, h('span', { class: 'banner-ic' }, icon(kind === 'unfinished' ? 'clock' : 'info', 18)),
      h('div', { class: 'grow' }, h('div', { class: 'banner-title' }, text), detail ? h('div', { class: 'banner-detail' }, detail) : null));
    if (dismiss) b.append(h('button', { type: 'button', class: 'btn icon-btn small', 'aria-label': 'Dismiss', onclick: () => b.remove() }, icon('close', 16)));
    banners.append(b);
    return b;
  }
  if (ix.inProgress) banner('unfinished', ix.exportedAt !== null ? `Unfinished · as of ${dateTime(ix.exportedAt)}` : 'Unfinished · as of the moment it was exported',
    { detail: 'The run was still going when this replay was made, so it ends where the log did.' });
  if (newer) banner('warn', 'This replay was made by a newer version of the app.', { dismiss: true, detail: 'Some things may be missing or wrong here.' });

  const empty = n === 0;
  const emptyCard = h('section', { class: 'empty-run card', role: 'status' }, icon('clock', 28), h('h2', {}, 'Nothing happened in this run yet'),
    h('p', {}, 'No agent has done anything, so there is nothing to replay. The run bar above is what the run looked like when this replay was made.'));
  mount.replaceChildren(h('div', { class: 'app' + (empty ? ' is-empty' : '') }, runbar.el, banners, empty ? h('div', { class: 'main' }, summary.el, emptyCard) : mainEl, empty ? null : transport.el));

  function setTab(id) {
    app.tab = id;
    app.follow = false;
    renderNow();
    // On a phone the page scrolls as one column: bring the new view's top up under the tab bar.
    if (!wide.matches && mainEl.scrollTop > tabs.offsetTop) mainEl.scrollTop = tabs.offsetTop;
  }
  const effectiveTab = () => (wide.matches && app.tab === 'team' ? 'timeline' : app.tab);

  // ---- drawing ----
  function renderNow() {
    const state = stateAt(ix, app.pos);
    const active = effectiveTab();
    const stepFrom = app.playing && app.lastRendered !== null && app.pos > app.lastRendered ? app.lastRendered : null;
    const ctx = { ix, sched, skipGaps: app.skipGaps, state, pos: app.pos, stepFrom, playing: app.playing, speed: app.speed, selected: app.selected, filterNode: app.filterNode, follow: app.follow && app.playing };
    runbar.update(ctx);
    summary.update(ctx);
    if (empty) return;
    transport.update(ctx);
    for (const [id, btn] of tabButtons) {
      setAttr(btn, 'aria-selected', String(id === active));
      setAttr(btn, 'tabindex', id === active ? '0' : '-1');
      setClass(btn, 'on', id === active);
    }
    const teamShown = wide.matches || active === 'team';
    for (const [id, p] of Object.entries(panels)) setAttr(p.el, 'hidden', id === 'team' ? (teamShown ? null : true) : id === active ? null : true);
    if (teamShown) team.update(ctx);
    if (active !== 'team') panels[active].update(ctx);
    app.lastRendered = app.pos;
  }
  wide.addEventListener('change', () => { arrange(); requestRender(); });
  for (const sc of [mainEl, content, team.el]) for (const type of ['wheel', 'touchmove']) sc.addEventListener(type, () => { app.follow = false; }, { passive: true });

  if (empty) { renderNow(); return; }

  // ---- links to a moment ----
  function applyHash(first) {
    const m = /^#e=(.+)$/.exec(location.hash);
    if (!m) return false;
    let id;
    try { id = decodeURIComponent(m[1]); } catch { id = m[1]; }
    const at = ix.eventIndexById(id);
    if (at < 0) {
      banner('warn', 'The moment in this link is not in this replay.', { dismiss: true, detail: first ? 'It opens at the end instead.' : 'The replay stays where it is.' });
      return false;
    }
    pause();
    app.pos = at; app.clock = clockFor(at);
    requestRender();
    return true;
  }
  window.addEventListener('hashchange', () => applyHash(false));
  applyHash(true);

  // ---- keys ----
  document.addEventListener('keydown', e => {
    if (e.defaultPrevented || e.ctrlKey || e.metaKey || e.altKey) return;
    const t = e.target instanceof Element ? e.target : null;
    if (t && t.closest('input:not([type=range]):not([type=checkbox]), textarea, select, [contenteditable]')) return;
    switch (e.key) {
      case ' ':
        if (t && t.closest('button, a, summary, input[type=checkbox], [role=button], [role=tab]')) return;   // space keeps its job on a control
        e.preventDefault(); toggle(); break;
      case 'ArrowLeft': e.preventDefault(); step(-1); break;
      case 'ArrowRight': e.preventDefault(); step(1); break;
      case 'j': case 'J': prevCh(); break;
      case 'k': case 'K': nextCh(); break;
      default: return;
    }
  });

  renderNow();
}

boot();
