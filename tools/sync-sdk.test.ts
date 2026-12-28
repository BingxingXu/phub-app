import { expect, test } from 'bun:test';
import { cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { syncSdk } from './sync-sdk';
import { validateSource } from './css/contract';

const repo = resolve(import.meta.dir, '..');

test('standalone checkout checks drift without writing through symlinks', () => {
  const root = mkdtempSync(join(tmpdir(), 'phub-sync-'));
  try {
    const at = (file: string) => join(root, file);
    cpSync(join(repo, 'shared/contracts'), at('shared/contracts'), { recursive: true });
    cpSync(join(repo, 'sdk/miniapp/src'), at('sdk/miniapp/src'), { recursive: true });
    const mirror = at('sdk/miniapp/src/miniservice-contract.ts');
    writeFileSync(mirror, 'stale');
    const drift = syncSdk(root, true);
    expect(drift).toContain('sdk/miniapp/src/miniservice-contract.ts');
    expect(readFileSync(mirror, 'utf8')).toBe('stale');
    expect(syncSdk(root, false)).toEqual(drift);
    expect(readFileSync(mirror, 'utf8')).toContain('export interface HostServiceSDK');
    expect(readFileSync(mirror, 'utf8')).not.toContain('validateServiceManifest');
    expect(syncSdk(root, true)).toEqual([]);
    expect(syncSdk(root, false)).toEqual([]);
    expect(existsSync(at('workbench'))).toBe(false);
    rmSync(mirror);
    symlinkSync(at('sdk/miniapp/src/host.ts'), mirror);
    expect(() => syncSdk(root, false)).toThrow('symlink');
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('style checker uses the shared Lynx property set', () => {
  expect(validateSource('src/test.css', '.demo { width: 24px; }')).toEqual([]);
  expect(validateSource('src/test.css', '.demo { invented-property: 1; }').length).toBeGreaterThan(0);
});
