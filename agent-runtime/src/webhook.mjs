// Webhook request shaping and response normalization for custom tools.
//
// The host is fixed when the tool is authored. The model only supplies validated values for {placeholders} in the path
// and query. Nothing here lets the model choose a host, scheme, header or credential.

import { MAX_FILE_BYTES, textual } from './file-output.mjs';

export const WEBHOOK_METHODS = ['GET', 'POST'];
export const DEFAULT_BUDGET = 20_000;
export const MAX_BODY_BYTES = 2_000_000;
export const DEFAULT_TIMEOUT_MS = 15_000;
export const MAX_TIMEOUT_MS = 60_000;
export const MAX_VALUE_LENGTH = 512;
export const MAX_REQUEST_BODY = 64_000;
export const MAX_RETRIES = 2;
export const RATE_LIMIT = { calls: 30, perMs: 60_000 };

const PLACEHOLDER = /\{([A-Za-z][A-Za-z0-9_]*)(\+?)\}/g;
const CONTROL = /[\u0000-\u001f\u007f]/;

/** True for loopback, private, link-local, CGNAT, unique-local, internal-only or single-label hosts. */
export function privateHost(hostname) {
  const host = hostname.toLowerCase().replace(/^\[|\]$/g, '').replace(/\.$/, '');
  if (!host) return true;
  if (host === 'localhost' || host.endsWith('.localhost') || host.endsWith('.local') || host.endsWith('.internal') ||
      host.endsWith('.lan') || host.endsWith('.home.arpa')) return true;
  const v4 = host.match(/^(\d+)\.(\d+)\.(\d+)\.(\d+)$/);
  if (v4) {
    const [a, b] = v4.slice(1).map(Number);
    return a === 0 || a === 10 || a === 127 || (a === 100 && b >= 64 && b <= 127) || (a === 169 && b === 254) ||
      (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168) || (a === 192 && b === 0) || (a === 198 && (b === 18 || b === 19)) ||
      (a === 192 && b === 88) || a >= 224;
  }
  if (host.includes(':')) {
    const mapped = host.match(/^::ffff:(\d+\.\d+\.\d+\.\d+)$/);
    if (mapped) return privateHost(mapped[1]);
    // Also unspecified, loopback, unique-local, link-local, IPv4-compatible and mapped, and the tunnel prefixes that can
    // wrap an IPv4 address (NAT64 64:ff9b::, 6to4 2002::, Teredo 2001:0::).
    return host === '::' || host === '::1' || /^f[cd]/.test(host) || /^fe[89ab]/.test(host) || host.startsWith('::ffff:') ||
      /^::[0-9a-f]{1,4}(:[0-9a-f]{1,4})?$/.test(host) || host.startsWith('64:ff9b:') || host.startsWith('2002:') ||
      host.startsWith('2001:0:') || host.startsWith('2001::') || /^fe[c-f]/.test(host) || /^ff/.test(host) ||
      host.startsWith('100::');
  }
  return !host.includes('.');
}

/**
 * Parses and validates a webhook URL template at authoring time. Returns the fixed origin and the path and query
 * pieces, or throws an Error with a message fit to show the author.
 */
