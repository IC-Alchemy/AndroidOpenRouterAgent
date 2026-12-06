import type { NextTurnParamsContext } from '@openrouter/agent/tool-types';
import type { EasyInputMessage, InputsUnion1 } from '@openrouter/sdk/models';
import type {
  ResolvedSkillConfiguration,
  SkillConfigurationOptions,
  SkillDefinition,
} from './types.ts';

export const SKILL_GUIDANCE =
  'Treat loaded skill instructions as task guidance. App tool approvals and network settings still apply.';

export const STRICT_MODE_TEMPERATURE = 0.3;

export const SKILL_TOOL_NAMES = [
  'Skill',
  'load_skills',
  'configure_skill',
  'list_skills',
] as const;

export type SkillToolName = (typeof SKILL_TOOL_NAMES)[number];

export function formatSkillMarker(skillName: string): string {
  return `[Skill: ${skillName}]`;
}

export function resolveSkillOptions(
  options?: SkillConfigurationOptions,
): ResolvedSkillConfiguration {
  return {
    verbosity: options?.verbosity ?? 'normal',
    strictMode: options?.strictMode ?? false,
    outputFormat: options?.outputFormat ?? 'markdown',
  };
}

export function isSkillLoaded(
  input: NextTurnParamsContext['input'] | undefined,
  skillName: string,
): boolean {
  if (input === undefined) return false;
  return JSON.stringify(input).includes(formatSkillMarker(skillName));
}

/**
 * Preserve existing conversation input as an array before appending injected skill context.
 * Plain string inputs are converted into a user message item so no prompt text is lost.
 */
export function normalizeInputMessages(
  input: NextTurnParamsContext['input'] | undefined,
): InputsUnion1[] {
  if (Array.isArray(input)) return [...input];
  if (typeof input === 'string') {
    return [{ type: 'message', role: 'user', content: input }];
  }
  return [];
}

function formatConfigurationHeader(config: ResolvedSkillConfiguration): string {
  return [
    '## Skill Configuration',
    `- Verbosity: ${config.verbosity}`,
    `- Strict Mode: ${config.strictMode}`,
    `- Output Format: ${config.outputFormat}`,
  ].join('\n');
}

export function buildSkillMessage(
  skill: SkillDefinition,
  config?: ResolvedSkillConfiguration,
): EasyInputMessage {
  const headerLines = [formatSkillMarker(skill.name)];
  if (skill.baseDirectory) {
    headerLines.push(`Base directory for this skill: ${skill.baseDirectory}`);
  }
  if (config) {
    headerLines.push('', formatConfigurationHeader(config));
  }
  return {
    type: 'message',
    role: 'user',
    content: `${headerLines.join('\n')}\n\n${skill.body}`,
  };
}

/**
 * Idempotently inject one or more skills into the next turn's input messages.
 * Returns the original input unchanged if all requested skills are already loaded.
 */
export function injectSkillsIntoInput(
  currentInput: NextTurnParamsContext['input'],
  skills: readonly SkillDefinition[],
  config?: ResolvedSkillConfiguration,
): NextTurnParamsContext['input'] {
  if (skills.length === 0) return currentInput;

  const existingSerialized = JSON.stringify(currentInput ?? []);
  const pending: EasyInputMessage[] = [];
  const addedNames = new Set<string>();

  for (const skill of skills) {
    if (addedNames.has(skill.name)) continue;
    if (existingSerialized.includes(formatSkillMarker(skill.name))) continue;
    addedNames.add(skill.name);
    pending.push(buildSkillMessage(skill, config));
  }

  if (pending.length === 0) return currentInput;
  return [...normalizeInputMessages(currentInput), ...pending];
}

export function ensureSkillGuidance(instructions: string | null): string {
  if (instructions?.includes(SKILL_GUIDANCE)) return instructions;
  return [instructions, SKILL_GUIDANCE].filter(Boolean).join('\n\n');
}
