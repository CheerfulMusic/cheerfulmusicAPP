import { ApiError, requestJson } from '../../shared/http/api-client'
import { t } from '../../shared/i18n'
import type { Work } from '../studio'
import type { CoverState } from '../works/api/covers'
import type { AudioAsset } from '../works/api/detail'
import type { LibraryItem } from '../works/api/works'
import { librarySongTitle, songBaseTitle } from '../works/model/song-title'
import { awaitingFinalization } from '../works/model/song-finalization'
import type { Recording } from './api'

const workPath = (id: string) => 'app/works/' + encodeURIComponent(id)
const workPageSize = 20
const batchSize = 5

async function readVersions(workId: string, title: string, coverId: string | null): Promise<Recording[]> {
  const versions = await requestJson<AudioAsset[]>(workPath(workId) + '/audio')
  return versions.filter(asset => asset.origin === 'GENERATED' && asset.byteSize > 0 && !awaitingFinalization(asset)).map(asset => ({
    workId, assetId: asset.id, title: asset.finalizedTitle || title, version: asset.versionNumber ?? null, coverId,
  }))
}

async function ignoreMissing<T>(read: Promise<T[]>): Promise<T[]> {
  try {
    return await read
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) return []
    throw error
  }
}

// Use the normal account's authorized GET routes without creating a session or transferring audio.
export async function readAccountRecordings(page: number) {
  const rows = await requestJson<LibraryItem[]>('app/works/library?page=' + page)
  const recordings: Recording[] = []
  for (let start = 0; start < rows.length; start += batchSize) {
    const batch = rows.slice(start, start + batchSize)
    const results = await Promise.all(batch.map(item =>
      ignoreMissing(readVersions(item.work.id, librarySongTitle(item), item.coverId ?? null))))
    recordings.push(...results.flat())
  }
  return { recordings, hasMore: rows.length === workPageSize }
}

export function readAccountWorkRecordings(id: string) {
  return ignoreMissing((async () => {
    const work = await requestJson<Work>(workPath(id))
    const cover = await requestJson<CoverState>(workPath(id) + '/covers')
    const title = songBaseTitle(work.title) || (work.recipient
      ? t('写给{recipient}的歌', { recipient: work.recipient }) : t('我的原创歌曲'))
    return readVersions(id, title, cover.currentCoverId)
  })())
}
