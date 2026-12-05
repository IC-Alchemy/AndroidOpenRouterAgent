// The agent's http_request tool: the argument schema, how a call becomes one plain request for the host to send, what
// the approval shows, and how the host's raw reply becomes the tool result. The same file is in the Android and the
// Windows app, so the tool behaves the same in both. Only sending differs: Android sends from Kotlin (NativeHttpRequest)
// and Windows from Node (src/main/runtime/http-transport.mjs).
//
// Limits that never change with the arguments: HTTPS on port 443, public addresses only (checked by the host while it
// connects), a 32 KB request body, a 16 KB response body, 60 seconds, five redirects that never leave the approved
// host, and one approval per call.

export const HTTP_METHODS = ['GET', 'HEAD', 'POST', 'PUT', 'PATCH', 'DELETE', 'OPTIONS'];
export const MAX_REQUEST_BODY_BYTES = 32_000;
export const MAX_RESPONSE_BYTES = 16_000;
export const MAX_TIMEOUT_SECONDS = 60;
export const MAX_REDIRECTS = 5;
const MAX_HEADERS = 40;
const MAX_RESPONSE_HEADERS = 100;
const MAX_RESPONSE_HEADER_CHARS = 2_000;

// Headers the host sets itself, or that would let a call reach somewhere else or smuggle a second request.
const FORBIDDEN_HEADERS = new Set(['host', 'content-length', 'transfer-encoding', 'connection', 'keep-alive', 'upgrade',
  'te', 'trailer', 'expect', 'http2-settings', 'proxy-authorization', 'proxy-connection', 'proxy-authenticate']);
const TOKEN = /^[!#$%&'*+.^_`|~0-9A-Za-z-]{1,100}$/;
// Header and query names whose values are hidden in the approval preview.
const SECRET_NAME = /^(authorization|cookie|set-cookie)$|auth|token|secret|api[-_]?key|apikey|password|passwd|session|signature|credential|private/i;

export const HTTP_REQUEST_DESCRIPTION =
  'Send one HTTPS request to a public host after the user approves it, and get back the status, the response headers ' +
  'and the body. Methods: GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS. Add query parameters with query, request ' +
  'headers with headers (any except connection-level ones such as Host or Content-Length), a bearer token or basic ' +
  'login with auth, and cookies with cookies. Send at most one body: body (text), json (any JSON value, sent as ' +
  'application/json), form (sent as application/x-www-form-urlencoded) or bodyBase64 (binary). followRedirects follows ' +
  'up to maxRedirects redirects on the same host; a redirect to another host is returned with its Location so you can ' +
  'make a new request. The reply has status, statusText, the final url, the redirect chain, every response header ' +
  '(set-cookie as a list, plus the cookies it set), timing, and the body: parsed json for JSON, text for text, ' +
  'bodyBase64 for binary. The body is cut at maxBytes (at most 16000 bytes) and marked truncated; to read further, ' +
  'send a Range header such as "bytes=16000-31999". Use HEAD to read only headers. Only port 443, no private or ' +
  'local addresses, no automatic retries.';

/** The argument schema, built with the app's own zod. */
export function httpRequestSchema(z) {
  const scalar = z.union([z.string().max(4000), z.number(), z.boolean(), z.null()]);
  return z.object({
    url: z.string().min(1).max(2000).describe('The https:// address. Query parameters can also go in query.'),
    method: z.enum(HTTP_METHODS).optional().describe('Default GET.'),
    query: z.record(z.string(), z.union([scalar, z.array(scalar).max(50)])).optional()
      .describe('Query parameters added to the URL, such as {"q":"cats","page":2}. A list repeats the name.'),
    headers: z.record(z.string(), z.string().max(4000)).optional().describe('Request headers, such as {"Accept":"application/json"}.'),
    auth: z.object({
      type: z.enum(['bearer', 'basic']),
      token: z.string().max(4000).optional().describe('For bearer.'),
      username: z.string().max(500).optional().describe('For basic.'),
      password: z.string().max(1000).optional().describe('For basic.'),
    }).optional().describe('Sets the Authorization header. Hidden in the approval preview.'),
    cookies: z.record(z.string(), z.string().max(4000)).optional().describe('Cookies to send, by name.'),
    body: z.string().max(MAX_REQUEST_BODY_BYTES).optional().describe('Text body.'),
    json: z.unknown().optional().describe('A JSON value to send as the body.'),
    form: z.record(z.string(), z.union([scalar, z.array(scalar).max(50)])).optional().describe('Fields to send URL-encoded.'),
    bodyBase64: z.string().max(Math.ceil(MAX_REQUEST_BODY_BYTES / 3) * 4 + 4).optional().describe('A binary body as base64.'),
    contentType: z.string().max(200).optional().describe('Content-Type for the body when headers do not set it.'),
    followRedirects: z.boolean().optional().describe('Follow redirects on the same host. Default false.'),
    maxRedirects: z.int().min(0).max(MAX_REDIRECTS).optional().describe('Default 5.'),
    timeoutSeconds: z.number().min(1).max(MAX_TIMEOUT_SECONDS).optional().describe('Whole request, redirects included. Default 30.'),
    maxBytes: z.int().min(1).max(MAX_RESPONSE_BYTES).optional().describe('Most response body bytes to return. Default and most 16000.'),
    responseType: z.enum(['auto', 'text', 'json', 'base64']).optional()
      .describe('How to return the body. auto (default) picks json, text or base64 from the content type.'),
    includeHeaders: z.boolean().optional().describe('Return the response headers. Default true.'),
  });
}

const bytesOf = text => new TextEncoder().encode(text).length;

function fail(message) {
  throw new Error(message);
}

function base64FromText(text) {
  const bytes = new TextEncoder().encode(text);
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary);
}

