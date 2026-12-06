// A line diff for the board's version compare. Pure.

/**
 * Lines of `a` -> lines of `b` as [{type: 'same'|'add'|'del', text}]. Common head and tail are trimmed first, the middle is a
 * longest-common-subsequence table. Returns null when the middle is too big to compare (the caller says so instead of guessing).
 */
export function diffLines(a, b, maxCells = 4_000_000) {
  const x = String(a ?? '').split('\n'), y = String(b ?? '').split('\n');
  let head = 0;
  while (head < x.length && head < y.length && x[head] === y[head]) head++;
  let tail = 0;
  while (tail < x.length - head && tail < y.length - head && x[x.length - 1 - tail] === y[y.length - 1 - tail]) tail++;
  const xs = x.slice(head, x.length - tail), ys = y.slice(head, y.length - tail);
  const n = xs.length, m = ys.length;
  if ((n + 1) * (m + 1) > maxCells) return null;

  const w = m + 1;
  const t = new Uint32Array((n + 1) * w);                         // t[i*w+j]: LCS length of xs[i..] and ys[j..]
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      t[i * w + j] = xs[i] === ys[j] ? t[(i + 1) * w + j + 1] + 1 : Math.max(t[(i + 1) * w + j], t[i * w + j + 1]);
    }
  }
  const out = [];
  for (let k = 0; k < head; k++) out.push({ type: 'same', text: x[k] });
  let i = 0, j = 0;
  while (i < n && j < m) {
    if (xs[i] === ys[j]) { out.push({ type: 'same', text: xs[i] }); i++; j++; }
    else if (t[(i + 1) * w + j] >= t[i * w + j + 1]) out.push({ type: 'del', text: xs[i++] });
    else out.push({ type: 'add', text: ys[j++] });
  }
  while (i < n) out.push({ type: 'del', text: xs[i++] });
  while (j < m) out.push({ type: 'add', text: ys[j++] });
  for (let k = x.length - tail; k < x.length; k++) out.push({ type: 'same', text: x[k] });
  return out;
}

/** Counts for a "+3 −1" label. */
export function diffStats(lines) {
  let add = 0, del = 0;
  for (const l of lines ?? []) { if (l.type === 'add') add++; else if (l.type === 'del') del++; }
  return { add, del };
}
