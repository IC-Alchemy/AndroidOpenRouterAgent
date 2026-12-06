import test from 'node:test';
import assert from 'node:assert/strict';
import { sdkParameters, withVariant } from '../src/customization.mjs';

const details = { 'a/m': { tools: true, parameters: [] }, 'b/f': { tools: true, parameters: [] } };
const call = sdk => sdkParameters({ model: 'a/m', modelDetails: details, sdk }, true);

test('routing variants are added to every model ID that is sent', () => {
  assert.equal(call({ routingVariant: 'floor' }).model, 'a/m:floor');
  assert.equal(call({}).model, 'a/m');
  assert.deepEqual(call({ routingVariant: 'nitro', fallbackModels: 'b/f' }).models({}), ['a/m:nitro', 'b/f:nitro']);
  assert.equal(call({ routingVariant: 'exacto', followUpModel: 'b/f' }).model({ numberOfTurns: 1 }), 'b/f:exacto');
});

test('a variant replaces another sorting variant and keeps catalog suffixes', () => {
  assert.equal(withVariant('a/m:free', 'nitro'), 'a/m:free:nitro');
  assert.equal(withVariant('a/m:floor', 'exacto'), 'a/m:exacto');
  assert.equal(withVariant('a/m', 'unknown'), 'a/m');
});

test('built-in dynamic parameters steady the finish in the final stretch', () => {
  const details = { 'a/m': { tools: true, parameters: ['temperature'] } };
  const call = sdk => sdkParameters({ model: 'a/m', modelDetails: details, sdk, maxSteps: 20,
    instructions: 'Base.', temperature: 1 }, true);
  // Early turns: no wrap-up, temperature as set.
  assert.equal(call({}).instructions({ numberOfTurns: 0 }), 'Base.');
  assert.equal(call({}).temperature({ numberOfTurns: 0 }), 1);
  // Final stretch (steps 18-20 of 20): wrap-up guidance appears, temperature cools 15%.
  assert.match(call({}).instructions({ numberOfTurns: 17 }), /almost out of steps/);
  assert.equal(call({}).temperature({ numberOfTurns: 17 }), 0.85);
  // A configured follow-up temperature wins over the built-in nudge.
  assert.equal(call({ followUpTemperature: 0.5 }).temperature({ numberOfTurns: 17 }), 0.5);
});

test('built-in wrap-up needs a step limit and tools', () => {
  const details = { 'a/m': { tools: true, parameters: [] } };
  assert.equal(sdkParameters({ model: 'a/m', modelDetails: details, sdk: {}, instructions: 'Base.' }, true)
    .instructions({ numberOfTurns: 99 }), 'Base.');
  assert.equal(sdkParameters({ model: 'a/m', modelDetails: details, sdk: {}, maxSteps: 20, instructions: 'Base.' }, false)
    .instructions({ numberOfTurns: 19 }), 'Base.');
});

test('provider filters and thresholds become provider preferences', () => {
  const { provider } = call({ providerSort: 'throughput', sortPartition: 'none', zdr: true, distillableText: true,
    quantizations: 'fp8, bf16', minThroughput: 50, maxLatency: 2.5, maxPromptPrice: 1, maxCompletionPrice: 4 });
  assert.deepEqual(provider({}), {
    sort: { by: 'throughput', partition: 'none' }, zdr: true, enforceDistillableText: true,
    quantizations: ['fp8', 'bf16'], preferredMinThroughput: 50, preferredMaxLatency: 2.5,
    maxPrice: { prompt: '1', completion: '4' },
  });
  assert.equal(call({ providerSort: 'price' }).provider({}).sort, 'price');
  assert.equal(call({}).provider({}), undefined);
});
