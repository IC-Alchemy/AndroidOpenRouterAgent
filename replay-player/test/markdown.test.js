import { test } from 'node:test';
import assert from 'node:assert/strict';
import { tokenize, render } from '../src/markdown.js';

// ---- helpers --------------------------------------------------------------------------------------------------------

/** Every token in the tree, depth first. */
function walk(tokens, visit) {
  for (const t of tokens || []) {
    visit(t);
    walk(t.children, visit);
    if (t.items) for (const item of t.items) walk(item.children, visit);
    if (t.header) for (const cell of t.header) walk(cell, visit);
    if (t.rows) for (const row of t.rows) for (const cell of row) walk(cell, visit);
  }
}
const all = tokens => { const out = []; walk(tokens, t => out.push(t)); return out; };
const types = tokens => new Set(all(tokens).map(t => t.type));
const plain = tokens => all(tokens).filter(t => t.type === 'text' || t.type === 'code').map(t => t.text).join('');

/** A DOM with only what a renderer should need. Anything that could parse HTML throws. */
function fakeDoc() {
  const forbidden = name => ({ get() { throw new Error(name + ' read'); }, set() { throw new Error(name + ' written'); } });
  class Node {
    constructor(nodeName) { this.nodeName = nodeName; this.childNodes = []; this.attrs = {}; this.listeners = {}; this._text = null; }
    appendChild(c) { this.childNodes.push(c); return c; }
    removeChild(c) { this.childNodes = this.childNodes.filter(x => x !== c); return c; }
    select() { this.selected = true; }
    setAttribute(k, v) { this.attrs[k] = String(v); }
    getAttribute(k) { return k in this.attrs ? this.attrs[k] : null; }
    addEventListener(k, f) { (this.listeners[k] ||= []).push(f); }
    set textContent(v) { this._text = String(v); this.childNodes = []; }
    get textContent() { return this._text ?? this.childNodes.map(c => c.textContent).join(''); }
  }
  for (const name of ['innerHTML', 'outerHTML', 'insertAdjacentHTML', 'srcdoc']) Object.defineProperty(Node.prototype, name, forbidden(name));
  class Text extends Node { constructor(s) { super('#text'); this._text = String(s); } }
  class Fragment extends Node { constructor() { super('#fragment'); } }
  const created = [];
  const doc = {
    created,
    copyResult: true, copied: [],
    createElement(tag) { created.push(tag); return new Node(String(tag).toUpperCase()); },
    createTextNode(s) { return new Text(s); },
    createDocumentFragment() { return new Fragment(); },
    execCommand(cmd) { if (cmd === 'copy') { doc.copied.push(doc.body.childNodes.map(c => c.value)); return doc.copyResult; } return false; },
  };
  doc.body = new Node('BODY');
  return doc;
}
const elements = (node, out = []) => { for (const c of node.childNodes) { if (c.nodeName !== '#text') { out.push(c); elements(c, out); } } return out; };
const byTag = (node, tag) => elements(node).filter(e => e.nodeName === tag.toUpperCase());

// ---- the brief's tests ----------------------------------------------------------------------------------------------

test('markdown keeps html as text', () => {
  const src = '<script>x</script> <img onerror=a> [a](javascript:b)';
  const tokens = tokenize(src);
  assert.ok(!types(tokens).has('html'), 'no html token');
  assert.ok(!all(tokens).some(t => t.type === 'link'), 'the javascript: link is not a link');
  const text = plain(tokens);
  assert.ok(text.includes('<script>x</script>'), 'script tag kept as visible text');
  assert.ok(text.includes('<img onerror=a>'));
  assert.ok(text.includes('[a](javascript:b)'), 'the downgraded link stays readable, as written');
  // and nothing of it survives as an element when rendered
  const doc = fakeDoc();
  const frag = render(tokens, doc);
  assert.deepEqual(doc.created.filter(t => !['p'].includes(t)), []);
  assert.ok(frag.textContent.includes('<script>x</script>'));
});

