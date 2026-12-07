import { apiUrl } from './api-client'
import type { EditorialSlot } from './editorial'

/** Check decoded images, not just successful HTTP responses (login/error HTML can return 200). */
export function imageLoads(url: string, timeoutMs = 8000): Promise<boolean> {
  if (!url) return Promise.resolve(false)
  return new Promise(resolve => {
    const image = new Image()
    let finished = false
    const finish = (loaded: boolean) => {
      if (finished) return
      finished = true
      clearTimeout(timer)
      image.onload = image.onerror = null
      if (!loaded) image.removeAttribute('src')
      resolve(loaded)
    }
    const timer = setTimeout(() => finish(false), timeoutMs)
    image.onload = () => finish(image.naturalWidth > 0)
    image.onerror = () => finish(false)
    image.src = url
    if (image.complete) finish(image.naturalWidth > 0)
  })
}

export async function checkEditorialImages(slot: EditorialSlot) {
  const urls = new Set<string>()
  if (slot.enabled) for (const track of slot.tracks) {
    const banner = track.ref.banner
    const desktop = banner?.desktopImage
    const mobile = banner?.mobileImage ?? desktop
    if (!desktop || !mobile) urls.add(track.cover)
    for (const id of [desktop, mobile]) if (id) urls.add(apiUrl('public/editorial/banner-images/' + encodeURIComponent(id)))
  }
  const results = await Promise.all([...urls].map(url => imageLoads(url)))
  return { checked: results.length, failed: results.filter(loaded => !loaded).length }
}
