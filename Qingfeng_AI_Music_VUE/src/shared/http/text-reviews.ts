import { getJson, requestJson } from './api-client'

export type TextReviewKind = 'ARTIST_NAME' | 'ARTIST_BIO' | 'SONG_TITLE' | 'SONG_DESCRIPTION' | 'ALBUM_TITLE' | 'ALBUM_DESCRIPTION' | 'SONG_STORY'
export type TextReview = { kind: TextReviewKind; status: 'APPROVED' | 'PENDING' | 'REJECTED' | 'PROCESSING'; note?: string | null;
  id?: string; message?: string; canRetry?: boolean; canAppeal?: boolean }

export function readTextReviews(target?: string, version = 0) {
  const query = new URLSearchParams({ version: String(version) })
  if (target) query.set('target', target)
  return getJson<TextReview[]>('app/text-reviews?' + query)
}
export const retryTextReview = (id: string) => requestJson<TextReview>(`app/text-reviews/${encodeURIComponent(id)}/retry`, 'POST', {})
export const appealTextReview = (id: string) => requestJson<TextReview>(`app/text-reviews/${encodeURIComponent(id)}/appeal`, 'POST', {})

export function getProfileTextReviews() {
  return getJson<TextReview[]>('app/artist-profile/text-reviews').catch(() => undefined)
}

export function textReviewMessage(review?: TextReview | null) {
  if (review?.message) return review.message
  if (review?.status === 'PROCESSING') return '内容已保存，审核服务暂时异常，正在自动重试。原内容继续显示。'
  if (review?.status === 'PENDING') return '新内容正在审核，原内容继续显示。'
  if (review?.status === 'REJECTED') return review.note || '内容未通过审核，请修改后重试。'
  return ''
}
