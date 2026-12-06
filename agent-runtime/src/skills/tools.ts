import { tool } from '@openrouter/agent';
import { z } from 'zod';
import {
  STRICT_MODE_TEMPERATURE,
  ensureSkillGuidance,
  injectSkillsIntoInput,
  isSkillLoaded,
  resolveSkillOptions,
} from './context-injection.ts';
import {
  extractSkillDescription,
  hasSkillConfig,
  matchesSkillCategory,
} from './repository.ts';
import type { SkillDefinition, SkillRepository } from './types.ts';

export interface SkillToolFactoryOptions {
  /** Whether the active model accepts a temperature parameter (defaults to true). */
  readonly supportsTemperature?: boolean;
}

function formatAvailableSkills(repository: SkillRepository): string {
  const skills = repository.listAll();
  if (skills.length === 0) return 'none configured';
  return skills
    .map(skill => `${skill.name}: ${extractSkillDescription(skill)}`)
    .join('\n');
}

function resolveRequestedSkills(
  repository: SkillRepository,
  names: readonly string[],
): SkillDefinition[] {
  const seen = new Set<string>();
  const found: SkillDefinition[] = [];
  for (const name of names) {
    if (seen.has(name)) continue;
    seen.add(name);
    const skill = repository.get(name);
    if (skill) found.push(skill);
  }
  return found;
}

const skillOptionsSchema = z.object({
  verbosity: z.enum(['minimal', 'normal', 'detailed']).default('normal'),
  strictMode: z.boolean().default(false),
  outputFormat: z.enum(['json', 'markdown', 'plain']).default('markdown'),
});

/**
 * Basic single-skill loader (`Skill`) demonstrating idempotent context injection
 * via `nextTurnParams.input`.
 */
export function createSkillTool(repository: SkillRepository) {
  return tool({
    name: 'Skill',
    description: `Load a specialized skill to enhance the assistant's capabilities.
Available skills:
${formatAvailableSkills(repository)}
Each skill provides domain-specific instructions and capabilities.`,
    inputSchema: z.object({
      type: z.string().describe("The skill type to load (e.g., 'pdf-processing')"),
    }),
    outputSchema: z.string(),
    nextTurnParams: {
      input: (params, context) => {
        const skill = repository.get(params.type);
        if (!skill) return context.input;
        return injectSkillsIntoInput(context.input, [skill]);
      },
      instructions: (params, context) => {
        if (!repository.get(params.type)) return context.instructions;
        return ensureSkillGuidance(context.instructions);
      },
    },
    execute: async (params, context) => {
      if (isSkillLoaded(context?.turnRequest?.input, params.type)) {
        return `Skill ${params.type} is already loaded`;
      }

      if (!repository.get(params.type)) {
        const available = repository.listNames();
        return `Skill "${params.type}" not found. Available skills: ${available.join(', ') || 'none'}`;
      }

      return `Launching skill ${params.type}`;
    },
  });
}

/**
 * Multi-skill loader (`load_skills`) that loads multiple skills in a single call.
 */
export function createMultiSkillTool(repository: SkillRepository) {
  return tool({
    name: 'load_skills',
    description: 'Load multiple skills at once for complex tasks.',
    inputSchema: z.object({
      skills: z.array(z.string()).describe('Array of skill names to load'),
    }),
    outputSchema: z.object({
      loaded: z.array(z.string()),
      failed: z.array(
        z.object({
          name: z.string(),
          reason: z.string(),
        }),
      ),
    }),
    nextTurnParams: {
      input: (params, context) => {
        const found = resolveRequestedSkills(repository, params.skills);
        return injectSkillsIntoInput(context.input, found);
      },
      instructions: (params, context) => {
        const found = resolveRequestedSkills(repository, params.skills);
        return found.length > 0
          ? ensureSkillGuidance(context.instructions)
          : context.instructions;
      },
    },
    execute: async ({ skills }) => {
      const seen = new Set<string>();
      const loaded: string[] = [];
      const failed: Array<{ name: string; reason: string }> = [];

      for (const skillName of skills) {
        if (seen.has(skillName)) continue;
        seen.add(skillName);

        if (repository.get(skillName)) {
          loaded.push(skillName);
        } else {
          failed.push({ name: skillName, reason: 'Skill not found' });
        }
      }

      return { loaded, failed };
    },
  });
}

