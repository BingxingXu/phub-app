import ts from 'typescript';
import { join } from 'node:path';
import { expect, test } from 'bun:test';
import { AGENT_PROTOCOL_VERSION, MAX_AGENT_ACTIONS, MAX_AGENT_INPUT_BYTES,
  MAX_AGENT_REPLY_CODE_POINTS, validateChoice } from '../../sdk/miniapp/src/host-agent';
import { generateServiceTypes } from '../../sdk/miniservice/service-codegen';
import template from '../../sdk/miniservice/template/api.json';
import { MAX_SERVICE_FILES, MAX_SERVICE_MANIFEST_BYTES, MAX_SERVICE_MESSAGE_BYTES,
  MAX_SERVICE_PACKAGE_BYTES, SERVICE_PROTOCOL_VERSION, SERVICE_RUNTIME_ABI,
  validateServiceApiContract, validateServiceManifest, validateWireRequest } from '../contracts/miniservice';
import agent from './agent/v1.json';
import manifest from './miniservice/v1.json';

test('the host and public SDK agree on Agent v1 budgets and legal choices', () => {
  expect(agent.protocolVersion).toBe(AGENT_PROTOCOL_VERSION);
  expect(agent.limits).toEqual({ maxActions: MAX_AGENT_ACTIONS,
    maxObservationActionBytes: MAX_AGENT_INPUT_BYTES, maxReplyCodePoints: MAX_AGENT_REPLY_CODE_POINTS });
  const input = { ...agent.lines, expression: 'lines' as const };
  expect(validateChoice(input, agent.choice)).toEqual(agent.choice);
  expect(() => validateChoice(input, { ...agent.choice, lineId: 'C21' })).toThrow();
});

test('MiniService v1 package and wire limits stay compatible with native hosts', () => {
  expect([SERVICE_PROTOCOL_VERSION, SERVICE_RUNTIME_ABI]).toEqual([1, 'phub-service-js-v1']);
  expect([MAX_SERVICE_FILES, MAX_SERVICE_PACKAGE_BYTES, MAX_SERVICE_MANIFEST_BYTES, MAX_SERVICE_MESSAGE_BYTES])
    .toEqual([16, 2097152, 65536, 65536]);
  expect(validateServiceManifest(manifest).ok).toBe(true);
  const file = manifest.files[0];
  for (const invalid of [
    { ...manifest, schemaVersion: 2 },
    { ...manifest, files: [{ ...file, path: '../service.js' }, ...manifest.files.slice(1)] },
    { ...manifest, files: [{ ...file, bytes: MAX_SERVICE_PACKAGE_BYTES }, ...manifest.files.slice(1)] },
  ]) expect(validateServiceManifest(invalid).ok).toBe(false);
  const call = { protocolVersion: 1, operation: 'invoke', requestId: manifest.buildId,
    sessionId: manifest.releaseId, method: 'getState', params: {}, deadlineMs: 1000 };
  expect(validateWireRequest(call).ok).toBe(true);
  expect(validateWireRequest({ ...call, protocolVersion: 2 }).ok).toBe(false);
  expect(validateWireRequest({ ...call, params: '汉'.repeat(22000) }).ok).toBe(false);
});

test('service types come only from declared business methods', async () => {
  const api = validateServiceApiContract(template);
  if (!api.ok) throw Error(api.errors.join(', '));
  const generated = generateServiceTypes(api.value);
  expect(generated).toContain('getState');
  expect(generated).toContain('stop');
  const js = new Bun.Transpiler({ loader: 'ts' }).transformSync(generated);
  const { createServiceClient } = await import('data:text/javascript;base64,' + Buffer.from(js).toString('base64'));
  const client = createServiceClient({ invoke: ({ method }: { method: string }) => method });
  expect(Object.keys(client).sort()).toEqual(Object.keys(template.methods).sort());
  expect(await client.getState({})).toBe('getState');
  expect(await client.getState({}, { method: 'writeGatt' })).toBe('getState');
  expect(() => client.writeGatt({})).toThrow(TypeError);
  expect(validateServiceApiContract({ ...template, methods: { ...template.methods, bogus: {} } }).ok).toBe(false);
});

test('generated clients compile with both public handles and legacy hosts', () => {
  const api = validateServiceApiContract(template);
  if (!api.ok) throw Error(api.errors.join(', '));
  const source = generateServiceTypes(api.value) + `
    import type { HostServiceSDK, SessionOpenOptions } from '../../sdk/miniapp/src/miniservice-contract';
    declare const oldHost: Omit<HostServiceSDK, 'openSession'>;
    const sdk: HostServiceSDK = oldHost;
    async function useServices(options: SessionOpenOptions) {
      const device = await sdk.open(options);
      const id: string = device.deviceId;
      await device.acquireControl();
      await device.releaseControl();
      createServiceClient(device).getState({});
      if (!sdk.openSession) return;
      const session = await sdk.openSession(options);
      createServiceClient(session).getState({});
      // @ts-expect-error A session has no device identity.
      session.deviceId;
      // @ts-expect-error A session has no physical lease.
      session.acquireControl();
    }
  `;
  const file = join(import.meta.dir, 'generated-client.ts');
  const options = { strict: true, noEmit: true, skipLibCheck: true, types: [],
    module: ts.ModuleKind.Preserve, target: ts.ScriptTarget.ES2022 };
  const host = ts.createCompilerHost(options);
  const read = host.readFile;
  host.readFile = path => path === file ? source : read(path);
  const program = ts.createProgram([file], options, host);
  expect(ts.getPreEmitDiagnostics(program).map(d => d.messageText)).toEqual([]);
});
