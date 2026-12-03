// A small markdown renderer for text the player does not control (model output, agent messages, artifacts).
//
//   tokenize(text)           -> token tree (plain data)
//   render(tokens, doc, o)   -> DocumentFragment, built with createElement/createTextNode/textContent only
//
// Safety, by construction rather than by filtering:
//  - Raw HTML is not a thing here. "<script>" is just characters; there is no html token, and render never parses markup.
//  - Only http, https and mailto links become links. Anything else (javascript:, data:, relative, obfuscated) stays as the
//    text the model wrote. Images are never fetched or drawn; they stay visible as their source text.
//  - render re-checks every href itself, so a hand-made token cannot smuggle one in.
//  - Hostile input (deep nesting, endless unmatched markers) is bounded: nesting is capped and inline scanning has a budget.
//
// Tokens. Blocks: paragraph{children}, heading{level,children}, code{lang,info,text}, blockquote{children},
//   list{ordered,start,tight,items:[{checked:true|false|null,children}]}, hr, table{align,header,rows}  (cells are inline arrays).
// Inline: text{text}, code{text}, strong|em|del{children}, link{href,children}, br.
// (A block `code` has a `lang`; an inline one does not. They never share a position.)

const MAX_BLOCK_DEPTH = 16;
const MAX_INLINE_DEPTH = 8;
const MAX_RENDER_DEPTH = 64;

const SAFE_HREF = /^(?:https?:\/\/|mailto:)[^\s\u0000-\u001f\u007f-\u009f]+$/i;
/** The only hrefs that may become links. */
export function safeHref(href) {
  return typeof href === 'string' && href.length <= 4000 && SAFE_HREF.test(href);
}

// ---- blocks ---------------------------------------------------------------------------------------------------------------

const FENCE = /^( {0,3})(`{3,}[^`]*|~{3,}.*)$/;
const ATX = /^ {0,3}(#{1,6})(?:[ \t]+(.*))?$/;
const HR = /^ {0,3}([-*_])(?:[ \t]*\1){2,}[ \t]*$/;
const QUOTE = /^ {0,3}>/;
const LIST = /^( {0,3})([-+*]|(\d{1,9})([.)]))( +|$)(.*)$/;
const DELIM_ROW = /^[ \t|:-]+$/;
const DELIM_CELL = /^:?-+:?$/;

const blank = l => !/\S/.test(l);
const indentOf = l => { let k = 0; while (l.charCodeAt(k) === 32) k++; return k; };

function normalize(text) {
  const s = typeof text === 'string' ? text : typeof text === 'number' || typeof text === 'boolean' ? String(text) : '';
  return s.replace(/\r\n?/g, '\n').replace(/\u0000/g, '�');
}

/** Leading tabs become spaces (tab stops of 4), so indentation can be counted. */
function expandTabs(line) {
  if (!line.includes('\t')) return line;
  let col = 0, k = 0;
  for (; k < line.length; k++) {
    const c = line[k];
    if (c === ' ') col++;
    else if (c === '\t') col += 4 - (col % 4);
    else break;
  }
  return ' '.repeat(col) + line.slice(k);
}

/** Could this line start a new block in the middle of a paragraph? */
function interrupts(l) {
  if (indentOf(l) >= 4) return false;
  if (FENCE.test(l) || ATX.test(l) || HR.test(l) || QUOTE.test(l)) return true;
  const m = LIST.exec(l);
  return !!m && m[6].trim() !== '' && (m[3] === undefined || Number(m[3]) === 1);
}

function splitRow(line) {
  let s = line.trim();
  if (s.startsWith('|')) s = s.slice(1);
  const cells = [];
  let cur = '', k = 0, endedOnPipe = false;
  while (k < s.length) {
    const c = s[k];
    endedOnPipe = false;
    if (c === '\\' && k + 1 < s.length) { cur += s[k + 1] === '|' ? '|' : c + s[k + 1]; k += 2; continue; }
    if (c === '|') { cells.push(cur.trim()); cur = ''; endedOnPipe = true; k++; continue; }
    cur += c; k++;
  }
  if (!endedOnPipe || cur.trim() !== '') cells.push(cur.trim());
  return cells;
}

