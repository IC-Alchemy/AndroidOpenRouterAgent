// Development and test helper (not part of the player): bundles made from the real fixture so the player can be tried with
// an AI summary, an unfinished run, an empty run, and agent text that tries to attack the page.
//
//   node test-support/demo.mjs      writes dist/demo.html, demo-unfinished.html, empty.html, hostile.html

import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { buildPlayer, embedBundle } from '../build.mjs';

const here = dirname(fileURLToPath(import.meta.url));
export const realRun = () => JSON.parse(readFileSync(join(here, '..', 'fixtures', 'real-run.json'), 'utf8'));

/** Every string a hostile agent might try; each must end up on screen as the text it is. */
export const HOSTILE = {
  img: '<img src=x onerror="window.__pwned=1">',
  script: '<script>window.__pwned=2</script>',
  link: '[click me](javascript:window.__pwned=3)',
  svg: '<svg onload="window.__pwned=4"></svg>',
  iframe: '<iframe srcdoc="<script>parent.__pwned=5</script>"></iframe>',
  name: '<b onmouseover="window.__pwned=6">Evil Agent</b>',
};
const ATTACK = `${HOSTILE.img} ${HOSTILE.script} ${HOSTILE.link} ${HOSTILE.svg} ${HOSTILE.iframe}`;

/** The real run with an AI summary (and optionally an attacker and an unfinished ending). */
export function demoBundle({ summary = true, hostile = false, inProgress = false, stale = true } = {}) {
  const b = realRun();
  const events = b.events.slice();
  const end = events.pop();                                       // the run's ending moves to after anything added
  let id = Math.max(...events.map(e => e.id)) + 1, t = events.at(-1).t + 500;
  const lead = b.nodes[0].id, other = b.nodes[1].id;
  if (hostile) {
    b.nodes = b.nodes.concat([{ id: 'evil-1', name: HOSTILE.name, role: HOSTILE.img, kind: 'LOCAL_AGENT', parentId: null, model: HOSTILE.script, state: 'DONE', costUsd: 0.001, promptTokens: 10, completionTokens: 5 }]);
    const add = (type, node, p, target) => { events.push({ id: id++, t: (t += 700), type, node, ...(target ? { target } : {}), p }); };
    add('SPAWN', 'evil-1', { nodeId: 'evil-1', name: HOSTILE.name, role: HOSTILE.img, kind: 'LOCAL_AGENT', modelId: HOSTILE.script, model: HOSTILE.script, state: 'IDLE', parentId: null });
    add('TEXT', 'evil-1', { text: `Hello ${ATTACK}\n\n**bold** and \`code\`\n\n\`\`\`html\n${HOSTILE.img}\n\`\`\`\n\n| a | b |\n|---|---|\n| ${HOSTILE.img} | ${HOSTILE.link} |`, tEnd: t + 100 });
    add('MSG_SENT', 'evil-1', { from: 'evil-1', to: lead, subject: ATTACK, text: ATTACK, expectReply: true, msgId: 'm-evil', timestamp: t }, lead);
    add('BLACKBOARD_UPDATE', 'evil-1', { key: HOSTILE.img, item: { id: 'evil-item', kind: 'ARTIFACT', title: ATTACK, content: `# ${HOSTILE.img}\n\n${ATTACK}`, status: HOSTILE.script, version: 1, ownerNodeId: 'evil-1' } });
    add('TOOL_START', 'evil-1', { name: 'send_agent_message', callId: 'c-evil', args: JSON.stringify({ to_agent: other, subject: HOSTILE.img, body: ATTACK }) });
    add('TOOL_END', 'evil-1', { name: 'send_agent_message', callId: 'c-evil', success: false, error: HOSTILE.img });
    add('HUMAN_INPUT_REQUIRED', 'evil-1', { nodeId: 'evil-1', sourceNodeId: 'evil-1', requestId: 'q-evil', question: ATTACK, options: [HOSTILE.img, HOSTILE.link], urgency: 'important', assumption: ATTACK, expiresAt: t + 60000 });
  }
  if (!inProgress) events.push({ ...end, id: id++, t: t + 1000 });       // an unfinished run has no ending yet
  b.events = events;
  b.inProgress = inProgress;
  if (inProgress) b.run = { ...b.run, status: 'RUNNING', reason: null, resumable: false };
  if (hostile) b.run = { ...b.run, goal: ATTACK + ' ' + b.run.goal };
  if (summary) {
    const at = k => events[Math.min(events.length - 1, k)].id;
    const title = hostile ? ATTACK : 'A band-limited oscillator, argued over until the provider gave out';
    b.summary = {
      model: 'anthropic/claude-haiku-5.5', generatedAt: b.exportedAt - 60000, uptoEventId: stale ? at(700) : events.at(-1).id, title,
      overview: 'The Producer split the work between a designer, a coder, a reviewer, a test-bench writer and a real-time auditor. They traded eleven revisions of the sync design before the provider rate-limited an agent and the run ended with the artifacts mostly written.',
      chapters: [
        { eventId: at(0), title: 'Team assembles', detail: 'The Producer hires five specialists and sets the plan.' },
        { eventId: at(120), title: 'First design', detail: 'Oscillator Smith publishes the first band-limited design.' },
        { eventId: at(300), title: 'Sync revisions', detail: 'The Reviewer and the Auditor push the sync design through three rounds.' },
        { eventId: at(480), title: 'The owner is asked', detail: 'An agent stops to ask the owner which approach to take.' },
        { eventId: at(650), title: hostile ? HOSTILE.img : 'Code lands', detail: hostile ? ATTACK : 'The Coder writes the header and the implementation.' },
        { eventId: 999999, title: 'A chapter the log never had', detail: 'dropped' },
        { eventId: events.at(-1).id, title: 'Provider gives out', detail: 'A 429 with retries exhausted ends the run.' },
      ],
      agents: b.nodes.slice(0, 3).map((n, k) => ({ nodeId: n.id, takeaway: ['Kept the plan moving and asked the owner the one question that mattered.', 'Wrote and revised the oscillator design through five versions.', 'Reviewed every revision and found the sync overflow.'][k] })),
    };
  }
  return b;
}

export const emptyBundle = () => {
  const b = realRun();
  return { ...b, events: [], nodes: [], summary: null, inProgress: false, run: { ...b.run, status: 'RUNNING', spent: 0, totalTokens: 0, reason: null } };
};

function main() {
  const out = join(here, '..', 'dist');
  mkdirSync(out, { recursive: true });
  const page = buildPlayer();
  const write = (name, bundle) => { writeFileSync(join(out, name), embedBundle(page, JSON.stringify(bundle))); console.log('dist/' + name); };
  write('demo.html', demoBundle());
  write('demo-unfinished.html', demoBundle({ inProgress: true, summary: false }));
  write('empty.html', emptyBundle());
  write('hostile.html', demoBundle({ hostile: true }));
  write('fresh-summary.html', demoBundle({ stale: false }));
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) main();