test('code fences become code tokens', () => {
  const tokens = tokenize('before\n\n```cpp\nint main() {\n  return 0; // <b>not bold</b> **nor this**\n}\n```\n\nafter');
  assert.deepEqual(tokens.map(t => t.type), ['paragraph', 'code', 'paragraph']);
  assert.equal(tokens[1].lang, 'cpp');
  assert.equal(tokens[1].text, 'int main() {\n  return 0; // <b>not bold</b> **nor this**\n}');
  const tilde = tokenize('~~~\nplain\n~~~');
  assert.deepEqual([tilde[0].type, tilde[0].lang, tilde[0].text], ['code', '', 'plain']);
});

// ---- code ---------------------------------------------------------------------------------------------------------

test('an unclosed fence (streamed or cut-off text) runs to the end rather than swallowing nothing', () => {
  const [c] = tokenize('```js\nconst x = 1;\nconst y = 2;');
  assert.deepEqual([c.type, c.lang, c.text], ['code', 'js', 'const x = 1;\nconst y = 2;']);
});

test('a longer fence can contain a shorter one', () => {
  const [c] = tokenize('````md\n```\ninner\n```\n````');
  assert.equal(c.text, '```\ninner\n```');
});

test('inline code keeps its contents literal', () => {
  const [p] = tokenize('use `a < b && **c**` here');
  const code = p.children.find(t => t.type === 'code');
  assert.equal(code.text, 'a < b && **c**');
  assert.ok(!p.children.some(t => t.type === 'strong'));
});

test('indented code after a blank line', () => {
  const tokens = tokenize('text\n\n    code line 1\n    code line 2\n\nmore');
  assert.deepEqual(tokens.map(t => t.type), ['paragraph', 'code', 'paragraph']);
  assert.equal(tokens[1].text, 'code line 1\ncode line 2');
});

// ---- links ----------------------------------------------------------------------------------------------------------

test('links: only http, https and mailto become links', () => {
  const ok = (md) => all(tokenize(md)).find(t => t.type === 'link');
  assert.equal(ok('[x](https://example.com/a?b=1#c)').href, 'https://example.com/a?b=1#c');
  assert.equal(ok('[x](http://example.com)').href, 'http://example.com');
  assert.equal(ok('[mail](mailto:me@example.com)').href, 'mailto:me@example.com');
  assert.equal(ok('[x](HTTPS://EXAMPLE.COM)').href, 'HTTPS://EXAMPLE.COM');
  for (const bad of [
    '[x](javascript:alert(1))', '[x](JaVaScRiPt:alert(1))', '[x]( javascript:alert(1))', '[x](java\tscript:alert(1))',
    '[x](&#106;avascript:alert(1))', '[x](data:text/html,<script>alert(1)</script>)', '[x](vbscript:msgbox)',
    '[x](file:///etc/passwd)', '[x](/relative/path)', '[x](#frag)', '[x](//evil.example/x)', '[x](ftp://example.com)',
    '[x](content://com.example/secret)', '[x]()', '[x](<javascript:alert(1)>)',
  ]) {
    assert.equal(ok(bad), undefined, 'must not be a link: ' + bad);
  }
});

test('link text keeps inline formatting; labels and urls with parentheses and titles parse', () => {
  const link = all(tokenize('see [**the** `docs`](https://example.com/a_(b) "A title")')).find(t => t.type === 'link');
  assert.equal(link.href, 'https://example.com/a_(b)');
  assert.deepEqual(link.children.map(t => t.type), ['strong', 'text', 'code']);
});

test('bare urls and <autolinks> become links, trailing punctuation stays outside', () => {
  const links = md => all(tokenize(md)).filter(t => t.type === 'link').map(t => t.href);
  assert.deepEqual(links('go to https://example.com/a. Then (https://example.org/x).'), ['https://example.com/a', 'https://example.org/x']);
  assert.deepEqual(links('<https://example.com/z>'), ['https://example.com/z']);
  assert.deepEqual(links('<javascript:alert(1)> and javascript:alert(1)'), []);
});

