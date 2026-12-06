import type { SkillDefinition, SkillRepository } from './types.ts';

const DESCRIPTION_LIMIT = 100;

/**
 * Reject empty, relative, or path-traversal skill names coming from untrusted input.
 */
export function isValidSkillName(name: string): boolean {
  if (!name || name === '.' || name === '..') return false;
  if (name.includes('/') || name.includes('\\') || name.includes('\0')) return false;
  return name.trim() === name;
}

/**
 * Extract a concise single-line summary for skill discovery.
 * Falls back to the first non-heading paragraph in the Markdown body when description is blank.
 */
export function extractSkillDescription(skill: SkillDefinition): string {
  const explicit = skill.description?.trim();
  if (explicit) return explicit.slice(0, DESCRIPTION_LIMIT);

  const lines = skill.body.split(/\r?\n/).map(line => line.trim()).filter(Boolean);
  const firstParagraph = lines.find(line => !line.startsWith('#')) ?? 'No description';
  return firstParagraph.slice(0, DESCRIPTION_LIMIT);
}

export function hasSkillConfig(skill: SkillDefinition): boolean {
  return Boolean(skill.config && Object.keys(skill.config).length > 0);
}

export function matchesSkillCategory(skill: SkillDefinition, category?: string): boolean {
  const query = category?.trim().toLowerCase();
  if (!query) return true;
  if (skill.category?.trim()) {
    return skill.category.trim().toLowerCase() === query;
  }
  return (
    skill.name.toLowerCase().includes(query) ||
    extractSkillDescription(skill).toLowerCase().includes(query)
  );
}

/**
 * Browser/WebView-safe in-memory SkillRepository backed by skills provided at runtime.
 */
export function createMemorySkillRepository(skills: readonly SkillDefinition[] = []): SkillRepository {
  const byName = new Map<string, SkillDefinition>();
  for (const skill of skills) {
    if (!skill || !isValidSkillName(skill.name) || byName.has(skill.name)) continue;
    byName.set(skill.name, skill);
  }

  return {
    listNames(): string[] {
      return [...byName.keys()];
    },
    get(name: string): SkillDefinition | undefined {
      if (!isValidSkillName(name)) return undefined;
      return byName.get(name);
    },
    listAll(): SkillDefinition[] {
      return [...byName.values()];
    },
  };
}
