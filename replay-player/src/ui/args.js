// A tool call's arguments as something a person can read: labelled fields, never a line of escaped JSON.
//
// The log keeps only a preview of the arguments (cut at about 280 characters), so the JSON is often unfinished. A whole one is
// parsed; a cut one is read field by field, and the result says it was cut so the player can say so too.

const isObj = v => v !== null && typeof v === 'object' && !Array.isArray(v);

/** "to_agent" -> "To agent". */
export function labelOf(key) {
  const t = String(key).replace(/[_-]+/g, ' ').replace(/([a-z])([A-Z])/g, '$1 $2').trim().toLowerCase();
  return t ? t.charAt(0).toUpperCase() + t.slice(1) : 'Value';
}

function field(key, value) {
  if (typeof value === 'string') return { key, label: labelOf(key), value, kind: value.includes('\n') || value.length > 90 ? 'block' : 'text' };
  if (value === null || typeof value !== 'object') return { key, label: labelOf(key), value: String(value), kind: 'text' };
  return { key, label: labelOf(key), value: JSON.stringify(value, null, 2), kind: 'code' };   // nested: pretty-printed, not escaped
}

const unescape = raw => { try { return JSON.parse('"' + raw + '"'); } catch { return raw.replace(/\\n/g, '\n').replace(/\\"/g, '"'); } };

// "key": "string" (the last one may have lost its closing quote), or "key": number / true / false / null.
const PAIR = /"([^"\\]{1,80})"\s*:\s*(?:"((?:[^"\\]|\\.)*)("?)|(-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?|true|false|null))/g;

/**
 * Fields of a tool call's argument preview, or null when there were none.
 * Returns `{ fields: [{key, label, value, kind: 'text'|'block'|'code'}], truncated }`.
 */
export function prettyArgs(args) {
  if (typeof args !== 'string' || args.trim() === '') return null;
  const text = args.trim();
  try {
    const v = JSON.parse(text);
    if (isObj(v)) {
      const fields = Object.entries(v).map(([k, x]) => field(k, x));
      return fields.length ? { fields, truncated: false } : null;
    }
    return { fields: [field('value', v)], truncated: false };
  } catch { /* cut off, or not JSON: read what is there */ }

  const fields = [];
  let truncated = false;
  for (const m of text.matchAll(PAIR)) {
    if (m[4] !== undefined) fields.push(field(m[1], m[4] === 'true' ? true : m[4] === 'false' ? false : m[4] === 'null' ? null : Number(m[4])));
    else {
      let raw = m[2];
      if (m[3] === '') { truncated = true; raw = raw.replace(/\\$/, ''); }        // no closing quote: this is where the preview stops
      fields.push(field(m[1], unescape(raw)));
    }
  }
  if (!fields.length) return { fields: [{ key: '', label: 'Arguments', value: text, kind: text.includes('\n') || text.length > 90 ? 'block' : 'text' }], truncated: true };
  if (!truncated && !/[}\]]\s*$/.test(text)) truncated = true;                  // the end of the object never came
  return { fields, truncated };
}