test('images are never fetched or rendered; they stay visible as the text the model wrote', () => {
  const tokens = tokenize('![alt text](https://example.com/p.png)');
  assert.ok(!types(tokens).has('image'));
  assert.ok(!types(tokens).has('link'));
  assert.ok(plain(tokens).includes('![alt text](https://example.com/p.png)'));
});

// ---- blocks ---------------------------------------------------------------------------------------------------------

test('headings, rules, paragraphs and soft line breaks', () => {
  const tokens = tokenize('# One\n\n### Three ###\n\nline a\nline b\n\n---\n\n#nospace');
  assert.deepEqual(tokens.map(t => t.type), ['heading', 'heading', 'paragraph', 'hr', 'paragraph']);
  assert.deepEqual([tokens[0].level, tokens[1].level], [1, 3]);
  assert.equal(plain([tokens[1]]), 'Three');
  assert.deepEqual(tokens[2].children.map(t => t.type), ['text', 'br', 'text']);
  assert.equal(plain([tokens[4]]), '#nospace');
});

test('emphasis, strong, strike; snake_case and math stars stay literal', () => {
  const p = (md) => tokenize(md)[0].children;
  assert.deepEqual(p('a **b** *c* _d_ ~~e~~ f').map(t => t.type), ['text', 'strong', 'text', 'em', 'text', 'em', 'text', 'del', 'text']);
  assert.deepEqual(p('some_snake_case_name').map(t => t.type), ['text']);
  assert.deepEqual(p('2 * 3 * 4').map(t => t.type), ['text']);
  assert.deepEqual(p('**unclosed bold').map(t => t.type), ['text']);
  assert.deepEqual(p('**bold with `code` inside**').map(t => t.type), ['strong']);
  assert.deepEqual(p('\\*not em\\*').map(t => t.type), ['text']);
  assert.equal(plain(tokenize('\\*not em\\*')), '*not em*');
});

test('bullet, numbered and nested lists, with task items', () => {
  const [ul, ol] = tokenize('- one\n- two\n  - nested a\n  - nested b\n- three\n\n3. start at three\n4. next');
  assert.equal(ul.type, 'list');
  assert.equal(ul.ordered, false);
  assert.equal(ul.items.length, 3);
  assert.deepEqual(ul.items[1].children.map(t => t.type), ['paragraph', 'list']);
  assert.equal(ul.items[1].children[1].items.length, 2);
  assert.deepEqual([ol.ordered, ol.start, ol.items.length], [true, 3, 2]);
  const [tasks] = tokenize('- [x] done\n- [ ] todo\n- plain');
  assert.deepEqual(tasks.items.map(i => i.checked), [true, false, null]);
});

test('a list item can hold a code block', () => {
  const [ul] = tokenize('1. run:\n\n   ```sh\n   make test\n   ```\n2. done');
  assert.deepEqual(ul.items[0].children.map(t => t.type), ['paragraph', 'code']);
  assert.equal(ul.items[0].children[1].text, 'make test');
});

test('blockquotes nest and hold blocks', () => {
  const [q] = tokenize('> quoted **text**\n> second line\n>\n> - item');
  assert.equal(q.type, 'blockquote');
  assert.deepEqual(q.children.map(t => t.type), ['paragraph', 'list']);
});

test('tables', () => {
  const [t] = tokenize('| Name | Cost |\n|:-----|-----:|\n| Coder | `0.10` |\n| **Rev** | 0.05 | extra |\n');
  assert.equal(t.type, 'table');
  assert.equal(t.rows.length, 2);
  assert.equal(t.header.length, 3, 'a row with an extra cell widens the table; nothing is cut');
  assert.deepEqual(t.align, ['left', 'right', null]);
  assert.equal(plain(t.rows[1][2]), 'extra');
  assert.ok(t.rows.every(r => r.length === 3) && t.header[2].length === 0, 'shorter rows and the header are padded with empty cells');
  assert.equal(plain(t.rows[0][1]), '0.10');
  assert.deepEqual(tokenize('a | b\nnot a table')[0].type, 'paragraph');
});

