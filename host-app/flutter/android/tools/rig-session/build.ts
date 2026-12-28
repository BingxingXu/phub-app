// Run with Bun before building the instrumentation APK. No production assets.
import { join } from 'node:path';
import { mkdir } from 'node:fs/promises';
import assert from 'node:assert/strict';

const target = join(import.meta.dir, '../../app/src/androidTest/assets/rig-session');
const result = await Bun.build({
  entrypoints: [join(import.meta.dir, 'radio.ts')],
  format: 'esm', target: 'browser', minify: true, throw: true,
});
assert.equal(result.outputs.length, 1);
const bundle = result.outputs[0];
// Exercise the bundled module itself with representative legal choices.
// This smoke check does not supply any decisions to the device test.
const code = await bundle.text();
const module = await import('data:text/javascript;base64,' + Buffer.from(code).toString('base64'));
const service = module.createService().methods;
const spec = service.spec();
assert.equal(spec.rulesVersion, 'radio-v1');
for (const last of [false, true]) {
  const history = { spec, revision: 0, records: [] as unknown[] };
  for (let revision = 0; revision < 9; ++revision) {
    const { actors, inputs, turnId } = service.collect(history);
    assert.equal(actors.length, revision === 8 ? 4 : 1);
    const choices = Object.fromEntries(actors.map((seat: string) => {
      const action = inputs[seat].actions.at(last ? -1 : 0);
      return [seat, { actionId: action.id, ...(action.lineIds ? { lineId: action.lineIds[0] } : {}) }];
    }));
    const { publicEvents } = service.step({ ...history, choices });
    history.records.push({ revision: ++history.revision, turnId, choices, publicEvents });
  }
  assert.equal(service.status(history).finished, true);
}
await mkdir(target, { recursive: true });
await Bun.write(join(target, 'radio.js'), bundle);
console.log('Silent Seven QuickJS test module ready:', bundle.size, 'bytes');
