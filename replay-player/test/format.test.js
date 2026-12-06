import { test } from 'node:test';
import assert from 'node:assert/strict';
import { usd, usdShort, duration, clock, compactTokens, dateTime, statusLabel, stateLabel, isActive, initials, plainReason } from '../src/ui/format.js';

test('money is written like the app: three decimals, short form two (one from $10)', () => {
  assert.equal(usd(0.51177075147), '$0.512');
  assert.equal(usd(0), '$0.000');
  assert.equal(usdShort(4), '$4.00');
  assert.equal(usdShort(12.34), '$12.3');
  assert.equal(usd(null), '—');
  assert.equal(usdShort(NaN), '—');
});

test('duration reads like "skipped 4m 12s"', () => {
  assert.equal(duration(252000), '4m 12s');
  assert.equal(duration(240000), '4m');
  assert.equal(duration(45000), '45s');
  assert.equal(duration(10001), '10s');
  assert.equal(duration(3720000), '1h 02m');
  assert.equal(duration(90000000), '1d 1h');
  assert.equal(duration(0), '0s');
  assert.equal(duration(400), '<1s');
  assert.equal(duration(-5), '—');
  assert.equal(duration(undefined), '—');
  assert.equal(duration(59600), '1m', 'rounding up to a minute does not print 60s');
});

test('clock is m:ss, and h:mm:ss past an hour', () => {
  assert.equal(clock(0), '0:00');
  assert.equal(clock(754000), '12:34');
  assert.equal(clock(3723000), '1:02:03');
  assert.equal(clock(-1), '0:00');
  assert.equal(clock(null), '0:00');
});

test('token counts are compact', () => {
  assert.equal(compactTokens(950), '950');
  assert.equal(compactTokens(163997), '164.0k');
  assert.equal(compactTokens(4243673), '4.2M');
  assert.equal(compactTokens(undefined), '—');
});

test('dates use the viewer locale and say nothing for a bad time', () => {
  assert.match(dateTime(1796313416575, 'en-US', 'UTC'), /Dec 3, 2026/);
  assert.equal(dateTime(null), '—');
});

test('labels match the swarm screens', () => {
  assert.equal(statusLabel('ERROR'), 'Failed');
  assert.equal(statusLabel('COMPLETED'), 'Completed');
  assert.equal(statusLabel('SOMETHING'), 'Something');
  assert.equal(statusLabel(null), 'Not started');
  assert.equal(stateLabel('TOOL_CALL'), 'Using a tool');
  assert.equal(stateLabel('WAITING_HUMAN'), 'Needs you');
  assert.equal(stateLabel('NEW_STATE'), 'New state');
  assert.equal(isActive('THINKING') && isActive('TOOL_CALL'), true);
  for (const s of ['IDLE', 'DONE', 'ERROR', 'WAITING_PEER', 'PAUSED', undefined]) assert.equal(isActive(s), false, String(s));
  assert.equal(initials('Oscillator Smith'), 'OS');
  assert.equal(initials('producer'), 'P');
  assert.equal(initials('  '), '?');
  assert.equal(initials('my_cool-agent x'), 'MC');
  assert.equal(initials('😀 smile'), '😀S');
});

test('run reasons are plain words', () => {
  assert.equal(plainReason('upstream_http_429'), 'The provider rate-limited an agent and retries ran out.');
  assert.equal(plainReason('upstream_http_503', false), 'The provider failed (HTTP 503).');
  assert.equal(plainReason('upstream_http_401'), 'The provider refused a request (HTTP 401).');
  assert.equal(plainReason('budget_exhausted'), 'The budget ran out.');
  assert.equal(plainReason('upstream_bad_body'), "The provider's reply broke off (bad body).");
  assert.equal(plainReason('odd_thing'), 'An agent hit an error (odd thing).');
  assert.equal(plainReason(null), 'The run ended.');
});
