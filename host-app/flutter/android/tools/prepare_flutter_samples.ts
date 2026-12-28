// From phub-app: bun host-app/flutter/android/tools/prepare_flutter_samples.ts [workspace]
// The optional workspace supplies a populated miniapps submodule and installed Workbench dependencies.
import { previewInputs } from './preview_inputs';
import { createHash } from 'node:crypto';
import { cp, mkdir, mkdtemp, readFile, rename, rm, symlink, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';

const repo = resolve(import.meta.dir, '../../../../..');
const workspace = resolve(Bun.argv[2] ?? repo);
const workbench = join(workspace, 'workbench');
const { buildGame } = await import(join(workbench, 'server/game-builder.ts'));
const { ProjectFiles } = await import(join(workbench, 'server/projects.ts'));
const generated = resolve(import.meta.dir, '../app/build/generated');
const target = join(generated, 'flutter-samples');
await mkdir(generated, { recursive: true });
const stage = await mkdtemp(join(generated, '.flutter-samples-'));

async function pack(runtime: string, directory: string, paths: string[]) {
  const root = join(stage, 'assets/apps', runtime);
  await mkdir(join(root, 'files'), { recursive: true });
  const index = [];
  for (const path of paths.toSorted()) {
    const data = await readFile(join(directory, path));
    if (!data.length) throw new Error('Empty sample file: ' + path);
    await writeFile(join(root, 'files', path), data);
    index.push([path, data.length, createHash('sha256').update(data).digest('hex')]);
  }
  await writeFile(join(root, 'index.json'), JSON.stringify(index));
  console.log(runtime, index);
}

async function buildLynx(name: string, dest: string) {
  const project = join(stage, 'sources', dest);
  const source = join(workspace, 'miniapps', name);
  for (const name of ['src', 'package.json', 'tsconfig.json', 'lynx.config.ts', 'workbench-entry.tsx', 'workbench-base.css']) {
    await cp(join(source, name), join(project, name), { recursive: true });
  }
  // Use the project's trusted wrapper and compiler. Never include the browser bundle.
  await symlink(join(workbench, 'node_modules'), join(project, 'node_modules'), 'dir');
  const build = Bun.spawn([process.execPath, '--bun', 'node_modules/@lynx-js/rspeedy/bin/rspeedy.js', 'build'], {
    cwd: project, stdout: 'inherit', stderr: 'inherit',
  });
  if (await build.exited !== 0) throw new Error('Lynx compilation failed');
  const dist = join(project, 'dist');
  await cp(join(project, 'src/app.json'), join(dist, 'app.json'));
  await pack(dest, dist, ['main.lynx.bundle', 'app.json']);

}

async function buildWeb(name: string, dest: string) {
  const html = join(stage, 'sources', dest);
  const game = join(stage, 'compiled', dest);
  await mkdir(html,{recursive:true});
  await cp(join(workspace, 'examples/minigames', name, 'index.html'), join(html, 'index.html'));
  const result = await buildGame({
    files: new ProjectFiles(html, stage, 'minigame'), output: game,
    signal: new AbortController().signal, log: console.log,
  });
  if (result.spec.miniGame.mode !== 'html' || !result.spec.miniGame.webOnly) {
    throw new Error('Expected a Web MiniGame');
  }
  await pack(dest, game, result.paths);
}

try {
  const catalog = JSON.parse(await readFile(join(workspace, 'tools/distribution/preview-catalog.json'), 'utf8'));
  const android = [];
  await mkdir(join(stage,'assets/apps'),{recursive:true});
  for (const {source,...entry} of previewInputs(catalog)) {
    const build = entry.runtime === 'lynx' ? buildLynx : buildWeb;
    await build(source, join(entry.runtime,entry.id));
    android.push({...entry, layout:2});
  }
  await writeFile(join(stage,'assets/apps/catalog.json'),JSON.stringify(android));
  await rm(target, { recursive: true, force: true });
  await rename(join(stage, 'assets'), target);
  console.log(target);
} finally {
  await rm(stage, { recursive: true, force: true });
}