test('a numbered line only interrupts a paragraph as a list when it starts at 1; a bullet always does', () => {
  assert.deepEqual(tokenize('The year was\n1999. Then').map(t => t.type), ['paragraph'], 'a sentence that happens to start with a number');
  assert.deepEqual(tokenize('Steps:\n1. first\n2. second').map(t => t.type), ['paragraph', 'list']);
  assert.deepEqual(tokenize('I went in\n- first').map(t => t.type), ['paragraph', 'list']);
  assert.equal(tokenize('1999. Then, at the start')[0].type, 'list', 'at the start of a block it is a list');
  assert.equal(tokenize('1999. Then, at the start')[0].start, 1999);
});

// ---- robustness -----------------------------------------------------------------------------------------------------

test('tokenize tolerates anything', () => {
  for (const v of [undefined, null, '', '\n\n\n', 0, 12, false, {}, [], Symbol.iterator.toString()]) {
    assert.doesNotThrow(() => tokenize(v));
    assert.ok(Array.isArray(tokenize(v)));
  }
  assert.deepEqual(tokenize(''), []);
  assert.equal(plain(tokenize('windows\r\nline endings\r\n\r\nnew paragraph')), 'windowsline endingsnew paragraph');
  assert.equal(tokenize('a\r\n\r\nb').length, 2);
});

test('hostile inputs stay fast and do not blow the stack', () => {
  const cases = {
    unmatchedStars: '**a '.repeat(50000),
    unmatchedBrackets: '[a'.repeat(50000),
    unmatchedBackticks: '`a'.repeat(50000),
    deepQuote: '>'.repeat(20000) + ' x',
    deepList: Array.from({ length: 1000 }, (_, i) => ' '.repeat(i * 2) + '- x').join('\n'),
    manyLines: 'line\n'.repeat(100000),
    longTableRow: '|' + ' a |'.repeat(20000) + '\n|' + '---|'.repeat(20000) + '\n',
    nestedEmphasis: '*a '.repeat(5000) + 'b' + ' a*'.repeat(5000),
    hugeFence: '`'.repeat(30000) + '\nx\n' + '`'.repeat(30000),
    manyFences: '```\nx\n```\n'.repeat(20000),
    manyLinks: '[a](https://example.com/x) '.repeat(20000),
    tildes: '~'.repeat(100000),
    openParens: '[x](' + '('.repeat(50000),
    longOrderedList: Array.from({ length: 20000 }, (_, i) => `${i + 1}. item`).join('\n'),
  };
  for (const [name, src] of Object.entries(cases)) {
    const t0 = performance.now();
    let out;
    assert.doesNotThrow(() => { out = tokenize(src); render(out, fakeDoc()); }, name);
    const ms = performance.now() - t0;
    assert.ok(ms < 1500, `${name} took ${ms.toFixed(0)}ms`);
  }
});

test('quadratic traps: an unclosed <destination and trailing ) or ] on a bare URL stay linear (200 KB in under 100 ms)', () => {
  const cases = {
    unclosedAngleDest: '[a](<'.repeat(40000),
    unclosedAngleDestLong: '[a](<' + 'x'.repeat(200000),
    trailingParens: ('http://a' + ')'.repeat(1990) + ' ').repeat(100),
    trailingBrackets: ('http://a' + ']'.repeat(1990) + ' ').repeat(100),
    bareUrlWithRejectedChar: 'http://\u007f'.repeat(30000),     // a char the link check refuses, 2000 chars into every match
    trailingMixed: ('http://a' + ')]'.repeat(995) + ' ').repeat(100),
  };
  for (const [name, src] of Object.entries(cases)) {
    assert.ok(src.length >= 200000 - 1000, name + ' is about 200 KB');
    const t0 = performance.now();
    let out;
    assert.doesNotThrow(() => { out = tokenize(src); render(out, fakeDoc()); }, name);
    const ms = performance.now() - t0;
    assert.ok(ms < 100, `${name} took ${ms.toFixed(0)}ms`);
  }
});

