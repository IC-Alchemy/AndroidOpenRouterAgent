// Builds the replay player into ONE self-contained HTML file: the page, the CSS and every JS module inlined, a CSP that
// allows no network, and one empty <script type="application/octet-stream" id="bundle"></script> the app fills with a run.
//
//   node build.mjs                          -> app/src/main/assets/replay/player.html   (what the app ships)
//   node build.mjs --embed fixtures/x.json  -> dist/dev.html                            (the player with that run inside)
//   options: --out <file>  choose the output path;  --plain  embed plain JSON instead of gzip+base64
//
// There is no dependency: the ES modules in src/ are joined by a small bundler below (static `import {..} from './x.js'`,
// `export function|const|let|class|{..}` only), each module in its own scope so names cannot collide.

import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { dirname, resolve, relative, join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { gzipSync } from 'node:zlib';

const here = dirname(fileURLToPath(import.meta.url));
const src = join(here, 'src');

/** The player's CSP, exactly as the plan fixes it. The page can make no network request. */
export const CSP = "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:";

const BUNDLE_MARK = 'id="bundle"';
export const BUNDLE_ELEMENT = `<script type="application/octet-stream" ${BUNDLE_MARK}></script>`;

// ---- the module joiner ----------------------------------------------------------------------------------------------------

const IMPORT = /^import\s+(?:\{([^}]*)\}|\*\s+as\s+([\w$]+)|([\w$]+))\s+from\s+['"]([^'"]+)['"]\s*;?[ \t]*$/gm;
const SIDE_EFFECT_IMPORT = /^import\s+['"]/m;
const EXPORT_DECL = /^export\s+(?:async\s+)?(?:function\*?|const|let|class)\s+([\w$]+)/gm;
const EXPORT_LIST = /^export\s*\{([^}]*)\}\s*;?[ \t]*$/gm;

function parseModule(file) {
  const raw = readFileSync(file, 'utf8').replace(/\r\n/g, '\n');
  if (/^export\s+default\b/m.test(raw)) throw new Error(`${file}: export default is not supported`);
  if (SIDE_EFFECT_IMPORT.test(raw)) throw new Error(`${file}: side-effect imports are not supported`);
  const imports = [];
  let code = raw.replace(IMPORT, (_all, names, star, def, from) => {
    if (def) throw new Error(`${file}: default imports are not supported`);
    imports.push({ from: resolve(dirname(file), from), names: names ?? null, star: star ?? null });
    return `/*import ${from}*/`;
  });
  if (/^import\s/m.test(code)) throw new Error(`${file}: an import statement this bundler cannot read`);
  const exports = [];
  code = code.replace(EXPORT_LIST, (_all, list) => {
    for (const part of list.split(',').map(s => s.trim()).filter(Boolean)) {
      const [local, exported] = part.split(/\s+as\s+/);
      exports.push([exported ?? local, local]);
    }
    return '';
  });
  code = code.replace(EXPORT_DECL, (all, name) => { exports.push([name, name]); return all.replace(/^export\s+/, ''); });
  if (/^export\s/m.test(code)) throw new Error(`${file}: an export statement this bundler cannot read`);
  return { file, code, imports, exports };
}

/** All modules reachable from the entry, dependencies first. */
function collect(entry) {
  const order = [], seen = new Map();
  const visit = file => {
    if (seen.get(file) === 'done') return;
    if (seen.get(file) === 'visiting') throw new Error(`import cycle through ${relative(here, file)}`);
    seen.set(file, 'visiting');
    const mod = parseModule(file);
    for (const imp of mod.imports) visit(imp.from);
    seen.set(file, 'done');
    order.push(mod);
  };
  visit(entry);
  return order;
}

