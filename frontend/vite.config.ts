import { fileURLToPath, URL } from 'node:url'

import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import vueDevTools from 'vite-plugin-vue-devtools'
import tailwindcss from '@tailwindcss/vite'

// https://vite.dev/config/
export default defineConfig(({ mode }) => ({
  plugins: [vue(), ...(mode === 'development' ? [vueDevTools()] : []), tailwindcss()],
  build: {
    outDir: '../backend/src/main/resources/static',
    emptyOutDir: true,
    minify: true,
  },
  optimizeDeps: {
    esbuildOptions: {
      loader: {
        '.keep': 'empty',
      },
    },
  },
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
      'codemirror/mode': '/node_modules/codemirror/mode', // Alias für CodeMirror-Modi
    },
  },
}))