test('links still work around the bounded searches: <dest> within the window, and balanced trailing brackets', () => {
  const p = md => tokenize(md)[0].children;
  assert.deepEqual(p('[a](<https://x.test/a>)').map(t => t.type), ['link']);
  assert.equal(p('[a](<https://x.test/a b>)').some(t => t.type === 'link'), false, 'a destination with a space is not an allowed link');
  const far = 'https://x.test/' + 'y'.repeat(2100);
  assert.equal(p('[a](<' + far + '>)').some(t => t.type === 'link' && t.children[0].text === 'a'), false, 'a destination longer than the window does not make [a] a link');
  assert.equal(p('[a](<https://x.test/a\nb>)').some(t => t.type === 'link' && t.children[0].text === 'a'), false, 'a destination that spans a line does not make [a] a link');
  assert.equal(p('see https://en.wikipedia.org/wiki/Foo_(bar) now').find(t => t.type === 'link').href, 'https://en.wikipedia.org/wiki/Foo_(bar)');
  assert.equal(p('(see https://x.test/a).').find(t => t.type === 'link').href, 'https://x.test/a');
  assert.equal(p('[x] https://x.test/a[0]] done').find(t => t.type === 'link').href, 'https://x.test/a[0]');
  assert.equal(p('https://x.test/a)))').find(t => t.type === 'link').href, 'https://x.test/a');
  assert.equal(p('https://x.test/a(b))').find(t => t.type === 'link').href, 'https://x.test/a(b)');
  assert.equal(p('https://x.test/a.)').find(t => t.type === 'link').href, 'https://x.test/a');
});

test('a lone tilde is a character, and ~~strike~~ needs both pairs', () => {
  const p = md => tokenize(md)[0].children;
  assert.deepEqual(p('a ~ b'), [{ type: 'text', text: 'a ~ b' }]);
  assert.deepEqual(p('~/bin and ~/lib'), [{ type: 'text', text: '~/bin and ~/lib' }]);
  assert.deepEqual(p('a ~~b~~ c').map(t => t.type), ['text', 'del', 'text']);
  assert.deepEqual(p('x ~~~ y'), [{ type: 'text', text: 'x ~~~ y' }], 'three tildes inline are not a strike');
});

test('***both*** is bold italic; markers inside words and URLs are left alone', () => {
  const [strong] = tokenize('***both***')[0].children;
  assert.equal(strong.type, 'strong');
  assert.equal(strong.children[0].type, 'em');
  assert.deepEqual(tokenize('file_name_v2.txt')[0].children.map(t => t.type), ['text'], 'underscores inside a word are literal');
  assert.deepEqual(tokenize('__init__.py')[0].children.map(t => t.type), ['strong', 'text'], 'at a word start they are not, as in CommonMark');
  const link = all(tokenize('see https://example.com/a_b_c*d now')).find(t => t.type === 'link');
  assert.ok(link, 'the url is one link, whatever markers it contains');
  assert.equal(link.href, 'https://example.com/a_b_c*d');
});

test('links inside emphasis, emphasis inside link labels, and no link inside a link or a code span', () => {
  const t = tokenize('**[bold link](https://example.com)** and [*em* label](https://example.org) and `https://example.net`')[0].children;
  assert.deepEqual(t.map(x => x.type), ['strong', 'text', 'link', 'text', 'code']);
  assert.equal(t[0].children[0].type, 'link');
  assert.equal(t[2].children[0].type, 'em');
  const nested = all(tokenize('[outer [inner](https://a.example) text](https://b.example)')).filter(x => x.type === 'link');
  assert.deepEqual(nested.map(x => x.href), ['https://b.example'], 'a link label never holds another link');
});

