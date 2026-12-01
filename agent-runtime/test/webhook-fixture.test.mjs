import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import test, { after, before, beforeEach } from 'node:test';
import { parseUrlTemplate, runWebhook } from '../src/webhook.mjs';

// End-to-end fixture: a real HTTP server on 127.0.0.1 stands in for the remote API. The templates use a public-looking
// host, which parseUrlTemplate requires, and a fetcher rewrites each request onto the local port. The fetcher mimics
// redirect:'error' by turning a 3xx into a thrown TypeError, as the native fetcher does.

const tpl = path => `https://api.fixture.test${path}`;
const spec = (template, extra = {}) => ({ name: 'fixture', parsed: parseUrlTemplate(template), ...extra });
const recorder = () => {
  const waits = [];
  return { waits, sleep: async ms => { waits.push(ms); } };
};

const BIG_JSON = '{"blob":"' + 'x'.repeat(2_500_000 - 11) + '"}';
const BIG_BYTES = Buffer.from(BIG_JSON);
const PDF_BYTES = Buffer.concat([Buffer.from('%PDF-1.4\n'), Buffer.from([0, 1, 2, 255, 254])]);
const HTML_PAGE = '<!doctype html><html><head><title>Fixture</title><style>.hidden{color:red}</style>' +
  '<script>var secret = "SCRIPT_MARK";</script></head><body>' +
  Array.from({ length: 400 }, (_, i) => `<div class="row"><section><p>Row <b>${i}</b> &amp; more</p></section></div>`).join('\n') +
  '<!-- COMMENT_MARK --></body></html>';
const ERROR_PAGE = '<html><head><title>Oops</title><style>body{}</style></head><body><h1>Internal Server Error</h1>' +
  '<p>Stack frame &amp; detail at Handler.process (/srv/app.js:10)</p>\n'.repeat(120) + '</body></html>';

const hits = [];
let slowCount = 0;
let server;
let port;

function route(req, res, url, body) {
  const send = (status, type, payload, headers = {}) => {
    res.writeHead(status, { 'content-type': type, ...headers });
    res.end(payload);
  };
  switch (url.pathname.startsWith('/echo/') ? '/echo' : url.pathname) {
    case '/ok':
      return send(200, 'application/json', JSON.stringify({ items: [{ id: 1, title: 'one' }, { id: 2, title: 'two' }] }));
    case '/html':
      return send(200, 'text/html; charset=utf-8', HTML_PAGE);
    case '/slow429':
      slowCount++;
      if (slowCount <= 2) return send(429, 'text/plain', 'slow down', { 'retry-after': '1' });
      return send(200, 'application/json', '{"done":true}');
    case '/boom':
      return send(500, 'text/html', ERROR_PAGE);
    case '/redirect':
      return send(302, 'text/plain', 'moved', { location: '/ok' });
    case '/big':
      return send(200, 'application/json', BIG_JSON);
    case '/binary':
      return send(200, 'application/pdf', PDF_BYTES);
    case '/echo': {
      let parsed = null;
      try { parsed = JSON.parse(body); } catch { parsed = null; }
      return send(200, 'application/json', JSON.stringify({ body: parsed, contentType: req.headers['content-type'] ?? null }));
    }
    default:
      return send(404, 'text/plain', 'no such route');
  }
}

// Forwards to the local server. Keeps method, headers, body and signal, and refuses redirects.
const fixtureFetcher = async (url, init = {}) => {
  const response = await fetch(`http://127.0.0.1:${port}${url.pathname}${url.search}`, {
    method: init.method,
    headers: init.headers,
    body: init.body,
    signal: init.signal,
    redirect: 'manual',
  });
  if (response.status >= 300 && response.status < 400) {
    await response.body?.cancel();
    throw new TypeError('redirect');
  }
  return response;
};

