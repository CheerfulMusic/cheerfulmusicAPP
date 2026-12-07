// @vitest-environment happy-dom
import { afterEach, expect, it, vi } from 'vitest'
import { checkEditorialImages, imageLoads } from '../src/shared/http/editorial-images'
import type { EditorialSlot } from '../src/shared/http/editorial'

afterEach(() => { vi.unstubAllGlobals(); vi.useRealTimers() })
function images() {
  const instances: { naturalWidth: number; complete: boolean; onload?: () => void; onerror?: () => void; src: string; removeAttribute: ReturnType<typeof vi.fn> }[] = []
  vi.stubGlobal('Image', class {
    naturalWidth = 0; complete = false; src = ''; onload?: () => void; onerror?: () => void
    removeAttribute = vi.fn()
    constructor() { instances.push(this) }
  })
  return instances
}
it('requires an actual decoded image and reports broken, timed out and cached images', async () => {
  vi.useFakeTimers()
  const instances = images()
  const good = imageLoads('/good.jpg'), bad = imageLoads('/returns-login-html'), slow = imageLoads('/slow.jpg')
  instances[0]!.naturalWidth = 100; instances[0]!.onload!()
  instances[1]!.onerror!()
  await vi.advanceTimersByTimeAsync(8000)
  expect(await Promise.all([good, bad, slow])).toEqual([true, false, false])
  expect(instances[2]!.removeAttribute).toHaveBeenCalledWith('src')
  vi.stubGlobal('Image', class { complete = true; naturalWidth = 32; src = ''; onload = null; onerror = null })
  expect(await imageLoads('/cached.jpg')).toBe(true)
})
it('checks unique published covers and both banner sizes and ignores disabled placements', async () => {
  const instances = images()
  const slot: EditorialSlot = { enabled: true, version: 2, tracks: [
    { ref: { source: 'SAMPLE', id: 'song', version: 0 }, title: 'Song', artist: '', audio: '/a.mp3', cover: '/published-cover.jpg' },
    { ref: { source: 'SAMPLE', id: 'banner', version: 0, banner: { desktopImage: 'desktop', mobileImage: 'mobile' } }, title: 'Banner', artist: '', audio: '/b.mp3', cover: '/unused-cover.jpg' },
  ] }
  const checked = checkEditorialImages(slot)
  expect(instances.map(image => image.src)).toEqual(['/published-cover.jpg', '/api/public/editorial/banner-images/desktop', '/api/public/editorial/banner-images/mobile'])
  for (const [index, image] of instances.entries()) { image.naturalWidth = index === 2 ? 0 : 20; image.onload!() }
  expect(await checked).toEqual({ checked: 3, failed: 1 })
  expect(await checkEditorialImages({ ...slot, enabled: false })).toEqual({ checked: 0, failed: 0 })
})
