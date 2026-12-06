import { test } from 'node:test';
import assert from 'node:assert/strict';
import { diffLines, diffStats } from '../src/ui/diff.js';

const show = d => d.map(l => ({ same: ' ', add: '+', del: '-' })[l.type] + l.text).join('|');

test('identical text has no changes', () => {
  assert.equal(show(diffLines('a\nb', 'a\nb')), ' a| b');
  assert.deepEqual(diffStats(diffLines('a\nb', 'a\nb')), { add: 0, del: 0 });
});

test('added, removed and changed lines', () => {
  assert.equal(show(diffLines('a\nb\nc', 'a\nb\nc\nd')), ' a| b| c|+d');
  assert.equal(show(diffLines('a\nb\nc', 'a\nc')), ' a|-b| c');
  assert.equal(show(diffLines('# Title\nold line\nend', '# Title\nnew line\nend')), ' # Title|-old line|+new line| end');
  assert.deepEqual(diffStats(diffLines('a\nb\nc', 'x\nb\ny\nz')), { add: 3, del: 2 });
});

test('empty text on either side', () => {
  assert.equal(show(diffLines('', 'a\nb')), '-|+a|+b');
  assert.equal(show(diffLines('a', '')), '-a|+');
  assert.equal(show(diffLines(undefined, null)), ' ');
});

test('moved blocks and repeats are still a valid edit script', () => {
  const a = 'one\ntwo\nthree\nfour\ntwo\nfive', b = 'two\nthree\nsix\nfour\ntwo\nfive\nseven';
  const d = diffLines(a, b);
  assert.equal(d.filter(l => l.type !== 'add').map(l => l.text).join('\n'), a, 'old text is every same+del line');
  assert.equal(d.filter(l => l.type !== 'del').map(l => l.text).join('\n'), b, 'new text is every same+add line');
});

test('too big to compare gives null, not a wrong answer', () => {
  const big = Array.from({ length: 3000 }, (_, i) => 'a' + i).join('\n'), other = Array.from({ length: 3000 }, (_, i) => 'b' + i).join('\n');
  assert.equal(diffLines(big, other), null);
  assert.ok(diffLines(big, big + '\nx'), 'a shared head is trimmed, so a small edit in a big text still compares');
});
