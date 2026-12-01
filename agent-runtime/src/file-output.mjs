// File outputs for webhook tools: names, safety checks, hashing and the hand-off to the app's file area.
//
// The model never chooses the path. It is built here from the tool name, the last URL path segment and the content
// hash, under outputs/<tool>/. The app re-checks the name and the bytes before writing.

export const MAX_FILE_BYTES = 10_000_000;

const EXTENSIONS = {
  'application/pdf': 'pdf', 'application/json': 'json', 'application/xml': 'xml', 'text/xml': 'xml',
  'text/csv': 'csv', 'text/plain': 'txt', 'text/html': 'html', 'text/markdown': 'md', 'application/zip': 'zip',
  'application/gzip': 'gz', 'application/x-tar': 'tar', 'image/png': 'png', 'image/jpeg': 'jpg', 'image/gif': 'gif',
  'image/webp': 'webp', 'image/svg+xml': 'svg', 'audio/mpeg': 'mp3', 'audio/wav': 'wav', 'video/mp4': 'mp4',
  'application/vnd.ms-excel': 'xls', 'application/octet-stream': 'bin',
  'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet': 'xlsx',
  'application/vnd.openxmlformats-officedocument.wordprocessingml.document': 'docx',
};

const BLOCKED_EXTENSIONS = new Set(['exe', 'dll', 'so', 'dylib', 'apk', 'aab', 'dex', 'jar', 'class', 'sh', 'bash', 'zsh',
  'bat', 'cmd', 'com', 'msi', 'scr', 'ps1', 'vbs', 'wsf', 'bin', 'elf', 'app', 'pkg', 'deb', 'rpm', 'js', 'mjs', 'py',
  'pl', 'rb', 'lnk', 'jse', 'hta', 'vbe', 'psm1', 'php', 'pyc', 'desktop', 'url', 'wasm', 'jsp', 'asp', 'aspx', 'cgi', 'run', 'ko']);
const BLOCKED_MIME = /(x-msdownload|x-dosexec|x-executable|x-sharedlib|x-mach-binary|android\.package-archive|java-archive|x-sh|x-shellscript|x-bat|javascript|x-python|x-msi)/i;

/** Why these bytes may not be saved, or undefined when they may. Checks type, extension and file signature. */
export function refusedReason(mimeType, extension, bytes) {
  if (BLOCKED_MIME.test(mimeType ?? '')) return `Executable content (${mimeType}) is never saved.`;
  if (BLOCKED_EXTENSIONS.has(String(extension).toLowerCase())) return `Files ending in .${extension} are never saved.`;
  const head = bytes.subarray(0, 4);
  const is = (...values) => values.every((value, index) => head[index] === value);
  if (is(0x4d, 0x5a) || is(0x7f, 0x45, 0x4c, 0x46) || is(0x23, 0x21) || is(0xca, 0xfe, 0xba, 0xbe) ||
      is(0xfe, 0xed, 0xfa) || is(0xcf, 0xfa, 0xed, 0xfe) || is(0xce, 0xfa, 0xed, 0xfe) || is(0x00, 0x61, 0x73, 0x6d) || is(0x64, 0x65, 0x78, 0x0a)) {
    return 'The bytes look like an executable program, which is never saved.';
  }
  return undefined;
}

/** True for responses that read as text: text/*, JSON, XML and similar. */
export function textual(contentType) {
  return /^(text\/|application\/(json|xml|x-ndjson|yaml|x-yaml|csv|xhtml\+xml|ld\+json|geo\+json)|.*\+(json|xml))/i
    .test(contentType ?? '');
}

function clean(value, limit) {
  return String(value ?? '').normalize('NFKD').replace(/[^A-Za-z0-9._-]+/g, '-').replace(/-{2,}/g, '-')
    .replace(/^[.\-_]+|[.\-_]+$/g, '').slice(0, limit);
}

/**
 * A safe workspace path for a response: outputs/<tool>/<name>-<hash8>.<ext>. Returns { path, extension } or throws when
 * the file type is refused.
 */
