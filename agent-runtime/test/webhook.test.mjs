import assert from 'node:assert/strict';
import test from 'node:test';
import { buildUrl, htmlToText, parseUrlTemplate, privateHost, rateLimiter, runWebhook, truncateJson }
  from '../src/webhook.mjs';

const crossref = 'https://api.crossref.org/works/{doi+}';
const response = (body, init = {}) => new Response(body, init);
const noSleep = { sleep: async () => {} };
const spec = (template, extra = {}) => ({ name: 't', parsed: parseUrlTemplate(template), ...extra });

test('host must be literal, public, https and credential-free', () => {
  for (const bad of ['http://example.com/a', 'https://{host}/a', 'https://exa{m}ple.com/a', 'https://u:p@example.com/a',
    'https://example.com/a#frag', 'https://localhost/a', 'https://127.0.0.1/a', 'https://10.0.0.5/a',
    'https://169.254.169.254/latest', 'https://[::1]/a', 'https://192.168.1.1/a', 'https://0x7f.1/a',
    'https://2130706433/a', 'https://intranet/a', 'https://printer.local/a', 'https://[::ffff:10.0.0.1]/a',
    'https://100.64.0.1/a', 'https://example.com/{a b}', 'https://example.com/?{k}=v', 'https://example.com/?q=pre{x}']) {
    assert.throws(() => parseUrlTemplate(bad), undefined, bad);
  }
  assert.equal(parseUrlTemplate('https://rest.ensembl.org/lookup/symbol/{species}/{symbol}').host, 'rest.ensembl.org');
});

test('private hosts are recognised', () => {
  for (const host of ['localhost', '127.0.0.1', '10.1.2.3', '172.16.0.1', '172.31.255.255', '192.168.0.1', '169.254.1.1',
    '[::1]', 'fd00::1', 'fe80::1', 'a.internal']) assert.equal(privateHost(host), true, host);
  for (const host of ['api.crossref.org', '8.8.8.8', '172.32.0.1']) assert.equal(privateHost(host), false, host);
});

test('Crossref DOI keeps slashes literal and encodes the rest', () => {
  const built = buildUrl(parseUrlTemplate(crossref), { doi: '10.1000/abc def' });
  assert.equal(built.url, 'https://api.crossref.org/works/10.1000/abc%20def');
});

test('single-segment placeholders refuse a slash; {name+} refuses empty segments', () => {
  const one = parseUrlTemplate('https://rest.uniprot.org/uniprotkb/{acc}.json');
  assert.equal(buildUrl(one, { acc: 'P12345' }).url, 'https://rest.uniprot.org/uniprotkb/P12345.json');
  assert.throws(() => buildUrl(one, { acc: 'a/b' }), /cannot contain "\/"/);
  assert.throws(() => buildUrl(parseUrlTemplate(crossref), { doi: '10.1000/' }), /empty segments/);
});

test('path values reject traversal, encoded slashes, control characters and long input', () => {
  const parsed = parseUrlTemplate(crossref);
  for (const doi of ['../etc/passwd', '10.1000/..', 'a//b', '10.1000%2Fabc', '10.1000%2fabc', '10.1/%5Cx', 'a\\b',
    'a\nb', 'a\rb', 'a\u0000b', '10.1/' + 'x'.repeat(600)]) {
    assert.throws(() => buildUrl(parsed, { doi }), undefined, JSON.stringify(doi));
  }
  assert.throws(() => buildUrl(parsed, {}), /required/);
});

test('query values reject & # CR LF and are percent-encoded; missing optional values are omitted', () => {
  const parsed = parseUrlTemplate('https://api.openalex.org/works?filter={filter}&per-page=5&q={q}');
  for (const value of ['a&b', 'a#b', 'a\r\nHost: evil', 'a\nb']) {
    assert.throws(() => buildUrl(parsed, { filter: value }), undefined, JSON.stringify(value));
  }
  const built = buildUrl(parsed, { filter: 'doi:10.1000/x y' });
  assert.equal(built.url, 'https://api.openalex.org/works?filter=doi%3A10.1000%2Fx%20y&per-page=5');
  assert.equal(built.redacted, 'https://api.openalex.org/works?filter=<filter>&per-page=5');
});