/** A table starts here if this line is a header row and the next is a delimiter row with as many cells. */
function tableAt(lines, i) {
  if (i + 1 >= lines.length || !lines[i].includes('|') || !DELIM_ROW.test(lines[i + 1]) || !lines[i + 1].includes('-')) return null;
  const head = splitRow(lines[i]), delim = splitRow(lines[i + 1]);
  if (!head.length || head.length !== delim.length || !delim.every(c => DELIM_CELL.test(c))) return null;
  return { head, align: delim.map(c => (c.startsWith(':') ? (c.endsWith(':') ? 'center' : 'left') : c.endsWith(':') ? 'right' : null)) };
}

function parseTable(lines, i, ctx) {
  const t = tableAt(lines, i);
  const raw = [];
  let j = i + 2;
  while (j < lines.length && !blank(lines[j]) && lines[j].includes('|') && !interrupts(lines[j])) { raw.push(splitRow(lines[j])); j++; }
  // A row wider than the header widens the table (with empty header cells) rather than silently losing its extra cells.
  const width = raw.reduce((w, r) => Math.max(w, r.length), t.head.length);
  const pad = cells => { const c = cells.slice(); while (c.length < width) c.push(''); return c.map(x => parseInline(x, 0, false, ctx)); };
  const align = t.align.slice();
  while (align.length < width) align.push(null);
  return { token: { type: 'table', align, header: pad(t.head), rows: raw.map(pad) }, next: j };
}

function parseList(lines, i, depth, ctx) {
  const first = LIST.exec(lines[i]);
  const ordered = first[3] !== undefined;
  const sameList = m => (m[3] !== undefined) === ordered && (ordered ? m[4] === first[4] : m[2] === first[2]);
  const items = [];
  let tight = true;
  const n = lines.length;
  for (;;) {
    const m = LIST.exec(lines[i]);
    const markerIndent = m[1].length;
    const spaces = m[5].length, rest = m[6];
    const gap = rest === '' ? 1 : spaces > 4 ? 1 : spaces;
    const contentIndent = markerIndent + m[2].length + gap;
    const itemLines = [m[5].slice(gap) + rest];
    i++;
    while (i < n) {
      const l = lines[i];
      if (blank(l)) {
        let j = i;
        while (j < n && blank(lines[j])) j++;
        const nested = j < n && (indentOf(lines[j]) >= contentIndent || (LIST.test(lines[j]) && indentOf(lines[j]) > markerIndent));
        if (!nested) break;
        for (; i < j; i++) itemLines.push('');
        continue;
      }
      const ind = indentOf(l);
      if (ind >= contentIndent) { itemLines.push(l.slice(contentIndent)); i++; continue; }
      const li = LIST.exec(l);
      if (li && !HR.test(l)) {
        if (ind > markerIndent) { itemLines.push(l.slice(Math.min(ind, contentIndent))); i++; continue; }   // nested, though indented less than the text
        break;                                                                                             // a sibling item, or another list
      }
      if (!blank(itemLines[itemLines.length - 1]) && !interrupts(l)) { itemLines.push(l.trim()); i++; continue; }  // lazy continuation
      break;
    }
    let checked = null;
    const task = /^\[([ xX])\][ \t]+/.exec(itemLines[0]);
    if (task) { checked = task[1] !== ' '; itemLines[0] = itemLines[0].slice(task[0].length); }
    while (itemLines.length && blank(itemLines[itemLines.length - 1])) itemLines.pop();
    if (itemLines.some((l, k) => blank(l) && k < itemLines.length - 1)) tight = false;
    items.push({ checked, children: parseBlocks(itemLines, depth + 1, ctx) });

    let j = i;
    while (j < n && blank(lines[j])) j++;
    const next = j < n && !HR.test(lines[j]) ? LIST.exec(lines[j]) : null;
    if (next && sameList(next)) { if (j > i) tight = false; i = j; continue; }
    break;
  }
  return { token: { type: 'list', ordered, start: ordered ? Number(first[3]) : 1, tight, items }, next: i };
}

