// A browser smoke test of the built player, driven through Chrome's DevTools protocol (headless Chrome or Edge, no dependency).
// It is not part of `npm test` (it needs a browser); run it with:  node test-support/smoke.mjs [--shots <dir>]
// It builds dist/*.html first, opens them in a real browser at phone and desktop sizes and checks what the unit tests cannot:
// that the page runs without errors, that hostile agent text never becomes markup, that keys, deep links and playback work,
// that a pulse only follows a real message, and that a paused player runs no timer or animation frame at all.

import { spawn, execFileSync } from 'node:child_process';
import { existsSync, mkdtempSync, mkdirSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import assert from 'node:assert/strict';

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, '..');
const shotsDir = process.argv.includes('--shots') ? process.argv[process.argv.indexOf('--shots') + 1] : null;

const CANDIDATES = [process.env.CHROME_PATH,
  'C:/Program Files/Google/Chrome/Application/chrome.exe', 'C:/Program Files (x86)/Google/Chrome/Application/chrome.exe',
  'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', 'C:/Program Files/Microsoft/Edge/Application/msedge.exe',
  '/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser', '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'].filter(Boolean);
const chrome = CANDIDATES.find(p => existsSync(p));
if (!chrome) { console.log('smoke: no Chrome or Edge found (set CHROME_PATH); skipped'); process.exit(0); }

execFileSync(process.execPath, [join(root, 'build.mjs')], { stdio: 'ignore' });
execFileSync(process.execPath, [join(root, 'build.mjs'), '--embed', join(root, 'fixtures/real-run.json')], { stdio: 'ignore' });
execFileSync(process.execPath, [join(here, 'demo.mjs')], { stdio: 'ignore' });
const page = name => pathToFileURL(join(root, 'dist', name)).href;

// ---- a tiny DevTools client ----
const profile = mkdtempSync(join(tmpdir(), 'replay-smoke-'));
const proc = spawn(chrome, ['--headless=new', '--remote-debugging-port=9339', `--user-data-dir=${profile}`, '--no-first-run', '--disable-gpu', '--hide-scrollbars', '--mute-audio', 'about:blank'], { stdio: 'ignore' });
const sleep = ms => new Promise(r => setTimeout(r, ms));
async function connect() {
  for (let k = 0; k < 100; k++) {
    try { const v = await (await fetch('http://127.0.0.1:9339/json/version')).json(); return new WebSocket(v.webSocketDebuggerUrl); } catch { await sleep(100); }
  }
  throw new Error('browser did not start');
}
const ws = await connect();
await new Promise((res, rej) => { ws.onopen = res; ws.onerror = rej; });
let nextId = 1;
const pending = new Map(), listeners = [];
ws.onmessage = ev => {
  const m = JSON.parse(ev.data);
  if (m.id && pending.has(m.id)) { const { res, rej } = pending.get(m.id); pending.delete(m.id); m.error ? rej(new Error(m.error.message)) : res(m.result); }
  else listeners.forEach(l => l(m));
};
const send = (method, params = {}, sessionId) => new Promise((res, rej) => { const id = nextId++; pending.set(id, { res, rej }); ws.send(JSON.stringify({ id, method, params, ...(sessionId ? { sessionId } : {}) })); });

const { targetId } = await send('Target.createTarget', { url: 'about:blank' });
const { sessionId } = await send('Target.attachToTarget', { targetId, flatten: true });
const cdp = (method, params) => send(method, params, sessionId);
const errors = [];
listeners.push(m => {
  if (m.sessionId !== sessionId) return;
  if (m.method === 'Runtime.exceptionThrown') errors.push(m.params.exceptionDetails.exception?.description ?? m.params.exceptionDetails.text);
  if (m.method === 'Runtime.consoleAPICalled' && m.params.type === 'error') errors.push(m.params.args.map(a => a.value ?? a.description).join(' '));
  if (m.method === 'Log.entryAdded' && m.params.entry.level === 'error') errors.push(m.params.entry.text + ' ' + (m.params.entry.url ?? ''));
});
await cdp('Page.enable'); await cdp('Runtime.enable'); await cdp('Log.enable');
// Count animation frames and timers from before the page's own scripts run.
await cdp('Page.addScriptToEvaluateOnNewDocument', { source: `
  window.__raf = 0; window.__timers = 0;
  const raf = window.requestAnimationFrame.bind(window); window.requestAnimationFrame = cb => { window.__raf++; return raf(cb); };
  const st = window.setTimeout.bind(window); window.setTimeout = (cb, ms, ...a) => { window.__timers++; return st(cb, ms, ...a); };
  const si = window.setInterval.bind(window); window.setInterval = (...a) => { window.__timers++; return si(...a); };
` });