test('GET sends no body; POST sends only fields that are not in the URL', async () => {
  const seen = [];
  const fetcher = async (url, init) => { seen.push({ url, init }); return response('{"ok":true}', { headers: { 'content-type': 'application/json' } }); };
  await runWebhook(spec(crossref, { method: 'GET' }), { doi: '10.1/x' }, undefined, fetcher);
  assert.equal(seen[0].init.method, 'GET');
  assert.equal(seen[0].init.body, undefined);
  assert.equal(seen[0].init.redirect, 'error');
  assert.equal(seen[0].init.credentials, 'omit');
  assert.deepEqual(Object.keys(seen[0].init.headers).sort(), ['Accept']);
  await runWebhook(spec('https://example.com/items/{id}', { method: 'POST' }), { id: '7', note: 'hi' }, undefined, fetcher);
  assert.equal(seen[1].init.body, '{"note":"hi"}');
  assert.equal(seen[1].init.headers['Content-Type'], 'application/json');
  for (const call of seen) assert.equal(Object.keys(call.init.headers).some(h => /cookie|authorization|host/i.test(h)), false);
});

test('success returns status, content type, redacted url and elapsed ms', async () => {
  const result = await runWebhook(spec('https://example.com/s?q={q}', { method: 'GET' }), { q: 'secret-ish' }, undefined,
    async () => response('{"a":1,"b":[1,2]}', { headers: { 'content-type': 'application/json; charset=utf-8' } }));
  assert.equal(result.ok, true);
  assert.equal(result.status, 200);
  assert.equal(result.contentType, 'application/json');
  assert.equal(result.url, 'https://example.com/s?q=<q>');
  assert.equal(typeof result.elapsedMs, 'number');
  assert.equal(result.body, '{"a":1,"b":[1,2]}');
  assert.equal(result.note, undefined);
});

test('a 500 gives one actionable line, not HTML', async () => {
  const page = '<html><head><style>x{}</style></head><body><h1>Internal Server Error</h1>' + '<p>stack</p>'.repeat(500) + '</body></html>';
  const result = await runWebhook(spec(crossref, { method: 'GET' }), { doi: '10.1/x' }, undefined,
    async () => response(page, { status: 500, headers: { 'content-type': 'text/html' } }), noSleep);
  assert.equal(result.ok, false);
  assert.equal(result.status, 500);
  assert.ok(result.message.length < 300);
  assert.ok(!/[<>]/.test(result.message));
  assert.match(result.message, /500/);
});

test('GET retries 429 and 5xx twice honoring Retry-After; POST never retries', async () => {
  let calls = 0;
  const waits = [];
  const flaky = async () => (++calls < 3
    ? response('busy', { status: 429, headers: { 'retry-after': '2' } })
    : response('{"ok":1}', { headers: { 'content-type': 'application/json' } }));
  const got = await runWebhook(spec(crossref, { method: 'GET' }), { doi: '10.1/x' }, undefined, flaky,
    { sleep: async ms => waits.push(ms) });
  assert.equal(got.ok, true);
  assert.equal(calls, 3);
  assert.deepEqual(waits, [2000, 2000]);
  calls = 0;
  const always = async () => { calls++; return response('x', { status: 503 }); };
  const failed = await runWebhook(spec(crossref, { method: 'GET' }), { doi: '10.1/x' }, undefined, always, noSleep);
  assert.equal(calls, 3);
  assert.equal(failed.status, 503);
  calls = 0;
  await runWebhook(spec('https://example.com/p', { method: 'POST' }), {}, undefined, always, noSleep);
  assert.equal(calls, 1);
});

test('429 carries retryAfter', async () => {
  const result = await runWebhook(spec('https://example.com/p', { method: 'POST' }), {}, undefined,
    async () => response('slow down', { status: 429, headers: { 'retry-after': '30' } }), noSleep);
  assert.equal(result.retryAfter, 30);
  assert.match(result.message, /Retry after 30/);
});

