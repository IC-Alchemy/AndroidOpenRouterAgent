import { tool } from '@openrouter/agent';
import { z } from 'zod';
import { parseUrlTemplate } from './webhook.mjs';

const brief = text => String(text ?? '').replace(/\s+/g, ' ').trim().slice(0, 120);

function webhookSummary(spec) {
  try {
    const parsed = parseUrlTemplate(spec.value);
    return { host: parsed.host, method: spec.method || 'POST', params: parsed.params, saveFiles: spec.saveFiles === true };
  } catch {
    return { problem: 'The URL is not valid.' };
  }
}

/**
 * A read-only listing of what this run can use, so the model does not have to guess its own surface: the custom tools
 * and skills that are on, the other tools by name, and the run limits. It lists the tool list as it stands when called.
 */
export function agentResourcesTool(options, liveTools) {
  return tool({
    name: 'list_agent_resources',
    description: 'List the tools, custom tools, skills and run limits available in this run. Use it before guessing what you can do.',
    inputSchema: z.object({}),
    execute: async () => {
      const functions = liveTools.map(item => item.function?.name).filter(Boolean);
      const server = liveTools.map(item => item.config?.type).filter(Boolean);
      const custom = (options.customTools ?? []).map(spec => ({
        name: spec.name, handler: spec.handler, description: brief(spec.description),
        ...(spec.handler === 'webhook' && webhookSummary(spec)),
      }));
      return {
        customTools: custom,
        skills: (options.skills ?? []).map(skill => ({ name: skill.name, description: brief(skill.description), pinned: skill.pinned === true })),
        appTools: functions.filter(name => !custom.some(item => item.name === name)),
        serverTools: server,
        limits: { maxSteps: options.maxSteps ?? null, maxCostDollars: options.maxCost ?? null },
        note: 'Saved tools and skills change on the next message, not this one.',
      };
    },
  });
}