before(async () => {
  server = createServer((req, res) => {
    let body = '';
    req.setEncoding('utf8');
    req.on('data', chunk => { body += chunk; });
    req.on('end', () => {
      const url = new URL(req.url, 'http://127.0.0.1');
      hits.push({ method: req.method, path: url.pathname, search: url.search, headers: req.headers, body });
      route(req, res, url, body);
    });
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  port = server.address().port;
});

after(async () => {
  await new Promise(resolve => {
    server.close(resolve);
    server.closeAllConnections();
  });
});

beforeEach(() => {
  hits.length = 0;
  slowCount = 0;
});

test('a 200 JSON reply comes back with status, content type, redacted url and timing', async () => {
  const result = await runWebhook(spec(tpl('/ok?q={q}'), { method: 'GET' }), { q: 'secret-ish' }, undefined, fixtureFetcher);
  assert.equal(result.ok, true);
  assert.equal(result.status, 200);
  assert.equal(result.contentType, 'application/json');
  assert.equal(result.url, 'https://api.fixture.test/ok?q=<q>');
  assert.equal(typeof result.elapsedMs, 'number');
  assert.ok(result.elapsedMs >= 0);
  assert.deepEqual(JSON.parse(result.body), { items: [{ id: 1, title: 'one' }, { id: 2, title: 'two' }] });
  assert.equal(result.note, undefined);
  assert.equal(hits[0].search, '?q=secret-ish');
});

test('HTML is stripped of script, style and comments, and capped at the budget with a note', async () => {
  const result = await runWebhook(spec(tpl('/html'), { method: 'GET', budget: 500 }), {}, undefined, fixtureFetcher);
  assert.equal(result.ok, true);
  assert.equal(result.contentType, 'text/html');
  assert.ok(result.body.length <= 500, `body is ${result.body.length} characters`);
  assert.ok(!/[<>]/.test(result.body));
  assert.ok(!result.body.includes('SCRIPT_MARK'));
  assert.ok(!result.body.includes('.hidden'));
  assert.ok(!result.body.includes('COMMENT_MARK'));
  assert.match(result.body, /Row 0/);
  assert.match(result.note, /cut at 500/);
});

test('a 429 with Retry-After is retried twice for GET, waiting 1 s each time, then succeeds', async () => {
  const { waits, sleep } = recorder();
  const result = await runWebhook(spec(tpl('/slow429'), { method: 'GET' }), {}, undefined, fixtureFetcher, { sleep });
  assert.equal(result.ok, true);
  assert.equal(result.status, 200);
  assert.equal(hits.length, 3);
  assert.deepEqual(waits, [1000, 1000]);
  assert.equal(result.body, '{"done":true}');
});

test('a 429 on POST is not retried', async () => {
  const { waits, sleep } = recorder();
  const result = await runWebhook(spec(tpl('/slow429'), { method: 'POST' }), { note: 'x' }, undefined, fixtureFetcher, { sleep });
  assert.equal(result.ok, false);
  assert.equal(result.status, 429);
  assert.equal(result.retryAfter, 1);
  assert.match(result.message, /Rate limited/);
  assert.equal(hits.length, 1);
  assert.deepEqual(waits, []);
});

test('a 500 yields one short line with no markup, and GET retries it with backoff', async () => {
  const { waits, sleep } = recorder();
  const result = await runWebhook(spec(tpl('/boom'), { method: 'GET' }), {}, undefined, fixtureFetcher, { sleep });
  assert.equal(result.ok, false);
  assert.equal(result.status, 500);
  assert.ok(result.message.length < 300, `message is ${result.message.length} characters`);
  assert.ok(!/[<>]/.test(result.message));
  assert.ok(!result.message.includes('\n'));
  assert.match(result.message, /500/);
  assert.equal(hits.length, 3);
  assert.deepEqual(waits, [1000, 2000]);
});

test('a redirect is not followed: the server sees one request and the reply says redirect', async () => {
  const result = await runWebhook(spec(tpl('/redirect'), { method: 'GET' }), {}, undefined, fixtureFetcher, recorder());
  assert.equal(result.ok, false);
  assert.match(result.message, /redirect/i);
  assert.equal(hits.length, 1);
  assert.equal(hits[0].path, '/redirect');
  assert.ok(!hits.some(hit => hit.path === '/ok'));
});

test('an oversize body is capped and the note says it passed 2 MB', async () => {
  const result = await runWebhook(spec(tpl('/big'), { method: 'GET' }), {}, undefined, fixtureFetcher);
  assert.equal(result.ok, true);
  assert.match(result.note, /2 MB/);
  assert.ok(result.body.length <= 20_000, `body is ${result.body.length} characters`);
});

test('with saveFiles, a PDF comes back as a file with the exact bytes', async () => {
  const result = await runWebhook(spec(tpl('/binary'), { method: 'GET', saveFiles: true }), {}, undefined, fixtureFetcher);
  assert.equal(result.ok, true);
  assert.equal(result.body, undefined);
  assert.equal(result.file.mimeType, 'application/pdf');
  assert.equal(result.file.clipped, false);
  assert.ok(Buffer.from(result.file.data).equals(PDF_BYTES));
  assert.equal(Buffer.from(result.file.data).subarray(0, 4).toString('latin1'), '%PDF');
});

test('with saveFiles, the 2.5 MB JSON is returned whole as a file rather than cut', async () => {
  const result = await runWebhook(spec(tpl('/big'), { method: 'GET', saveFiles: true }), {}, undefined, fixtureFetcher);
  assert.equal(result.ok, true);
  assert.equal(result.body, undefined);
  assert.equal(result.file.mimeType, 'application/json');
  assert.equal(result.file.clipped, false);
  assert.equal(result.file.data.byteLength, BIG_BYTES.byteLength);
  assert.ok(Buffer.from(result.file.data).equals(BIG_BYTES));
});

test('POST sends only the fields not used in the URL, as JSON', async () => {
  const result = await runWebhook(spec(tpl('/echo/{id}?lang={lang}'), { method: 'POST' }),
    { id: '42', lang: 'en', note: 'hi', tags: ['a', 'b'] }, undefined, fixtureFetcher);
  assert.equal(result.ok, true);
  assert.equal(hits.length, 1);
  assert.equal(hits[0].method, 'POST');
  assert.equal(hits[0].path, '/echo/42');
  assert.equal(hits[0].search, '?lang=en');
  assert.equal(hits[0].body, '{"note":"hi","tags":["a","b"]}');
  assert.equal(hits[0].headers['content-type'], 'application/json');
  assert.deepEqual(JSON.parse(result.body), { body: { note: 'hi', tags: ['a', 'b'] }, contentType: 'application/json' });
});

test('GET sends no body and no Content-Type, and every request carries Accept but no Cookie or Authorization', async () => {
  await runWebhook(spec(tpl('/ok?q={q}'), { method: 'GET' }), { q: 'x' }, undefined, fixtureFetcher);
  await runWebhook(spec(tpl('/echo/{id}'), { method: 'POST' }), { id: '1', note: 'y' }, undefined, fixtureFetcher);
  assert.equal(hits.length, 2);
  const [get, post] = hits;
  assert.equal(get.body, '');
  assert.equal(get.headers['content-type'], undefined);
  assert.equal(post.body, '{"note":"y"}');
  for (const hit of hits) {
    assert.match(hit.headers.accept, /application\/json/);
    assert.equal(hit.headers.cookie, undefined);
    assert.equal(hit.headers.authorization, undefined);
  }
});
