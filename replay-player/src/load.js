// Reads the run out of the page. The app writes it into the one `bundle` element as base64 of gzipped JSON; a plain JSON text
// (starting with `{`) is read as it is, which is what development builds and a viewer that passes JSON use.

export class LoadError extends Error {
  constructor(code, message) { super(message); this.name = 'LoadError'; this.code = code; }
}

/** base64 text to bytes; whitespace (a wrapped line) is ignored. */
function fromBase64(text) {
  let bin;
  try { bin = atob(text.replace(/\s+/g, '')); } catch { throw new LoadError('encoding', 'The replay data in this file is damaged (it is not valid base64).'); }
  const out = new Uint8Array(bin.length);
  for (let k = 0; k < bin.length; k++) out[k] = bin.charCodeAt(k);
  return out;
}

async function gunzip(bytes) {
  if (typeof DecompressionStream !== 'function') throw new LoadError('unsupported', 'This browser cannot open compressed replays. Open the file in a current Chrome, Edge, Safari or Firefox.');
  try {
    const stream = new Blob([bytes]).stream().pipeThrough(new DecompressionStream('gzip'));
    return new Uint8Array(await new Response(stream).arrayBuffer());
  } catch { throw new LoadError('gzip', 'The replay data in this file is damaged (it could not be decompressed).'); }
}

/**
 * The bundle in `text`. Throws LoadError with a message a person can read: nothing inside, damaged, or not a swarm run.
 * Returns `{ bundle, newer }`; `newer` is true when the file was made by a newer version of the app than this player knows.
 */
export async function readBundle(text) {
  const t = typeof text === 'string' ? text.trim() : '';
  if (t === '') throw new LoadError('empty', 'This file has no run inside it.');
  let json;
  if (t.startsWith('{')) json = t;
  else {
    let bytes = fromBase64(t);
    if (bytes[0] === 0x1f && bytes[1] === 0x8b) bytes = await gunzip(bytes);
    json = new TextDecoder('utf-8').decode(bytes);
  }
  let bundle;
  try { bundle = JSON.parse(json); } catch { throw new LoadError('json', 'The replay data in this file is damaged (it is not valid JSON).'); }
  if (bundle === null || typeof bundle !== 'object' || Array.isArray(bundle) || bundle.format !== 'swarm-run-bundle') {
    throw new LoadError('format', 'This is not a swarm run replay.');
  }
  const version = typeof bundle.version === 'number' ? bundle.version : 1;
  return { bundle, newer: version > 1 };
}
