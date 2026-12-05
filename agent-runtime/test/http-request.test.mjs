import assert from 'node:assert/strict';
import test from 'node:test';
import { approvalPreview, formatHttpResponse, groupHeaders, maskUrl, nextRedirect, parseSetCookies, prepareHttpRequest }
  from '../src/http-request.mjs';

const b64 = text => Buffer.from(text).toString('base64');

test('query, auth, cookies and json become one request; the preview hides secrets', () => {
  const { request, preview } = prepareHttpRequest({
    url: 'https://api.example.com/v1/items?x=1#frag', method: 'post', query: { q: 'cats', tag: ['a', 'b'], skip: null, api_key: 'k1' },
    headers: { Accept: 'application/json', 'X-Api-Key': 'k2' }, auth: { type: 'bearer', token: 't' },
    cookies: { sid: 's1' }, json: { a: 1 }, timeoutSeconds: 10,
  });
  assert.equal(request.method, 'POST');
  assert.equal(request.url, 'https://api.example.com/v1/items?x=1&q=cats&tag=a&tag=b&api_key=k1');
  assert.deepEqual(request.headers, { Accept: 'application/json', 'X-Api-Key': 'k2', Authorization: 'Bearer t',
    Cookie: 'sid=s1', 'Content-Type': 'application/json' });
  assert.equal(request.body, '{"a":1}');
  assert.equal(request.timeoutMs, 10_000);
  assert.equal(request.maxBytes, 16_000);
  assert.equal(request.followRedirects, false);
  assert.equal(preview.headers.Authorization, '[redacted]');
  assert.equal(preview.headers.Cookie, '[redacted]');
  assert.equal(preview.headers['X-Api-Key'], '[redacted]');
  assert.equal(preview.headers.Accept, 'application/json');
  assert.match(preview.url, /api_key=%5Bredacted%5D/);
  assert.doesNotMatch(JSON.stringify(preview), /k1|k2|Bearer t|s1/);
});

test('basic auth, form and binary bodies', () => {
  assert.equal(prepareHttpRequest({ url: 'https://e.com', auth: { type: 'basic', username: 'u', password: 'p' } })
    .request.headers.Authorization, 'Basic ' + b64('u:p'));
  const form = prepareHttpRequest({ url: 'https://e.com', method: 'PUT', form: { a: 'x y', b: [1, 2] } }).request;
  assert.equal(form.body, 'a=x+y&b=1&b=2');
  assert.equal(form.headers['Content-Type'], 'application/x-www-form-urlencoded');
  const binary = prepareHttpRequest({ url: 'https://e.com', method: 'PATCH', bodyBase64: b64('\x00\x01'), contentType: 'image/png' });
  assert.equal(binary.request.bodyBase64, b64('\x00\x01'));
  assert.equal(binary.request.headers['Content-Type'], 'image/png');
  assert.equal(binary.preview.body, '[binary, 2 bytes]');
  assert.equal(prepareHttpRequest({ url: 'https://e.com', method: 'POST', body: 'hi' }).request.headers['Content-Type'],
    'text/plain; charset=utf-8');
  assert.equal(prepareHttpRequest({ url: 'https://e.com', method: 'POST', body: '{"a":1}' }).request.headers['Content-Type'],
    'application/json');
});

test('unsafe or conflicting requests are refused before approval', () => {
  const refuse = (args, pattern) => assert.throws(() => prepareHttpRequest(args), pattern);
  refuse({ url: 'http://e.com' }, /HTTPS/);
  refuse({ url: 'https://e.com:8443' }, /HTTPS/);
  refuse({ url: 'https://u:p@e.com' }, /HTTPS/);
  refuse({ url: 'https://e.com', method: 'TRACE' }, /Choose/);
  refuse({ url: 'https://e.com', headers: { Host: 'other.com' } }, /set by the app/);
  refuse({ url: 'https://e.com', headers: { 'Proxy-X': '1' } }, /set by the app/);
  refuse({ url: 'https://e.com', headers: { 'X-A': 'a\r\nB: c' } }, /not allowed/);
  refuse({ url: 'https://e.com', headers: { 'bad name': 'a' } }, /valid header name/);
  refuse({ url: 'https://e.com', headers: { Authorization: 'x' }, auth: { type: 'bearer', token: 't' } }, /twice/);
  refuse({ url: 'https://e.com', method: 'GET', body: 'x' }, /cannot include a body/);
  refuse({ url: 'https://e.com', method: 'POST', body: 'x', json: {} }, /only one/);
  refuse({ url: 'https://e.com', method: 'POST', body: 'x'.repeat(32_001) }, /limited/);
  refuse({ url: 'https://e.com', method: 'POST', bodyBase64: '***' }, /base64/);
});

