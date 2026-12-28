import { pluginReactLynx } from '@lynx-js/react-rsbuild-plugin';
import { defineConfig } from '@lynx-js/rspeedy';

export default defineConfig({
  plugins: [pluginReactLynx()],
  // The trusted wrapper imports the immutable base stylesheet before src/index,
  // for both the native and web environments.
  source: { entry: { main: './workbench-entry.tsx' } },
  environments: {
    // Native has no browser script location. Keep resource ZIPs relocatable.
    lynx: { output: { assetPrefix: './' } },
    // The Web runtime evaluates the bundle away from its URL; set a per-build
    // prefix instead of discovering it relative to the runtime's own JS chunks.
    web: { output: { assetPrefix: process.env.LYNX_WEB_ASSET_PREFIX || './' } },
  },
  output: { sourceMap: false },
});