function decodeBase64(text) {
  const clean = String(text).replace(/\s+/g, '');
  if (!/^[A-Za-z0-9+/]*={0,2}$/.test(clean) || clean.length % 4 === 1) fail('bodyBase64 is not valid base64.');
  const binary = atob(clean.padEnd(Math.ceil(clean.length / 4) * 4, '='));
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return bytes;
}

function encodeBase64(bytes) {
  let binary = '';
  for (let i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return btoa(binary);
}

function appendParams(params, values) {
  for (const [name, value] of Object.entries(values ?? {})) {
    for (const item of Array.isArray(value) ? value : [value]) {
      if (item === null || item === undefined) continue;
      params.append(name, String(item));
    }
  }
}

/** Checks a URL the tool may call: https, port 443, no login in the URL, no fragment. */
export function checkHttpsUrl(text) {
  let url;
  try { url = new URL(text); } catch { fail('Invalid URL.'); }
  if (url.protocol !== 'https:' || url.username || url.password || (url.port && url.port !== '443')) {
    fail('Only HTTPS on port 443 is supported, without a login in the URL.');
  }
  if (!url.hostname) fail('Invalid URL.');
  url.hash = '';
  return url;
}

/** Hides the values of secret-looking query parameters, for the approval preview. */
export function maskUrl(text) {
  try {
    const url = new URL(text);
    let changed = false;
    for (const name of new Set(url.searchParams.keys())) {
      if (!SECRET_NAME.test(name)) continue;
      const count = url.searchParams.getAll(name).length;
      url.searchParams.delete(name);
      for (let i = 0; i < count; i++) url.searchParams.append(name, '[redacted]');
      changed = true;
    }
    return changed ? url.toString() : text;
  } catch {
    return text;
  }
}

/**
 * Turns the model's arguments into one plain request for the host, and the redacted copy the approval shows.
 * Throws an Error with a message the model can act on when the arguments cannot be sent.
 */
export function prepareHttpRequest(args) {
  const method = String(args.method ?? 'GET').toUpperCase();
  if (!HTTP_METHODS.includes(method)) fail('Choose one of ' + HTTP_METHODS.join(', ') + '.');
  const url = checkHttpsUrl(args.url);
  appendParams(url.searchParams, args.query);
  if (url.href.length > 8000) fail('The URL is too long.');

  const headers = {};
  const lower = new Map();
  const setHeader = (name, value, source) => {
    const key = name.toLowerCase();
    if (lower.has(key)) fail(`The ${lower.get(key)} header is set twice (${source}).`);
    lower.set(key, name);
    headers[name] = value;
  };
  for (const [name, raw] of Object.entries(args.headers ?? {})) {
    const value = String(raw);
    if (!TOKEN.test(name)) fail(`"${name}" is not a valid header name.`);
    if (FORBIDDEN_HEADERS.has(name.toLowerCase()) || /^proxy-/i.test(name)) fail(`The ${name} header is set by the app and cannot be sent.`);
    if (/[\r\n\0]/.test(value) || value.length > 4000) fail(`The ${name} header value is not allowed.`);
    setHeader(name, value, 'in headers');
  }
  if (Object.keys(headers).length > MAX_HEADERS) fail(`Send at most ${MAX_HEADERS} headers.`);

  if (args.auth) {
    const { type, token, username, password } = args.auth;
    let value;
    if (type === 'bearer') {
      if (!token) fail('auth.token is required for bearer.');
      value = 'Bearer ' + token;
    } else if (type === 'basic') {
      if (username == null || username.includes(':')) fail('auth.username is required for basic and cannot contain ":".');
      value = 'Basic ' + base64FromText(username + ':' + (password ?? ''));
    } else {
      fail('auth.type must be bearer or basic.');
    }
    if (/[\r\n\0]/.test(value)) fail('The auth value is not allowed.');
    setHeader('Authorization', value, 'by auth');
  }

  const cookieEntries = Object.entries(args.cookies ?? {});
  if (cookieEntries.length) {
    for (const [name, value] of cookieEntries) {
      if (!TOKEN.test(name) || /[;\r\n\0]/.test(value)) fail(`The cookie ${name} is not allowed.`);
    }
    const cookie = cookieEntries.map(([name, value]) => name + '=' + value).join('; ');
    const existing = lower.get('cookie');
    if (existing) headers[existing] += '; ' + cookie;
    else setHeader('Cookie', cookie, 'by cookies');
  }

  const sources = ['body', 'json', 'form', 'bodyBase64'].filter(key => args[key] !== undefined);
  if (sources.length > 1) fail('Send only one of body, json, form and bodyBase64.');
  if (sources.length && (method === 'GET' || method === 'HEAD')) fail(`${method} cannot include a body.`);
  let body;
  let bodyBase64;
  let defaultType;
  if (sources[0] === 'body') {
    body = String(args.body);
    try { JSON.parse(body); defaultType = 'application/json'; } catch { defaultType = 'text/plain; charset=utf-8'; }
  } else if (sources[0] === 'json') {
    body = JSON.stringify(args.json);
    if (body === undefined) fail('json must be a JSON value.');
    defaultType = 'application/json';
  } else if (sources[0] === 'form') {
    const params = new URLSearchParams();
    appendParams(params, args.form);
    body = params.toString();
    defaultType = 'application/x-www-form-urlencoded';
  } else if (sources[0] === 'bodyBase64') {
    const bytes = decodeBase64(args.bodyBase64);
    if (bytes.length > MAX_REQUEST_BODY_BYTES) fail(`The body is limited to ${MAX_REQUEST_BODY_BYTES} bytes.`);
    bodyBase64 = encodeBase64(bytes);
    defaultType = 'application/octet-stream';
  }
  if (body !== undefined && bytesOf(body) > MAX_REQUEST_BODY_BYTES) fail(`The body is limited to ${MAX_REQUEST_BODY_BYTES} bytes.`);
  if (args.contentType !== undefined) {
    if (lower.has('content-type')) fail('Set Content-Type in headers or contentType, not both.');
    if (/[\r\n\0]/.test(args.contentType)) fail('The contentType value is not allowed.');
    setHeader('Content-Type', args.contentType, 'by contentType');
  } else if (defaultType && !lower.has('content-type')) {
    setHeader('Content-Type', defaultType, 'for the body');
  }

  const timeoutSeconds = Math.min(MAX_TIMEOUT_SECONDS, Math.max(1, Number(args.timeoutSeconds ?? 30) || 30));
  const request = {
    url: url.toString(),
    method,
    headers,
    ...(body !== undefined ? { body } : {}),
    ...(bodyBase64 !== undefined ? { bodyBase64 } : {}),
    followRedirects: args.followRedirects === true,
    maxRedirects: Math.min(MAX_REDIRECTS, Math.max(0, Math.trunc(args.maxRedirects ?? MAX_REDIRECTS))),
    timeoutMs: Math.round(timeoutSeconds * 1000),
    maxBytes: Math.min(MAX_RESPONSE_BYTES, Math.max(1, Math.trunc(args.maxBytes ?? MAX_RESPONSE_BYTES))),
    responseType: args.responseType ?? 'auto',
    includeHeaders: args.includeHeaders !== false,
  };
  return { request, preview: approvalPreview(request) };
}

/** What the approval shows: the request as it will be sent, with secret values hidden. */
export function approvalPreview(request) {
  const headers = Object.fromEntries(Object.entries(request.headers)
    .map(([name, value]) => [name, SECRET_NAME.test(name) ? '[redacted]' : value]));
  return {
    method: request.method,
    url: maskUrl(request.url),
    ...(Object.keys(headers).length ? { headers } : {}),
    ...(request.body !== undefined ? { body: request.body } : {}),
    ...(request.bodyBase64 !== undefined ? { body: `[binary, ${decodeBase64(request.bodyBase64).length} bytes]` } : {}),
    ...(request.followRedirects ? { followRedirects: `same host, up to ${request.maxRedirects}` } : {}),
    timeoutSeconds: request.timeoutMs / 1000,
  };
}

function charsetOf(contentType) {
  const match = /;\s*charset\s*=\s*"?([^";]+)"?/i.exec(contentType ?? '');
  return match ? match[1].trim().toLowerCase() : '';
}

