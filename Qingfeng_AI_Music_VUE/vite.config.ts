/// <reference types="vitest/config" />
import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'
import legacy from '@vitejs/plugin-legacy'
import { fileURLToPath } from 'node:url'
import {previewMediaPlugin} from './build/preview-media'
import { siteSeoPlugin } from './build/site-seo'
import { distributionPreviewApiBase } from './src/modules/distribution/preview-endpoint'

const previewCookies = /^(QF_SESSION|XSRF-TOKEN)=/
const previewCookiePrefix = 'QF_DISTRIBUTION_PREVIEW_'

const posterModule = fileURLToPath(new URL('./src/modules/works/model/song-poster.ts', import.meta.url))
const wechatCardModule = fileURLToPath(new URL('./src/modules/works/components/wechat-self-card-embed.ts', import.meta.url))

export default defineConfig(({ mode, command, isPreview }) => {
  const env = loadEnv(mode, process.cwd(), '')
  const localDistributionBackend = command === 'serve' && !isPreview
    && env.VITE_DISTRIBUTION_LOCAL_BACKEND === 'true' && env.VITE_DISTRIBUTION_ENABLED !== 'true'
  return {
    plugins: [
      vue(),
      previewMediaPlugin(),
      siteSeoPlugin(),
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
        ...(localDistributionBackend ? {
          [`^${distributionPreviewApiBase}/(?:public/(?:csrf|session)$|app/(?:distribution(?:/|$)|works/[^/]+/(?:audio|covers)/[^/?]+(?:[?]|$)))`]: {
            target: 'http://127.0.0.1:18082',
            changeOrigin: true,
            rewrite: path => path.slice(distributionPreviewApiBase.length - '/api'.length),
            cookiePathRewrite: distributionPreviewApiBase,
            bypass: req => {
              const remote = req.socket.remoteAddress
              if (remote !== '127.0.0.1' && remote !== '::1' && remote !== '::ffff:127.0.0.1') return false
            },
            configure: proxy => {
              proxy.on('proxyReq', (forwarded, req) => {
                const cookies = (req.headers.cookie ?? '').split(';').map(cookie => cookie.trim())
                  .filter(cookie => cookie.startsWith(previewCookiePrefix))
                  .map(cookie => cookie.slice(previewCookiePrefix.length))
                  .filter(cookie => previewCookies.test(cookie))
                forwarded.removeHeader('authorization')
                if (cookies.length) forwarded.setHeader('cookie', cookies.join('; '))
                else forwarded.removeHeader('cookie')
              })
              proxy.on('proxyRes', response => {
                const cookies = response.headers['set-cookie']
                if (cookies) response.headers['set-cookie'] = cookies.filter(cookie => previewCookies.test(cookie))
                  .map(cookie => previewCookiePrefix + cookie)
              })
            },
          },
        } : {}),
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