const evalJs = async expr => {
  const r = await cdp('Runtime.evaluate', { expression: expr, awaitPromise: true, returnByValue: true });
  if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description ?? r.exceptionDetails.text);
  return r.result.value;
};
async function open(name, { width = 412, height = 915, dark = true, reduceMotion = false, hash = '' } = {}) {
  await cdp('Emulation.setDeviceMetricsOverride', { width, height, deviceScaleFactor: Number(process.env.SMOKE_SCALE) || 1, mobile: width < 600 });
  await cdp('Emulation.setEmulatedMedia', { features: [{ name: 'prefers-color-scheme', value: dark ? 'dark' : 'light' }, { name: 'prefers-reduced-motion', value: reduceMotion ? 'reduce' : 'no-preference' }] });
  await cdp('Page.navigate', { url: 'about:blank' });                     // always a fresh load, even for a link that only differs by its hash
  await cdp('Page.navigate', { url: page(name) + hash });
  for (let k = 0; k < 100; k++) { if (await evalJs(`!!document.querySelector('.runbar, .fatal')`)) break; await sleep(50); }
  await sleep(150);
  if (process.env.SMOKE_DEBUG) console.log('   [open]', name, await evalJs(`location.href.slice(-30) + ' | ' + document.body.innerText.slice(0, 400)`));
}
async function shot(name) {
  if (!shotsDir) return;
  mkdirSync(shotsDir, { recursive: true });
  const { data } = await cdp('Page.captureScreenshot', { format: 'png' });
  writeFileSync(join(shotsDir, name + '.png'), Buffer.from(data, 'base64'));
}
const key = (k, target = 'document.body') => evalJs(`${target}.dispatchEvent(new KeyboardEvent('keydown', {key: ${JSON.stringify(k)}, bubbles: true, cancelable: true})); 1`);
const scrubTo = v => evalJs(`(() => { const r = document.querySelector('.scrub'); r.value = ${v}; r.dispatchEvent(new Event('input', {bubbles: true})); })()`);
const text = sel => evalJs(`document.querySelector(${JSON.stringify(sel)})?.textContent ?? null`);
const eventNo = async () => Number((await text('.event-count')).match(/event (\d+) of/)[1]);
const until = async (fn, ms = 8000) => { const t0 = Date.now(); while (Date.now() - t0 < ms) { if (await fn()) return true; await sleep(30); } return false; };

const checks = [];
const check = async (name, fn) => {
  const before = errors.length;
  try { await fn(); assert.equal(errors.length, before, 'page errors: ' + errors.slice(before).join(' | ')); checks.push([name, true]); console.log('  ok   ' + name); }
  catch (e) { checks.push([name, false, e]); console.log('  FAIL ' + name + '\n       ' + String(e.message).split('\n').join('\n       ')); }
};

