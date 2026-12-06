import { createMemorySkillRepository } from './repository.ts';
import { createSkillToolsFromRepository } from './tools.ts';
import type { SkillSystemOptions } from './types.ts';

export {
  SKILL_GUIDANCE,
  SKILL_TOOL_NAMES,
  STRICT_MODE_TEMPERATURE,
  buildSkillMessage,
  ensureSkillGuidance,
  formatSkillMarker,
  injectSkillsIntoInput,
  isSkillLoaded,
  normalizeInputMessages,
  resolveSkillOptions,
} from './context-injection.ts';
export type { SkillToolName } from './context-injection.ts';
export {
  createMemorySkillRepository,
  extractSkillDescription,
  hasSkillConfig,
  isValidSkillName,
  matchesSkillCategory,
} from './repository.ts';
export {
  createConfigurableSkillTool,
  createMultiSkillTool,
  createSkillDiscoveryTool,
  createSkillTool,
  createSkillToolsFromRepository,
} from './tools.ts';
export type { SkillToolFactoryOptions } from './tools.ts';
export type {
  ResolvedSkillConfiguration,
  SkillConfigurationOptions,
  SkillDefinition,
  SkillModelDetails,
  SkillOutputFormat,
  SkillRepository,
  SkillSummary,
  SkillSystemOptions,
  SkillVerbosity,
} from './types.ts';

/**
 * Create the complete suite of skill tools (`Skill`, `load_skills`, `configure_skill`,
 * `list_skills`) for an agent run, respecting discovery and model capability settings.
 */
export function createSkillTools(options: SkillSystemOptions) {
  if (
    options.sdk?.discoverSkills === false ||
    (options.model && options.modelDetails?.[options.model]?.tools === false)
  ) {
    return [];
  }

  const repository = createMemorySkillRepository(options.skills);
  if (repository.listNames().length === 0) {
    return [];
  }

  const activeDetails = options.model ? options.modelDetails?.[options.model] : undefined;
  const supportsTemperature =
    !activeDetails?.parameters || activeDetails.parameters.includes('temperature');

  return [...createSkillToolsFromRepository(repository, { supportsTemperature })];
}