function parseBlocks(lines, depth, ctx) {
  const out = [];
  const n = lines.length;
  let i = 0;
  while (i < n) {
    const line = lines[i];
    if (blank(line)) { i++; continue; }

    if (depth >= MAX_BLOCK_DEPTH) {              // nested too deep to be anything but an attack: keep the rest as plain text
      const rest = [];
      for (; i < n && !blank(lines[i]); i++) rest.push(lines[i].trim());
      out.push({ type: 'paragraph', children: parseInline(rest.join('\n'), 0, false, ctx) });
      continue;
    }

    let m;
    if ((m = FENCE.exec(line))) {
      const indent = m[1].length, mark = m[2][0];
      const open = /^[`~]+/.exec(m[2])[0].length;
      const info = m[2].slice(open).trim();
      const lang = info.split(/\s+/)[0].slice(0, 40);
      const isClose = l => { const c = /^ {0,3}(`+|~+)[ \t]*$/.exec(l); return c !== null && c[1][0] === mark && c[1].length >= open; };
      const body = [];
      i++;
      while (i < n && !isClose(lines[i])) {
        const l = lines[i];
        body.push(l.slice(Math.min(indent, indentOf(l))));
        i++;
      }
      i++;                                      // the closing fence; an unclosed fence runs to the end of the text
      out.push({ type: 'code', lang, info: info.slice(0, 200), text: body.join('\n') });
      continue;
    }
    if ((m = ATX.exec(line))) {
      const text = (m[2] ?? '').replace(/(^|[ \t]+)#+[ \t]*$/, '').trim();
      out.push({ type: 'heading', level: m[1].length, children: parseInline(text, 0, false, ctx) });
      i++;
      continue;
    }
    if (HR.test(line)) { out.push({ type: 'hr' }); i++; continue; }
    if (QUOTE.test(line)) {
      const inner = [];
      while (i < n && QUOTE.test(lines[i])) { inner.push(lines[i].replace(/^ {0,3}> ?/, '')); i++; }
      out.push({ type: 'blockquote', children: parseBlocks(inner, depth + 1, ctx) });
      continue;
    }
    if (LIST.test(line)) {
      const r = parseList(lines, i, depth, ctx);
      out.push(r.token);
      i = r.next;
      continue;
    }
    if (tableAt(lines, i)) {
      const r = parseTable(lines, i, ctx);
      out.push(r.token);
      i = r.next;
      continue;
    }
    if (indentOf(line) >= 4) {                  // indented code
      const body = [];
      while (i < n && (blank(lines[i]) || indentOf(lines[i]) >= 4)) { body.push(lines[i].slice(Math.min(4, indentOf(lines[i])))); i++; }
      while (body.length && blank(body[body.length - 1])) body.pop();
      out.push({ type: 'code', lang: '', text: body.join('\n') });
      continue;
    }

    const para = [line.trim()];
    i++;
    while (i < n && !blank(lines[i]) && !interrupts(lines[i]) && !tableAt(lines, i)) { para.push(lines[i].trim()); i++; }
    out.push({ type: 'paragraph', children: parseInline(para.join('\n'), 0, false, ctx) });
  }
  return out;
}

/** Markdown text to a token tree. Never throws; anything that is not text gives []. */
export function tokenize(text) {
  const src = normalize(text);
  if (src === '') return [];
  const lines = src.split('\n').map(expandTabs);
  return parseBlocks(lines, 0, { budget: 100000 + 20 * src.length });
}

// ---- inline ---------------------------------------------------------------------------------------------------------------

