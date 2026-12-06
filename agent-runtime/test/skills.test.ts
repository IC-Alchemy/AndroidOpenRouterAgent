import assert from 'node:assert/strict';
import test from 'node:test';
import {
  createMemorySkillRepository,
  createSkillTools,
  createSkillToolsFromRepository,
  formatSkillMarker,
  injectSkillsIntoInput,
} from '../src/skills/index.ts';

const skills = [
  { name: 'pdf-processing', description: 'Work with PDFs.', body: '# PDF\nExtract tables.', baseDirectory: '/s/pdf' },
  { name: 'data-analysis', description: '', body: '# Data\nAnalyze data well.' },
];
const repository = createMemorySkillRepository(skills);
const [skill, multi, configure, list] = createSkillToolsFromRepository(repository);
const context = (input: unknown) => ({ input, instructions: null, temperature: 0.7 }) as never;

test('Skill injects a marked message once and preserves input', () => {
  const next = skill.function.nextTurnParams!.input!({ type: 'pdf-processing' }, context('hello')) as any[];
  assert.equal(next.length, 2);
  assert.equal(next[0].content, 'hello');
  assert.match(next[1].content, /\[Skill: pdf-processing\]\nBase directory for this skill: \/s\/pdf/);
  assert.deepEqual(skill.function.nextTurnParams!.input!({ type: 'pdf-processing' }, context(next)), next);
});

test('Skill ignores unknown and path-like names', async () => {
  for (const type of ['nope', '../x', '..']) {
    assert.equal(skill.function.nextTurnParams!.input!({ type }, context('hi')), 'hi');
    assert.match(String(await skill.function.execute({ type })), /not found/);
  }
});

test('load_skills reports loaded and failed, injects only found skills', async () => {
  const args = { skills: ['pdf-processing', 'data-analysis', 'pdf-processing', 'missing'] };
  assert.deepEqual(await multi.function.execute(args), {
    loaded: ['pdf-processing', 'data-analysis'],
    failed: [{ name: 'missing', reason: 'Skill not found' }],
  });
  const next = multi.function.nextTurnParams!.input!(args, context([])) as any[];
  assert.equal(next.length, 2);
});

test('configure_skill adds configuration, converts string input, lowers temperature in strict mode', async () => {
  const args = { skillName: 'pdf-processing', options: { verbosity: 'detailed', strictMode: true, outputFormat: 'json' } } as const;
  const next = configure.function.nextTurnParams!.input!(args, context('hi')) as any[];
  assert.deepEqual(next[0], { type: 'message', role: 'user', content: 'hi' });
  assert.match(next[1].content, /Strict Mode: true/);
  assert.equal(configure.function.nextTurnParams!.temperature!(args, context('hi')), 0.3);
  assert.equal(configure.function.nextTurnParams!.temperature!({ skillName: 'pdf-processing' }, context('hi')), 0.7);
  assert.equal((await configure.function.execute({ skillName: 'x' }) as any).status, 'not_found');
});

test('list_skills describes skills and filters by category', async () => {
  const all = await list.function.execute({}) as any;
  assert.equal(all.totalCount, 2);
  assert.equal(all.skills[1].description, 'Analyze data well.');
  assert.equal((await list.function.execute({ category: 'pdf' }) as any).totalCount, 1);
});

test('createSkillTools respects discovery, tool support, and empty lists', () => {
  assert.equal(createSkillTools({ skills }).length, 4);
  assert.equal(createSkillTools({ skills, sdk: { discoverSkills: false } }).length, 0);
  assert.equal(createSkillTools({ skills, model: 'm', modelDetails: { m: { tools: false } } }).length, 0);
  assert.equal(createSkillTools({ skills: [] }).length, 0);
});

test('injectSkillsIntoInput is idempotent by marker', () => {
  const once = injectSkillsIntoInput([], skills) as any[];
  assert.equal(once.length, 2);
  assert.ok(JSON.stringify(once).includes(formatSkillMarker('data-analysis')));
  assert.equal(injectSkillsIntoInput(once as never, skills), once);
});
