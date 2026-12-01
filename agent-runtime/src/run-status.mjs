import { z } from 'zod';

// A one-line status stamped on every client-side tool result, so the model sees how much of its budget is left:
// [step 7/20 · $0.14/$0.50 · 3m12s]. It goes on the end of results, not in the instructions, so prompt caching holds.

export function formatDuration(ms) {
  const seconds = Math.max(0, Math.round(ms / 1000));
  return seconds < 60 ? `${seconds}s` : `${Math.floor(seconds / 60)}m${String(seconds % 60).padStart(2, '0')}s`;
}

export function formatStatus({ step, maxSteps, cost, maxCost, elapsedMs }) {
  const parts = [`step ${step}/${maxSteps}`];
  if (maxCost != null) parts.push(`$${cost.toFixed(2)}/$${Number(maxCost).toFixed(2)}`);
  else if (cost > 0) parts.push(`$${cost.toFixed(2)}`);
  parts.push(formatDuration(elapsedMs));
  return `[${parts.join(' · ')}]`;
}

/**
 * Wraps each tool that runs in this app so its result carries a status line: objects get a runStatus field, strings get
 * a trailing line. Server-side tools (shell, web search) run on OpenRouter and are left alone. Returns the same array.
 */
export function withRunStatus(tools, meter, options) {
  if (!options.maxSteps || options.sdk?.runFooter === false) return tools;
  const status = context => formatStatus({
    step: Math.min((context?.numberOfTurns ?? 0) + 1, options.maxSteps), maxSteps: options.maxSteps,
    cost: meter.cost + (meter.workerUsage?.cost ?? 0), maxCost: options.maxCost, elapsedMs: Date.now() - meter.started,
  });
  const stamp = (result, context) => {
    if (typeof result === 'string') return `${result}\n${status(context)}`;
    if (result && typeof result === 'object' && !Array.isArray(result)) return { ...result, runStatus: status(context) };
    return result;
  };
  for (const item of tools) {
    const fn = item?.function;
    if (typeof fn?.execute !== 'function') continue;
    const original = fn.execute;
    const schema = fn.outputSchema;
    // Output is validated against the schema, which would drop the extra field, so widen object schemas to allow it.
    if (schema && typeof schema.extend === 'function') {
      fn.outputSchema = schema.extend({ runStatus: z.string().optional() });
    }
    if (original.constructor?.name === 'AsyncGeneratorFunction') {
      fn.execute = async function* (args, context) {
        const iterator = original.call(this, args, context);
        let step = await iterator.next();
        while (!step.done) {
          yield step.value;
          step = await iterator.next();
        }
        return step.value === undefined ? undefined : stamp(step.value, context);
      };
    } else {
      fn.execute = async function (args, context) {
        return stamp(await original.call(this, args, context), context);
      };
    }
  }
  return tools;
}