test('limits never go above the fixed caps', () => {
  const { request } = prepareHttpRequest({ url: 'https://e.com', maxBytes: 5, timeoutSeconds: 60, followRedirects: true, maxRedirects: 2 });
  assert.equal(request.maxBytes, 5);
  assert.equal(request.timeoutMs, 60_000);
  assert.equal(request.maxRedirects, 2);
  assert.equal(approvalPreview(request).followRedirects, 'same host, up to 2');
});

test('headers are grouped, set-cookie stays a list and cookies are parsed', () => {
  const { headers } = groupHeaders([['Content-Type', 'text/html'], ['Vary', 'a'], ['vary', 'b'],
    ['Set-Cookie', 'sid=1; Path=/; HttpOnly; Secure'], ['set-cookie', 'theme=dark; Max-Age=60']]);
  assert.deepEqual(headers, { 'content-type': 'text/html', vary: 'a, b', 'set-cookie': ['sid=1; Path=/; HttpOnly; Secure', 'theme=dark; Max-Age=60'] });
  assert.deepEqual(parseSetCookies(headers['set-cookie']), [
    { name: 'sid', value: '1', path: '/', httpOnly: true, secure: true }, { name: 'theme', value: 'dark', maxAge: '60' }]);
});

test('the reply carries status, headers and a body shaped by its content type', () => {
  const request = prepareHttpRequest({ url: 'https://e.com/a' }).request;
  const json = formatHttpResponse({ ok: true, status: 200, statusText: 'OK', url: 'https://e.com/a', redirects: [],
    headers: [['Content-Type', 'application/json; charset=utf-8'], ['ETag', '"1"']], bodyBase64: b64('{"a":[1]}'),
    truncated: false, timing: { totalMs: 12 } }, request);
  assert.equal(json.success, true);
  assert.deepEqual(json.json, { a: [1] });
  assert.equal(json.bodyFormat, 'json');
  assert.equal(json.headers.etag, '"1"');
  assert.deepEqual(json.timing, { totalMs: 12 });

  const text = formatHttpResponse({ ok: true, status: 404, headers: [['Content-Type', 'text/plain']], bodyBase64: b64('nope'), truncated: true }, request);
  assert.equal(text.success, false);
  assert.equal(text.body, 'nope');
  assert.equal(text.statusText, 'Not Found');
  assert.equal(text.truncated, true);
  assert.match(text.note, /Range/);

  const binary = formatHttpResponse({ ok: true, status: 200, headers: [['Content-Type', 'image/png']], bodyBase64: b64('\x89PNG'), truncated: false }, request);
  assert.equal(binary.bodyFormat, 'base64');
  assert.equal(binary.bodyBase64, b64('\x89PNG'));

  const head = formatHttpResponse({ ok: true, status: 301, headers: [['Location', '/b']], bodyBase64: '' },
    { ...request, includeHeaders: false });
  assert.equal(head.headers, undefined);
  assert.equal(head.location, '/b');
  assert.equal(head.bodyFormat, 'none');

  assert.deepEqual(formatHttpResponse({ ok: false, declined: true }, request), { ok: false, declined: true });
  assert.deepEqual(formatHttpResponse({ ok: false, kind: 'timeout', error: 'x' }, request), { ok: false, kind: 'timeout', error: 'x' });
});

test('redirects stay on the approved host and change method like browsers do', () => {
  assert.deepEqual(nextRedirect('https://e.com/a', '/b', 302, 'POST'), { url: 'https://e.com/b', method: 'GET', keepBody: false });
  assert.deepEqual(nextRedirect('https://e.com/a', 'https://E.com/c', 307, 'POST'), { url: 'https://e.com/c', method: 'POST', keepBody: true });
  assert.deepEqual(nextRedirect('https://e.com/a', '/d', 303, 'PUT'), { url: 'https://e.com/d', method: 'GET', keepBody: false });
  assert.match(nextRedirect('https://e.com/a', 'https://other.com/', 302, 'GET').blocked, /another host/);
  assert.match(nextRedirect('https://e.com/a', 'http://e.com/', 302, 'GET').blocked, /HTTPS/);
});

test('maskUrl leaves ordinary URLs alone', () => {
  assert.equal(maskUrl('https://e.com/a?q=1'), 'https://e.com/a?q=1');
  assert.equal(maskUrl('https://e.com/a?token=abc'), 'https://e.com/a?token=%5Bredacted%5D');
});
