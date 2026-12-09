import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig(({ mode }) => {
  const target = mode === 'integration' ? process.env.VITE_OPERATIONS_API_PROXY_TARGET || 'http://127.0.0.1:18082' : 'http://127.0.0.1:8080'
  return {
    plugins: [vue()],
    build: mode === 'local-monitor' ? { rolldownOptions: { input: 'system-monitor.html' } } : {},
    server: {
      host: '127.0.0.1', port: mode === 'integration' ? 15176 : 5174, strictPort: true,
      proxy: { '/api': { target, changeOrigin: false }, '/media': target },
    },
  }
})
