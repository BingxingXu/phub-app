import { copyFile, mkdir, readFile, writeFile } from 'node:fs/promises';
import { join } from 'node:path';

// Native resource generation is a build step. No filesystem or JSON access on the UI thread.
const shared = new URL('../shared/design/', import.meta.url);
const design = JSON.parse(await readFile(new URL('host-design.json', shared), 'utf8'));
const res = process.argv[2];
if (!res) throw new Error('Expected an Android resource directory');
const resourceName = (key) => 'host_' + key.replace(/[A-Z]/g, c => '_' + c.toLowerCase());
const colors = (palette) => Object.entries(palette).map(([key, value]) => {
  if (!/^#[a-f\d]{6}$/i.test(value)) throw new Error(`Invalid host color: ${key}`);
  return `  <color name="${resourceName(key)}">${value}</color>`;
});
async function values(qualifier, entries) {
  const dir = join(res, qualifier);
  await mkdir(dir, { recursive: true });
  await writeFile(join(dir, 'host_design.xml'), `<resources>\n${entries.join('\n')}\n</resources>\n`);
}
const gradient = Object.fromEntries(design.primaryGradient.map((value, index) => [`primary_${index}`, value]));
await values('values', [...colors(design.light), ...colors(gradient),
  `  <integer name="host_market_cover_aspect">${design.marketArtwork.coverAspect}</integer>`]);
await values('values-night', colors(design.dark));
const drawables = join(res, 'drawable-nodpi');
await mkdir(drawables, { recursive: true });
for (const preset of design.marketArtwork.presets) {
  for (const role of ['icon', 'cover']) {
    await copyFile(new URL(`market-art/${preset}-${role}.png`, shared), join(drawables, `market_${preset}_${role}.png`));
  }
}
