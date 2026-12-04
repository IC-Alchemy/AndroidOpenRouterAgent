// The bottom bar: play and pause, speed, chapters, the scrubber with its chapter ticks, skip-quiet-gaps, and the clock.

import { h, icon, setText, setAttr, setClass, clear } from './dom.js';
import { clock, duration } from './format.js';

export const SPEEDS = [1, 4, 16, 64];
const RES = 1000;                                              // scrubber resolution

export function createTransport(ix, actions) {
  const prev = h('button', { type: 'button', class: 'btn icon-btn', 'aria-label': 'Previous chapter (J)', title: 'Previous chapter (J)', onclick: actions.prevChapter }, icon('prev'));
  const next = h('button', { type: 'button', class: 'btn icon-btn', 'aria-label': 'Next chapter (K)', title: 'Next chapter (K)', onclick: actions.nextChapter }, icon('next'));
  const playIcon = h('span', { class: 'play-icon' }, icon('play', 24));
  const play = h('button', { type: 'button', class: 'btn play-btn', 'aria-label': 'Play', title: 'Play (space)', onclick: actions.toggle }, playIcon);
  const speed = h('button', { type: 'button', class: 'chip speed', 'aria-label': 'Playback speed 1×. Tap to change', title: 'Playback speed', onclick: actions.cycleSpeed }, '1×');
  const skipBox = h('input', { type: 'checkbox', checked: true, onchange: e => actions.setSkip(e.target.checked) });
  const skip = h('label', { class: 'toggle', title: 'Quiet stretches longer than 10 seconds play as 1 second' }, skipBox, h('span', { class: 'switch', 'aria-hidden': 'true' }), h('span', { class: 'toggle-text' }, 'Skip quiet gaps'));

  const now = h('span', { class: 'tele time-now' }, '0:00');
  const total = h('span', { class: 'tele time-total' }, '0:00');
  const range = h('input', { type: 'range', class: 'scrub', min: 0, max: RES, step: 1, value: RES, 'aria-label': 'Position in the run' });
  const ticks = h('div', { class: 'ticks' });
  const scrub = h('div', { class: 'scrub-wrap' }, range, ticks);
  const events = h('span', { class: 'tele muted event-count' });
  const el = h('footer', { class: 'transport', 'aria-label': 'Playback' },
    h('div', { class: 'transport-scrub' }, now, scrub, total),
    h('div', { class: 'transport-row' }, prev, play, next, speed, h('span', { class: 'grow' }), events, skip));

  let dragging = false;
  range.addEventListener('pointerdown', () => { dragging = true; });
  const stopDrag = () => { dragging = false; };
  range.addEventListener('pointerup', stopDrag);
  range.addEventListener('pointercancel', stopDrag);
  range.addEventListener('blur', stopDrag);
  range.addEventListener('input', () => actions.scrubTo(Number(range.value) / RES));

  let ticksKey = '', shownPlaying = false;
  function buildTicks(sched) {
    const key = `${sched.totalMs}:${ix.chapters.length}:${ix.chapters.map(c => c.index).join(',')}`;
    if (key === ticksKey) return;
    ticksKey = key;
    clear(ticks);
    const n = ix.events.length;
    ix.chapters.forEach(c => {
      const frac = sched.totalMs > 0 ? sched.playTimes[c.index] / sched.totalMs : (c.index + 1) / n;
      ticks.append(h('button', { type: 'button', class: 'tick', style: `left:${(frac * 100).toFixed(3)}%`, 'aria-label': `Chapter: ${c.title}`, title: c.title,
        onclick: () => actions.seek(c.index) }));
    });
  }

  function update({ pos, playing, speed: sp, sched, skipGaps, state }) {
    buildTicks(sched);
    const n = ix.events.length, last = n - 1;
    const frac = pos < 0 ? 0 : sched.totalMs > 0 ? sched.playTimes[pos] / sched.totalMs : (pos + 1) / n;
    if (!dragging) range.value = String(Math.round(frac * RES));
    range.style.setProperty('--fill', `${(frac * 100).toFixed(2)}%`);
    setAttr(range, 'aria-valuetext', `${clock(state.t === null ? 0 : state.t - ix.start)} of ${clock(ix.end - ix.start)}, event ${Math.max(0, pos + 1)} of ${n}`);
    setText(now, clock(state.t === null ? 0 : state.t - ix.start));
    setText(total, clock(ix.end - ix.start));
    setAttr(total, 'title', `Run length ${duration(ix.end - ix.start)}`);
    setText(events, `event ${Math.max(0, pos + 1)} of ${n}`);

    const atEnd = pos >= last;
    play.setAttribute('aria-label', playing ? 'Pause' : atEnd ? 'Play from the start' : 'Play');
    play.title = playing ? 'Pause (space)' : atEnd ? 'Play from the start (space)' : 'Play (space)';
    setClass(play, 'playing', playing);
    if (playing !== shownPlaying) { shownPlaying = playing; playIcon.replaceChildren(icon(playing ? 'pause' : 'play', 24)); }
    setText(speed, `${sp}×`);
    setAttr(speed, 'aria-label', `Playback speed ${sp}×. Tap to change`);
    prev.disabled = !ix.chapters.length;
    next.disabled = !ix.chapters.length;
    skipBox.checked = skipGaps;
    setClass(scrub, 'has-ticks', ix.chapters.length > 0);
  }
  return { el, update };
}
