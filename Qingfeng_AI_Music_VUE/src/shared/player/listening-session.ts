import { requestJson } from '../http/api-client'
import { beginListeningIdentity, confirmListeningIdentity, forgetListeningIdentity } from './listening-access'

let pending: Promise<void> | undefined
let generation = 0

function preconnect(value: string) {
  try {
    const url = new URL(value)
    if (url.protocol !== 'https:' || url.username || url.password || url.search || url.hash || !['', '/'].includes(url.pathname)) return
    if (document.querySelector('link[data-listening-cdn]')) return
    const link = document.createElement('link')
    link.rel = 'preconnect'; link.href = url.origin; link.crossOrigin = 'anonymous'; link.dataset.listeningCdn = ''
    document.head.appendChild(link)
  } catch { /* Playback still works without this connection hint. */ }
}

export function refreshListeningSession(): Promise<void> {
  if (pending) return pending
  beginListeningIdentity()
  const version = generation
  const request = requestJson<{ authenticated: boolean; previewSeconds: number; cdnOrigin: string }>('public/listening/status')
    .then(result => {
      if (version !== generation) return
      if (typeof result.authenticated !== 'boolean' || result.previewSeconds !== 30 || typeof result.cdnOrigin !== 'string') throw new Error('Invalid listening status')
      confirmListeningIdentity(result.authenticated)
      preconnect(result.cdnOrigin)
    }).finally(() => { if (pending === request) pending = undefined })
  pending = request
  return request
}

/** A confirmed logout must invalidate an older in-flight status read and decoded full audio. */
export function clearListeningSession() { generation++; pending = undefined; forgetListeningIdentity() }

export function installListeningSession() {
  const refresh = () => { void refreshListeningSession().catch(() => undefined) }
  const changed = () => { generation++; pending = undefined; refresh() }
  const visible = () => { if (document.visibilityState === 'visible') refresh() }
  refresh()
  window.addEventListener('qingfeng:identity-changed', changed)
  document.addEventListener('visibilitychange', visible)
  window.addEventListener('focus', refresh)
  return () => {
    window.removeEventListener('qingfeng:identity-changed', changed)
    document.removeEventListener('visibilitychange', visible)
    window.removeEventListener('focus', refresh)
  }
}