test('redirects are refused by the fetcher and reported, not followed', async () => {
  const result = await runWebhook(spec(crossref, { method: 'GET' }), { doi: '10.1/x' }, undefined,
    async () => { throw new TypeError('fetch failed: redirect mode is set to error'); }, noSleep);
  assert.equal(result.ok, false);
  assert.match(result.message, /redirect/i);
});

test('oversize bodies are capped at 2 MB and say so', async () => {
  const big = '{"v":"' + 'a'.repeat(2_100_000) + '"}';
  const result = await runWebhook(spec(crossref, { method: 'GET' }), { doi: '10.1/x' }, undefined,
    async () => response(big, { headers: { 'content-type': 'application/json' } }));
  assert.equal(result.ok, true);
  assert.match(result.note, /2 MB/);
  assert.match(result.note, /Ask for less/);
  assert.ok(result.body.length <= 20_100);
});

test('JSON over budget truncates on a value boundary, keeps key order, and explains how to narrow', async () => {
  const items = Array.from({ length: 500 }, (_, i) => ({ id: i, title: 'T' + i }));
  const result = await runWebhook(spec('https://example.com/w?q={q}', { method: 'GET', budget: 2000 }), { q: 'x' }, undefined,
    async () => response(JSON.stringify({ total: 500, items }), { headers: { 'content-type': 'application/json' } }));
  assert.ok(result.body.length < 2500);
  const parsed = JSON.parse(result.body);
  assert.deepEqual(Object.keys(parsed), ['total', 'items']);
  assert.match(result.note, /shortened/);
  assert.match(result.note, /\(q\)/);
});

test('truncateJson returns small values unchanged', () => {
  assert.deepEqual(truncateJson({ a: [1, 2] }, 100), { value: { a: [1, 2] }, truncated: false });
});

test('HTML is stripped, collapsed and capped', async () => {
  assert.equal(htmlToText('<p>Hi   <b>there</b></p><script>alert(1)</script><style>p{}</style>'), 'Hi there');
  const html = '<body>' + '<p>word </p>'.repeat(5000) + '</body>';
  const result = await runWebhook(spec('https://example.com/h', { method: 'GET', budget: 500 }), {}, undefined,
    async () => response(html, { headers: { 'content-type': 'text/html' } }));
  assert.ok(result.body.length <= 500);
  assert.ok(!result.body.includes('<'));
  assert.match(result.note, /cut at 500/);
});

test('timeouts and blocked requests are classified', async () => {
  const hang = (url, init) => new Promise((_, reject) => init.signal.addEventListener('abort', () => reject(init.signal.reason)));
  const timed = await runWebhook(spec('https://example.com/h', { method: 'POST', timeoutMs: 1_000 }), {}, undefined, hang);
  assert.equal(timed.failure, 'timeout');
  const cors = await runWebhook(spec('https://example.com/h', { method: 'POST' }), {}, undefined,
    async () => { throw new TypeError('Failed to fetch'); });
  assert.equal(cors.failure, 'cors');
  assert.match(cors.message, /longer timeout will not fix/);
});

test('audit records parameter names only, never values or query strings', async () => {
  const records = [];
  await runWebhook(spec(crossref, { method: 'GET', name: 'by_doi' }), { doi: '10.1/secret-value' }, undefined,
    async () => response('{}', { headers: { 'content-type': 'application/json' } }), { audit: r => records.push(r) });
  assert.equal(records.length, 1);
  assert.deepEqual(records[0].params, ['doi']);
  assert.equal(records[0].host, 'api.crossref.org');
  assert.equal(records[0].tool, 'by_doi');
  assert.ok(!JSON.stringify(records[0]).includes('secret-value'));
  for (const key of ['at', 'status', 'bytes', 'latencyMs']) assert.ok(key in records[0], key);
});