const TEXT_TYPE = /^text\/|^message\/|json|xml|javascript|ecmascript|x-www-form-urlencoded|csv|yaml|graphql|ndjson|toml|sql/i;
const JSON_TYPE = /[/+]json\b/i;

function decodeText(bytes, charset) {
  try {
    return new TextDecoder(charset || 'utf-8', { fatal: false }).decode(bytes);
  } catch {
    return new TextDecoder('utf-8').decode(bytes);
  }
}

function looksLikeUtf8(bytes) {
  try {
    const text = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
    // Control characters other than tab, newline and carriage return point to binary data.
    return !/[\u0000-\u0008\u000B\u000C\u000E-\u001F]/.test(text);
  } catch {
    return false;
  }
}

// Reason phrases for HTTP/2 and HTTP/3 replies, which carry none.
const STATUS_TEXT = { 100: 'Continue', 101: 'Switching Protocols', 200: 'OK', 201: 'Created', 202: 'Accepted',
  203: 'Non-Authoritative Information', 204: 'No Content', 205: 'Reset Content', 206: 'Partial Content',
  300: 'Multiple Choices', 301: 'Moved Permanently', 302: 'Found', 303: 'See Other', 304: 'Not Modified',
  307: 'Temporary Redirect', 308: 'Permanent Redirect', 400: 'Bad Request', 401: 'Unauthorized', 402: 'Payment Required',
  403: 'Forbidden', 404: 'Not Found', 405: 'Method Not Allowed', 406: 'Not Acceptable', 408: 'Request Timeout',
  409: 'Conflict', 410: 'Gone', 411: 'Length Required', 412: 'Precondition Failed', 413: 'Content Too Large',
  414: 'URI Too Long', 415: 'Unsupported Media Type', 416: 'Range Not Satisfiable', 418: "I'm a teapot",
  422: 'Unprocessable Content', 425: 'Too Early', 428: 'Precondition Required', 429: 'Too Many Requests',
  431: 'Request Header Fields Too Large', 451: 'Unavailable For Legal Reasons', 500: 'Internal Server Error',
  501: 'Not Implemented', 502: 'Bad Gateway', 503: 'Service Unavailable', 504: 'Gateway Timeout',
  505: 'HTTP Version Not Supported' };