const NEXT = /[\\`*_~\[!<\n]|https?:\/\//gi;
const BARE_URL = /https?:\/\/[^\s<>\u0000-\u001f\u007f-\u009f]{1,2000}/iy;   // the same characters safeHref allows
const AUTOLINK = /<((?:https?:\/\/|mailto:)[^\s<>]{1,2000})>/iy;
const PUNCT = /[!-/:-@[-`{-~]/;
const isSpace = c => c === undefined || /\s/.test(c);
const isAlnum = c => c !== undefined && /[\p{L}\p{N}]/u.test(c);

/** `[label](dest "title")` starting at the '['. Returns where it ends, or null if this is not that construct. */
function parseLink(text, i, ctx, lastClose) {
  if (i > lastClose || ctx.budget <= 0) return null;
  const n = text.length;
  const limit = Math.min(n, i + 1000);
  let depth = 1, j = i + 1;
  for (; j < limit; j++) {
    const c = text[j];
    if (c === '\\') j++;
    else if (c === '[') depth++;
    else if (c === ']' && --depth === 0) break;
  }
  ctx.budget -= j - i;
  if (j >= limit || text[j] !== ']' || text[j + 1] !== '(') return null;
  let p = j + 2;
  while (p < n && /\s/.test(text[p])) p++;
  let dest;
  if (text[p] === '<') {
    // Look for the closing '>' only inside a window: scanning the whole rest of the text for every '[a](<' is quadratic.
    const stop = Math.min(n, p + 2001);
    let close = -1;
    for (let q = p + 1; q < stop; q++) {
      const c = text[q];
      if (c === '>') { close = q; break; }
      if (c === '\n' || c === '<') break;
    }
    if (close < 0) return null;
    dest = text.slice(p + 1, close);
    p = close + 1;
  } else {
    const start = p;
    let parens = 0;
    for (; p < n && p - start < 2000; p++) {
      const c = text[p];
      if (c === '\\') { p++; continue; }
      if (/[\s\u0000-\u001f]/.test(c)) break;
      if (c === '(') parens++;
      else if (c === ')') { if (parens === 0) break; parens--; }
    }
    dest = text.slice(start, p);
  }
  while (p < n && /\s/.test(text[p])) p++;
  if (text[p] === '"' || text[p] === "'" || text[p] === '(') {            // an optional title, dropped
    const close = text[p] === '(' ? ')' : text[p];
    let q = p + 1;
    for (; q < n && q - p < 1000 && text[q] !== close; q++) if (text[q] === '\\') q++;
    if (text[q] !== close) return null;
    p = q + 1;
    while (p < n && /\s/.test(text[p])) p++;
  }
  if (text[p] !== ')') return null;
  return { end: p + 1, label: text.slice(i + 1, j), dest: dest.replace(/\\([!-/:-@[-`{-~])/g, '$1') };
}

function parseInline(text, depth, inLink, ctx) {
  const out = [];
  const n = text.length;
  let buf = '';
  const flush = () => { if (buf !== '') { out.push({ type: 'text', text: buf }); buf = ''; } };

  // Backtick runs, for matching code spans in constant time per lookup.
  const byLen = new Map();
  if (text.includes('`')) for (const r of text.matchAll(/`+/g)) { const a = byLen.get(r[0].length); if (a) a.push(r.index); else byLen.set(r[0].length, [r.index]); }
  const closeFor = (pos, len) => {
    const a = byLen.get(len);
    if (!a) return -1;
    let lo = 0, hi = a.length;
    while (lo < hi) { const mid = (lo + hi) >> 1; if (a[mid] > pos) hi = mid; else lo = mid + 1; }
    return lo < a.length ? a[lo] : -1;
  };
  const lastClose = text.lastIndexOf(']');
  const failedFrom = new Map();                 // delimiter -> a start position from which no closer exists, so none exists later either

  const findCloser = (ch, len, start) => {
    const key = ch + len;
    if (failedFrom.has(key) && start >= failedFrom.get(key)) return -1;
    let j = start;
    while (j < n) {
      const c = text[j];
      if (c === '\\') { j += 2; continue; }
      if (c === '`') {
        let L = 1; while (text[j + L] === '`') L++;
        const close = closeFor(j, L);
        j = close >= 0 ? close + L : j + L;
        continue;
      }
      if (c === ch) {
        let r = 1; while (text[j + r] === ch) r++;
        if (r === len && j > start && !isSpace(text[j - 1]) && (ch !== '_' || !isAlnum(text[j + r]))) { ctx.budget -= j - start; return j; }
        j += r;
        continue;
      }
      j++;
    }
    ctx.budget -= n - start;
    failedFrom.set(key, Math.min(start, failedFrom.get(key) ?? start));
    return -1;
  };

  let i = 0;
  while (i < n) {
    NEXT.lastIndex = i;
    const m = NEXT.exec(text);
    if (!m) { buf += text.slice(i); break; }
    buf += text.slice(i, m.index);
    i = m.index;
    const ch = text[i];

    if (ch === '\\') {
      const next = text[i + 1];
      if (next === '\n') { flush(); out.push({ type: 'br' }); i += 2; }
      else if (next !== undefined && PUNCT.test(next)) { buf += next; i += 2; }
      else { buf += ch; i++; }
    } else if (ch === '\n') {
      flush(); out.push({ type: 'br' }); i++;
    } else if (ch === '`') {
      let L = 1; while (text[i + L] === '`') L++;
      const close = closeFor(i, L);
      if (close < 0) { buf += '`'.repeat(L); i += L; continue; }
      let code = text.slice(i + L, close).replace(/\n/g, ' ');
      if (code.length > 2 && code.startsWith(' ') && code.endsWith(' ') && /\S/.test(code)) code = code.slice(1, -1);
      flush(); out.push({ type: 'code', text: code });
      i = close + L;
    } else if (ch === '*' || ch === '_' || ch === '~') {
      let r = 1; while (text[i + r] === ch) r++;
      const len = ch === '~' ? (r === 2 ? 2 : 0) : Math.min(r, 3);
      if (len === 0) { buf += ch.repeat(r); i += r; continue; }                    // a lone ~ is just a character
      if (r > len) { buf += ch.repeat(r - len); i += r - len; }                    // surplus markers are literal
      const prev = text[i - 1], next = text[i + len];
      const canOpen = depth < MAX_INLINE_DEPTH && ctx.budget > 0 && !isSpace(next) && (ch !== '_' || !isAlnum(prev));
      const close = canOpen ? findCloser(ch, len, i + len) : -1;
      if (close < 0) { buf += ch.repeat(len); i += len; continue; }
      const children = parseInline(text.slice(i + len, close), depth + 1, inLink, ctx);
      flush();
      const type = ch === '~' ? 'del' : len === 1 ? 'em' : len === 2 ? 'strong' : null;
      out.push(type ? { type, children } : { type: 'strong', children: [{ type: 'em', children }] });
      i = close + len;
    } else if (ch === '!' || ch === '[') {
      const at = ch === '!' ? (text[i + 1] === '[' ? i + 1 : -1) : i;
      const link = at >= 0 && !(inLink && ch === '[') ? parseLink(text, at, ctx, lastClose) : null;
      if (!link) { buf += ch; i++; continue; }
      if (ch === '[' && safeHref(link.dest)) {
        flush();
        out.push({ type: 'link', href: link.dest, children: parseInline(link.label, depth + 1, true, ctx) });
      } else {
        buf += text.slice(i, link.end);        // an image, or a link that is not allowed: the text as the model wrote it
      }
      i = link.end;
    } else if (ch === '<') {
      AUTOLINK.lastIndex = i;
      const a = inLink ? null : AUTOLINK.exec(text);
      if (a && safeHref(a[1])) { flush(); out.push({ type: 'link', href: a[1], children: [{ type: 'text', text: a[1] }] }); i += a[0].length; }
      else { buf += ch; i++; }
    } else {                                   // "http://" or "https://"
      if (inLink || isAlnum(text[i - 1])) { buf += text[i]; i++; continue; }
      BARE_URL.lastIndex = i;
      const u = BARE_URL.exec(text);
      let url = u ? u[0] : '';
      // Trim trailing punctuation, and a ) or ] with no opener inside the URL. The bracket counts move as the end moves
      // back, so trimming a long run of them is linear (re-counting per character was quadratic).
      let end = url.length, opens = 0, closes = 0, sqOpens = 0, sqCloses = 0;
      for (let j = 0; j < end; j++) {
        const c = url[j];
        if (c === '(') opens++; else if (c === ')') closes++; else if (c === '[') sqOpens++; else if (c === ']') sqCloses++;
      }
      for (; end > 0; end--) {
        const last = url[end - 1];
        if (/[.,;:!?'"*_~]/.test(last)) continue;
        if (last === ')' && opens < closes) { closes--; continue; }
        if (last === ']' && sqOpens < sqCloses) { sqCloses--; continue; }
        break;
      }
      url = url.slice(0, end);
      if (url && safeHref(url)) { flush(); out.push({ type: 'link', href: url, children: [{ type: 'text', text: url }] }); i += url.length; }
      else { buf += text[i]; i++; }
    }
  }
  flush();
  return out;
}

// ---- render ---------------------------------------------------------------------------------------------------------------

const el = (doc, tag, cls) => {
  const e = doc.createElement(tag);
  if (cls) e.setAttribute('class', cls);
  return e;
};

function defaultCopy(doc) {
  const nav = (doc.defaultView && doc.defaultView.navigator) || globalThis.navigator;
  if (nav && nav.clipboard && typeof nav.clipboard.writeText === 'function') return text => nav.clipboard.writeText(text);
  return async text => {                         // no async clipboard here: the old way, through a hidden field
    const field = doc.createElement('textarea');
    field.value = text;
    field.setAttribute('readonly', '');
    field.setAttribute('style', 'position:fixed;opacity:0;pointer-events:none');
    doc.body.appendChild(field);
    field.select();
    let ok = false;
    try { ok = doc.execCommand('copy'); } finally { doc.body.removeChild(field); }
    if (!ok) throw new Error('copy not available');
  };
}

function codeBlock(doc, t, opts) {
  const text = typeof t.text === 'string' ? t.text : '';
  const wrap = el(doc, 'div', 'md-code');
  const head = el(doc, 'div', 'md-code-head');
  const lang = el(doc, 'span', 'md-code-lang');
  lang.textContent = typeof t.info === 'string' && t.info !== '' ? t.info : typeof t.lang === 'string' ? t.lang : '';
  const btn = el(doc, 'button', 'md-copy');
  btn.setAttribute('type', 'button');
  btn.setAttribute('aria-label', 'Copy code');
  btn.textContent = 'Copy';
  const copy = opts && typeof opts.copy === 'function' ? opts.copy : defaultCopy(doc);
  let timer = null;
  btn.addEventListener('click', async () => {
    let label;
    try { await copy(text); label = 'Copied'; } catch { label = 'Copy failed'; }   // "Copied" only if it really was
    btn.textContent = label;
    const clock = (doc.defaultView && doc.defaultView.setTimeout) ? doc.defaultView : globalThis;
    if (timer !== null) clock.clearTimeout(timer);
    timer = clock.setTimeout(() => { btn.textContent = 'Copy'; timer = null; }, 1800);
    if (timer && typeof timer.unref === 'function') timer.unref();
  });
  head.appendChild(lang);
  head.appendChild(btn);
  const pre = el(doc, 'pre');
  const code = el(doc, 'code');
  code.textContent = text;
  pre.appendChild(code);
  wrap.appendChild(head);
  wrap.appendChild(pre);
  return wrap;
}

function inlines(doc, parent, tokens, depth) {
  if (!Array.isArray(tokens) || depth > MAX_RENDER_DEPTH) return;
  for (const t of tokens) {
    if (!t || typeof t !== 'object') continue;
    switch (t.type) {
      case 'text': parent.appendChild(doc.createTextNode(typeof t.text === 'string' ? t.text : '')); break;
      case 'br': parent.appendChild(doc.createElement('br')); break;
      case 'code': { const c = doc.createElement('code'); c.textContent = typeof t.text === 'string' ? t.text : ''; parent.appendChild(c); break; }
      case 'strong': case 'em': case 'del': { const e = doc.createElement(t.type); inlines(doc, e, t.children, depth + 1); parent.appendChild(e); break; }
      case 'link':
        if (safeHref(t.href)) {
          const a = doc.createElement('a');
          a.setAttribute('href', t.href);
          a.setAttribute('rel', 'noopener noreferrer nofollow');
          a.setAttribute('target', '_blank');
          inlines(doc, a, t.children, depth + 1);
          parent.appendChild(a);
        } else {
          inlines(doc, parent, t.children, depth + 1);             // not a link any more: its label, as text
        }
        break;
      default: break;                                               // unknown inline types are dropped, never turned into markup
    }
  }
}

function block(doc, parent, t, opts, depth) {
  if (!t || typeof t !== 'object' || depth > MAX_RENDER_DEPTH) return;
  switch (t.type) {
    case 'paragraph': { const p = doc.createElement('p'); inlines(doc, p, t.children, 0); parent.appendChild(p); break; }
    case 'heading': {
      const level = Number.isInteger(t.level) ? Math.min(6, Math.max(1, t.level)) : 1;
      const h = doc.createElement('h' + level);
      inlines(doc, h, t.children, 0);
      parent.appendChild(h);
      break;
    }
    case 'code': parent.appendChild(codeBlock(doc, t, opts)); break;
    case 'hr': parent.appendChild(doc.createElement('hr')); break;
    case 'blockquote': {
      const q = doc.createElement('blockquote');
      for (const c of Array.isArray(t.children) ? t.children : []) block(doc, q, c, opts, depth + 1);
      parent.appendChild(q);
      break;
    }
    case 'list': {
      const list = doc.createElement(t.ordered ? 'ol' : 'ul');
      if (t.ordered && Number.isInteger(t.start) && t.start !== 1) list.setAttribute('start', String(t.start));
      if (t.tight) list.setAttribute('class', 'md-tight');
      for (const item of Array.isArray(t.items) ? t.items : []) {
        if (!item || typeof item !== 'object') continue;
        const li = doc.createElement('li');
        if (item.checked === true || item.checked === false) {
          const box = doc.createElement('input');
          box.setAttribute('type', 'checkbox');
          box.setAttribute('disabled', '');
          if (item.checked) box.setAttribute('checked', '');
          li.appendChild(box);
        }
        for (const c of Array.isArray(item.children) ? item.children : []) block(doc, li, c, opts, depth + 1);
        list.appendChild(li);
      }
      parent.appendChild(list);
      break;
    }
    case 'table': {
      const wrap = el(doc, 'div', 'md-table');
      const table = doc.createElement('table');
      const align = Array.isArray(t.align) ? t.align : [];
      const row = (cells, tag, into) => {
        const tr = doc.createElement('tr');
        (Array.isArray(cells) ? cells : []).forEach((cell, k) => {
          const c = doc.createElement(tag);
          if (['left', 'center', 'right'].includes(align[k])) c.setAttribute('class', 'md-align-' + align[k]);
          inlines(doc, c, cell, 0);
          tr.appendChild(c);
        });
        into.appendChild(tr);
      };
      const thead = doc.createElement('thead'), tbody = doc.createElement('tbody');
      row(t.header, 'th', thead);
      for (const r of Array.isArray(t.rows) ? t.rows : []) row(r, 'td', tbody);
      table.appendChild(thead);
      table.appendChild(tbody);
      wrap.appendChild(table);
      parent.appendChild(wrap);
      break;
    }
    default: break;                                                 // unknown block types (an "html" token, say) are dropped
  }
}

/**
 * Tokens to a DocumentFragment. Uses createElement, createTextNode, setAttribute and textContent only: no innerHTML, no
 * parsing of strings into markup. opts.copy(text) -> Promise overrides how the code-block copy button writes to the clipboard.
 */
export function render(tokens, doc, opts) {
  const d = doc || globalThis.document;
  const frag = d.createDocumentFragment();
  if (!Array.isArray(tokens)) return frag;
  for (const t of tokens) block(d, frag, t, opts, 0);
  return frag;
}
