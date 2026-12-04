// The card above the tabs: the run's goal, and (when the bundle has one) the AI summary with its chapters.
// The summary is labelled with the model that wrote it and says when the run has moved on since.

import { h, setClass, setAttr, clear } from './dom.js';
import { dateTime } from './format.js';
import { summaryInfo, chapterAt } from './derive.js';

export function createSummary(ix, { seek }) {
  const info = summaryInfo(ix);
  const goal = typeof ix.run.goal === 'string' ? ix.run.goal.trim() : '';
  const root = h('section', { class: 'summary card', 'aria-label': 'Goal and summary' });

  // Long text (the goal, the overview) shows a few lines, with the rest one tap away; the link only appears when text is cut off.
  const clamped = (tag, cls, content) => {
    const text = h(tag, { class: `${cls} clamp` }, content);
    const more = h('button', { type: 'button', class: 'link-btn', 'aria-expanded': 'false', hidden: true, onclick: () => {
      const open = text.classList.toggle('clamp') === false;
      more.textContent = open ? 'Show less' : 'Show more';
      setAttr(more, 'aria-expanded', String(open));
    } }, 'Show more');
    const check = () => { more.hidden = text.classList.contains('clamp') ? !(text.scrollHeight > text.clientHeight + 1) : false; };
    requestAnimationFrame(check);
    window.addEventListener('resize', check);
    return [text, more];
  };
  if (goal) root.append(h('div', { class: 'goal' }, h('div', { class: 'label' }, 'Goal'), ...clamped('p', 'goal-text', goal)));

  const chips = [];
  let chapterNote = null;
  if (info) {
    const head = h('div', { class: 'ai-head' },
      h('span', { class: 'ai-chip' }, info.model ? `AI summary · ${info.model}` : 'AI summary'),
      info.stale ? h('span', { class: 'stale-chip', title: `The summary was written when the run's last event was #${info.uptoEventId}; the run goes on to #${info.lastEventId}.` },
        `Out of date · covers up to #${info.uptoEventId} of #${info.lastEventId}`) : null,
      info.generatedAt !== null ? h('span', { class: 'tele muted' }, dateTime(info.generatedAt)) : null);
    const body = h('div', { class: 'ai-body' }, head,
      info.title ? h('h2', { class: 'ai-title' }, info.title) : null,
      info.overview ? h('div', { class: 'ai-overview-box' }, ...clamped('p', 'ai-overview', info.overview)) : null);
    root.append(h('div', { class: 'ai' }, body));

    if (ix.chapters.length) {
      chapterNote = h('p', { class: 'chapter-note' });
      const strip = h('div', { class: 'chapters', role: 'list', 'aria-label': 'Chapters' });
      ix.chapters.forEach(c => {
        const b = h('button', { type: 'button', class: 'chip chapter', role: 'listitem', title: c.detail || c.title, onclick: () => seek(c.index) }, c.title || 'Chapter');
        chips.push([c, b]);
        strip.append(b);
      });
      body.append(strip, chapterNote);
    }
    if (ix.droppedChapters > 0) {
      body.append(h('p', { class: 'small muted' }, `${ix.droppedChapters} chapter${ix.droppedChapters === 1 ? '' : 's'} pointed at events that are not in this replay and ${ix.droppedChapters === 1 ? 'was' : 'were'} left out.`));
    }
    const takeaways = Array.isArray(ix.summary.agents) ? ix.summary.agents.filter(a => a && typeof a.takeaway === 'string' && a.takeaway.trim() && ix.nodesById[a.nodeId]) : [];
    if (takeaways.length) {
      body.append(h('details', { class: 'takeaways' }, h('summary', {}, 'What each agent did'),
        h('ul', {}, takeaways.map(a => h('li', {}, h('strong', {}, ix.nodesById[a.nodeId].name), ' ', a.takeaway.trim())))));
    }
  }
  if (!goal && !info) root.hidden = true;

  let lastChapter = undefined;
  function update({ pos }) {
    if (!chips.length) return;
    const cur = chapterAt(ix, pos);
    if (cur === lastChapter) return;
    lastChapter = cur;
    for (const [c, b] of chips) { const on = c === cur; setClass(b, 'current', on); setAttr(b, 'aria-current', on ? 'true' : null); }
    clear(chapterNote);
    if (cur && cur.detail) chapterNote.append(h('strong', {}, cur.title + ': '), cur.detail);
  }
  return { el: root, update };
}
