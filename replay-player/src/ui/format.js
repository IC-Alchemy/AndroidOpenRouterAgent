// Words and numbers, the way the swarm screens write them. Pure functions: no DOM.

const num = v => (typeof v === 'number' && Number.isFinite(v) ? v : null);

/** "$0.512": the app's usd(). */
export const usd = v => (num(v) === null ? '—' : '$' + v.toFixed(3));
/** "$4.00" / "$12.5": the app's usdShort(). */
export const usdShort = v => (num(v) === null ? '—' : '$' + v.toFixed(v >= 10 ? 1 : 2));

/** "4m 12s", "45s", "1h 02m", "2d 3h": a length of time, for skipped gaps and totals. */
export function duration(ms) {
  const t = num(ms);
  if (t === null || t < 0) return '—';
  if (t < 1000) return t === 0 ? '0s' : '<1s';
  const s = Math.round(t / 1000);
  if (s < 60) return `${s}s`;
  const m = Math.floor(s / 60);
  if (m < 60) return s % 60 ? `${m}m ${s % 60}s` : `${m}m`;
  const h = Math.floor(m / 60);
  if (h < 24) return `${h}h ${String(m % 60).padStart(2, '0')}m`;
  return `${Math.floor(h / 24)}d ${h % 24}h`;
}

/** "12:34" (or "1:02:03" past an hour): a position on the run's clock. */
export function clock(ms) {
  const t = Math.max(0, num(ms) ?? 0);
  const s = Math.floor(t / 1000), h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), sec = s % 60;
  const two = x => String(x).padStart(2, '0');
  return h ? `${h}:${two(m)}:${two(sec)}` : `${m}:${two(sec)}`;
}

/** "1.2k", "3.4M": the app's compactTokens(). */
export function compactTokens(n) {
  const v = num(n);
  if (v === null) return '—';
  if (v >= 1e6) return (v / 1e6).toFixed(1) + 'M';
  if (v >= 1e3) return (v / 1e3).toFixed(1) + 'k';
  return String(Math.round(v));
}

/** A date and time in the viewer's own locale and zone (tests pass both). */
export function dateTime(ms, locale, timeZone) {
  const t = num(ms);
  if (t === null) return '—';
  try { return new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'short', timeZone }).format(new Date(t)); }
  catch { return new Date(t).toISOString(); }
}

const STATUS = { RUNNING: 'Running', PAUSED: 'Paused', COMPLETED: 'Completed', ERROR: 'Failed', STOPPED: 'Stopped' };
export const statusLabel = s => (typeof s === 'string' && s ? STATUS[s] ?? s.charAt(0) + s.slice(1).toLowerCase() : 'Not started');

const STATE = {
  IDLE: 'Idle', THINKING: 'Thinking', TOOL_CALL: 'Using a tool', SUSPENDED: 'Suspended', WAITING_PEER: 'Waiting on a peer',
  WAITING_HUMAN: 'Needs you', PAUSED: 'Paused', DONE: 'Done', ERROR: 'Error',
};
export const stateLabel = s => STATE[s] ?? (typeof s === 'string' && s ? s.charAt(0) + s.slice(1).toLowerCase().replace(/_/g, ' ') : 'Idle');
/** An agent that is really working: the only states that get a ring. */
export const isActive = s => s === 'THINKING' || s === 'TOOL_CALL';

/** Two letters for an agent's round badge. */
export function initials(name) {
  const parts = String(name ?? '').split(/[\s_-]+/).filter(Boolean).slice(0, 2);
  return parts.map(p => [...p][0].toUpperCase()).join('') || '?';
}

/** Why a run ended, in plain words (the app's plainReason). */
export function plainReason(reason, retried = true) {
  if (typeof reason !== 'string' || reason === '') return 'The run ended.';
  const http = /^upstream_http_(\d+)$/.exec(reason);
  const code = http ? Number(http[1]) : null;
  if (code === 429) return retried ? 'The provider rate-limited an agent and retries ran out.' : 'The provider rate-limited an agent.';
  if (code !== null && code >= 500) return retried ? `The provider kept failing (HTTP ${code}) and retries ran out.` : `The provider failed (HTTP ${code}).`;
  if (code !== null) return `The provider refused a request (HTTP ${code}).`;
  switch (reason) {
    case 'upstream_connection_failed': return retried ? "Couldn't reach the provider, and retries ran out." : "Couldn't reach the provider.";
    case 'budget_exhausted': return 'The budget ran out.';
    case 'turn_limit': return 'An agent used all its turns.';
    case 'user_stop': return 'You stopped the run.';
    case 'server_shutdown': case 'server_restarted_key_not_retained': return 'The server restarted, which stopped the run.';
    case 'quiescent': return 'Every agent finished.';
    case 'peer_wait_deadlock': return 'Agents were all waiting on each other.';
    case 'usage_cost_unknown': return "The provider didn't report a cost, so the run stopped to be safe.";
    case 'provider_incomplete': return 'The provider cut a reply short.';
    case 'cancelled_request_cost_unknown': return 'An agent was stopped mid-reply, so its cost is unknown.';
    case 'wall_clock_timeout': return 'The run hit its time limit.';
    default: return reason.startsWith('upstream_')
      ? `The provider's reply broke off (${reason.slice(9).replace(/_/g, ' ')}).`
      : `An agent hit an error (${reason.replace(/_/g, ' ')}).`;
  }
}

/** "Rate limited" / "Provider error", for a retry record. */
export const retryWhat = status => (status === 429 ? 'Rate limited' : 'Provider error');
