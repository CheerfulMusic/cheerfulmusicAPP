/// <reference types="vitest/config" />
import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'
import legacy from '@vitejs/plugin-legacy'
import { fileURLToPath } from 'node:url'
import { resolve } from 'node:path'
import {previewMediaPlugin} from './build/preview-media'
import { siteSeoPlugin } from './build/site-seo'
import { distributionPreviewProxy, distributionRecordingSource } from './build/distribution-preview'
import { summitCdnPreview } from './build/summit-cdn-preview'

const posterModule = fileURLToPath(new URL('./src/modules/works/model/song-poster.ts', import.meta.url))
const wechatCardModule = fileURLToPath(new URL('./src/modules/works/components/wechat-self-card-embed.ts', import.meta.url))
const recommendationRegistry = fileURLToPath(new URL('../Qingfeng_AI_Music/qf-server/src/main/java/com/qingfeng/music/server/hotsong/RecommendationSamples.java', import.meta.url))
const projectDirectory = fileURLToPath(new URL('.', import.meta.url))

export default defineConfig(({ mode, command, isPreview }) => {
  const env = loadEnv(mode, process.cwd(), '')
  const mainApiTarget = env.VITE_API_PROXY_TARGET || 'http://127.0.0.1:8080'
  const summitProperties = command === 'serve' && !isPreview && mode === 'development'
    ? env.QINGFENG_LOCAL_SUMMIT_CDN_PROPERTIES?.trim() : undefined
  const localDistributionBackend = command === 'serve' && !isPreview
    && env.VITE_DISTRIBUTION_LOCAL_BACKEND === 'true' && env.VITE_DISTRIBUTION_ENABLED !== 'true'
  return {
    plugins: [
      vue(),
      previewMediaPlugin(),
      siteSeoPlugin(),
      ...(summitProperties ? [summitCdnPreview(recommendationRegistry, resolve(projectDirectory, summitProperties), true)] : []),
      ...(localDistributionBackend ? [distributionRecordingSource(mainApiTarget)] : []),
      // 微信/老版本内置 WebView 对 <script type="module" crossorigin> 有静默失败坑，
      // 会整页白屏（#app 为空、仅 <title> 显示）。生成一份 nomodule 的 ES5 兜底，
      // 让所有 WebView 都能加载，桌面现代浏览器仍走原 module 构建。
      legacy({
        targets: [
          'defaults',
          'ios >= 12',
          'android >= 6',
          'chrome >= 56',
          'safari >= 10',
          'edge >= 18',
          'firefox >= 60',
          'not dead',
        ],
        renderLegacyChunks: true,
        polyfills: true,
      }),
    ],
    base: '/',
    resolve: { alias: { '/brand/song-poster.js': posterModule, '/brand/wechat-self-card.js': wechatCardModule } },
    build: {
      manifest: true,
      modulePreload: {
        // WebKit can retain failed modulepreloads across a reload. Let the login
        // module fetch its JS imports normally, while still preloading its styles.
        resolveDependencies: (filename, dependencies) => /(?:^|\/)LoginModal-[^/]+\.js$/.test(filename)
          ? dependencies.filter(path => path.endsWith('.css')) : dependencies,
      },
      rolldownOptions: {
        input: { index: fileURLToPath(new URL('./index.html', import.meta.url)), 'song-poster': posterModule, 'wechat-self-card': wechatCardModule },
        preserveEntrySignatures: 'exports-only',
        output: { entryFileNames: chunk => ['song-poster', 'wechat-self-card'].includes(chunk.name) ? 'brand/[name].js' : 'assets/[name]-[hash].js' },
      },
    },
    test: { setupFiles: ['./tests/setup-locale.ts'] },
    server: {
      port: 5173,
      strictPort: true,
      proxy: {
        ...(localDistributionBackend ? distributionPreviewProxy(env.VITE_DISTRIBUTION_LOCAL_PORT || '18082') : {}),
        '^/media/recommendations/nyc-summit-[a-z0-9-]+-[a-f0-9]{12}-original\\.mp3(?:[?]|$)': {
          target: mainApiTarget,
          changeOrigin: true,
        },
        '^/media/(?:sample-[a-z0-9-]+-v[12](?:-preview-128\\.mp3|-cover\\.jpg)|explore-(?:(?:love|family|travel)-v1\\.webp|(?:disco|rock|electronic|instrumental)-v1\\.jpg|guofeng-v1\\.svg)|recommendations/[a-z0-9-]+-[a-f0-9]{12}-(?:preview-128\\.mp3|cover\\.jpg))(?:[?]|$)': {
          target: env.VITE_API_PROXY_TARGET || 'http://127.0.0.1:8080',
          changeOrigin: true,
        },
        '/song/': { target: env.VITE_API_PROXY_TARGET || 'http://127.0.0.1:8080', changeOrigin: true },
        '/api': { target: env.VITE_API_PROXY_TARGET || 'http://127.0.0.1:8080', changeOrigin: true },
      },
    },
  }
})