/** Parses Set-Cookie values into name, value and the attributes the server gave. */
export function parseSetCookies(values) {
  const cookies = [];
  for (const line of values) {
    const [pair, ...attributes] = String(line).split(';');
    const index = pair.indexOf('=');
    if (index <= 0) continue;
    const cookie = { name: pair.slice(0, index).trim(), value: pair.slice(index + 1).trim() };
    for (const attribute of attributes) {
      const [rawKey, ...rest] = attribute.split('=');
      const key = rawKey.trim().toLowerCase();
      const value = rest.join('=').trim();
      if (key === 'expires' || key === 'max-age' || key === 'domain' || key === 'path' || key === 'samesite') cookie[key === 'max-age' ? 'maxAge' : key === 'samesite' ? 'sameSite' : key] = value;
      else if (key === 'secure') cookie.secure = true;
      else if (key === 'httponly') cookie.httpOnly = true;
    }
    cookies.push(cookie);
  }
  return cookies;
}

/** Groups raw [name, value] header pairs: lowercase names, repeated headers joined with ", ", set-cookie kept as a list. */
export function groupHeaders(pairs) {
  const headers = {};
  let truncated = false;
  let count = 0;
  for (const [rawName, rawValue] of pairs ?? []) {
    const name = String(rawName).toLowerCase();
    let value = String(rawValue);
    if (value.length > MAX_RESPONSE_HEADER_CHARS) { value = value.slice(0, MAX_RESPONSE_HEADER_CHARS) + '…'; truncated = true; }
    if (!Object.hasOwn(headers, name)) {
      if (count >= MAX_RESPONSE_HEADERS) { truncated = true; continue; }
      count++;
      headers[name] = name === 'set-cookie' ? [value] : value;
    } else if (name === 'set-cookie') {
      headers[name].push(value);
    } else {
      headers[name] += ', ' + value;
    }
  }
  return { headers, truncated };
}

