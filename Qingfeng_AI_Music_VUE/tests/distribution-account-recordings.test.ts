import { afterEach, expect, it, vi } from 'vitest'
import { readAccountRecordings, readAccountWorkRecordings } from '../src/modules/distribution/account-recordings'

const work = (id: string, title: string) => ({
  id, title, recipient: '', occasion: '', story: '', message: '', style: '', vocalGender: 'AUTO', version: 1,
})
const audio = (id: string, versionNumber: number, origin = 'GENERATED', byteSize = 256) => ({
  id, workId: 'work-0', contentType: 'audio/mpeg', origin, byteSize, versionNumber,
})
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status })

afterEach(() => vi.unstubAllGlobals())

it('lists every valid generated version using the normal account API and GET requests', async () => {
  const rows = Array.from({ length: 20 }, (_, i) => ({
    work: work('work-' + i, 'Recorded song'), status: 'COMPLETED', coverId: 'cover-1',
  }))
  const fetch = vi.fn(async (path: string, _options: RequestInit) => {
    if (path === '/api/app/works/library?page=2') return json(rows)
    if (path === '/api/app/works/work-0/audio') return json([
      audio('version-2', 2), audio('version-1', 1), audio('imported', 3, 'IMPORTED'), audio('empty', 4, 'GENERATED', 0),
    ])
    if (path === '/api/app/works/work-1/audio') return json({ message: 'Deleted' }, 404)
    return json([])
  })
  vi.stubGlobal('fetch', fetch)

  const result = await readAccountRecordings(2)
  expect(result.hasMore).toBe(true)
  expect(result.recordings).toEqual([2, 1].map(version => ({
    workId: 'work-0', assetId: 'version-' + version, title: 'Recorded song', version, coverId: 'cover-1',
  })))
  expect(fetch.mock.calls.every(([path, options]) => path.startsWith('/api/app/works/') && options.method === 'GET')).toBe(true)
})

it('loads a linked work outside the first page without creating an order or session', async () => {
  const fetch = vi.fn()
    .mockResolvedValueOnce(json(work('older-work', 'Older recording')))
    .mockResolvedValueOnce(json({ currentCoverId: 'older-cover', version: 1, assets: [], edits: [], aiAvailable: false }))
    .mockResolvedValueOnce(json([{ ...audio('older-version', 3), workId: 'older-work' }]))
  vi.stubGlobal('fetch', fetch)

  await expect(readAccountWorkRecordings('older-work')).resolves.toEqual([{
    workId: 'older-work', assetId: 'older-version', title: 'Older recording', version: 3, coverId: 'older-cover',
  }])
  expect(fetch.mock.calls.map(([path, options]) => [path, options.method])).toEqual([
    ['/api/app/works/older-work', 'GET'], ['/api/app/works/older-work/covers', 'GET'], ['/api/app/works/older-work/audio', 'GET'],
  ])
})

it('does not load media for an unavailable work and preserves authentication failures', async () => {
  const fetch = vi.fn()
    .mockResolvedValueOnce(json({ message: 'Not found' }, 404))
    .mockResolvedValueOnce(json({ message: 'Unauthorized' }, 401))
  vi.stubGlobal('fetch', fetch)

  await expect(readAccountWorkRecordings('missing-work')).resolves.toEqual([])
  await expect(readAccountWorkRecordings('missing-work')).rejects.toMatchObject({ status: 401 })
  expect(fetch.mock.calls.map(([path]) => path)).toEqual(['/api/app/works/missing-work', '/api/app/works/missing-work'])
})
