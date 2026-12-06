import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, mkdtempSync, existsSync, rmSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import vm from 'node:vm';
import { gunzipSync } from 'node:zlib';
import { buildPlayer, embedBundle, CSP } from '../build.mjs';

const root = new URL('..', import.meta.url);
const fixtureText = () => readFileSync(new URL('fixtures/real-run.json', root), 'utf8');
const MARK = 'id="bundle"';

const count = (text, needle) => text.split(needle).length - 1;
const scripts = html => [...html.matchAll(/<script([^>]*)>([\s\S]*?)<\/script>/g)].map(m => ({ attrs: m[1], body: m[2] }));

test('built player is self-contained', () => {
  const html = buildPlayer();
  assert.ok(html.startsWith('<!doctype html>'), 'standards mode');
  // The page may not reference anything outside itself.
  assert.doesNotMatch(html, /\b(?:src|href|action|poster|data|srcset|formaction)\s*=\s*["']?\s*(?:https?:)?\/\//i, 'no src= or href= to http(s)');
  assert.doesNotMatch(html, /<link\b/i, 'no stylesheet or icon links');
  assert.doesNotMatch(html, /<script[^>]*\bsrc\s*=/i, 'no external scripts');
  assert.doesNotMatch(html, /@import|url\(\s*["']?(?!data:|#)/i, 'no CSS imports or url() to anything but data: and a #fragment of this page');
  assert.equal(count(html, MARK), 1, 'exactly one id="bundle"');
  assert.equal(count(html, '<script type="application/octet-stream" id="bundle"></script>'), 1, 'and it is the empty octet-stream script the app fills');
  // The CSP: exactly the string the plan fixes.
  assert.equal(CSP, "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:");
  assert.equal(count(html, `<meta http-equiv="Content-Security-Policy" content="${CSP}">`), 1, 'the CSP meta, exactly once');
  assert.ok(html.indexOf('Content-Security-Policy') < html.indexOf('<style'), 'the CSP comes before anything that could load');
  assert.ok(html.indexOf('Content-Security-Policy') < html.indexOf('<script'), 'and before any script');
});

test('built player never parses text as HTML, runs strings as code, or touches the network', () => {
  const html = buildPlayer();
  for (const word of ['innerHTML', 'outerHTML', 'insertAdjacentHTML', 'srcdoc', 'document.write', 'createContextualFragment', 'DOMParser', 'eval(', 'new Function', 'setTimeout("', "setTimeout('",
    'fetch(', 'XMLHttpRequest', 'WebSocket', 'sendBeacon', 'EventSource', 'importScripts', 'new Worker', 'import(', 'localStorage', 'sessionStorage', 'document.cookie']) {
    assert.equal(html.includes(word), false, `built player must not contain ${word}`);
  }
  for (const s of scripts(html)) {
    assert.doesNotMatch(s.body, /<\/script/i, 'a script body cannot end its own element');
    assert.doesNotMatch(s.body, /<!--/, 'nor open an HTML comment inside it');
  }
  const markup = html.replace(/<style>[\s\S]*?<\/style>/, '').replace(/<script[^>]*>[\s\S]*?<\/script>/g, '');
  assert.doesNotMatch(markup, /<[a-z][^>]*\son[a-z]+\s*=/i, 'no inline event handler attributes in the page');
  assert.doesNotMatch(scripts(html).map(x => x.body).join(' '), /setAttribute\(\s*['"`]on/i, 'and the script never writes one');
});

test('built script is valid JavaScript and the page is one piece', () => {
  const html = buildPlayer();
  const code = scripts(html).filter(s => !/octet-stream/.test(s.attrs));
  assert.equal(code.length, 1, 'one program');
  assert.doesNotThrow(() => new vm.Script(code[0].body, { filename: 'player.js' }));
  assert.match(code[0].body, /^\s*'use strict';/, 'strict mode');
  assert.equal(count(html, '<style>'), 1);
  assert.match(html, /<meta name="viewport" content="width=device-width, initial-scale=1"/);
  assert.match(html, /<noscript>/, 'tells a browser without JavaScript why the page is empty');
});

test('the one bundle element can be filled the way the app does it', () => {
  // The Android side (ReplayExport.html): find id="bundle", then the first '>' and the first '</' after it; between them must be blank.
  const html = buildPlayer();
  const at = html.indexOf(MARK);
  const open = html.indexOf('>', at);
  const close = html.indexOf('</', open);
  assert.ok(at > 0 && open > at && close > open);
  assert.equal(html.slice(open + 1, close).trim(), '', 'empty until filled');
  assert.equal(html.slice(close, close + 9), '</script>');
});

test('embedBundle puts gzip+base64 in the element and nothing in the bundle can leave it', () => {
  const hostile = JSON.stringify({ format: 'swarm-run-bundle', version: 1, note: '</script><script>alert(1)</script><!-- <img src=x onerror=alert(1)> café ☃ 🚀' });
  const base = buildPlayer();
  const gz = embedBundle(base, hostile);
  assert.equal(count(gz, MARK), 1);
  const inner = gz.slice(gz.indexOf('>', gz.indexOf(MARK)) + 1, gz.indexOf('</script>', gz.indexOf(MARK)));
  assert.match(inner, /^[A-Za-z0-9+/=]+$/, 'one unbroken base64 line');
  assert.equal(gunzipSync(Buffer.from(inner, 'base64')).toString('utf8'), hostile, 'round trip, including non-ASCII');
  assert.equal(gz.length, base.length + inner.length);

  const plain = embedBundle(base, hostile, { plain: true });
  const body = plain.slice(plain.indexOf('>', plain.indexOf(MARK)) + 1, plain.indexOf('</script>', plain.indexOf(MARK)));
  assert.ok(body.startsWith('{'), 'plain JSON starts with {');
  assert.ok(!body.includes('<'), 'every < is escaped, so nothing can close the element or open a comment');
  assert.equal(JSON.parse(body).note, JSON.parse(hostile).note, 'and it is still the same JSON');
  assert.equal(count(plain, '</script>'), count(base, '</script>'), 'no extra script end');

  assert.throws(() => embedBundle(gz, hostile), /exactly one|empty/, 'a filled element is refused, as the app refuses it');
  assert.throws(() => embedBundle('<html></html>', hostile), /exactly one/);
});

test('a hostile run embedded as plain JSON adds no element, script or handler to the page', async () => {
  const { demoBundle, HOSTILE } = await import('../test-support/demo.mjs');
  const base = buildPlayer();
  const bundle = demoBundle({ hostile: true });
  const text = JSON.stringify(bundle);
  assert.ok(bundle.run.goal.includes(HOSTILE.img) && bundle.run.goal.includes(HOSTILE.script) && bundle.run.goal.includes('javascript:'), 'the fixture really holds the attacks');
  assert.ok(text.includes('<script>') && text.includes('<img'), 'as raw markup in the JSON');
  const page = embedBundle(base, text, { plain: true });
  const markup = page.replace(/<style>[\s\S]*?<\/style>/, '').replace(/<script[^>]*>[\s\S]*?<\/script>/g, '');
  assert.equal(markup, base.replace(/<style>[\s\S]*?<\/style>/, '').replace(/<script[^>]*>[\s\S]*?<\/script>/g, ''), 'outside the script elements nothing changed');
  assert.equal(count(page, '<script'), count(base, '<script'), 'no extra script element');
  assert.equal(count(page, '<img'), count(base, '<img'), 'no image element');
  assert.equal(count(page, '<iframe'), 0);
  assert.equal(count(page, '</script>'), count(base, '</script>'));
});

test('dev build embeds fixture', () => {
  const dir = mkdtempSync(join(tmpdir(), 'replay-build-'));
  try {
    const out = join(dir, 'dev.html');
    execFileSync(process.execPath, ['build.mjs', '--embed', 'fixtures/real-run.json', '--out', out], { cwd: root, stdio: 'pipe' });
    assert.ok(existsSync(out));
    const html = readFileSync(out, 'utf8');
    assert.equal(count(html, MARK), 1);
    const inner = html.slice(html.indexOf('>', html.indexOf(MARK)) + 1, html.indexOf('</script>', html.indexOf(MARK)));
    assert.deepEqual(JSON.parse(gunzipSync(Buffer.from(inner, 'base64')).toString('utf8')), JSON.parse(fixtureText()), 'the fixture is in there, byte for byte as data');
    assert.equal(html.replace(inner, ''), buildPlayer(), 'and nothing else differs from the shipped player');

    const plainOut = join(dir, 'plain.html');
    execFileSync(process.execPath, ['build.mjs', '--embed', 'fixtures/real-run.json', '--plain', '--out', plainOut], { cwd: root, stdio: 'pipe' });
    const p = readFileSync(plainOut, 'utf8');
    const body = p.slice(p.indexOf('>', p.indexOf(MARK)) + 1, p.indexOf('</script>', p.indexOf(MARK)));
    assert.deepEqual(JSON.parse(body), JSON.parse(fixtureText()));
  } finally { rmSync(dir, { recursive: true, force: true }); }
});

test('the player the app ships is the one these sources build', () => {
  const shipped = new URL('../app/src/main/assets/replay/player.html', root);
  assert.ok(existsSync(shipped), 'app/src/main/assets/replay/player.html exists: run npm run build');
  assert.equal(readFileSync(shipped, 'utf8').replace(/\r\n/g, '\n'), buildPlayer(), 'the shipped player is stale: run npm run build');   // a checkout may have changed the line endings
});