/**
 * Configurable skill loader (`configure_skill`) supporting verbosity, strict mode
 * (which lowers temperature to 0.3 on subsequent turns), and output format options.
 */
export function createConfigurableSkillTool(
  repository: SkillRepository,
  factoryOptions: SkillToolFactoryOptions = {},
) {
  const supportsTemperature = factoryOptions.supportsTemperature ?? true;

  return tool({
    name: 'configure_skill',
    description: 'Load a skill with custom configuration options.',
    inputSchema: z.object({
      skillName: z.string().describe('The skill name to load'),
      options: skillOptionsSchema.optional(),
    }),
    outputSchema: z.object({
      status: z.enum(['loaded', 'already_loaded', 'not_found']),
      message: z.string(),
      configuration: z.record(z.string(), z.unknown()).optional(),
    }),
    strict: false,
    nextTurnParams: {
      input: (params, context) => {
        const skill = repository.get(params.skillName);
        if (!skill) return context.input;
        return injectSkillsIntoInput(
          context.input,
          [skill],
          resolveSkillOptions(params.options),
        );
      },
      temperature: (params, context) => {
        if (!supportsTemperature) return context.temperature;
        const skill = repository.get(params.skillName);
        if (skill && params.options?.strictMode) {
          return STRICT_MODE_TEMPERATURE;
        }
        return context.temperature;
      },
      instructions: (params, context) => {
        if (!repository.get(params.skillName)) return context.instructions;
        return ensureSkillGuidance(context.instructions);
      },
    },
    execute: async ({ skillName, options }, context) => {
      if (!repository.get(skillName)) {
        return {
          status: 'not_found' as const,
          message: `Skill "${skillName}" not found`,
        };
      }

      const configuration = resolveSkillOptions(options);
      if (isSkillLoaded(context?.turnRequest?.input, skillName)) {
        return {
          status: 'already_loaded' as const,
          message: `Skill "${skillName}" is already loaded`,
          configuration,
        };
      }

      return {
        status: 'loaded' as const,
        message: `Skill "${skillName}" loaded with configuration`,
        configuration,
      };
    },
  });
}

/**
 * Skill discovery tool (`list_skills`) listing available skills with descriptions
 * and optional category filtering.
 */
export function createSkillDiscoveryTool(repository: SkillRepository) {
  return tool({
    name: 'list_skills',
    description: 'List all available skills with their descriptions.',
    inputSchema: z.object({
      category: z.string().optional().describe('Filter by category'),
    }),
    outputSchema: z.object({
      skills: z.array(
        z.object({
          name: z.string(),
          description: z.string(),
          hasConfig: z.boolean(),
        }),
      ),
      totalCount: z.number(),
    }),
    strict: false,
    execute: async ({ category }) => {
      const matched = repository
        .listAll()
        .filter(skill => matchesSkillCategory(skill, category))
        .map(skill => ({
          name: skill.name,
          description: extractSkillDescription(skill),
          hasConfig: hasSkillConfig(skill),
        }));

      return {
        skills: matched,
        totalCount: matched.length,
      };
    },
  });
}

export function createSkillToolsFromRepository(
  repository: SkillRepository,
  factoryOptions: SkillToolFactoryOptions = {},
) {
  return [
    createSkillTool(repository),
    createMultiSkillTool(repository),
    createConfigurableSkillTool(repository, factoryOptions),
    createSkillDiscoveryTool(repository),
  ] as const;
}
