import { requestEditorialPage } from './editorial'
import type { EditorialTrack } from './editorial'
import { readInviteStatus } from '../../modules/beta-access/api'
import { checkEditorialImages } from './editorial-images'

type Ref = EditorialTrack['ref']
type SourceTrack = { id: string; publication?: { song: { id: string; version: number } } }

export function captureRef(track: SourceTrack, group?: 'square' | 'wide', artwork?: string): Ref {
  const song = track.publication?.song
  return song ? { source: 'PUBLIC_RELEASE', id: song.id, version: song.version, group, artwork }
    : { source: 'SAMPLE', id: track.id, version: 0, group, artwork }
}

function editorialChannel(surface: 'home' | 'discover' | 'summit', action: 'takeover' | 'verify') {
  const query = new URLSearchParams(window.location.search)
  const key = query.get('placement')
  const token = query.get(action)
  const origin = query.get('replyTo')
  const opener = window.opener
  if (!opener || !key?.startsWith(surface + '.') || !/^[a-z.]{3,64}(?:-[a-z.]+)*$/.test(key)
      || !token || !/^[0-9a-f-]{36}$/.test(token) || !origin) return
  const local = (hostname: string) => hostname === '127.0.0.1' || hostname === 'localhost'
  try {
    const target = new URL(origin)
    const loopback = import.meta.env.DEV && local(location.hostname) && local(target.hostname)
      && (target.protocol === 'http:' || target.protocol === 'https:')
    if (target.origin !== origin || (origin !== 'https://admin.cheerfulmusic.com' && !loopback)) return
  } catch { return }
  return { key, query, send(kind: string, payload: object) {
    opener.postMessage({ kind, token, key, ...payload }, origin)
  } }
}

export function editorialCapture(surface: 'home' | 'discover' | 'summit') {
  const channel = editorialChannel(surface, 'takeover')
  if (channel) return { key: channel.key, send(items: Ref[] | undefined, publicItems?: Ref[]) {
    channel.send('qingfeng-editorial-capture', { layout: items ? { enabled: true, items, publicItems } : undefined })
  } }
}

export function editorialPublicationReporter(surface: 'home' | 'discover' | 'summit') {
  const channel = editorialChannel(surface, 'verify')
  const supported = ['discover.carousel', 'discover.featured', 'discover.vocal', 'discover.genre.jazz-soul', 'summit.new-york',
    'home.trending.mandopop', 'home.trending.electronic', 'home.trending.global-pop', 'home.trending.hip-hop-rnb']
  if (!channel || !supported.includes(channel.key)) return
  const audience = channel.query.get('audience')
  if (audience !== 'guest' && (audience !== 'invited' || surface !== 'discover')) return
  const send = (payload: object) => channel.send('qingfeng-editorial-verification', payload)
  return async () => {
    try {
      if (audience === 'invited' && channel.key !== 'discover.carousel') {
        const status = await readInviteStatus()
        if (!status.enabled) {
          send({ status: 'unavailable' })
          return
        }
        if (!status.admitted) {
          send({ status: 'invite-required' })
          return
        }
      }
      const slot = (await requestEditorialPage(surface, audience === 'guest' || channel.key === 'discover.carousel'))[channel.key]
      if (!slot) {
        send({ status: 'fallback' })
      } else if (Number.isSafeInteger(slot.version) && typeof slot.enabled === 'boolean' && Array.isArray(slot.tracks)) {
        const images = await checkEditorialImages(slot)
        send({ status: 'loaded', version: slot.version, count: slot.tracks.length, enabled: slot.enabled, images })
      } else {
        send({ status: 'unavailable' })
      }
    } catch {
      send({ status: 'unavailable' })
    }
  }
}
