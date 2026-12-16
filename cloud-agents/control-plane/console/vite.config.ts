import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';
import { fileURLToPath, URL } from 'node:url';

export default defineConfig({
  plugins: [react(), tailwindcss()],
  resolve: {
    alias: {
      '@saa/runtime-sdk': fileURLToPath(new URL('../../../sdk/agent/runtime-ts/src/index.ts', import.meta.url)),
      '@saa/protocol': fileURLToPath(new URL('../../../runtime/protocol/src/index.ts', import.meta.url)),
      '@saa/agent-sdk': fileURLToPath(new URL('../../../sdk/agent/typescript/src/index.ts', import.meta.url)),
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  build: {
    outDir: '../ui',
    emptyOutDir: true,
  },
  server: {
    fs: { allow: [fileURLToPath(new URL('.', import.meta.url)), fileURLToPath(new URL('../../../sdk/agent', import.meta.url)), fileURLToPath(new URL('../../../runtime/protocol/src', import.meta.url))] },
    proxy: {
      '/v1': {
        target: 'http://localhost:18080',
        changeOrigin: true,
      },
      '/api': {
        target: 'http://localhost:18080',
        changeOrigin: true,
      },
    },
  },
});