test('rate limiter blocks after the window fills and recovers', () => {
  let now = 0;
  const allow = rateLimiter({ calls: 2, perMs: 1000 }, () => now);
  assert.deepEqual([allow('a'), allow('a'), allow('a'), allow('b')], [true, true, false, true]);
  now = 1500;
  assert.equal(allow('a'), true);
});

test('an invalid argument returns an error result instead of throwing', async () => {
  const result = await runWebhook(spec(crossref, { method: 'GET' }), { doi: '../x' }, undefined, async () => { throw new Error('unreachable'); });
  assert.equal(result.ok, false);
  assert.match(result.message, /\.\./);
});

test('credential-looking query parameters are rejected at authoring time', () => {
  for (const key of ['api_key', 'apikey', 'token', 'access_token', 'password', 'sig']) {
    assert.throws(() => parseUrlTemplate(`https://example.com/a?${key}={v}`), /credential/, key);
    assert.throws(() => parseUrlTemplate(`https://example.com/a?${key}=abc123`), /credential/, key);
  }
});

import { nativeFetcher } from '../src/webhook.mjs';

const b64 = text => btoa(text);

test('native fetcher turns an Android reply into a Response and passes limits through', async () => {
  const seen = [];
  const fetcher = nativeFetcher(async request => {
    seen.push(request);
    return { ok: true, status: 200, contentType: 'application/json', retryAfter: '', bodyBase64: b64('{"a":1}') };
  });
  const result = await runWebhook(spec(crossref, { method: 'GET', timeoutMs: 20_000 }), { doi: '10.1/x' }, undefined, fetcher);
  assert.equal(result.ok, true);
  assert.equal(result.body, '{"a":1}');
  assert.equal(seen[0].tool, 'webhook');
  assert.equal(seen[0].url, 'https://api.crossref.org/works/10.1/x');
  assert.equal(seen[0].timeoutMs, 20_000);
  assert.equal(seen[0].maxBytes, 2_000_000);
  assert.equal(seen[0].body, null);
});

test('native fetcher maps Android failures to the failure classes', async () => {
  const run = reply => runWebhook(spec(crossref, { method: 'GET' }), { doi: '10.1/x' }, undefined, nativeFetcher(async () => reply), noSleep);
  assert.equal((await run({ ok: false, kind: 'dns', error: 'x' })).failure, 'dns');
  assert.equal((await run({ ok: false, kind: 'timeout', error: 'x' })).failure, 'timeout');
  const blocked = await run({ ok: false, kind: 'blocked', error: 'Blocked: host resolves to a private or local address.' });
  assert.equal(blocked.failure, 'blocked');
  assert.match(blocked.message, /private/);
  const redirect = await run({ ok: true, status: 302, contentType: '', bodyBase64: '' });
  assert.match(redirect.message, /redirect/i);
});

test('native fetcher passes Retry-After so GET retries wait', async () => {
  let calls = 0;
  const waits = [];
  const fetcher = nativeFetcher(async () => ++calls < 2
    ? { ok: true, status: 429, contentType: 'text/plain', retryAfter: '3', bodyBase64: b64('slow') }
    : { ok: true, status: 200, contentType: 'text/plain', bodyBase64: b64('fine') });
  const result = await runWebhook(spec(crossref, { method: 'GET' }), { doi: '10.1/x' }, undefined, fetcher, { sleep: async ms => waits.push(ms) });
  assert.equal(result.body, 'fine');
  assert.deepEqual(waits, [3000]);
});

test('native fetcher rejects when the run is cancelled', async () => {
  const controller = new AbortController();
  const fetcher = nativeFetcher(() => new Promise(() => {}));
  const pending = runWebhook(spec(crossref, { method: 'GET' }), { doi: '10.1/x' }, controller.signal, fetcher);
  queueMicrotask(() => controller.abort(new Error('stopped')));
  await assert.rejects(pending, /stopped/);
});

