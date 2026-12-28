import ts from 'typescript';
import { SERVICE_ERROR_CODES } from '../shared/contracts/miniservice';

// MiniApps can import only project-local files and do not need the validators.
// Copy type declarations from the contract without emitting runtime code.
export function serviceTypes(source: string): string {
  const file = ts.createSourceFile('miniservice.ts', source, ts.ScriptTarget.Latest);
  const declarations = new Map<string, string>();
  for (const node of file.statements) {
    if (ts.isInterfaceDeclaration(node) || ts.isTypeAliasDeclaration(node)) {
      declarations.set(node.name.text, node.getText(file));
    }
  }
  const names = [
    'ServiceOutcome', 'ServiceError', 'ServiceInstallationStatusValue',
    'ServiceInstallationStatus', 'ServiceInstallation', 'ServiceSubscription',
    'ServiceEvent', 'ServiceAbortSignal', 'SessionOpenOptions', 'SessionServiceHandle',
    'ServiceHandle', 'HostServiceSDK',
  ];
  const codes = Object.values(SERVICE_ERROR_CODES).map(code => "  | '" + code + "'").join('\n');
  return [
    '// Generated from shared/contracts/miniservice.ts by bun run sdk:sync. Do not edit.',
    'export type ServiceErrorCode =\n' + codes + ';',
    ...names.map(name => {
      const declaration = declarations.get(name);
      if (!declaration) throw Error('Missing public service type: ' + name);
      return declaration;
    }),
  ].join('\n\n') + '\n';
}