test('a fence of any length opens and closes; the other marker inside is just text', () => {
  assert.equal(tokenize('```\na\n```\n')[0].text, 'a');
  assert.equal(tokenize('`````\na\n```\nb\n`````')[0].text, 'a\n```\nb');
  assert.equal(tokenize('~~~\n```\nx\n```\n~~~')[0].text, '```\nx\n```');
  assert.equal(tokenize('```\n\n  indented\n\n```')[0].text, '\n  indented\n');
});

test('headings: closing hashes are dropped, a # inside the text is kept', () => {
  assert.equal(plain(tokenize('## Title ##')), 'Title');
  assert.equal(plain(tokenize('# C#')), 'C#');
  assert.equal(plain(tokenize('# ')), '');
  assert.equal(tokenize('####### seven')[0].type, 'paragraph');
});

test('list markers: * and + bullets, ) numbering, and a rule is not a list', () => {
  assert.equal(tokenize('* a\n* b')[0].items.length, 2);
  assert.equal(tokenize('+ a\n+ b')[0].items.length, 2);
  assert.equal(tokenize('1) a\n2) b')[0].ordered, true);
  assert.deepEqual(tokenize('* * *').map(t => t.type), ['hr']);
  assert.deepEqual(tokenize('- a\n\n\n- b').map(t => [t.type, t.items.length, t.tight]), [['list', 2, false]]);
  assert.deepEqual(tokenize('- a\n- b').map(t => t.tight), [true]);
  assert.equal(tokenize('3.14 is pi')[0].type, 'paragraph');
});

test('lazy continuation: a wrapped list item stays in its item', () => {
  const [ul] = tokenize('- first line\nwrapped line\n- second');
  assert.equal(ul.items.length, 2);
  assert.equal(plain(ul.items[0].children), 'first linewrapped line');
});

test('tabs indent like four spaces', () => {
  const [ul] = tokenize('- a\n\t- b');
  assert.equal(ul.items[0].children[1].type, 'list');
});

// ---- render ---------------------------------------------------------------------------------------------------------

test('render builds elements with createElement/textContent only (innerHTML would throw in this DOM)', () => {
  const doc = fakeDoc();
  const md = '# Title\n\nHello **bold** and *em* with `code` and [site](https://example.com).\n\n- a\n- b\n\n1. x\n\n> quote\n\n| h |\n|---|\n| c |\n\n---\n\n```js\nlet a = "<b>";\n```';
  const frag = render(tokenize(md), doc);
  assert.equal(frag.nodeName, '#fragment');
  const tags = new Set(doc.created);
  for (const t of ['h1', 'p', 'strong', 'em', 'code', 'a', 'ul', 'li', 'ol', 'blockquote', 'table', 'hr', 'pre']) assert.ok(tags.has(t), 'has <' + t + '>');
  for (const t of tags) assert.ok(/^(h[1-6]|p|strong|em|del|code|a|ul|ol|li|blockquote|table|thead|tbody|tr|th|td|hr|pre|br|div|span|button|input)$/.test(t), 'unexpected element ' + t);
  assert.ok(!tags.has('script') && !tags.has('img') && !tags.has('iframe') && !tags.has('style'));
});

test('render: links carry only a vetted href, open safely, and cannot be forged through hand-made tokens', () => {
  const doc = fakeDoc();
  const frag = render([
    { type: 'paragraph', children: [
      { type: 'link', href: 'https://example.com/ok', children: [{ type: 'text', text: 'ok' }] },
      { type: 'link', href: 'javascript:alert(1)', children: [{ type: 'text', text: 'evil' }] },
      { type: 'link', href: '/relative', children: [{ type: 'text', text: 'rel' }] },
    ] },
  ], doc);
  const links = byTag(frag, 'a');
  assert.equal(links.length, 1);
  assert.equal(links[0].getAttribute('href'), 'https://example.com/ok');
  assert.match(links[0].getAttribute('rel'), /noopener/);
  assert.match(links[0].getAttribute('rel'), /noreferrer/);
  assert.equal(links[0].getAttribute('target'), '_blank');
  assert.ok(frag.textContent.includes('evil') && frag.textContent.includes('rel'), 'the label still shows as text');
});