export function bundleScript(entry = join(src, 'app.js')) {
  const id = file => relative(src, file).replace(/\\/g, '/');
  const mods = collect(entry);
  const out = [];
  mods.forEach((mod, k) => {
    const last = k === mods.length - 1;
    const head = mod.imports.map(imp => {
      const from = `__m[${JSON.stringify(id(imp.from))}]`;
      if (imp.star) return `const ${imp.star} = ${from};`;
      const names = imp.names.split(',').map(s => s.trim()).filter(Boolean).map(s => s.replace(/\s+as\s+/, ': '));
      return names.length ? `const { ${names.join(', ')} } = ${from};` : '';
    }).join('\n');
    const tail = mod.exports.length ? `\nreturn { ${mod.exports.map(([e, l]) => (e === l ? e : `${e}: ${l}`)).join(', ')} };` : '';
    if (last) out.push(`// ---- ${id(mod.file)}\n{\n${head}\n${mod.code}\n}`);
    else out.push(`// ---- ${id(mod.file)}\n__m[${JSON.stringify(id(mod.file))}] = (() => {\n${head}\n${mod.code}${tail}\n})();`);
  });
  return `'use strict';\n(() => {\nconst __m = Object.create(null);\n${out.join('\n\n')}\n})();`;
}

// ---- the page --------------------------------------------------------------------------------------------------------------

/** Inline text must not be able to end its own element or open an HTML comment. */
const safeInline = (text, closing) => text
  .replace(new RegExp(`</(${closing})`, 'gi'), '<\\/$1')
  .replace(/<!--/g, '<\\!--');

export function buildPlayer() {
  const page = readFileSync(join(src, 'index.html'), 'utf8').replace(/\r\n/g, '\n');
  const css = safeInline(readFileSync(join(src, 'styles.css'), 'utf8').replace(/\r\n/g, '\n'), 'style');
  const js = safeInline(bundleScript(), 'script');
  const parts = { CSP, STYLE: css, BUNDLE: BUNDLE_ELEMENT, SCRIPT: js };
  return page.replace(/\{\{(CSP|STYLE|BUNDLE|SCRIPT)\}\}/g, (_m, name) => parts[name]);
}

/**
 * Fills the player's one empty bundle element: gzip+base64 in one unbroken line (what the app writes), or with `plain`, the JSON
 * itself with every `<` written as < so no bundle can close the element or open a comment. Refuses a page whose element is
 * missing, repeated or already filled, as the app does.
 */
export function embedBundle(html, bundleJson, { plain = false } = {}) {
  const at = html.indexOf(BUNDLE_MARK);
  if (at < 0 || html.indexOf(BUNDLE_MARK, at + 1) >= 0) throw new Error(`The player must have exactly one ${BUNDLE_MARK} element.`);
  const open = html.indexOf('>', at);
  const close = open < 0 ? -1 : html.indexOf('</', open);
  if (close < 0 || html.slice(open + 1, close).trim() !== '') throw new Error(`The ${BUNDLE_MARK} element must be empty.`);
  const payload = plain ? bundleJson.replace(/</g, '\\u003c') : gzipSync(Buffer.from(bundleJson, 'utf8')).toString('base64');
  return html.slice(0, open + 1) + payload + html.slice(close);
}

// ---- command line ----------------------------------------------------------------------------------------------------------

function main(argv) {
  const opt = name => { const k = argv.indexOf(name); return k >= 0 ? argv[k + 1] : undefined; };
  const embed = opt('--embed');
  if (argv.includes('--embed') && !embed) throw new Error('--embed needs a bundle file');
  let html = buildPlayer();
  if (embed) html = embedBundle(html, readFileSync(resolve(process.cwd(), embed), 'utf8'), { plain: argv.includes('--plain') });
  const out = resolve(process.cwd(), opt('--out') ?? (embed ? join(here, 'dist', 'dev.html') : join(here, '..', 'app', 'src', 'main', 'assets', 'replay', 'player.html')));
  mkdirSync(dirname(out), { recursive: true });
  writeFileSync(out, html, 'utf8');
  console.log(`${relative(process.cwd(), out) || out}  ${(Buffer.byteLength(html) / 1024).toFixed(1)} KB`);
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) main(process.argv.slice(2));