try {
  console.log('smoke: ' + chrome);

  await check('real run opens at the end, phone size', async () => {
    await open('dev.html'); await shot('phone-team');
    assert.equal(await text('.run-title'), 'Failed · $0.51 / $4.00');
    assert.equal(await text('.event-count'), 'event 829 of 829');
    assert.equal(await evalJs(`document.querySelectorAll('.agent-row:not([hidden])').length`), 6);
    assert.equal(await evalJs(`document.querySelectorAll('.node:not([display])').length`), 6);
    assert.equal(await evalJs(`document.querySelectorAll('.tab').length`), 5);
    assert.match(await text('.goal-text'), /band-limited oscillator voice/);
    assert.equal(await evalJs(`document.scrollingElement.scrollWidth <= innerWidth`), true, 'no sideways scroll');
  });

  await check('every tab draws', async () => {
    for (const tab of ['timeline', 'transcript', 'board', 'stats', 'team']) {
      await evalJs(`document.querySelector('.tab-${tab}').click()`); await sleep(120); await shot('phone-' + tab);
      assert.equal(await evalJs(`!document.querySelector('#panel-${tab}').hidden`), true, tab + ' shown');
    }
    await evalJs(`document.querySelector('.tab-timeline').click()`); await sleep(100);
    assert.ok(await evalJs(`document.querySelectorAll('.seg').length`) > 50, 'lane segments');
    assert.ok(await evalJs(`document.querySelectorAll('.feed-row').length`) > 100, 'feed rows');
    assert.ok(await evalJs(`document.querySelectorAll('.gap-row').length`) > 10, 'skipped-gap markers in the feed');
    assert.match(await text('.gap-label'), /^skipped \d+(s|m \d+s|m|h \d\dm)$/, 'a gap marker carries its real length');
    await evalJs(`document.querySelector('.tab-transcript').click()`); await sleep(100);
    assert.ok(await evalJs(`document.querySelectorAll('.rows > .bubble, .rows > .tools').length`) > 20, 'transcript rows');
    assert.ok(await evalJs(`document.querySelectorAll('.rows > .gap-row').length`) > 5, 'gap markers in the transcript');
    await evalJs(`document.querySelector('.tab-board').click()`); await sleep(100);
    assert.ok(await evalJs(`document.querySelectorAll('.board-item').length`) > 10, 'board items');
    await evalJs(`document.querySelector('.tab-stats').click()`); await sleep(100);
    assert.equal(await evalJs(`document.querySelectorAll('.tile').length`), 4);
    assert.equal(await evalJs(`document.querySelectorAll('.bar-row').length > 6`), true);
  });

  await check('tool calls fold behind a summary and open to readable arguments', async () => {
    await evalJs(`document.querySelector('.tab-transcript').click()`); await sleep(100);
    const head = await text('.tools.group .tools-summary');
    assert.match(head, /^\d+ tool calls · /, head);
    await evalJs(`document.querySelector('.tools.group .tools-head').click(); document.querySelector('.tools.group .tool-line').click()`); await sleep(100);
    const args = await evalJs(`document.querySelector('.tools.group .args-list')?.textContent ?? ''`);
    assert.ok(args.length > 0, 'arguments shown');
    assert.doesNotMatch(args, /\\n|\\"|\{"/, 'never raw escaped JSON');
    await shot('phone-tools-open');
  });

  await check('hostile agent text is shown as text and nothing runs', async () => {
    await open('hostile.html');
    for (const tab of ['team', 'timeline', 'transcript', 'board', 'stats']) { await evalJs(`document.querySelector('.tab-${tab}').click()`); await sleep(100); }
    // open every board item and every tool row so everything the attacker wrote has been drawn
    await evalJs(`document.querySelector('.tab-board').click(); document.querySelectorAll('.board-item').forEach(b => b.click())`);
    await evalJs(`document.querySelector('.tab-transcript').click(); document.querySelectorAll('.tools-head, .tool-line').forEach(b => b.click())`); await sleep(150);
    assert.equal(await evalJs(`window.__pwned === undefined`), true, 'no attacker script ran');
    assert.equal(await evalJs(`document.querySelectorAll('img, iframe, object, embed, svg[onload], .app script').length`), 0, 'no element came out of text');
    assert.equal(await evalJs(`[...document.querySelectorAll('*')].filter(e => [...e.attributes].some(a => a.name.startsWith('on'))).length`), 0, 'no handler attribute');
    assert.equal(await evalJs(`[...document.querySelectorAll('a')].filter(a => !/^(https?:|mailto:)/.test(a.getAttribute('href'))).length`), 0, 'no unsafe link');
    assert.equal(await evalJs(`document.body.innerText.includes('<img src=x onerror="window.__pwned=1">')`), true, 'it is on screen as the text it is');
    await shot('phone-hostile-transcript');
  });

  await check('keys: arrows step one event, J and K move between chapters, space plays and pauses', async () => {
    await open('demo.html');
    assert.equal(await eventNo(), 829);
    await key('ArrowLeft'); await key('ArrowLeft'); await sleep(80);
    assert.equal(await eventNo(), 827);
    await key('ArrowRight'); await sleep(80);
    assert.equal(await eventNo(), 828);
    await key('j'); await sleep(80);
    assert.ok(await eventNo() < 828, 'J goes back to a chapter');
    const at = await eventNo();
    await key('k'); await sleep(80);
    assert.ok(await eventNo() > at, 'K goes forward to the next chapter');
    await key(' '); await sleep(120);
    assert.equal(await evalJs(`document.querySelector('.play-btn').getAttribute('aria-label')`), 'Pause');
    await key(' '); await sleep(120);
    assert.equal(await evalJs(`document.querySelector('.play-btn').getAttribute('aria-label')`), 'Play');
    await key(' ', `document.querySelector('.speed')`); await sleep(80);
    assert.equal(await evalJs(`document.querySelector('.play-btn').getAttribute('aria-label')`), 'Play', 'space on a button leaves play alone');
  });

  await check('summary card: AI label with the model, chapter chips, stale notice, dropped chapter noted', async () => {
    await open('demo.html'); await shot('phone-summary');
    assert.equal(await text('.ai-chip'), 'AI summary · anthropic/claude-haiku-5.5');
    assert.equal(await evalJs(`document.querySelectorAll('.chapter').length`), 6);
    assert.match(await text('.stale-chip'), /^Out of date · covers up to #\d+ of #\d+$/);
    assert.match(await text('.takeaways ~ *, .ai-body'), /1 chapter pointed at events that are not in this replay/);
    assert.equal(await evalJs(`document.querySelectorAll('.tick').length`), 6, 'chapter ticks on the scrubber');
    await open('fresh-summary.html');
    assert.equal(await evalJs(`!document.querySelector('.stale-chip')`), true, 'a summary that covers the run is not called out of date');
  });

  await check('deep link opens at that moment; the page rewrites its own link when paused', async () => {
    await open('dev.html'); await key('ArrowLeft'); await sleep(500);
    const hash = await evalJs(`location.hash`);
    assert.match(hash, /^#e=\d+$/);
    await open('dev.html', { hash });
    assert.equal(await eventNo(), 828, 'reopened at the same event');
    await open('dev.html', { hash: '#e=999999' });
    assert.equal(await eventNo(), 829);
    assert.match(await text('.banner.warn'), /not in this replay/);
  });

  await check('scrubbing: the far left is "nothing yet", the far right is the end', async () => {
    await open('dev.html');
    await scrubTo(0); await sleep(100);
    assert.equal(await text('.event-count'), 'event 0 of 829');
    assert.match(await text('.run-title'), /^Not started/);
    await scrubTo(500); await sleep(100);
    const mid = await eventNo();
    assert.ok(mid > 100 && mid < 800, 'middle is somewhere in the run: ' + mid);
    await scrubTo(1000); await sleep(100);
    assert.equal(await eventNo(), 829);
  });

  await check('play from the start at 16x: runs to the end and stops by itself, pulses follow real messages only', async () => {
    await open('dev.html');
    await evalJs(`document.querySelector('.speed').click(); document.querySelector('.speed').click()`);
    assert.equal(await text('.speed'), '16×');
    await evalJs(`window.__pulses = 0; window.__maxFired = 0; new MutationObserver(ms => { for (const m of ms) for (const n of m.addedNodes) if (n.classList && n.classList.contains('pulse-dot')) window.__pulses++; }).observe(document.querySelector('.pulses'), { childList: true })`);
    await evalJs(`document.querySelector('.play-btn').click()`);
    assert.equal(await evalJs(`document.querySelector('.play-btn').getAttribute('aria-label')`), 'Pause');
    await sleep(300);
    assert.ok(await eventNo() < 100, 'it started over from the beginning, not from the end');
    await shot('phone-playing');
    const finished = await until(async () => (await evalJs(`document.querySelector('.play-btn').getAttribute('aria-label')`)) !== 'Pause', 60000);
    assert.ok(finished, 'playback ended by itself');
    assert.equal(await eventNo(), 829);
    assert.ok(await evalJs(`window.__pulses`) > 5, 'edges pulsed while messages played: ' + (await evalJs(`window.__pulses`)));
    assert.equal(await evalJs(`document.querySelector('.play-btn').getAttribute('aria-label')`), 'Play from the start');
  });

  await check('a paused player is still: no animation frame, no timer', async () => {
    await open('dev.html');
    await sleep(400);                                          // let start-up work (the hash timer, layout checks) finish
    const before = await evalJs(`({raf: window.__raf, timers: window.__timers})`);
    await sleep(1500);
    const after = await evalJs(`({raf: window.__raf, timers: window.__timers})`);
    assert.deepEqual(after, before, 'nothing was scheduled while idle');
    assert.equal(await evalJs(`document.getAnimations().length`), 0, 'no running CSS or SVG animation');
  });

  await check('no ring unless an agent is thinking or using a tool', async () => {
    await open('dev.html');
    await scrubTo(160); await sleep(120);
    const rows = await evalJs(`[...document.querySelectorAll('.node:not([display])')].map(n => [n.classList.contains('active'), n.className.baseVal.match(/st-\\w+/)[0]])`);
    assert.ok(rows.length > 0);
    for (const [active, st] of rows) assert.equal(active, st === 'st-THINKING' || st === 'st-TOOL_CALL', `${st} ring=${active}`);
    assert.ok(rows.some(([a]) => a) && rows.some(([a]) => !a), 'a mix of working and not working at this moment');
  });

  await check('desktop: two columns, tabs without Team, light theme', async () => {
    await open('demo.html', { width: 1280, height: 800, dark: false }); await shot('desktop-light');
    assert.equal(await evalJs(`getComputedStyle(document.querySelector('.tab-team')).display`), 'none');
    assert.equal(await evalJs(`!document.querySelector('#panel-team').hidden && !document.querySelector('#panel-timeline').hidden`), true, 'team and timeline side by side');
    assert.equal(await evalJs(`getComputedStyle(document.body).backgroundColor`), 'rgb(247, 248, 250)', 'light background');
    await open('demo.html', { width: 1280, height: 800, dark: true }); await shot('desktop-dark');
    assert.equal(await evalJs(`getComputedStyle(document.body).backgroundColor`), 'rgb(5, 6, 8)', 'dark background');
  });

  await check('unfinished banner, and an empty run says nothing happened', async () => {
    await open('demo-unfinished.html'); await shot('phone-unfinished');
    assert.match(await text('.banner.unfinished .banner-title'), /^Unfinished · as of /);
    await open('empty.html'); await shot('phone-empty');
    assert.equal(await text('.empty-run h2'), 'Nothing happened in this run yet');
    assert.equal(await evalJs(`!document.querySelector('.transport')`), true);
  });

  await check('damaged and empty files say so', async () => {
    const broken = join(profile, 'broken.html');
    const html = (await import('node:fs')).readFileSync(join(root, '..', 'app/src/main/assets/replay/player.html'), 'utf8');
    writeFileSync(broken, html);                                // an empty bundle element
    await cdp('Page.navigate', { url: pathToFileURL(broken).href }); await sleep(500);
    assert.match(await text('.fatal h1'), /can.t be opened/);
    assert.match(await text('.fatal p'), /no run inside/);
    writeFileSync(broken, html.replace('id="bundle"></script>', 'id="bundle">!!!not base64</script>'));
    await cdp('Page.navigate', { url: pathToFileURL(broken).href }); await sleep(500);
    assert.match(await text('.fatal p'), /damaged/);
  });
} finally {
  ws.close(); proc.kill();
  await sleep(300);
  try { rmSync(profile, { recursive: true, force: true }); } catch { /* the browser may still hold it */ }
}
const failed = checks.filter(c => !c[1]);
console.log(`smoke: ${checks.length - failed.length}/${checks.length} passed` + (shotsDir ? `, screenshots in ${shotsDir}` : ''));
process.exit(failed.length ? 1 : 0);