test('render: unknown token types and garbage never become markup', () => {
  const doc = fakeDoc();
  const frag = render([{ type: 'html', text: '<script>alert(1)</script>' }, { type: 'wat' }, null, 'x', { type: 'paragraph', children: [{ type: 'text', text: '<b>hi</b>' }, { type: 'image', src: 'x' }] }], doc);
  assert.ok(!doc.created.includes('script') && !doc.created.includes('b') && !doc.created.includes('img'));
  assert.ok(frag.textContent.includes('<b>hi</b>'), 'text is shown as text');
  assert.ok(!frag.textContent.includes('alert(1)'), 'an html token is dropped, not smuggled');
});

test('render: code blocks are monospace blocks with a copy button that reports what really happened', async () => {
  const doc = fakeDoc();
  const copied = [];
  const frag = render(tokenize('```cpp\nint x;\n```'), doc, { copy: async text => { copied.push(text); } });
  const pre = byTag(frag, 'pre')[0];
  assert.ok(pre);
  assert.equal(pre.textContent, 'int x;');
  const btn = byTag(frag, 'button')[0];
  assert.equal(btn.getAttribute('type'), 'button');
  assert.equal(btn.textContent, 'Copy');
  await btn.listeners.click[0]();
  assert.deepEqual(copied, ['int x;']);
  assert.equal(btn.textContent, 'Copied');

  const failing = render(tokenize('```\nx\n```'), doc, { copy: async () => { throw new Error('denied'); } });
  const b2 = byTag(failing, 'button')[0];
  await b2.listeners.click[0]();
  assert.equal(b2.textContent, 'Copy failed', 'no "Copied" unless the copy succeeded');
});

test('render: without an async clipboard the copy button falls back to a hidden field, and still only says Copied if it worked', async () => {
  const doc = fakeDoc();
  const frag = render(tokenize('```\nsecret = 1\n```'), doc);        // no opts.copy; this fake window has no navigator.clipboard
  const btn = byTag(frag, 'button')[0];
  await btn.listeners.click[0]();
  assert.equal(btn.textContent, 'Copied');
  assert.deepEqual(doc.copied, [['secret = 1']]);
  assert.equal(doc.body.childNodes.length, 0, 'the hidden field is removed again');
  doc.copyResult = false;
  await btn.listeners.click[0]();
  assert.equal(btn.textContent, 'Copy failed');
  assert.equal(doc.body.childNodes.length, 0);
});

test('render: soft breaks become br, task items get a disabled checkbox, table alignment is a class not a style', () => {
  const doc = fakeDoc();
  const frag = render(tokenize('a\nb\n\n- [x] done\n\n| h |\n|:-:|\n| c |'), doc);
  assert.equal(byTag(frag, 'br').length, 1);
  const box = byTag(frag, 'input')[0];
  assert.equal(box.getAttribute('type'), 'checkbox');
  assert.equal(box.getAttribute('disabled'), '');
  assert.equal(box.getAttribute('checked'), '');
  const cells = [...byTag(frag, 'th'), ...byTag(frag, 'td')];
  assert.ok(cells.every(c => c.attrs.style === undefined));
  assert.ok(cells.every(c => /align-center/.test(c.attrs.class || c.className || '')));
});

test('render handles missing arguments', () => {
  assert.doesNotThrow(() => render([], fakeDoc()));
  assert.doesNotThrow(() => render(null, fakeDoc()));
  assert.doesNotThrow(() => render(undefined, fakeDoc()));
});

// ---- generated input ------------------------------------------------------------------------------------------------------