test('review fixes: entity order, IPv4-compatible IPv6 hosts, binary without saveFiles, abortable retry wait', async () => {
  assert.equal(htmlToText('<p>&amp;lt;b&amp;gt;</p>'), '&lt;b&gt;');
  for (const host of ['https://[::7f00:1]/a', 'https://[64:ff9b::7f00:1]/a', 'https://[2002:7f00:1::]/a']) {
    assert.throws(() => parseUrlTemplate(host), /public host/, host);
  }
  const binary = await runWebhook(spec('https://example.com/f', { method: 'GET' }), {}, undefined,
    async () => new Response(new Uint8Array([0x25, 0x50, 0xff]), { headers: { 'content-type': 'application/pdf' } }));
  assert.equal(binary.body, '');
  assert.match(binary.note, /Save files/);
  const controller = new AbortController();
  const slow = runWebhook(spec(crossref, { method: 'GET' }), { doi: '10.1/x' }, controller.signal,
    async () => new Response('x', { status: 503, headers: { 'retry-after': '9' } }), { sleep: () => new Promise(() => {}) });
  queueMicrotask(() => setTimeout(() => controller.abort(new Error('stopped')), 5));
  await assert.rejects(slow, /stopped/);
});

test('security review fixes', async () => {
  // Hostile HTML must not hang the runtime.
  for (const evil of ['<script '.repeat(80_000), '<'.repeat(200_000), '<!--'.repeat(80_000), '<a '.repeat(100_000)]) {
    const started = Date.now();
    htmlToText(evil);
    assert.ok(Date.now() - started < 1500, `htmlToText took ${Date.now() - started} ms`);
  }
  assert.equal(htmlToText('a<script>x</script>b<!-- c -->d<style>p{}</style>e'), 'a b d e');
  // Hosts, ports and template oddities.
  for (const bad of ['https://example.com:8443/x', 'https://good.com\\.evil.com/x', 'https:///example.com/a', 'https://example.com/a\\b',
    'https://[fec0::1]/a', 'https://[ff02::1]/a', 'https://198.18.0.1/a', 'https://192.88.99.1/a', 'https://[100::1]/a',
    'https://example.com/s?q={q+}']) assert.throws(() => parseUrlTemplate(bad), undefined, bad);
  assert.equal(parseUrlTemplate('https://example.com:443/x').host, 'example.com');
  // A "." segment, and the URL shown is the URL sent.
  const one = parseUrlTemplate('https://api.example.com/v1/{id}/x');
  assert.throws(() => buildUrl(one, { id: '.' }), /"\."/);
  assert.throws(() => buildUrl(parseUrlTemplate('https://api.example.com/v1/{id+}'), { id: 'a/./b' }), /"\."/);
  assert.equal(buildUrl(one, { id: 'a b' }).url, new URL(buildUrl(one, { id: 'a b' }).url).href);
  // Inherited names are not values.
  const proto = parseUrlTemplate('https://h.example.com/s?c={constructor}');
  assert.equal(buildUrl(proto, {}).url, 'https://h.example.com/s');
  // POST sends only declared fields, and not oversize bodies.
  const sent = [];
  const echo = async (url, init) => { sent.push(init.body); return new Response('{}', { headers: { 'content-type': 'application/json' } }); };
  const post = { name: 't', parsed: parseUrlTemplate('https://example.com/p'), method: 'POST', allowedKeys: ['a'] };
  await runWebhook(post, { a: 1, extra: 'x', __proto__x: 1 }, undefined, echo);
  assert.equal(sent[0], '{"a":1}');
  const big = await runWebhook(post, { a: 'x'.repeat(70_000) }, undefined, echo);
  assert.equal(big.ok, false);
  assert.match(big.message, /64 KB/);
  assert.equal(sent.length, 1);
  // The audit log names only declared parameters.
  const records = [];
  await runWebhook(post, { a: 1, secretish: 'v' }, undefined, echo, { audit: r => records.push(r) });
  assert.deepEqual(records[0].params, ['a']);
});

test('HTML stripping keeps indexes aligned for characters whose lowercase is longer', () => {
  assert.equal(htmlToText('İİİ<SCRIPT>x</SCRIPT>after'), 'İİİ after');
});