export function parseUrlTemplate(template) {
  const text = String(template ?? '').trim();
  const authority = text.match(/^https:\/\/([^/?#]*)/i);
  if (!authority) throw new Error('The webhook needs an HTTPS URL.');
  if (/[{}]/.test(authority[1])) throw new Error('The host must be written out; placeholders are allowed only in the path and query.');
  if (authority[1].includes('@')) throw new Error('The webhook URL cannot contain credentials.');
  if (text.includes('#')) throw new Error('The webhook URL cannot contain a fragment.');
  if (text.includes('\\') || /^https:\/\/\//i.test(text)) throw new Error('The webhook URL cannot contain a backslash or an empty host.');
  const probe = text.replace(PLACEHOLDER, 'x');
  if (/[{}]/.test(probe)) throw new Error('Write placeholders as {name} using letters, digits and underscores.');
  let url;
  try { url = new URL(probe); } catch { throw new Error('The webhook URL is not valid.'); }
  if (url.username || url.password) throw new Error('The webhook URL cannot contain credentials.');
  if (url.port && url.port !== '443') throw new Error('Only the standard HTTPS port (443) is allowed.');
  if (privateHost(url.hostname)) throw new Error('The webhook host must be a public host, not a private, loopback or link-local address.');
  if (/\?$/.test(text) || /[?&]&|&$/.test(text)) throw new Error('The webhook URL has an empty query.');
  const rest = text.slice(authority[0].length);
  const queryAt = rest.indexOf('?');
  const path = queryAt < 0 ? rest : rest.slice(0, queryAt);
  const query = queryAt < 0 ? '' : rest.slice(queryAt + 1);
  const queryParts = query ? query.split('&').map(part => {
    const eq = part.indexOf('=');
    const key = eq < 0 ? part : part.slice(0, eq);
    const value = eq < 0 ? '' : part.slice(eq + 1);
    if (/[{}]/.test(key)) throw new Error('Query parameter names must be fixed; only values can be placeholders.');
    if (/^(api[-_]?key|key|token|access[-_]?token|secret|password|passwd|auth|authorization|sig|signature|credential)s?$/i.test(key)) {
      throw new Error(`"${key}" looks like a credential. Tool definitions cannot hold secrets; use an MCP server for keyed APIs.`);
    }
    if (/\+\}/.test(value)) throw new Error(`"${key}": {name+} works only in the path.`);
    if (/\{[^}]*\}./.test(value) || /.\{/.test(value)) {
      throw new Error(`Make the whole value of "${key}" one placeholder, such as ${key}={name}.`);
    }
    const holder = value.match(/^\{([A-Za-z][A-Za-z0-9_]*)\}$/);
    return holder ? { key, param: holder[1] } : { key, literal: value, bare: eq < 0 };
  }) : [];
  const pathParts = path.split(PLACEHOLDER).reduce((parts, piece, index) => {
    // split() with two capture groups yields: text, name, plus-flag, text, ...
    const slot = index % 3;
    if (slot === 0) parts.push({ literal: piece });
    else if (slot === 1) parts.push({ param: piece, multi: false });
    else if (piece === '+') parts[parts.length - 1].multi = true;
    return parts;
  }, []).filter(part => part.param || part.literal);
  const params = [...pathParts.filter(p => p.param).map(p => p.param), ...queryParts.filter(p => p.param).map(p => p.param)];
  return { origin: url.origin, host: url.hostname, pathParts, queryParts, params: [...new Set(params)] };
}

function stringify(value) {
  return typeof value === 'string' ? value : typeof value === 'object' ? JSON.stringify(value) : String(value);
}

function pathValue(name, raw, multi) {
  const value = stringify(raw);
  if (!value) throw new Error(`"${name}" cannot be empty.`);
  if (value.length > MAX_VALUE_LENGTH) throw new Error(`"${name}" is longer than ${MAX_VALUE_LENGTH} characters.`);
  if (CONTROL.test(value)) throw new Error(`"${name}" contains a control character.`);
  if (value.includes('..')) throw new Error(`"${name}" cannot contain "..".`);
  if (value.split('/').includes('.')) throw new Error(`"${name}" cannot contain a "." segment.`);
  if (value.includes('//')) throw new Error(`"${name}" cannot contain "//".`);
  if (/%2f/i.test(value) || /%5c/i.test(value) || value.includes('\\')) throw new Error(`"${name}" cannot contain an encoded slash.`);
  if (!multi && value.includes('/')) throw new Error(`"${name}" cannot contain "/".`);
  const segments = multi ? value.split('/') : [value];
  if (segments.some(segment => !segment)) throw new Error(`"${name}" cannot start or end with "/" or contain empty segments.`);
  // A {name+} placeholder may span path segments. Each segment is encoded and the slashes stay literal, so the value
  // cannot leave the path the author fixed, and an encoded slash is never sent.
  const encoded = segments.map(encodeURIComponent).join('/');
  if (/%2f/i.test(encoded)) throw new Error(`"${name}" cannot contain an encoded slash.`);
  return encoded;
}

function queryValue(name, raw) {
  const value = stringify(raw);
  if (value.length > MAX_VALUE_LENGTH) throw new Error(`"${name}" is longer than ${MAX_VALUE_LENGTH} characters.`);
  if (/[&#\r\n]/.test(value) || CONTROL.test(value)) throw new Error(`"${name}" cannot contain &, #, or line breaks.`);
  return encodeURIComponent(value);
}

/**
 * Builds the request URL for one call. Returns { url, used, redacted }: the full URL, the parameter names placed in the
 * URL, and the URL with query values replaced by their names, safe to log or show.
 */
export function buildUrl(parsed, args) {
  const values = args ?? {};
  const missing = name => !Object.hasOwn(values, name) || values[name] === undefined || values[name] === null;
  const path = parsed.pathParts.map(part => {
    if (!part.param) return part.literal;
    if (missing(part.param)) throw new Error(`"${part.param}" is required.`);
    return pathValue(part.param, values[part.param], part.multi);
  }).join('');
  const query = [];
  const shown = [];
  for (const part of parsed.queryParts) {
    if (part.param) {
      if (missing(part.param)) continue;
      query.push(`${part.key}=${queryValue(part.param, values[part.param])}`);
      shown.push(`${part.key}=<${part.param}>`);
    } else {
      query.push(part.bare ? part.key : `${part.key}=${part.literal}`);
      shown.push(query[query.length - 1]);
    }
  }
  const suffix = (parts) => parts.length ? '?' + parts.join('&') : '';
  const used = new Set(parsed.params.filter(name => !missing(name)));
  // Normalise the way the request will be, so the URL shown for approval is the URL sent, and check it stayed on the host.
  const full = new URL(parsed.origin + path + suffix(query));
  if (full.origin !== parsed.origin) throw new Error('The values would change the host, which is not allowed.');
  return { url: full.href, redacted: parsed.origin + path + suffix(shown), used };
}

/** A fixed-window rate limiter keyed by tool name. */
export function rateLimiter(limit = RATE_LIMIT, now = Date.now) {
  const calls = new Map();
  return name => {
    const t = now();
    const recent = (calls.get(name) ?? []).filter(at => t - at < limit.perMs);
    if (recent.length >= limit.calls) {
      calls.set(name, recent);
      return false;
    }
    recent.push(t);
    calls.set(name, recent);
    return true;
  };
}

const HTML_INPUT_LIMIT = 300_000;

const BLOCK_NAMES = ['script', 'style', 'noscript', 'template'];

/** Removes <script>, <style>, <noscript>, <template> blocks and comments in one linear pass. An unclosed one drops the rest. */
function stripBlocks(html) {
  // ASCII-only lowercasing keeps every index the same in both strings; toLowerCase() can change the length.
  const lower = html.replace(/[A-Z]+/g, match => match.toLowerCase());
  const parts = [];
  let start = 0; // text from here is kept until a block is found
  let at = 0;
  while (true) {
    const lt = lower.indexOf('<', at);
    if (lt < 0) break;
    let end = -1; // where the block being removed ends, or -2 to drop the rest of the page
    if (lower.startsWith('<!--', lt)) {
      const close = lower.indexOf('-->', lt + 4);
      end = close < 0 ? -2 : close + 3;
    } else {
      for (const name of BLOCK_NAMES) {
        if (!lower.startsWith(`<${name}`, lt) || /[a-z0-9]/.test(lower.charAt(lt + 1 + name.length))) continue;
        const close = lower.indexOf(`</${name}`, lt + 1);
        if (close < 0) { end = -2; break; }
        const gt = lower.indexOf('>', close);
        end = gt < 0 ? lower.length : gt + 1;
        break;
      }
    }
    if (end === -1) { at = lt + 1; continue; }
    parts.push(html.slice(start, lt), ' ');
    if (end === -2) return parts.join('');
    start = at = end;
  }
  parts.push(html.slice(start));
  return parts.join('');
}

/**
 * Strips tags, scripts and styles from HTML and collapses whitespace. Input is cut to 300,000 characters first and every
 * pattern is bounded, so a hostile page cannot make this run for long.
 */
export function htmlToText(html) {
  return stripBlocks(String(html).slice(0, HTML_INPUT_LIMIT))
    .replace(/<\/?(p|div|br|li|tr|h[1-6]|section|article|table)(?![a-z0-9])[^<>]{0,500}>/gi, '\n')
    .replace(/<[^<>]{0,2000}>/g, ' ')
    .replace(/&nbsp;/g, ' ').replace(/&lt;/g, '<').replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"').replace(/&#39;/g, "'").replace(/&amp;/g, '&')
    .replace(/[ \t\f\v\r]+/g, ' ').replace(/ ?\n ?/g, '\n').replace(/\n{3,}/g, '\n\n').trim();
}

/**
 * Shrinks parsed JSON to a budget of serialized characters, cutting on value boundaries: long strings are shortened,
 * long arrays and objects keep their first entries and a marker says how many were dropped. Key order is preserved.
 */
export function truncateJson(value, budget) {
  let used = 0;
  let cut = false;
  const full = JSON.stringify(value);
  if (full.length <= budget) return { value, truncated: false };
  const walk = (node, depth) => {
    if (used >= budget) { cut = true; return undefined; }
    if (typeof node === 'string') {
      const room = Math.max(40, Math.min(budget - used, 400));
      used += Math.min(node.length, room) + 2;
      if (node.length > room) { cut = true; return node.slice(0, room) + '…'; }
      return node;
    }
    if (node === null || typeof node !== 'object') { used += String(node).length; return node; }
    if (Array.isArray(node)) {
      const out = [];
      for (let i = 0; i < node.length; i++) {
        if (used >= budget) { cut = true; out.push(`…${node.length - i} more items`); break; }
        used += 1;
        out.push(walk(node[i], depth + 1));
      }
      return out;
    }
    const out = {};
    const entries = Object.entries(node);
    for (let i = 0; i < entries.length; i++) {
      if (used >= budget) { cut = true; out['…'] = `${entries.length - i} more keys`; break; }
      used += entries[i][0].length + 4;
      out[entries[i][0]] = walk(entries[i][1], depth + 1);
    }
    return out;
  };
  const shrunk = walk(value, 0);
  return { value: shrunk, truncated: cut };
}

function narrowHint(parsed) {
  const optional = parsed.queryParts.filter(p => p.param).map(p => p.key);
  return optional.length
    ? `Ask for less by filling a narrowing parameter (${optional.join(', ')}) or a more specific value.`
    : 'Ask for less by using a more specific value for the parameters.';
}

function describeError(status, text, parsed, retryAfter) {
  const oneLine = htmlToText(text).replace(/[<>]/g, '').replace(/\s+/g, ' ').slice(0, 160);
  if (status === 429) return `Rate limited (429). ${retryAfter ? `Retry after ${retryAfter}. ` : ''}Wait before calling this tool again.`;
  if (status >= 500) return `The server failed (${status}). ${oneLine ? oneLine + ' ' : ''}Try again later; the request itself looks valid.`;
  if (status === 404) return `Not found (404). Check the value you passed.`;
  if (status === 401 || status === 403) return `The server refused the request (${status}). This tool sends no credentials; the API may need a key, which belongs in an MCP server.`;
  return `The server returned ${status}. ${oneLine}`.trim();
}

const parseRetryAfter = header => {
  if (!header) return undefined;
  const seconds = Number(header);
  if (Number.isFinite(seconds)) return Math.max(0, seconds);
  const at = Date.parse(header);
  return Number.isNaN(at) ? undefined : Math.max(0, Math.ceil((at - Date.now()) / 1000));
};

/**
 * A fetch-shaped function that sends the request through Android (OkHttp) using the runtime's local bridge. The WebView's
 * own fetch is subject to CORS; this is not. Redirects are not followed, and a 3xx surfaces as a redirect error.
 */
export function nativeFetcher(local) {
  return async (url, init = {}) => {
    const { timeoutMs, maxBytes } = init.native ?? {};
    const call = local({ tool: 'webhook', url: String(url), method: init.method, headers: init.headers,
      body: init.body ?? null, timeoutMs, maxBytes });
    const aborted = new Promise((_, reject) => {
      const stop = () => reject(init.signal.reason ?? new Error('The request was cancelled.'));
      if (init.signal?.aborted) stop(); else init.signal?.addEventListener('abort', stop, { once: true });
    });
    const reply = await Promise.race([call, aborted]);
    if (!reply?.ok) {
      const error = new Error(reply?.error ?? 'The request failed.');
      error.kind = reply?.kind;
      throw error;
    }
    if (reply.status >= 300 && reply.status < 400) {
      const error = new TypeError('The server sent a redirect, which is not followed.');
      error.kind = 'redirect';
      throw error;
    }
    const bytes = Uint8Array.from(atob(reply.bodyBase64 ?? ''), character => character.charCodeAt(0));
    const empty = [204, 205, 304].includes(reply.status);
    const headers = { 'content-type': reply.contentType ?? '', ...(reply.retryAfter && { 'retry-after': reply.retryAfter }) };
    return new Response(empty ? null : bytes, { status: reply.status, headers });
  };
}

const redactedMessage = (error) => String(error?.message ?? error).replace(/https?:\/\/\S+/g, '[url]').slice(0, 200);

/** Classifies a thrown fetch failure into one of the authoring-feedback categories with a next action. */
export function classifyFailure(error, timedOut) {
  if (error?.kind === 'blocked') return { kind: 'blocked', message: String(error.message).replace(/^Blocked:\s*/, '') };
  if (error?.kind === 'redirect') return { kind: 'redirect', message: 'The server redirected, and redirects are not followed. Use the final URL as the endpoint.' };
  if (error?.kind === 'dns') return { kind: 'dns', message: 'The host name did not resolve. Check the host in the URL.' };
  if (error?.kind === 'timeout') return { kind: 'timeout', message: 'The request timed out. Narrow the query or try again later.' };
  if (error?.kind === 'network') return { kind: 'network', message: String(error.message) };
  if (timedOut) return { kind: 'timeout', message: 'The request timed out. Narrow the query or try again later.' };
  const text = String(error?.message ?? error);
  if (/redirect/i.test(text)) return { kind: 'redirect', message: 'The server redirected, and redirects are off for custom tools. Use the final URL as the endpoint.' };
  if (/ENOTFOUND|getaddrinfo|dns|resolve/i.test(text)) return { kind: 'dns', message: 'The host name did not resolve. Check the host in the URL.' };
  if (/Failed to fetch|NetworkError|Load failed|cors/i.test(text)) {
    return { kind: 'cors', message: 'The request was blocked before a response arrived, which usually means the server sends no CORS headers. A longer timeout will not fix this; use an MCP server or adapter.' };
  }
  return { kind: 'network', message: `The request failed: ${redactedMessage(error)}` };
}

/**
 * Runs one webhook call and returns a normalized result. Never throws for HTTP or network failures: they come back as
 * { ok: false, status, message }. Bad arguments (a rejected value) come back the same way.
 */
export async function runWebhook(spec, args, signal, fetcher, hooks = {}) {
  const { parsed, method = 'POST', timeoutMs = DEFAULT_TIMEOUT_MS, budget = DEFAULT_BUDGET } = spec;
  const started = Date.now();
  const sleep = hooks.sleep ?? (ms => new Promise(resolve => setTimeout(resolve, ms)));
  let built;
  try { built = buildUrl(parsed, args); } catch (error) {
    return { ok: false, status: 0, message: error.message, elapsedMs: 0 };
  }
  const cap = Math.min(Math.max(timeoutMs, 1_000), MAX_TIMEOUT_MS);
  // Only fields the schema declares are sent, and not those already in the URL.
  const allowed = spec.allowedKeys ? new Set(spec.allowedKeys) : undefined;
  const sentKeys = Object.keys(args ?? {}).filter(key => (!allowed || allowed.has(key)) && !built.used.has(key));
  const body = method === 'POST' ? JSON.stringify(Object.fromEntries(sentKeys.map(key => [key, args[key]]))) : undefined;
  if (body !== undefined && body.length > MAX_REQUEST_BODY) {
    return { ok: false, status: 0, message: `The request body is larger than ${MAX_REQUEST_BODY / 1000} KB. Send less.`, elapsedMs: 0 };
  }
  const headers = { Accept: 'application/json, text/html;q=0.8, text/plain;q=0.5' };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const audit = fields => hooks.audit?.({ at: new Date(started).toISOString(), tool: spec.name, host: parsed.host,
    params: Object.keys(args ?? {}).filter(key => !allowed || allowed.has(key)), ...fields });
  let attempt = 0;
  for (;;) {
    const controller = new AbortController();
    let timedOut = false;
    const abort = () => controller.abort(signal?.reason);
    signal?.addEventListener('abort', abort, { once: true });
    if (signal?.aborted) abort();
    const timer = setTimeout(() => { timedOut = true; controller.abort(new Error('timeout')); }, cap);
    try {
      const response = await fetcher(new URL(built.url), { method, headers, body, credentials: 'omit', redirect: 'error',
        signal: controller.signal, native: { timeoutMs: cap, maxBytes: spec.saveFiles ? MAX_FILE_BYTES : MAX_BODY_BYTES } });
      const raw = await readCapped(response, spec.saveFiles ? MAX_FILE_BYTES : MAX_BODY_BYTES);
      const contentType = (response.headers?.get?.('content-type') ?? '').split(';')[0].trim().toLowerCase();
      const retryAfter = parseRetryAfter(response.headers?.get?.('retry-after'));
      const retryable = method === 'GET' && (response.status === 429 || response.status >= 500) && attempt < MAX_RETRIES;
      if (retryable) {
        attempt++;
        await Promise.race([sleep(Math.min(retryAfter != null ? retryAfter * 1000 : 500 * 2 ** attempt, 10_000)),
          new Promise((_, reject) => {
            if (signal?.aborted) reject(signal.reason);
            else signal?.addEventListener('abort', () => reject(signal.reason), { once: true });
          })]);
        continue;
      }
      const elapsedMs = Date.now() - started;
      audit({ status: response.status, bytes: raw.bytes, latencyMs: elapsedMs });
      const base = { status: response.status, contentType, url: built.redacted, elapsedMs };
      if (response.status >= 400) {
        return { ok: false, ...base, message: describeError(response.status, raw.text, parsed, retryAfter),
          ...(retryAfter != null && { retryAfter }) };
      }
      // With file output on, binary and oversize responses go to a workspace file instead of the reply.
      if (spec.saveFiles && ((contentType && !textual(contentType)) || raw.text.length > budget)) {
        return { ok: true, ...base, file: { data: raw.data, mimeType: contentType, clipped: raw.clipped,
          preview: textual(contentType) || !contentType ? raw.text.slice(0, 400) : undefined } };
      }
      if (contentType && !textual(contentType)) {
        return { ok: true, ...base, body: '', note: `A ${contentType} response of ${raw.bytes} bytes was not returned as text. ` +
          'Turn on "Save files" for this tool to keep it as a workspace file.' };
      }
      const shaped = shapeBody(raw, contentType, budget, parsed);
      return { ok: true, ...base, body: shaped.text, ...(shaped.note && { note: shaped.note }) };
    } catch (error) {
      if (signal?.aborted && !timedOut) throw signal.reason ?? error;
      const failure = classifyFailure(error, timedOut);
      audit({ status: 0, bytes: 0, latencyMs: Date.now() - started, failure: failure.kind });
      return { ok: false, status: 0, url: built.redacted, elapsedMs: Date.now() - started, failure: failure.kind,
        message: failure.message };
    } finally {
      clearTimeout(timer);
      signal?.removeEventListener('abort', abort);
    }
  }
}

async function readCapped(response, limit) {
  const reader = response.body?.getReader?.();
  const finish = (chunks, bytes, clipped) => {
    const data = new Uint8Array(bytes);
    let at = 0;
    for (const chunk of chunks) { data.set(chunk, at); at += chunk.length; }
    return { data, bytes, clipped, text: new TextDecoder().decode(data) };
  };
  if (!reader) {
    const buffer = typeof response.arrayBuffer === 'function' ? new Uint8Array(await response.arrayBuffer()) : new Uint8Array();
    return finish([buffer.subarray(0, limit)], Math.min(buffer.length, limit), buffer.length > limit);
  }
  const chunks = [];
  let bytes = 0;
  try {
    for (;;) {
      const part = await reader.read();
      if (part.done) return finish(chunks, bytes, false);
      const room = limit - bytes;
      const chunk = part.value.subarray(0, Math.max(room, 0));
      chunks.push(chunk);
      bytes += chunk.length;
      if (part.value.length > room) return finish(chunks, bytes, true);
    }
  } finally {
    await reader.cancel().catch(() => {});
  }
}

function shapeBody(raw, contentType, budget, parsed) {
  const notes = [];
  if (raw.clipped) notes.push(`The response exceeded ${MAX_BODY_BYTES / 1_000_000} MB and was cut.`);
  let text = raw.text;
  const looksJson = contentType.includes('json') || /^\s*[[{]/.test(text);
  if (looksJson) {
    try {
      const { value, truncated } = truncateJson(JSON.parse(text), budget);
      text = JSON.stringify(value);
      if (truncated) notes.push(`JSON was shortened to about ${budget} characters.`);
      return { text, note: finishNote(notes, parsed) };
    } catch { /* fall through to plain text */ }
  }
  if (contentType.includes('html') || /^\s*<(!doctype|html)/i.test(text)) text = htmlToText(text);
  if (text.length > budget) {
    text = text.slice(0, budget);
    notes.push(`Text was cut at ${budget} characters.`);
  }
  return { text, note: finishNote(notes, parsed) };
}

function finishNote(notes, parsed) {
  return notes.length ? `${notes.join(' ')} ${narrowHint(parsed)}` : undefined;
}
