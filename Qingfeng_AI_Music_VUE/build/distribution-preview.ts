import { createHash } from 'node:crypto'
import type { IncomingMessage } from 'node:http'
import { Readable, Transform } from 'node:stream'
import { pipeline } from 'node:stream/promises'
import type { Plugin, ProxyOptions } from 'vite'
import { distributionPreviewApiBase } from '../src/modules/distribution/preview-endpoint'

const previewCookies = /^(QF_SESSION|XSRF-TOKEN)=/
const cookieMarker = 'QF_DISTRIBUTION_PREVIEW_'
const route = /^\/source\/([a-zA-Z0-9-]{1,64})\/(audio|covers)\/([a-zA-Z0-9-]{1,64})$/
const loopback = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1'])

function cookies(req: IncomingMessage) {
  return (req.headers.cookie ?? '').split(';').map(cookie => cookie.trim())
}

function prefix(req: IncomingMessage) {
  const primary = cookies(req).find(cookie => cookie.startsWith('QF_SESSION=')) ?? 'anonymous'
  return cookieMarker + createHash('sha256').update(primary).digest('hex').slice(0, 24) + '_'
}

export function distributionPreviewProxy(port: string): Record<string, ProxyOptions> {
  if (!/^\d{1,5}$/.test(port) || Number(port) < 1024 || Number(port) > 65535)
    throw new Error('Invalid local distribution preview port')
  return {
    [`^${distributionPreviewApiBase}/(?:public/(?:csrf|session)$|app/(?:distribution(?:/|$)|works/[^/]+/(?:audio|covers)/[^/?]+(?:[?]|$)))`]: {
      target: 'http://127.0.0.1:' + port,
      changeOrigin: true,
      rewrite: path => '/api' + path.slice(distributionPreviewApiBase.length),
      cookiePathRewrite: distributionPreviewApiBase,
      bypass: req => { if (!loopback.has(req.socket.remoteAddress ?? '')) return false },
      configure: proxy => {
        proxy.on('proxyReq', (forwarded, req) => {
          const scope = prefix(req)
          const scoped = cookies(req).filter(cookie => cookie.startsWith(scope))
            .map(cookie => cookie.slice(scope.length)).filter(cookie => previewCookies.test(cookie))
          forwarded.removeHeader('authorization')
          if (scoped.length) forwarded.setHeader('cookie', scoped.join('; '))
          else forwarded.removeHeader('cookie')
        })
        proxy.on('proxyRes', (response, req) => {
          const setCookie = response.headers['set-cookie']
          if (setCookie) response.headers['set-cookie'] = setCookie.filter(cookie => previewCookies.test(cookie))
            .map(cookie => prefix(req) + cookie)
        })
      },
    },
  }
}

export function distributionRecordingSource(mainApiTarget: string): Plugin {
  return {
    name: 'distribution-preview-recording-source',
    configureServer(server) {
      server.middlewares.use(distributionPreviewApiBase + '/source', async (req, res) => {
        const match = route.exec('/source' + (req.url ?? ''))
        if (!match || req.method !== 'GET' || !loopback.has(req.socket.remoteAddress ?? '')) {
          res.writeHead(404).end()
          return
        }
        const [, work, kind, asset] = match
        const signal = AbortSignal.timeout(60000)
        try {
          const source = new URL(`/api/app/works/${work}/${kind}/${asset}`, mainApiTarget)
          const regularCookies = cookies(req).filter(cookie => !cookie.startsWith(cookieMarker)).join('; ')
          let media = await fetch(source, {
            headers: regularCookies ? { cookie: regularCookies } : {}, redirect: 'manual', signal,
          })
          const location = media.headers.get('location')
          if (location && media.status >= 300 && media.status < 400) {
            const cdn = new URL(location)
            await media.body?.cancel()
            if (cdn.origin !== 'https://media.cheerfulmusic.com' || cdn.username || cdn.password) {
              res.writeHead(502).end()
              return
            }
            media = await fetch(cdn, { redirect: 'error', signal })
          }
          const contentType = media.headers.get('content-type') ?? ''
          const length = Number(media.headers.get('content-length'))
          const audio = kind === 'audio'
          const limit = (audio ? 20 : 5) * 1024 * 1024
          const permitted = audio ? /^audio\/(mpeg|wav|x-wav|mp3)(?:;|$)/i : /^image\/(jpeg|png)(?:;|$)/i
          if (media.status !== 200 || !media.body || !permitted.test(contentType)
            || length > limit) {
            await media.body?.cancel()
            res.writeHead(media.status === 401 || media.status === 403 || media.status === 404 ? media.status : 502).end()
            return
          }
          res.writeHead(200, { 'Content-Type': contentType, 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' })
          let copied = 0
          const bounded = new Transform({ transform(chunk: Buffer, _encoding, done) {
            copied += chunk.length
            if (copied > limit) done(new Error('Recording snapshot exceeds its size limit'))
            else done(null, chunk)
          } })
          await pipeline(Readable.fromWeb(media.body as import('node:stream/web').ReadableStream), bounded, res)
        } catch {
          if (!res.headersSent) res.writeHead(502).end()
          else res.destroy()
        }
      })
    },
  }
}
