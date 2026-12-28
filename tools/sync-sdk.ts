import { serviceTypes } from './service-types';
import { resolve } from 'node:path';
import { copier } from './copier';

export function syncSdk(root: string, check: boolean) {
  const {changes, copy} = copier(root, check);
  copy('shared/contracts/miniservice.ts', 'sdk/miniapp/src/miniservice-contract.ts', serviceTypes);
  copy('shared/contracts/agent-context.ts', 'sdk/miniapp/src/host-agent-context.ts');
  copy('shared/contracts/agent-context.ts', 'sdk/minigame/src/agent-context.ts');

  copy('shared/contracts/auth.ts', 'sdk/miniapp/src/host-auth.ts');
  copy('shared/contracts/auth.ts', 'sdk/minigame/src/auth.ts');
  return changes;
}

if (import.meta.main) {
  const args = process.argv.slice(2);
  if (args.length && (args.length !== 1 || args[0] !== '--check')) throw Error('Usage: bun tools/sync-sdk.ts [--check]');
  const check = args.length === 1;
  const changes = syncSdk(resolve(import.meta.dir, '..'), check);
  if (check && changes.length) {
    console.error('SDK copies differ. Run bun run sdk:sync\n' + changes.join('\n'));
    process.exitCode = 1;
  } else console.log(check ? 'SDK copies match' : 'Updated SDK files: ' + changes.length);
}
