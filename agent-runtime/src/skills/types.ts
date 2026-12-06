export type SkillVerbosity = 'minimal' | 'normal' | 'detailed';
export type SkillOutputFormat = 'json' | 'markdown' | 'plain';

export interface SkillConfigurationOptions {
  readonly verbosity?: SkillVerbosity;
  readonly strictMode?: boolean;
  readonly outputFormat?: SkillOutputFormat;
}

export type ResolvedSkillConfiguration = {
  readonly verbosity: SkillVerbosity;
  readonly strictMode: boolean;
  readonly outputFormat: SkillOutputFormat;
};

export interface SkillDefinition {
  readonly name: string;
  readonly description: string;
  readonly body: string;
  readonly pinned?: boolean;
  readonly baseDirectory?: string;
  readonly category?: string;
  readonly config?: Readonly<Record<string, unknown>>;
}

export interface SkillSummary {
  readonly name: string;
  readonly description: string;
  readonly hasConfig: boolean;
}

/**
 * Read-only skill source abstraction.
 * Decouples skill tools from storage (in-memory app skills vs. filesystem).
 */
export interface SkillRepository {
  listNames(): string[];
  get(name: string): SkillDefinition | undefined;
  listAll(): SkillDefinition[];
}

export interface SkillModelDetails {
  readonly tools?: boolean;
  readonly parameters?: readonly string[];
}

export interface SkillSystemOptions {
  readonly skills?: readonly SkillDefinition[];
  readonly model?: string;
  readonly modelDetails?: Readonly<Record<string, SkillModelDetails | undefined>>;
  readonly sdk?: {
    readonly discoverSkills?: boolean;
  };
}
