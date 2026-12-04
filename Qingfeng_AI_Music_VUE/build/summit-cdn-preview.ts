import { createHash, randomUUID } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import type { Plugin } from 'vite'

const loopback = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1'])
const cdnOrigin = 'https://media.cheerfulmusic.com'
const mediaRoute = /^\/media\/recommendations\/(nyc-summit-[a-z0-9-]+-[a-f0-9]{12}-(?:original\.mp3|cover\.jpg))$/
const registeredMedia = /^[ \t]*Map\.entry\("recommendations\/(nyc-summit-[a-z0-9-]+-([a-f0-9]{12})-(original|cover)\.(?:mp3|jpg))", "(qingfeng\/recommendation-samples\/\d{8}\/\3\/\2\/\1)"\),?[ \t]*$/gm

export function summitCdnPreview(registryPath: string, propertiesPath: string, audioViaBackend = false): Plugin {
  return {
    name: 'summit-cdn-preview',
    apply: 'serve',
    configureServer(server) {
      server.middlewares.use(async (req, res, next) => {
        const match = mediaRoute.exec(req.url?.split('?', 1)[0] ?? '')
        if (audioViaBackend && match?.[1]?.endsWith('.mp3')) return next()
        if (!match || (req.method !== 'GET' && req.method !== 'HEAD') || !loopback.has(req.socket.remoteAddress ?? '')) {
          return next()
        }

        try {
          // Read the backend allowlist on demand so new local track registrations work without a Java restart.
          const registry = await readFile(registryPath, 'utf8')
          const entry = Array.from(registry.matchAll(registeredMedia)).find(([, name]) => name === match[1])
          if (!entry) return next()

          const properties = await readFile(propertiesPath, 'utf8')
          const settings = new Map(Array.from(
            properties.matchAll(/^[ \t]*qingfeng\.cdn\.(domain|enabled|key-primary|uid)[ \t]*=[ \t]*(.*)$/gm),
            ([, field, value]) => [field, value!.trim()] as const,
          ))
          const key = settings.get('key-primary')
          const uid = settings.get('uid') || '0'
          if (settings.get('enabled') !== 'true' || settings.get('domain')?.replace(/\/+$/, '') !== cdnOrigin
            || !key || !/^[a-zA-Z0-9_]+$/.test(uid)) return next()

          const uri = '/' + entry[4]
          const nonce = randomUUID().replaceAll('-', '')
          const parts = [Math.floor(Date.now() / 1000), nonce, uid].join('-')
          const digest = createHash('md5').update([uri, parts, key].join('-')).digest('hex')
          res.writeHead(302, {
            Location: cdnOrigin + uri + '?auth_key=' + parts + '-' + digest,
            'Cache-Control': 'no-store',
            'Referrer-Policy': 'no-referrer',
          }).end()
        } catch {
          next()
        }
      })
    },
  }
}