function rng(seed) {                                  // mulberry32: the same "random" input on every run
  let a = seed >>> 0;
  return () => { a = (a + 0x6D2B79F5) >>> 0; let t = a; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
}
const MARKUP = ['\n', '\n\n', '\n', ' ', ' ', '  ', '    ', '\t', '- ', '* ', '+ ', '1. ', '2) ', '> ', '# ', '## ', '---', '***', '___', '|', ' | ', '|:---:|', '|---|',
  '`', '``', '```', '~~~', '*', '**', '_', '__', '~~', '[', ']', '(', ')', '![', '<', '>', '\\', '&amp;', '<script>', '</b>', '"', ':', '!',
  '\n| alpha | beta |\n|:--|--:|\n| gamma | delta | omega |\n| beta |\n', '\n- [ ] ', '\n  - ', '[alpha ](beta )', '![omega ](gamma )'];
const WORDS = ['alpha ', 'beta ', 'gamma ', 'delta ', 'omega '];
const DANGER = ['javascript:', 'JaVaScRiPt:', 'data:', 'vbscript:', 'http://', 'https://example.com/', 'mailto:', 'HTTPS://X.Y/z_(a)', 'java\tscript:', '//evil/', '/x', '#y'];
function generate(rand, pool, len) {
  let s = '';
  for (let k = 0; k < len; k++) s += pool[Math.floor(rand() * pool.length)];
  return s;
}
const ALLOWED_TAGS = new Set(['h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'p', 'strong', 'em', 'del', 'code', 'a', 'ul', 'ol', 'li', 'blockquote', 'table', 'thead', 'tbody', 'tr', 'th', 'td', 'hr', 'pre', 'br', 'div', 'span', 'button', 'input']);
/** Visible words: all text except the copy button's label. */
const visibleText = node => (node.nodeName === 'BUTTON' ? '' : node.nodeName === '#text' ? node.textContent : node.childNodes.map(visibleText).join(' '));

test('generated markdown: never throws, only allowed elements, only safe hrefs, and every word survives in order', () => {
  const rand = rng(20261203);
  for (let n = 0; n < 400; n++) {
    const pool = [...MARKUP, ...MARKUP, ...WORDS, ...WORDS, ...WORDS];
    const src = generate(rand, pool, 5 + Math.floor(rand() * 60));
    const doc = fakeDoc();
    let frag;
    assert.doesNotThrow(() => { frag = render(tokenize(src), doc); }, JSON.stringify(src));
    for (const tag of doc.created) assert.ok(ALLOWED_TAGS.has(tag), `<${tag}> from ${JSON.stringify(src)}`);
    assert.equal(byTag(frag, 'a').length, 0, 'no allowed link syntax in this pool, so no link: ' + JSON.stringify(src));
    const words = s => s.match(/[A-Za-z]+/g) ?? [];
    // Entities and tags are text too, so compare only the model's words (ours are all in WORDS).
    const mine = s => words(s).filter(w => WORDS.includes(w));
    assert.deepEqual(mine(visibleText(frag)), mine(src), 'no word dropped, added or reordered: ' + JSON.stringify(src));
  }
});

test('generated markdown with hostile links: every link that comes out is http, https or mailto', () => {
  const rand = rng(7);
  let links = 0;
  for (let n = 0; n < 600; n++) {
    const pool = [...MARKUP, ...WORDS, ...DANGER, ...DANGER, '](', '[', '](', ')'];
    const src = generate(rand, pool, 5 + Math.floor(rand() * 50));
    const doc = fakeDoc();
    const tokens = tokenize(src);
    for (const t of all(tokens)) if (t.type === 'link') { links++; assert.match(t.href, /^(?:https?:\/\/|mailto:)\S+$/i, JSON.stringify(src)); }
    const frag = render(tokens, doc);
    for (const a of byTag(frag, 'a')) {
      assert.match(a.getAttribute('href'), /^(?:https?:\/\/|mailto:)\S+$/i, JSON.stringify(src));
      assert.match(a.getAttribute('rel'), /noopener/);
    }
    for (const tag of doc.created) assert.ok(ALLOWED_TAGS.has(tag), `<${tag}> from ${JSON.stringify(src)}`);
  }
  assert.ok(links > 20, 'the generator really does produce links (' + links + ')');
});
