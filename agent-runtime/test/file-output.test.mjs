import assert from 'node:assert/strict';
import test from 'node:test';
import { outputPath, refusedReason, saveOutput, sha256Hex, textual, toBase64 } from '../src/file-output.mjs';
import { parseUrlTemplate, runWebhook } from '../src/webhook.mjs';

const bytes = (...values) => Uint8Array.from(values);
const spec = (extra = {}) => ({ name: 'get_report', parsed: parseUrlTemplate('https://example.com/files/{name}'), method: 'GET', ...extra });
const reply = (body, type) => async () => new Response(body, { headers: { 'content-type': type } });

test('sha256 matches known vectors', () => {
  assert.equal(sha256Hex(new TextEncoder().encode('abc')), 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad');
  assert.equal(sha256Hex(new Uint8Array()), 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855');
});

test('output paths stay under outputs/<tool>/ with a cleaned name', () => {
  const hash = 'a'.repeat(64);
  assert.equal(outputPath('get_report', '/files/Q3 Report.PDF', 'application/pdf', hash).path, 'outputs/get_report/Q3-Report-aaaaaaaa.pdf');
  for (const hostile of ['/files/../../etc/passwd', '/files/%2e%2e%2f%2e%2e%2fx', '/files/a\\b', '/files/.hidden']) {
    const { path } = outputPath('t', hostile, 'text/plain', hash);
    assert.match(path, /^outputs\/t\/[A-Za-z0-9._-]+-aaaaaaaa\.txt$/, hostile);
    assert.ok(!path.includes('..'), path);
  }
});

test('executables are refused by type, extension and signature', () => {
  assert.match(refusedReason('application/x-msdownload', 'dat', bytes(1)), /Executable/);
  assert.match(refusedReason('application/vnd.android.package-archive', 'apk', bytes(1)), /never saved/);
  assert.match(refusedReason('application/octet-stream', 'exe', bytes(1)), /never saved/);
  assert.match(refusedReason('application/octet-stream', 'sh', bytes(1)), /never saved/);
  assert.match(refusedReason('text/javascript', 'txt', bytes(1)), /Executable/);
  for (const head of [[0x4d, 0x5a, 0, 0], [0x7f, 0x45, 0x4c, 0x46], [0x23, 0x21, 0x2f, 0x62], [0xca, 0xfe, 0xba, 0xbe],
    [0x64, 0x65, 0x78, 0x0a]]) assert.match(refusedReason('application/pdf', 'pdf', bytes(...head)), /executable/i);
  assert.equal(refusedReason('application/pdf', 'pdf', bytes(0x25, 0x50, 0x44, 0x46)), undefined);
});

test('textual content types', () => {
  for (const type of ['text/html', 'application/json', 'application/problem+json', 'application/xml']) assert.equal(textual(type), true, type);
  for (const type of ['application/pdf', 'image/png', 'application/octet-stream']) assert.equal(textual(type), false, type);
});

test('a PDF response becomes a file candidate; without saveFiles it stays inline-shaped', async () => {
  const pdf = bytes(0x25, 0x50, 0x44, 0x46, 0x2d, 1, 2, 3, 255, 254);
  const on = await runWebhook(spec({ saveFiles: true }), { name: 'r.pdf' }, undefined, reply(pdf, 'application/pdf'));
  assert.equal(on.ok, true);
  assert.deepEqual([...on.file.data], [...pdf]);
  assert.equal(on.file.mimeType, 'application/pdf');
  assert.equal(on.body, undefined);
  const off = await runWebhook(spec(), { name: 'r.pdf' }, undefined, reply(pdf, 'application/pdf'));
  assert.equal(off.file, undefined);
});

test('oversize text goes to a file when saveFiles is on, with a preview', async () => {
  const big = 'x'.repeat(30_000);
  const result = await runWebhook(spec({ saveFiles: true, budget: 1000 }), { name: 'a' }, undefined, reply(big, 'text/plain'));
  assert.equal(result.file.data.length, 30_000);
  assert.equal(result.file.preview.length, 400);
});

test('saveOutput asks for approval naming the file, then writes through the app and reports size, type and hash', async () => {
  const data = bytes(0x25, 0x50, 0x44, 0x46, 7);
  const calls = [];
  const events = {
    approval: async (...args) => { calls.push(['approval', ...args]); return true; },
    appAction: async (name, args) => { calls.push([name, args]); return { path: args.path }; },
  };
  const result = await saveOutput({ toolName: 'get_report', url: 'https://example.com/files/r.pdf', mimeType: 'application/pdf', data, events });
  assert.equal(result.saved, true);
  assert.equal(result.bytes, 5);
  assert.equal(result.sha256, sha256Hex(data));
  assert.match(result.path, /^outputs\/get_report\/r-[0-9a-f]{8}\.pdf$/);
  assert.equal(calls[0][0], 'approval');
  assert.equal(calls[0][2].file, result.path);
  assert.equal(calls[0][3], `workspace:${result.path}`);
  assert.equal(calls[1][0], 'write_project_bytes');
  assert.equal(calls[1][1].base64, toBase64(data));
});

test('saveOutput writes nothing when declined, refused, or no file area exists', async () => {
  let writes = 0;
  const appAction = async () => { writes++; return {}; };
  const base = { toolName: 't', url: 'https://example.com/a.pdf', mimeType: 'application/pdf', data: bytes(1, 2) };
  assert.equal((await saveOutput({ ...base, events: { approval: async () => false, appAction } })).saved, false);
  assert.equal((await saveOutput({ ...base, mimeType: 'application/x-msdownload', events: { approval: async () => true, appAction } })).saved, false);
  assert.equal((await saveOutput({ ...base, data: bytes(0x4d, 0x5a, 0), events: { approval: async () => true, appAction } })).saved, false);
  assert.equal((await saveOutput({ ...base, events: { approval: async () => true } })).saved, false);
  assert.equal(writes, 0);
});

test('a failed write is reported, not thrown', async () => {
  const result = await saveOutput({ toolName: 't', url: 'https://example.com/a.pdf', mimeType: 'application/pdf', data: bytes(1),
    events: { approval: async () => true, appAction: async () => { throw new Error('Disk full'); } } });
  assert.equal(result.saved, false);
  assert.match(result.message, /Disk full/);
});
