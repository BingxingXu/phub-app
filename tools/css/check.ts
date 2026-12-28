import { validateSource } from './contract.ts';

// NDJSON would be overkill: one request per invocation, JSON in and JSON out.
// The Go server owns auth, quotas and HTTP status; this helper only parses.
try {
  const chunks: Uint8Array[] = [];
  for await (const chunk of Bun.stdin.stream()) chunks.push(chunk);
  const input = JSON.parse(Buffer.concat(chunks.map((chunk) => Buffer.from(chunk))).toString('utf8')) as {
    path?: unknown;
    content?: unknown;
  };
  if (typeof input.path !== 'string' || typeof input.content !== 'string') {
    throw new Error('path and content must be strings');
  }
  process.stdout.write(JSON.stringify({ diagnostics: validateSource(input.path, input.content) }));
} catch (error) {
  process.stderr.write(error instanceof Error ? error.message : String(error));
  process.exit(1);
}