/**
 * Turns the host's raw reply into the tool result. The raw reply has status, statusText, url, redirects, headers as
 * [name, value] pairs, bodyBase64 (already cut at maxBytes), truncated and timing. Failures pass through unchanged.
 */
export function formatHttpResponse(raw, request) {
  if (!raw || typeof raw !== 'object' || raw.ok === false || raw.declined) return raw;
  const { headers, truncated: headersTruncated } = groupHeaders(raw.headers);
  const contentType = typeof headers['content-type'] === 'string' ? headers['content-type'] : '';
  const bytes = raw.bodyBase64 ? decodeBase64(raw.bodyBase64) : new Uint8Array();
  const truncated = raw.truncated === true;
  const result = {
    ok: true,
    success: raw.status >= 200 && raw.status < 300,
    status: raw.status,
    statusText: raw.statusText || STATUS_TEXT[raw.status] || '',
    method: raw.method ?? request.method,
    url: raw.url ?? request.url,
    redirected: (raw.redirects?.length ?? 0) > 0,
    ...(raw.redirects?.length ? { redirects: raw.redirects } : {}),
    ...(raw.redirectBlocked ? { redirectBlocked: raw.redirectBlocked } : {}),
    ...(raw.httpVersion ? { httpVersion: raw.httpVersion } : {}),
    contentType,
    ...(headers['content-length'] !== undefined ? { contentLength: Number(headers['content-length']) } : {}),
  };
  if (request.includeHeaders !== false) {
    result.headers = headers;
    if (headersTruncated) result.headersTruncated = true;
    const setCookies = headers['set-cookie'];
    if (Array.isArray(setCookies) && setCookies.length) result.cookies = parseSetCookies(setCookies);
  } else {
    // Without the headers, still say where a redirect points.
    if (typeof headers.location === 'string') result.location = headers.location;
  }

  const responseType = request.responseType ?? 'auto';
  result.bodyBytes = bytes.length;
  result.truncated = truncated;
  if (truncated) result.note = `The body was cut at ${bytes.length} bytes. Send a Range header such as "bytes=${bytes.length}-" to read more.`;
  if (!bytes.length) {
    result.bodyFormat = 'none';
  } else if (responseType === 'base64') {
    result.bodyFormat = 'base64';
    result.bodyBase64 = encodeBase64(bytes);
  } else {
    const textual = responseType === 'text' || responseType === 'json' || TEXT_TYPE.test(contentType) ||
      (!contentType && looksLikeUtf8(bytes));
    if (!textual) {
      result.bodyFormat = 'base64';
      result.bodyBase64 = encodeBase64(bytes);
    } else {
      const text = decodeText(bytes, charsetOf(contentType));
      const wantsJson = responseType === 'json' || (responseType === 'auto' && JSON_TYPE.test(contentType));
      let parsed = false;
      if (wantsJson && !truncated) {
        try {
          result.json = JSON.parse(text);
          result.bodyFormat = 'json';
          parsed = true;
        } catch {
          if (responseType === 'json') result.jsonError = 'The body is not valid JSON.';
        }
      } else if (wantsJson && truncated) {
        result.jsonError = 'The body was cut short, so it is returned as text.';
      }
      if (!parsed) {
        result.bodyFormat = 'text';
        result.body = text;
      }
    }
  }
  if (raw.timing) result.timing = raw.timing;
  return result;
}

/**
 * Where a redirect may go: the same host over https on port 443, else null with the reason. Used by both hosts.
 * Returns the method and whether the body is kept, per the status code (303, and 301/302 after POST, become GET).
 */
export function nextRedirect(currentUrl, location, status, method) {
  let target;
  try { target = new URL(location, currentUrl); } catch { return { blocked: 'The Location header is not a valid URL.' }; }
  const current = new URL(currentUrl);
  if (target.protocol !== 'https:' || (target.port && target.port !== '443') || target.username || target.password) {
    return { blocked: 'The redirect leaves HTTPS on port 443.', location: target.toString() };
  }
  if (target.hostname.toLowerCase() !== current.hostname.toLowerCase()) {
    return { blocked: 'The redirect goes to another host. Send a new request to follow it.', location: target.toString() };
  }
  target.hash = '';
  const toGet = status === 303 ? method !== 'HEAD' : (status === 301 || status === 302) && method === 'POST';
  return { url: target.toString(), method: toGet ? 'GET' : method, keepBody: !toGet && status !== 303 };
}
