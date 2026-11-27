import type { EditorialTrack } from './editorial'

type Ref = EditorialTrack['ref']
type SourceTrack = { id: string; publication?: { song: { id: string; version: number } } }

export function captureRef(track: SourceTrack, group?: 'square' | 'wide', artwork?: string): Ref {
  const song = track.publication?.song
  return song ? { source: 'PUBLIC_RELEASE', id: song.id, version: song.version, group, artwork }
    : { source: 'SAMPLE', id: track.id, version: 0, group, artwork }
}

export function editorialCapture(surface: 'home' | 'discover' | 'summit') {
  const query = new URLSearchParams(window.location.search)
  const key = query.get('placement')
  const token = query.get('takeover')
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
  return {
    key,
    send(items: Ref[] | undefined, publicItems?: Ref[]) {
      opener.postMessage({ kind: 'qingfeng-editorial-capture', token, key,
        layout: items ? { enabled: true, items, publicItems } : undefined }, origin)
    },
  }
}
