// The run bar: the same compact row as the swarm screen. Status dot, "$spent / $budget", what is happening, the run's clock,
// and a thin budget bar. It shows the run as of the playhead, not as of the export.

import { h, setText, setClass, setStyle, setAttr } from './dom.js';
import { usdShort, statusLabel, plainReason, clock, isActive } from './format.js';

const STATUS_CLASS = { RUNNING: 'run-running', PAUSED: 'run-paused', COMPLETED: 'run-done', ERROR: 'run-error' };

export function createRunBar() {
  const dot = h('span', { class: 'run-dot' });
  const title = h('div', { class: 'run-title' });
  const detail = h('div', { class: 'run-detail' });
  const time = h('div', { class: 'run-time tele', title: 'Time into the run' });
  const fill = h('div', { class: 'budget-fill' });
  const track = h('div', { class: 'budget-track', role: 'progressbar', 'aria-label': 'Budget used', 'aria-valuemin': '0', 'aria-valuemax': '100' }, fill);
  const el = h('header', { class: 'runbar card', 'aria-label': 'Run' },
    h('div', { class: 'runbar-row' }, dot, h('div', { class: 'run-main' }, title, detail), time), track);

  // A run with no events has nothing to replay; its bar shows the run as the bundle describes it.
  const header = ix => {
    const r = ix.run, status = typeof r.status === 'string' && r.status ? (r.status === 'FAILED' ? 'ERROR' : r.status) : null;
    return { status, reason: typeof r.reason === 'string' ? r.reason : null, spent: Number.isFinite(r.spent) ? r.spent : 0, maxBudget: Number.isFinite(r.maxBudget) && r.maxBudget > 0 ? r.maxBudget : null };
  };

  function update({ ix, state }) {
    const nothing = ix.events.length === 0;
    const run = nothing ? header(ix) : state.run;
    const status = run.status;
    const ended = status !== null && status !== 'RUNNING' && status !== 'PAUSED';
    const spent = usdShort(run.spent);
    const budget = run.maxBudget !== null && run.maxBudget > 0 ? run.maxBudget : null;
    const money = budget === null ? spent : `${spent} / ${usdShort(budget)}`;
    setText(title, status === null ? `Not started · ${money}` : ended ? `${statusLabel(status)} · ${money}` : money);

    const nodes = Object.values(state.nodes);
    const working = nodes.filter(n => isActive(n.state)).length;
    const retrying = nodes.filter(n => n.retry !== null).length;
    let line;
    if (status === null) line = nothing ? 'No agent has started work.' : 'Nothing has happened yet at this point in the run.';
    else if (!ended) {
      line = nothing ? 'No agent has started work.' : [`${working} working`, retrying ? `${retrying} waiting on the provider` : null].filter(Boolean).join(' · ');
      if (status === 'PAUSED') line = 'Paused' + (working ? ` · ${working} still finishing` : '');
    } else line = plainReason(run.reason, true);
    setText(detail, line);
    setClass(detail, 'warn', status === 'ERROR');

    for (const c of Object.values(STATUS_CLASS)) setClass(el, c, false);
    setClass(el, STATUS_CLASS[status] ?? 'run-idle', true);

    const fraction = budget === null ? 0 : Math.max(0, Math.min(1, run.spent / budget));
    setStyle(fill, 'width', `${(fraction * 100).toFixed(2)}%`);
    setClass(fill, 'over', fraction >= 1);
    setClass(fill, 'near', fraction >= 0.8 && fraction < 1);
    setAttr(track, 'aria-valuenow', budget === null ? null : Math.round(fraction * 100));
    setAttr(track, 'hidden', budget === null ? true : null);

    setText(time, state.t === null ? '0:00' : clock(state.t - ix.start));
    setAttr(dot, 'title', statusLabel(status));
  }
  return { el, update };
}