export function outputPath(toolName, urlPath, mimeType, hash) {
  const last = decodeURIComponentSafe(String(urlPath ?? '').split('?')[0].split('/').filter(Boolean).pop() ?? '');
  const given = last.includes('.') ? last.slice(last.lastIndexOf('.') + 1) : '';
  const known = EXTENSIONS[String(mimeType).split(';')[0].trim().toLowerCase()];
  const extension = clean(known ?? given, 8).toLowerCase() || 'dat';
  const stem = clean(last.replace(/\.[^.]*$/, ''), 48) || clean(toolName, 48) || 'response';
  return { path: `outputs/${clean(toolName, 48) || 'tool'}/${stem}-${hash.slice(0, 8)}.${extension}`, extension };
}

function decodeURIComponentSafe(value) {
  try { return decodeURIComponent(value); } catch { return value; }
}

const K = new Uint32Array([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5, 0xd807aa98,
  0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786,
  0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8,
  0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
  0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819,
  0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a,
  0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7,
  0xc67178f2]);

/** SHA-256 as lowercase hex. Pure JavaScript, because crypto.subtle is missing in insecure WebView contexts. */
export function sha256Hex(bytes) {
  const length = bytes.length;
  const padded = new Uint8Array(((length + 9 + 63) >> 6) << 6);
  padded.set(bytes);
  padded[length] = 0x80;
  const view = new DataView(padded.buffer);
  view.setUint32(padded.length - 8, Math.floor(length / 0x20000000));
  view.setUint32(padded.length - 4, (length << 3) >>> 0);
  const h = new Uint32Array([0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19]);
  const w = new Uint32Array(64);
  const rotr = (x, n) => (x >>> n) | (x << (32 - n));
  for (let offset = 0; offset < padded.length; offset += 64) {
    for (let i = 0; i < 16; i++) w[i] = view.getUint32(offset + i * 4);
    for (let i = 16; i < 64; i++) {
      const s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >>> 3);
      const s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >>> 10);
      w[i] = (w[i - 16] + s0 + w[i - 7] + s1) | 0;
    }
    let [a, b, c, d, e, f, g, hh] = h;
    for (let i = 0; i < 64; i++) {
      const t1 = (hh + (rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)) + ((e & f) ^ (~e & g)) + K[i] + w[i]) | 0;
      const t2 = ((rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)) + ((a & b) ^ (a & c) ^ (b & c))) | 0;
      hh = g; g = f; f = e; e = (d + t1) | 0; d = c; c = b; b = a; a = (t1 + t2) | 0;
    }
    h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
  }
  return [...h].map(value => (value >>> 0).toString(16).padStart(8, '0')).join('');
}

export function toBase64(bytes) {
  let out = '';
  for (let i = 0; i < bytes.length; i += 0x8000) out += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return btoa(out);
}

/**
 * Saves a response body to the workspace after the user approves the exact file name. Returns the result the model
 * sees: where it went, its size, type and hash, and how to read it later. Never throws for a refusal.
 */
export async function saveOutput({ toolName, url, mimeType, data, events, preview }) {
  const hash = sha256Hex(data);
  let target;
  try {
    target = outputPath(toolName, new URL(url).pathname, mimeType, hash);
  } catch (error) {
    return { saved: false, message: error.message };
  }
  const refusal = refusedReason(mimeType, target.extension, data);
  if (refusal) return { saved: false, message: refusal };
  if (!events?.appAction) return { saved: false, message: 'This chat has no file area to save the response in.' };
  const accepted = await events.approval?.(`${toolName}: save file`,
    { file: target.path, bytes: data.length, mimeType: mimeType || 'unknown' }, `workspace:${target.path}`);
  if (!accepted) return { saved: false, message: 'The user declined saving the file. Use a narrower request or answer without it.' };
  try {
    const result = await events.appAction('write_project_bytes',
      { path: target.path, base64: toBase64(data), mimeType: mimeType || '' });
    return {
      saved: true, path: result.path, bytes: data.length, mimeType: mimeType || 'unknown', sha256: hash,
      ...(preview && { preview }),
      readWith: 'Text files: read_project_file with this path. Other types: tell the user the path; the model cannot read them.',
    };
  } catch (error) {
    return { saved: false, message: `The file could not be saved: ${String(error?.message ?? error).slice(0, 160)}` };
  }
}
